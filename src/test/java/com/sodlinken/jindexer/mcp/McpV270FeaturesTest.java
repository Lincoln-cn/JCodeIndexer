package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 2.7.0 特性端到端测试：框架/反射使用单列、读写不对称、候选测试引用证据、
 * 配置树审计、索引发散度摘要与完整导出。
 */
class McpV270FeaturesTest {

    private static final Method HANDLE_MESSAGE;

    static {
        try {
            HANDLE_MESSAGE = McpServer.class.getDeclaredMethod("handleMessage", String.class);
            HANDLE_MESSAGE.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TempDir
    Path projectDir;

    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @BeforeEach
    void setUp() throws Exception {
        originalOut = System.out;
        writeFixtureFiles();
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void frameworkReflectiveUsageIsSeparatedFromCandidates() throws Exception {
        waitForIndex();
        JsonObject r = tool("detect_dead_code", "{\"include_fields\":true,\"limit\":500}");
        JsonObject summary = r.getAsJsonObject("summary");
        assertTrue(summary.get("framework_usage_total").getAsInt() >= 6, "framework_usage_total: " + summary);
        JsonObject byReason = summary.getAsJsonObject("framework_usage_by_reason");
        for (String reason : new String[]{"logback_reflection_setter", "injected_field", "record_accessor",
            "jackson_accessor", "lombok_generated_accessor", "configuration_binding_accessor"}) {
            assertTrue(byReason.has(reason) && byReason.get(reason).getAsInt() >= 1, "缺少 framework reason " + reason + ": " + byReason);
        }
        JsonArray fw = r.getAsJsonArray("framework_usage");
        assertNotNull(fw, "应返回 framework_usage 数组: " + r.keySet());
        JsonObject setPrefix = find(fw, "setPrefix");
        assertNotNull(setPrefix, "Logback XML setter 应进入 framework_usage: " + fw);
        assertEquals("framework_or_reflective_usage", setPrefix.get("category").getAsString(), setPrefix.toString());
        assertEquals("logback_reflection_setter", setPrefix.get("reason").getAsString(), setPrefix.toString());
        assertNotNull(find(fw, "repo"), "@Autowired 字段应进入 framework_usage");
        assertNotNull(find(fw, "x"), "record 访问器应进入 framework_usage");
        assertNotNull(find(fw, "getLabel"), "Jackson getter 应进入 framework_usage");
        assertNotNull(find(fw, "getName"), "Lombok getter 应进入 framework_usage");
        assertNotNull(find(fw, "setUnread"), "配置绑定 setter 应进入 framework_usage");

        JsonArray dead = r.getAsJsonArray("dead_code");
        assertNull(find(dead, "setPrefix"), "框架 setter 不应混入 dead_code: " + dead);
        assertNull(find(fw, "lonelyHelper"), "普通候选不应混入 framework_usage");
        JsonObject lonely = find(dead, "lonelyHelper");
        assertNotNull(lonely, "零引用 public 方法仍应是候选: " + dead);
        // ③ 候选条目直接给生产/测试引用数
        JsonObject ev = lonely.getAsJsonObject("evidence");
        assertEquals(0, ev.get("prod_refs").getAsInt(), lonely.toString());
        assertEquals(0, ev.get("test_refs").getAsInt(), lonely.toString());
        assertTrue(lonely.has("confidence_reason") && lonely.get("confidence_reason").getAsString().contains("public"), lonely.toString());
        JsonArray verify = lonely.getAsJsonArray("verify_commands");
        assertNotNull(verify);
        assertTrue(verify.toString().contains("git grep -n -F 'lonelyHelper'"), "应自动生成核实命令: " + verify);

        JsonObject onlyTest = find(r.getAsJsonArray("uncertain"), "onlyInTest");
        if (onlyTest != null) {
            assertEquals(0, onlyTest.getAsJsonObject("evidence").get("prod_refs").getAsInt(), onlyTest.toString());
            assertTrue(onlyTest.getAsJsonObject("evidence").get("test_refs").getAsInt() >= 1, onlyTest.toString());
            assertNotNull(onlyTest.get("evidence").getAsJsonObject().get("last_test"), onlyTest.toString());
        }
    }

    @Test
    void testOnlyUsageIsReportedWithTestRefsAndLastTest() throws Exception {
        waitForIndex();
        JsonObject r = tool("detect_dead_code", "{\"include_uncertain\":true,\"limit\":500}");
        assertEquals("symbol_usages", r.get("evidence_mode").getAsString(), r.toString());
        JsonObject onlyTest = find(r.getAsJsonArray("uncertain"), "onlyInTest");
        assertNotNull(onlyTest, "仅测试调用的方法应进入 uncertain: " + r);
        assertEquals("used_only_by_tests", onlyTest.get("reason").getAsString(), onlyTest.toString());
        JsonObject ev = onlyTest.getAsJsonObject("evidence");
        assertEquals(0, ev.get("prod_refs").getAsInt(), onlyTest.toString());
        assertTrue(ev.get("test_refs").getAsInt() >= 1, onlyTest.toString());
        String lastTest = ev.get("last_test").getAsString();
        assertTrue(lastTest.contains("Test.java"), "last_test 应指向测试文件: " + lastTest);
        assertTrue(onlyTest.get("verify_commands").toString().contains("git grep -n -F 'onlyInTest'"), onlyTest.toString());
    }

    @Test
    void readWriteAsymmetryReportFlagsHalfWiredComponent() throws Exception {
        waitForIndex();
        JsonObject r = tool("detect_dead_code", "{\"limit\":500}");
        assertTrue(r.getAsJsonObject("summary").get("read_write_asymmetry_total").getAsInt() >= 1, r.toString());
        JsonArray asym = r.getAsJsonArray("read_write_asymmetry");
        JsonObject half = find(asym, "HalfWired");
        assertNotNull(half, "读写不对称报告应包含 HalfWired: " + asym);
        assertEquals("read_write_asymmetry", half.get("category").getAsString(), half.toString());
        assertEquals(0, half.get("write_prod_calls").getAsInt(), half.toString());
        assertTrue(half.get("read_prod_calls").getAsInt() >= 1, half.toString());
        JsonObject writeMethod = find(half.getAsJsonArray("write_methods"), "setValue");
        assertNotNull(writeMethod, half.toString());
        assertEquals(0, writeMethod.get("prod_calls").getAsInt(), writeMethod.toString());
        JsonObject readMethod = find(half.getAsJsonArray("read_methods"), "getValue");
        assertNotNull(readMethod, half.toString());
        assertTrue(readMethod.get("prod_calls").getAsInt() >= 1, readMethod.toString());
        assertFalse(readMethod.getAsJsonArray("prod_call_locations").isEmpty(), readMethod.toString());
        assertTrue(half.get("verify_commands").toString().contains("git grep"), half.toString());
        // 完全接线的组件不应出现
        assertNull(find(asym, "FullyWired"), "写入与读取都有生产调用的组件不应进入读写不对称报告");
    }

    @Test
    void auditConfigTreeFindsUnboundKeysAndBoundButUnreadFields() throws Exception {
        waitForIndex();
        JsonObject r = tool("audit_config_tree", "{\"limit\":200}");
        JsonObject summary = r.getAsJsonObject("summary");
        assertTrue(summary.get("unbound_config_keys_total").getAsInt() >= 1, r.toString());
        JsonArray unbound = r.getAsJsonArray("unbound_config_keys");
        JsonObject extra = findByKey(unbound, "app.extra");
        assertNotNull(extra, "YAML 中无绑定消费的 app.extra 应被报告: " + unbound);
        assertEquals("no_static_binding_consumer", extra.get("reason").getAsString(), extra.toString());
        assertTrue(extra.get("verify_commands").toString().contains("git grep -n -F 'app.extra'"), extra.toString());

        JsonArray unread = r.getAsJsonArray("bound_but_unread_fields");
        JsonObject unused = find(unread, "unread");
        assertNotNull(unused, "已绑定但零读取的字段 unread 应被报告: " + r);
        assertEquals("app.unread", unused.get("config_key").getAsString(), unused.toString());
        assertEquals("bound_but_no_getter_or_field_read", unused.get("reason").getAsString(), unused.toString());
        assertEquals(0, unused.get("getter_prod_calls").getAsInt(), unused.toString());
        assertEquals(0, unused.get("field_prod_reads").getAsInt(), unused.toString());
        assertNull(find(unread, "name"), "有生产读取的 name 字段不应被报告");
        assertTrue(r.has("coverage") && r.has("notice"), r.toString());
    }

    @Test
    void freshnessMetadataAndCommitLineAreExposed() throws Exception {
        waitForIndex();
        JsonObject status = tool("index_status", "{}");
        assertTrue(status.has("index_commit_line"), status.toString());
        String line = status.get("index_commit_line").getAsString();
        assertTrue(line.contains("索引对应提交") && line.contains("当前 HEAD"), line);
        // 临时目录不是 git 仓库时 Gson 会省略值为 null 的 worktree 字段；只有在 git 可用（索引提交非空）时才校验
        if (status.has("last_indexed_commit")) {
            assertTrue(status.has("index_worktree_digest") && status.has("current_worktree_digest")
                && status.has("indexed_worktree_dirty_files") && status.has("current_worktree_dirty_files"), status.toString());
        }
        // 任意查询工具的结果也应带一行索引对应提交对比
        JsonObject found = tool("find_symbol", "{\"query\":\"Orphan\"}");
        assertTrue(found.has("index_commit_line"), found.toString());
        assertTrue(found.get("index_commit_line").getAsString().contains("当前 HEAD"), found.toString());
    }

    @Test
    void defaultScopeIgnoresNonJavaSourcesAndInnerdoc() throws Exception {
        waitForIndex();
        JsonObject noise = tool("find_symbol", "{\"query\":\"InnerdocNoise\"}");
        assertEquals(0, noise.get("total").getAsInt(), "innerdoc/** 默认不应被索引: " + noise);
        JsonObject kt = tool("find_symbol", "{\"query\":\"NoiseKt\"}");
        assertEquals(0, kt.get("total").getAsInt(), "非 Java 源（Kotlin/Scala/Shell）默认不应被索引: " + kt);
        JsonObject java = tool("find_symbol", "{\"query\":\"Orphan\"}");
        assertTrue(java.get("total").getAsInt() >= 1, "Java 源应正常索引: " + java);
    }

    @Test
    void exportWritesFullCandidateListToFile() throws Exception {
        waitForIndex();
        JsonObject r = tool("detect_dead_code", "{\"limit\":1,\"include_uncertain\":true,\"export\":true}");
        assertTrue(r.has("export"), "export=true 应返回导出信息: " + r.keySet());
        JsonObject export = r.getAsJsonObject("export");
        Path file = projectDir.resolve(export.get("relative_path").getAsString());
        assertTrue(Files.isRegularFile(file), "导出文件应存在: " + file);
        assertTrue(export.get("bytes").getAsLong() > 0, export.toString());
        JsonObject full = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        for (String key : new String[]{"summary", "dead_code", "uncertain", "framework_usage", "read_write_asymmetry", "exported_at"}) {
            assertTrue(full.has(key), "导出文件缺少 " + key + ": " + full.keySet());
        }
        assertFalse(full.get("project").getAsString().isBlank(), full.toString());
        assertTrue(full.getAsJsonArray("dead_code").size() >= 2, "导出应包含完整候选清单而不是分页后的 1 条: " + full);
        assertTrue(full.getAsJsonArray("uncertain").size() >= 1, "导出应包含 uncertain 完整列表: " + full);
        assertTrue(file.toString().replace('\\', '/').contains(".jindexer/exports/"), file.toString());
    }

    // ==================== 夹具 ====================

    private static JsonObject find(JsonArray arr, String name) {
        if (arr == null) return null;
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            for (String key : new String[]{"name", "class_name", "field_name"}) {
                if (o.has(key) && name.equals(o.get(key).getAsString())) return o;
            }
        }
        return null;
    }

    private static JsonObject findByKey(JsonArray arr, String key) {
        if (arr == null) return null;
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("key") && key.equals(o.get("key").getAsString())) return o;
        }
        return null;
    }

    private void writeFixtureFiles() throws Exception {
        write("src/main/java/com/example/Orphan.java", """
            package com.example;

            public class Orphan {
                public void lonelyHelper() {
                    String onlyLocal = "x";
                }

                public void anotherLonely() {
                }
            }
            """);
        write("src/main/java/com/example/MyEncoder.java", """
            package com.example;

            public class MyEncoder {
                private String prefix;

                public void setPrefix(String prefix) {
                    this.prefix = prefix;
                }

                public String describe() {
                    return prefix;
                }
            }
            """);
        write("src/main/resources/logback-spring.xml", """
            <configuration>
                <appender name="CUSTOM" class="com.example.MyEncoder"/>
            </configuration>
            """);
        write("src/main/java/com/example/InjectedSvc.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Autowired;
            import org.springframework.stereotype.Component;

            @Component
            public class InjectedSvc {
                @Autowired
                private Repo repo;

                public void serve() {
                }
            }
            """);
        write("src/main/java/com/example/Repo.java", """
            package com.example;

            public interface Repo {
                void save();
            }
            """);
        write("src/main/java/com/example/Point.java", """
            package com.example;

            public record Point(int x, int y) {
                public int x() {
                    return x;
                }
            }
            """);
        write("src/main/java/com/example/Widget.java", """
            package com.example;

            import com.fasterxml.jackson.annotation.JsonInclude;

            @JsonInclude
            public class Widget {
                public String getLabel() {
                    return "w";
                }

                public void setLabel(String label) {
                }
            }
            """);
        write("src/main/java/com/example/Dto.java", """
            package com.example;

            import lombok.Getter;

            @Getter
            public class Dto {
                private String name;

                public String getName() {
                    return name;
                }
            }
            """);
        write("src/main/java/com/example/AppProps.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "app")
            public class AppProps {
                private String name;
                private String unread;

                public String getName() {
                    return name;
                }

                public void setName(String name) {
                    this.name = name;
                }

                public String getUnread() {
                    return unread;
                }

                public void setUnread(String unread) {
                    this.unread = unread;
                }
            }
            """);
        write("src/main/java/com/example/PropsConsumer.java", """
            package com.example;

            import org.springframework.stereotype.Component;

            @Component
            public class PropsConsumer {
                private final AppProps props;

                public PropsConsumer(AppProps props) {
                    this.props = props;
                }

                public String label() {
                    return props.getName();
                }
            }
            """);
        write("src/main/resources/application.yml", """
            app:
              name: demo
              extra: 42
            server:
              port: 8080
            """);
        write("src/main/java/com/example/HalfWired.java", """
            package com.example;

            import org.springframework.stereotype.Component;

            @Component
            public class HalfWired {
                private String value;

                public void setValue(String value) {
                    this.value = value;
                }

                public String getValue() {
                    return value;
                }
            }
            """);
        write("src/main/java/com/example/FullyWired.java", """
            package com.example;

            public class FullyWired {
                private String value;

                public void setValue(String value) {
                    this.value = value;
                }

                public String getValue() {
                    return value;
                }
            }
            """);
        write("src/main/java/com/example/WireClient.java", """
            package com.example;

            public class WireClient {
                public String use(HalfWired half, FullyWired full) {
                    full.setValue("x");
                    return half.getValue() + full.getValue();
                }
            }
            """);
        write("src/main/java/com/example/TestOnlyUsed.java", """
            package com.example;

            public class TestOnlyUsed {
                public static void onlyInTest() {
                }
            }
            """);
        write("src/test/java/com/example/TestOnlyUsedTest.java", """
            package com.example;

            public class TestOnlyUsedTest {
                void checks() {
                    TestOnlyUsed.onlyInTest();
                }
            }
            """);
        // 噪声：innerdoc 下 Java、默认不索引的 Kotlin/Shell
        write("innerdoc/tmp/InnerdocNoise.java", """
            package com.example;

            public class InnerdocNoise {
                public void nope() {
                }
            }
            """);
        write("src/main/kotlin/com/example/NoiseKt.kt", """
            package com.example

            class NoiseKt {
                fun nope() {}
            }
            """);
        write("scripts/build.sh", "#!/bin/sh\necho this is not valid shell (((\n");
    }

    private void write(String relativePath, String content) throws Exception {
        Path file = projectDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private String invoke(String json) throws Exception {
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, json);
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        String request = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name
            + "\",\"arguments\":" + (argumentsJson == null ? "{}" : argumentsJson) + "}}";
        String out = invoke(request);
        JsonObject response = null;
        for (String line : out.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject() && el.getAsJsonObject().has("id")
                    && el.getAsJsonObject().get("id").isJsonPrimitive()
                    && el.getAsJsonObject().get("id").getAsJsonPrimitive().isNumber()
                    && el.getAsJsonObject().get("id").getAsInt() == 7) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
            }
        }
        assertNotNull(response, "未找到工具响应(" + name + "): " + out);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        JsonArray content = result.getAsJsonArray("content");
        String text = content.get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private JsonObject waitForIndex() throws Exception {
        JsonObject status = tool("index_status", "{}");
        if (isIdleAndIndexed(status)) return status;
        if (!hasActiveJob(status)) {
            JsonObject accepted = tool("reindex", "{}");
            assertEquals("accepted", accepted.get("status").getAsString(), accepted.toString());
            assertTrue(accepted.has("job_id"), accepted.toString());
        }
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = tool("index_status", "{}");
            String jobStatus = jobStatus(status);
            if ("failed".equals(jobStatus)) fail("后台索引失败: " + status);
            if (("succeeded".equals(jobStatus) || jobStatus == null) && isIdleAndIndexed(status)) return status;
            Thread.sleep(100);
        }
        fail("等待后台索引超时: " + status);
        return status;
    }

    private static boolean hasActiveJob(JsonObject status) {
        if (!status.has("job") || !status.get("job").isJsonObject()) return false;
        String s = jobStatus(status);
        return "queued".equals(s) || "running".equals(s);
    }

    private static String jobStatus(JsonObject status) {
        if (status.has("job") && status.get("job").isJsonObject()) {
            JsonElement job = status.get("job");
            if (job.getAsJsonObject().has("status")) return job.getAsJsonObject().get("status").getAsString();
        }
        return null;
    }

    private static boolean isIdleAndIndexed(JsonObject status) {
        return status.has("symbols") && status.get("symbols").getAsInt() > 0
            && !(status.has("indexing") && status.get("indexing").getAsBoolean());
    }
}
