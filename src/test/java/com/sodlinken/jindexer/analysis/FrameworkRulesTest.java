package com.sodlinken.jindexer.analysis;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P2：框架规则数据化（单一事实来源）的单元测试。
 */
class FrameworkRulesTest {

    @Test
    void rulesAreNonEmptyUniqueAndCoverAllCategories() {
        assertFalse(FrameworkRules.rules().isEmpty());
        Set<String> seen = new HashSet<>();
        for (FrameworkRules.Rule r : FrameworkRules.rules()) {
            assertNotNull(r.annotation());
            assertFalse(r.annotation().isBlank());
            assertNotNull(r.target());
            assertNotNull(r.category());
            // 同一 (注解, 位置, 类别) 只能出现一次
            assertTrue(seen.add(r.annotation() + "|" + r.target() + "|" + r.category()),
                    "重复规则: " + r);
        }
        EnumSet<FrameworkRules.Category> cats = FrameworkRules.rules().stream()
                .map(FrameworkRules.Rule::category).collect(Collectors.toCollection(() -> EnumSet.noneOf(FrameworkRules.Category.class)));
        assertEquals(EnumSet.allOf(FrameworkRules.Category.class), cats, "五类规则都应有数据");
        // allAnnotations 是规则涉及的注解并集 + Override
        Set<String> expected = FrameworkRules.rules().stream().map(FrameworkRules.Rule::annotation).collect(Collectors.toSet());
        expected.add("Override");
        assertEquals(expected, FrameworkRules.allAnnotations());
    }

    @Test
    void newFrameworkEntryAnnotationsMatchOnTheRightTarget() {
        // 方法级：消息监听、WebSocket、JAX-RS、JPA 回调、JUnit 扩展
        for (String a : Set.of("KafkaHandler", "OnOpen", "GET", "PostPersist", "Lookup", "AfterAllCallback", "MessageMapping")) {
            assertTrue(FrameworkRules.matches(Set.of(a), FrameworkRules.Target.METHOD, FrameworkRules.Category.FRAMEWORK), a);
            assertFalse(FrameworkRules.matches(Set.of(a), FrameworkRules.Target.TYPE, FrameworkRules.Category.FRAMEWORK), a + " 不应作为类型级规则");
        }
        // 类型级：Servlet/WebService/WebSocket/自动配置
        for (String a : Set.of("WebServlet", "WebService", "ServerEndpoint", "SpringBootConfiguration", "AutoConfiguration", "TestConfiguration")) {
            assertTrue(FrameworkRules.matches(Set.of(a), FrameworkRules.Target.TYPE, FrameworkRules.Category.FRAMEWORK), a);
        }
        // 注入字段
        for (String a : Set.of("PersistenceUnit", "EJB", "Autowired", "Value")) {
            assertTrue(FrameworkRules.matches(Set.of(a), FrameworkRules.Target.FIELD, FrameworkRules.Category.INJECTION), a);
        }
        // 持久化与配置绑定
        assertTrue(FrameworkRules.matches(Set.of("Entity"), FrameworkRules.Target.TYPE, FrameworkRules.Category.PERSISTENCE));
        assertTrue(FrameworkRules.matches(Set.of("Document"), FrameworkRules.Target.TYPE, FrameworkRules.Category.PERSISTENCE));
        assertTrue(FrameworkRules.matches(Set.of("ConfigurationProperties"), FrameworkRules.Target.TYPE, FrameworkRules.Category.CONFIG_BOUND));
        assertTrue(FrameworkRules.matches(Set.of("Data"), FrameworkRules.Target.TYPE, FrameworkRules.Category.LOMBOK));
    }

    @Test
    void matchesAnyAndNegativeCases() {
        assertTrue(FrameworkRules.matchesAny(Set.of("Override", "KafkaListener"), FrameworkRules.Target.METHOD,
                FrameworkRules.Category.LOMBOK, FrameworkRules.Category.FRAMEWORK), "KafkaListener 命中 FRAMEWORK");
        assertFalse(FrameworkRules.matches(Set.of("MyCustomMethod"), FrameworkRules.Target.METHOD, FrameworkRules.Category.FRAMEWORK));
        assertFalse(FrameworkRules.matches(Set.of(), FrameworkRules.Target.METHOD, FrameworkRules.Category.FRAMEWORK));
        assertFalse(FrameworkRules.matches(null, FrameworkRules.Target.METHOD, FrameworkRules.Category.FRAMEWORK));
        assertFalse(FrameworkRules.matches(Set.of("KafkaListener"), FrameworkRules.Target.FIELD, FrameworkRules.Category.INJECTION));
        // Override 只进 allAnnotations（用于加载注解与单独判断），不被当作框架入口规则
        assertTrue(FrameworkRules.allAnnotations().contains("Override"));
        assertFalse(FrameworkRules.rules().stream().anyMatch(r -> r.annotation().equals("Override")));
    }
}
