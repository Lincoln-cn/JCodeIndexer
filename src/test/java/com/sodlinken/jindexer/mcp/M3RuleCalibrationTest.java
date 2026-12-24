package com.sodlinken.jindexer.mcp;

import com.sodlinken.jindexer.analysis.DeadCodeDetector;
import com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M3（3.2.0）精度规则校准的端到端单元测试：直接调用 {@link McpServer#computeDeadCodeAudit} /
 * {@link McpServer#computeConfigTreeAudit} 服务层（经真实 Indexer 写入临时索引库），
 * 逐条锁定 3.2.0 收紧后的误报形态：Logback XML setter 精确匹配、Jackson 字段注解、
 * 普通字符串字面量只进 uncertain、void 非写入动词不算半接线、框架 owner 跳过半接线、
 * 容器/嵌套 POJO 绑定键前缀与 Lombok 生成方法的配置审计。
 */
class M3RuleCalibrationTest {

    @TempDir
    Path projectDir;

    // ==================== 1. Logback XML：只把已配置属性视为反射 setter ====================

    @Test
    void logbackSetterIsFrameworkOnlyWhenConfiguredInXml() throws Exception {
        write("src/main/resources/logback.xml", """
            <?xml version="1.0" encoding="UTF-8"?>
            <configuration>
                <appender name="X" class="demo.XmlAppender">
                    <pattern>%m</pattern>
                    <queue-size>10</queue-size>
                </appender>
                <appender name="H" class="demo.HeuristicAppender"/>
            </configuration>
            """);
        write("src/main/java/demo/XmlAppender.java", """
            package demo;
            public class XmlAppender {
                public void setPattern(String p) { }
                public void setQueueSize(int n) { }
                public void setNotInXml(String v) { }
                public void unrelated() { }
            }
            """);
        write("src/main/java/demo/HeuristicAppender.java", """
            package demo;
            public class HeuristicAppender {
                public void setLegacy(String v) { }
            }
            """);
        Config config = newConfig();
        indexNow(config);
        Analysis analysis = analyze(config, false);
        List<DeadCodeDetector.DeadCodeInfo> fw = analysis.dead().frameworkUsage();
        List<DeadCodeDetector.DeadCodeInfo> candidates = analysis.dead().report().candidates();

        // class="..." 指向的类本身是框架使用面
        assertEquals("logback_xml_class", reason(fw, "XmlAppender"), fw.toString());
        assertEquals("logback_xml_class", reason(fw, "HeuristicAppender"), fw.toString());
        // 已在 XML 中配置的属性（含 kebab-case）→ 反射 setter
        assertEquals("logback_reflection_setter", reason(fw, "setPattern"), fw.toString());
        assertEquals("logback_reflection_setter", reason(fw, "setQueueSize"), fw.toString()
            + " (kebab-case 子元素应匹配 setQueueSize)");
        // 该 class 在 XML 中无任何属性子元素 → 保守沿用旧的“全部 set*”启发式
        assertEquals("logback_reflection_setter", reason(fw, "setLegacy"), fw.toString());

        // 未在 XML 中配置的 setter 不再被当作框架入口；public 方法仍按公开 API 面给 medium
        DeadCodeDetector.DeadCodeInfo notInXml = candidate(candidates, "setNotInXml");
        assertNotNull(notInXml, "未配置的 setter 应重新成为候选: " + names(candidates));
        assertEquals("medium", notInXml.confidence(), notInXml.toString());
        assertEquals("public_api_no_internal_usage", notInXml.reason());
        assertNotNull(candidate(candidates, "unrelated"), "普通 public 方法仍应是候选");
        assertNull(candidate(candidates, "setPattern"), "已配置 setter 不应进入 dead_code");
        // 归为框架类本身不在候选
        assertNull(candidate(candidates, "XmlAppender"), "logback XML 类本身不应进入 dead_code");
    }

    // ==================== 2. Jackson 字段注解（include_fields 时归 framework） ====================

    @Test
    void jacksonAnnotatedFieldIsFrameworkUsageOnlyWhenFieldsIncluded() throws Exception {
        write("src/main/java/demo/Payload.java", """
            package demo;
            import com.fasterxml.jackson.annotation.JsonProperty;
            public class Payload {
                @JsonProperty("alias")
                private String aliasField;
                private String plainField;
            }
            """);
        Config config = newConfig();
        indexNow(config);

        Analysis withoutFields = analyze(config, false);
        assertNull(find(withoutFields.dead().frameworkUsage(), "aliasField"), "默认不应列出字段");
        assertNull(candidate(withoutFields.dead().report().candidates(), "aliasField"), "默认不应列出字段");

        Analysis withFields = analyze(config, true);
        DeadCodeDetector.DeadCodeInfo alias = find(withFields.dead().frameworkUsage(), "aliasField");
        assertNotNull(alias, "include_fields=true 时带 Jackson 字段注解的字段应归 framework_usage: " + names(withFields.dead().frameworkUsage()));
        assertEquals("jackson_annotated_field", alias.reason());
        assertEquals("framework_or_reflective_usage", alias.category());
        assertNull(candidate(withFields.dead().report().candidates(), "aliasField"), "Jackson 字段注解字段不应进入 dead_code");
        DeadCodeDetector.DeadCodeInfo plain = candidate(withFields.dead().report().candidates(), "plainField");
        assertNotNull(plain, "无注解的私有字段仍应作为候选: " + names(withFields.dead().report().candidates()));
        assertEquals("high", plain.confidence());
    }

    // ==================== 3. 普通字符串/文本块字面量提及只进 uncertain ====================

    @Test
    void plainStringLiteralMentionGoesToUncertainNotCandidate() throws Exception {
        write("src/main/java/demo/Notes.java", """
            package demo;
            public class Notes {
                private static final String NOTE = "see orphanHelper for details";
                private static final String BLOCK = \"\"\"
                    text block mentions blockOnlyHelper too
                    \"\"\";
                private void orphanHelper() { }
                private void blockOnlyHelper() { }
            }
            """);
        Config config = newConfig();
        indexNow(config);
        Analysis analysis = analyze(config, false);

        List<DeadCodeDetector.DeadCodeInfo> uncertain = analysis.dead().report().uncertain();
        List<DeadCodeDetector.DeadCodeInfo> candidates = analysis.dead().report().candidates();

        DeadCodeDetector.DeadCodeInfo note = find(uncertain, "orphanHelper");
        assertNotNull(note, "普通字符串字面量提及应进入 uncertain: " + names(uncertain));
        assertEquals("string_literal_mention", note.reason());
        assertEquals("low", note.confidence(), "纯文本线索只给低置信 uncertain");
        assertNull(candidate(candidates, "orphanHelper"), "字符串字面量提及时不应进入 dead_code 候选");

        DeadCodeDetector.DeadCodeInfo block = find(uncertain, "blockOnlyHelper");
        assertNotNull(block, "文本块字面量提及应进入 uncertain: " + names(uncertain));
        assertEquals("string_literal_mention", block.reason());
        assertNull(candidate(candidates, "blockOnlyHelper"));

        // text_occurrences 的既有语义：字符串/注释等非代码文本不计入
        assertEquals(0, note.textOccurrences(), "字符串字面量里的标识符不应计入 text_occurrences");
    }

    // ==================== 4. 半接线：void 非写入动词不算写入路径；真半接线仍报 ====================

    @Test
    void voidRenderIsNotTreatedAsWritePathAndRealHalfWiredStillReported() throws Exception {
        write("src/main/java/demo/Renderer.java", """
            package demo;
            public class Renderer {
                private String title;
                public void render() { }
                public String title() { return title; }
            }
            """);
        write("src/main/java/demo/ViewUser.java", """
            package demo;
            public class ViewUser {
                void show(Renderer r) { r.title(); }
            }
            """);
        write("src/main/java/demo/Toggle.java", """
            package demo;
            public class Toggle {
                private boolean on;
                public boolean isOn() { return on; }
                public void setOn(boolean on) { this.on = on; }
            }
            """);
        write("src/main/java/demo/ToggleUser.java", """
            package demo;
            public class ToggleUser {
                void go(Toggle t) { if (t.isOn()) { } }
            }
            """);
        Config config = newConfig();
        indexNow(config);
        Analysis analysis = analyze(config, false);

        List<ReadWriteAsymmetryAnalyzer.Component> asym = analysis.dead().asymmetry();
        assertNull(findComponent(asym, "Renderer"),
            "void render() 不是写入动词前缀，不应把 Renderer 误判为半接线: " + componentNames(asym));
        ReadWriteAsymmetryAnalyzer.Component toggle = findComponent(asym, "Toggle");
        assertNotNull(toggle, "真正只被调用读取侧 setOn 未被调用的 Toggle 仍应报半接线: " + componentNames(asym));
        assertEquals(0, toggle.writeProdCalls(), toggle.toString());
        assertTrue(toggle.readProdCalls() >= 1, toggle.toString());
        assertTrue(toggle.writeMethods().stream().anyMatch(m -> "setOn".equals(m.name())), toggle.toString());
        assertTrue(toggle.readMethods().stream().anyMatch(m -> "isOn".equals(m.name())), toggle.toString());
    }

    // ==================== 5. 框架注解 owner 跳过半接线候选 ====================

    @Test
    void frameworkAnnotatedOwnersAreSkippedForHalfWiredAnalysis() throws Exception {
        // 对照：无框架注解的同形态类会被报出
        write("src/main/java/demo/PlainBean.java", """
            package demo;
            public class PlainBean {
                private boolean active;
                public boolean isActive() { return active; }
                public void setActive(boolean active) { this.active = active; }
            }
            """);
        write("src/main/java/demo/PlainBeanUser.java", """
            package demo;
            public class PlainBeanUser {
                void go(PlainBean b) { if (b.isActive()) { } }
            }
            """);
        // Lombok owner
        write("src/main/java/demo/LombokBean.java", """
            package demo;
            import lombok.Data;
            @Data
            public class LombokBean {
                private boolean active;
                public boolean isActive() { return active; }
                public void setActive(boolean active) { this.active = active; }
            }
            """);
        write("src/main/java/demo/LombokBeanUser.java", """
            package demo;
            public class LombokBeanUser {
                void go(LombokBean b) { if (b.isActive()) { } }
            }
            """);
        // @ConfigurationProperties owner
        write("src/main/java/demo/PropsBean.java", """
            package demo;
            import org.springframework.boot.context.properties.ConfigurationProperties;
            @ConfigurationProperties(prefix = "props")
            public class PropsBean {
                private String value;
                public String getValue() { return value; }
                public void setValue(String value) { this.value = value; }
            }
            """);
        write("src/main/java/demo/PropsBeanUser.java", """
            package demo;
            public class PropsBeanUser {
                void go(PropsBean b) { b.getValue(); }
            }
            """);
        Config config = newConfig();
        indexNow(config);
        Analysis analysis = analyze(config, false);

        List<ReadWriteAsymmetryAnalyzer.Component> asym = analysis.dead().asymmetry();
        assertNotNull(findComponent(asym, "PlainBean"), "无框架注解的 PlainBean 应被报为半接线: " + componentNames(asym));
        assertNull(findComponent(asym, "LombokBean"), "Lombok @Data owner 的访问器由框架调用，不应报半接线: " + componentNames(asym));
        assertNull(findComponent(asym, "PropsBean"), "配置绑定 owner 的 setter 由 Binder 反射调用，不应报半接线: " + componentNames(asym));
    }

    // ==================== 6. 配置审计：容器/嵌套前缀、Lombok 生成方法 ====================

    @Test
    void configAuditConsumesContainerAndNestedPrefixesAndSkipsLombokOwnedFields() throws Exception {
        write("src/main/java/demo/ContainerProps.java", """
            package demo;
            import org.springframework.boot.context.properties.ConfigurationProperties;
            import java.util.Map;
            @ConfigurationProperties(prefix = "container")
            public class ContainerProps {
                private Map<String, String> custom;
                private Nested nested;
                private String host;
                private String orphan;
                public Map<String, String> getCustom() { return custom; }
                public void setCustom(Map<String, String> custom) { this.custom = custom; }
                public Nested getNested() { return nested; }
                public void setNested(Nested nested) { this.nested = nested; }
                public String getHost() { return host; }
                public void setHost(String host) { this.host = host; }
                public String getOrphan() { return orphan; }
                public void setOrphan(String orphan) { this.orphan = orphan; }
            }
            """);
        write("src/main/java/demo/Nested.java", """
            package demo;
            public class Nested {
                private Child child;
                public Child getChild() { return child; }
                public void setChild(Child child) { this.child = child; }
            }
            """);
        write("src/main/java/demo/Child.java", """
            package demo;
            public class Child {
                private String name;
                public String getName() { return name; }
                public void setName(String name) { this.name = name; }
            }
            """);
        write("src/main/java/demo/ContainerUser.java", """
            package demo;
            public class ContainerUser {
                void go(ContainerProps p) {
                    p.getHost();
                    p.getCustom();
                    p.getNested();
                }
            }
            """);
        write("src/main/java/demo/LombokProps.java", """
            package demo;
            import lombok.Data;
            import org.springframework.boot.context.properties.ConfigurationProperties;
            @Data
            @ConfigurationProperties(prefix = "lombok")
            public class LombokProps {
                private String token;
                public String getToken() { return token; }
                public void setToken(String token) { this.token = token; }
            }
            """);
        write("src/main/java/demo/PlainProps.java", """
            package demo;
            import org.springframework.boot.context.properties.ConfigurationProperties;
            @ConfigurationProperties(prefix = "plain")
            public class PlainProps {
                private String token;
                public String getToken() { return token; }
                public void setToken(String token) { this.token = token; }
            }
            """);
        write("src/main/resources/application.yml", """
            container:
              custom:
                dynamic-key: v
              nested:
                child:
                  name: demo
              host: localhost
              orphan: not-read
              unbound-key: stray
            container-typo:
              provider: unknown
            lombok:
              token: secret
            plain:
              token: unused
            """);
        Config config = newConfig();
        indexNow(config);
        Analysis analysis = analyze(config, false);

        Set<String> unbound = unboundKeys(analysis.config());
        assertEquals(Set.of("container.unbound-key", "container-typo.provider"), unbound,
            "Map/嵌套 POJO 子键不应报 unbound，真实无绑定键仍应报: " + analysis.config());

        List<Map<String, Object>> unread = unreadFields(analysis.config());
        Set<String> unreadKeys = unread.stream()
            .map(m -> String.valueOf(m.get("owner_qualified_name")) + "#" + m.get("field_name"))
            .collect(Collectors.toSet());
        Set<String> unreadNames = unread.stream().map(m -> String.valueOf(m.get("field_name"))).collect(Collectors.toSet());
        assertTrue(unreadNames.contains("orphan"), "真未读字段 orphan 仍应报: " + unread);
        assertTrue(unreadKeys.stream().anyMatch(k -> k.contains("PlainProps") && k.endsWith("#token")),
            "无 Lombok 的普通配置类真未读字段仍应报: " + unread);
        assertFalse(unreadNames.contains("host"), "被 getHost 读取的字段不应报 unread: " + unread);
        assertEquals(Set.of("orphan", "token"), unreadNames, "应只报 ContainerProps.orphan 与 PlainProps.token: " + unread);
        assertFalse(unreadKeys.stream().anyMatch(k -> k.contains("LombokProps")),
            "Lombok @Data owner 的字段由生成方法读取，不应报 unread: " + unread);
        // 两个字段 token 分属 PlainProps（真未读）与 LombokProps（已跳过）
        assertEquals(2, unread.size(), "unbound/unread 只含真实问题: " + unread);
    }

    // ==================== helpers ====================

    private record Analysis(McpServer.DeadCodeAudit dead, Map<String, Object> config) {
    }

    private Config newConfig() {
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        return config;
    }

    private void write(String relativePath, String content) throws Exception {
        Path file = projectDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private void indexNow(Config config) throws Exception {
        try (DatabaseManager db = new DatabaseManager(config.getDbPath())) {
            db.initialize();
            new Indexer(config, new StorageService(db), db).index();
        }
    }

    private Analysis analyze(Config config, boolean includeFields) throws Exception {
        try (DatabaseManager db = new DatabaseManager(config.getDbPath())) {
            db.initialize();
            StorageService storage = new StorageService(db);
            McpServer.DeadCodeAudit dead = McpServer.computeDeadCodeAudit(config, storage, "demo", false, includeFields, true);
            Map<String, Object> configAudit = McpServer.computeConfigTreeAudit(storage, "demo", Integer.MAX_VALUE);
            return new Analysis(dead, configAudit);
        }
    }

    private static DeadCodeDetector.DeadCodeInfo find(List<DeadCodeDetector.DeadCodeInfo> list, String name) {
        return list.stream().filter(d -> name.equals(d.name())).findFirst().orElse(null);
    }

    private static DeadCodeDetector.DeadCodeInfo candidate(List<DeadCodeDetector.DeadCodeInfo> list, String name) {
        return find(list, name);
    }

    private static String reason(List<DeadCodeDetector.DeadCodeInfo> list, String name) {
        DeadCodeDetector.DeadCodeInfo d = find(list, name);
        assertNotNull(d, "未找到 " + name + "，实际: " + names(list));
        return d.reason();
    }

    private static ReadWriteAsymmetryAnalyzer.Component findComponent(List<ReadWriteAsymmetryAnalyzer.Component> list, String className) {
        return list.stream().filter(c -> className.equals(c.className())).findFirst().orElse(null);
    }

    private static List<String> names(List<DeadCodeDetector.DeadCodeInfo> list) {
        return list.stream().map(DeadCodeDetector.DeadCodeInfo::name).toList();
    }

    private static List<String> componentNames(List<ReadWriteAsymmetryAnalyzer.Component> list) {
        return list.stream().map(ReadWriteAsymmetryAnalyzer.Component::className).toList();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> unboundKeys(Map<String, Object> configAudit) {
        List<Map<String, Object>> list = (List<Map<String, Object>>) configAudit.get("unbound_config_keys");
        return list.stream().map(m -> String.valueOf(m.get("normalized_key"))).collect(Collectors.toSet());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> unreadFields(Map<String, Object> configAudit) {
        return (List<Map<String, Object>>) configAudit.get("bound_but_unread_fields");
    }
}
