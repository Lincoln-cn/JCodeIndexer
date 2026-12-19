package com.sodlinken.jindexer.analysis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 框架规则表（P2：规则数据化）。
 *
 * <p>死代码判定里“哪些注解意味着框架会主动调用/注入成员”的规则集中在这里声明为
 * {@link Rule} 数据，而不是散落在判定逻辑中的多个 {@code Set.of(...)}。新增框架支持
 * 只需在 {@link #RULES} 追加一行，不需要修改 {@code DeadCodeDetector.classifyExcluded}。
 * 规则只按注解简单名匹配（与索引里存储的注解名一致），不区分包名，所以同名自定义注解
 * 会被保守地当作框架注解处理（偏保守：可能少报，不会把真入口误报成死代码）。</p>
 *
 * <p>注意：这些规则只描述“框架会不会主动调用/写读它”，不构成“业务代码没有调用”的反证；
 * 判定结果仍是候选清单，删除前必须人工复核。</p>
 */
public final class FrameworkRules {

    /** 注解出现的位置。 */
    public enum Target { TYPE, METHOD, FIELD }

    /** 规则类别，对应 {@code excluded_by} 里的排除原因或框架面识别。 */
    public enum Category {
        /** 框架入口（控制器、消息监听、回调、测试方法等）：零业务引用也不代表死代码。 */
        FRAMEWORK,
        /** 依赖注入/配置值注入的字段或方法。 */
        INJECTION,
        /** 配置绑定类（Spring Boot Binder 通过 getter/setter 读写）。 */
        CONFIG_BOUND,
        /** 持久化映射类（JPA/Mongo/Redis 等通过访问器读写）。 */
        PERSISTENCE,
        /** Lombok 生成的访问器/构造器的类级注解。 */
        LOMBOK
    }

    /**
     * 一条规则。
     *
     * @param annotation 注解简单名
     * @param target     注解出现位置
     * @param category   规则类别
     */
    public record Rule(String annotation, Target target, Category category) {
    }

    private static final List<Rule> RULES = buildRules();

    private static final Map<Target, Map<Category, Set<String>>> BY_TARGET_CATEGORY;
    private static final Set<String> ALL_ANNOTATIONS;

    static {
        Map<Target, Map<Category, Set<String>>> byTarget = new EnumMap<>(Target.class);
        Set<String> all = new LinkedHashSet<>();
        all.add("Override");
        for (Rule r : RULES) {
            byTarget.computeIfAbsent(r.target(), k -> new EnumMap<>(Category.class))
                    .computeIfAbsent(r.category(), k -> new LinkedHashSet<>())
                    .add(r.annotation());
            all.add(r.annotation());
        }
        Map<Target, Map<Category, Set<String>>> frozen = new EnumMap<>(Target.class);
        for (Map.Entry<Target, Map<Category, Set<String>>> e : byTarget.entrySet()) {
            Map<Category, Set<String>> m = new EnumMap<>(Category.class);
            for (Map.Entry<Category, Set<String>> ce : e.getValue().entrySet()) {
                m.put(ce.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(ce.getValue())));
            }
            frozen.put(e.getKey(), Collections.unmodifiableMap(m));
        }
        BY_TARGET_CATEGORY = Collections.unmodifiableMap(frozen);
        ALL_ANNOTATIONS = Collections.unmodifiableSet(all);
    }

    private FrameworkRules() {
    }

    /** 全部规则（只读），用于测试与文档核对。 */
    public static List<Rule> rules() {
        return RULES;
    }

    /** 全部需要从索引注解表加载的注解简单名（规则涉及的 + Override）。 */
    public static Set<String> allAnnotations() {
        return ALL_ANNOTATIONS;
    }

    /** 某位置、某类别下的全部注解名。 */
    public static Set<String> annotations(Target target, Category category) {
        Map<Category, Set<String>> m = BY_TARGET_CATEGORY.get(target);
        if (m == null) return Set.of();
        return m.getOrDefault(category, Set.of());
    }

    /** 给定成员上实际出现的注解名集合，是否命中该位置/类别下的任意规则。 */
    public static boolean matches(Set<String> actualAnnotations, Target target, Category category) {
        if (actualAnnotations == null || actualAnnotations.isEmpty()) return false;
        Set<String> rules = annotations(target, category);
        if (rules.isEmpty()) return false;
        for (String a : actualAnnotations) {
            if (rules.contains(a)) return true;
        }
        return false;
    }

    /** 给定成员上实际出现的注解名集合，是否命中该位置下多个类别中的任意规则。 */
    public static boolean matchesAny(Set<String> actualAnnotations, Target target, Category... categories) {
        if (actualAnnotations == null || actualAnnotations.isEmpty()) return false;
        for (Category c : categories) {
            if (matches(actualAnnotations, target, c)) return true;
        }
        return false;
    }

    // ==================== 规则数据（单一事实来源） ====================

    private static List<Rule> buildRules() {
        List<Rule> rules = new ArrayList<>();

        // ---- Lombok：类上的注解意味着编译器生成 getter/setter/构造器等 ----
        for (String a : List.of(
                "Data", "Value", "Getter", "Setter", "Builder", "SuperBuilder",
                "AllArgsConstructor", "NoArgsConstructor", "RequiredArgsConstructor",
                "With", "Accessors", "EqualsAndHashCode", "ToString")) {
            rules.add(new Rule(a, Target.TYPE, Category.LOMBOK));
        }

        // ---- 框架入口：类级（类型本身由容器/框架实例化或调用）----
        for (String a : List.of(
                "SpringBootApplication", "SpringBootConfiguration", "TestConfiguration", "AutoConfiguration",
                "Configuration", "RestController", "Controller", "Service", "Repository", "Component",
                "ConfigurationProperties", "Mapper", "FeignClient", "Aspect", "ControllerAdvice",
                "RestControllerAdvice", "JsonComponent", "Converter", "IntegrationConverter",
                "EnableBinding", "ControllerEndpoint", "RestControllerEndpoint",
                "WebServlet", "WebFilter", "WebListener", "ServerEndpoint", "WebService",
                "Entity", "MappedSuperclass", "Embeddable", "Document", "RedisHash",
                "ConditionalOnProperty", "ConditionalOnBean", "ConditionalOnMissingBean",
                "SpringBootTest", "WebMvcTest", "DataJpaTest")) {
            rules.add(new Rule(a, Target.TYPE, Category.FRAMEWORK));
        }

        // ---- 框架入口：方法级（容器、消息中间件、测试框架、序列化、持久化回调等主动调用）----
        for (String a : List.of(
                // Spring 容器生命周期/装配
                "Bean", "Scheduled", "Schedules", "EventListener", "TransactionalEventListener", "Order", "Primary",
                "PostConstruct", "PreDestroy", "Lookup",
                // 依赖注入方法（构造器注入/方法注入/setter 注入）
                "Autowired", "Value", "Resource", "Inject", "Qualifier", "JakartaInject",
                // Spring MVC / WebFlux
                "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping",
                "MessageMapping", "SubscribeMapping", "ExceptionHandler", "InitBinder", "ModelAttribute",
                // JAX-RS
                "Path", "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH",
                // WebSocket
                "OnOpen", "OnMessage", "OnClose", "OnError",
                // 消息监听
                "KafkaListener", "KafkaHandler", "RabbitListener", "JmsListener", "StreamListener", "RabbitHandler",
                // Jackson
                "JsonCreator", "JsonGetter", "JsonSetter", "JsonProperty", "JsonAnyGetter", "JsonAnySetter", "JsonValue",
                // AOP / 缓存 / 事务
                "Around", "Before", "After", "AfterReturning", "AfterThrowing",
                "Cacheable", "CachePut", "CacheEvict", "CacheConfig", "Async", "Transactional",
                // JPA 生命周期回调
                "PrePersist", "PostPersist", "PreUpdate", "PostUpdate", "PreRemove", "PostRemove", "PostLoad",
                // JUnit
                "Test", "TestFactory", "ParameterizedTest", "RepeatedTest", "TestTemplate",
                "BeforeEach", "AfterEach", "BeforeAll", "AfterAll",
                "BeforeEachCallback", "AfterEachCallback", "AfterAllCallback",
                "BeforeTestExecutionCallback", "AfterTestExecutionCallback",
                // 项目/框架自定义入口（保留既有规则）
                "MachineId", "ScheduledTask", "FeignClient")) {
            rules.add(new Rule(a, Target.METHOD, Category.FRAMEWORK));
        }

        // ---- 注入字段：框架/容器反射写入 ----
        for (String a : List.of(
                "Autowired", "Value", "Resource", "Inject", "ConfigurationProperties", "Scheduled",
                "PersistenceContext", "PersistenceUnit", "Qualifier", "JakartaInject", "EJB")) {
            rules.add(new Rule(a, Target.FIELD, Category.INJECTION));
        }

        // ---- 配置绑定类：Spring Boot Binder 用 getter/setter 反射读写 ----
        rules.add(new Rule("ConfigurationProperties", Target.TYPE, Category.CONFIG_BOUND));

        // ---- 持久化映射类：访问器由 JPA/Mongo/Redis 等调用 ----
        for (String a : List.of("Entity", "MappedSuperclass", "Embeddable", "Document", "RedisHash")) {
            rules.add(new Rule(a, Target.TYPE, Category.PERSISTENCE));
        }

        return List.copyOf(rules);
    }
}
