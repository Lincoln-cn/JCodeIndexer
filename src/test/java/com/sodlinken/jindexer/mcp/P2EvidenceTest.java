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
 * P2 端到端测试：接口/父类分派展开（+subtype_dispatch）、super 限定不展开、
 * 注解字符串线索（annotation_string_mention）、框架规则数据化后扩展注解的排除。
 */
class P2EvidenceTest {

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
        config.setAutoIndexOnStart(false);
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void interfaceDispatchAnnotationsStringsAndFrameworkRulesEndToEnd() throws Exception {
        waitForIndex();

        // ---------- 1. 接口接收者：字段声明类型是接口，调用分派到接口方法 + 实现类覆盖方法 ----------
        JsonObject implGreet = findReferencesById(symbolId("com.example.GreeterImpl.greet"));
        JsonArray greetRefs = implGreet.getAsJsonArray("references");
        assertEquals(1, greetRefs.size(), implGreet.toString());
        JsonObject greetRef = greetRefs.get(0).getAsJsonObject();
        assertEquals("exact", greetRef.get("resolution").getAsString(), greetRef.toString());
        assertTrue(greetRef.get("basis").getAsString().endsWith("+subtype_dispatch"), greetRef.toString());
        assertEquals("production", greetRef.get("scope").getAsString(), greetRef.toString());
        assertTrue(greetRef.get("from_file").getAsString().endsWith("Service.java"), greetRef.toString());
        assertEquals("com.example.Service.exercise", greetRef.get("caller_symbol").getAsString(), greetRef.toString());
        assertEquals("Greeter", greetRef.get("receiver_type").getAsString(), greetRef.toString());
        assertEquals(1, greetRef.get("arg_count").getAsInt(), greetRef.toString());
        assertEquals("CALL", greetRef.get("ref_kind").getAsString(), greetRef.toString());

        // 接口方法本身同样拿到这条分派证据
        JsonObject ifaceGreet = findReferencesById(symbolId("com.example.Greeter.greet"));
        JsonArray ifaceRefs = ifaceGreet.getAsJsonArray("references");
        assertEquals(1, ifaceRefs.size(), ifaceGreet.toString());
        JsonObject ifaceRef = ifaceRefs.get(0).getAsJsonObject();
        assertEquals("exact", ifaceRef.get("resolution").getAsString(), ifaceRef.toString());
        assertTrue(ifaceRef.get("basis").getAsString().endsWith("+subtype_dispatch"), ifaceRef.toString());

        // ---------- 2. super.ping() 精确指向父类方法，且不构成对子类覆盖方法的证据 ----------
        JsonObject basePing = findReferencesById(symbolId("com.example.Base.ping"));
        JsonObject baseExact = null;
        JsonObject baseAmbiguous = null;
        for (JsonElement e : basePing.getAsJsonArray("references")) {
            JsonObject r = e.getAsJsonObject();
            if (r.get("from_file").getAsString().endsWith("Child.java")) baseExact = r;
            if (r.get("from_file").getAsString().endsWith("Service.java")) baseAmbiguous = r;
        }
        assertNotNull(baseExact, "Base.ping 应拿到 Child.java 中 super.ping() 的引用: " + basePing);
        assertEquals("exact", baseExact.get("resolution").getAsString(), baseExact.toString());
        assertEquals("super_type", baseExact.get("basis").getAsString(), baseExact.toString());
        assertEquals("com.example.Child.ping", baseExact.get("caller_symbol").getAsString(), baseExact.toString());
        assertEquals("CALL", baseExact.get("ref_kind").getAsString(), baseExact.toString());
        assertNotNull(baseAmbiguous, "Service 中 c.ping()（静态类型 Child）对父类同名方法应保留歧义证据: " + basePing);
        assertEquals("ambiguous", baseAmbiguous.get("resolution").getAsString(), baseAmbiguous.toString());
        assertEquals("Service.java", baseAmbiguous.get("from_file").getAsString().substring(
                baseAmbiguous.get("from_file").getAsString().length() - "Service.java".length()));

        JsonObject childPing = findReferencesById(symbolId("com.example.Child.ping"));
        JsonArray childRefs = childPing.getAsJsonArray("references");
        assertEquals(1, childRefs.size(), "Child.ping 只有 c.ping() 一条歧义引用，super.ping() 不得计入: " + childPing);
        JsonObject childRef = childRefs.get(0).getAsJsonObject();
        assertTrue(childRef.get("from_file").getAsString().endsWith("Service.java"), childRef.toString());
        assertEquals("ambiguous", childRef.get("resolution").getAsString(), childRef.toString());
        for (JsonElement e : childRefs) {
            assertFalse(e.getAsJsonObject().get("from_file").getAsString().endsWith("Child.java"),
                    "super.ping() 被错误地算作 Child.ping 的引用: " + childPing);
        }

        // ---------- 3. detect_dead_code：注解字符串线索只进 uncertain，不当作硬使用也不当死代码 ----------
        JsonObject dead = tool("detect_dead_code", "{\"include_fields\":true,\"include_uncertain\":true,\"limit\":200}");
        JsonArray candidates = dead.getAsJsonArray("dead_code");
        JsonArray uncertain = dead.getAsJsonArray("uncertain");
        assertNotNull(uncertain, dead.toString());

        JsonObject refresh = findUncertain(uncertain, "com.example.Vault.refresh");
        assertNotNull(refresh, "Vault.refresh 仅出现在 @Value 注解字符串表达式中，应进入 uncertain: " + uncertain);
        assertEquals("annotation_string_mention", refresh.get("reason").getAsString(), refresh.toString());
        assertEquals("low", refresh.get("confidence").getAsString(), refresh.toString());
        assertNull(findByQualifiedName(candidates, "com.example.Vault.refresh"), "注解字符串线索不能当作确定未使用候选");
        JsonObject refEvidence = refresh.getAsJsonObject("evidence");
        assertNotNull(refEvidence, refresh.toString());
        assertTrue(refEvidence.get("annotation_string_mentions").getAsInt() >= 1, refresh.toString());
        assertEquals(0, refEvidence.get("exact_usages").getAsInt(), refresh.toString());
        assertTrue(refresh.has("sample_locations") || refEvidence.has("sample_locations"), refresh.toString());

        // 从未被任何形式提及的方法仍是候选
        JsonObject neverTouched = findByQualifiedName(candidates, "com.example.Vault.neverTouched");
        assertNotNull(neverTouched, "Vault.neverTouched 无任何证据，应为候选: " + candidates);
        assertEquals("no_usage_evidence", neverTouched.get("reason").getAsString(), neverTouched.toString());

        // 分派命中的实现类方法精确使用：不在候选，也不在 uncertain
        assertNull(findByName(candidates, "greet"), "GreeterImpl.greet 有精确分派证据，不应为候选: " + candidates);
        assertNull(findByName(uncertain, "greet"), "GreeterImpl.greet 不应进入 uncertain: " + uncertain);

        // ---------- 4. 框架规则数据化：@KafkaListener 方法被识别为框架入口而静默排除 ----------
        assertNull(findByName(candidates, "onMessage"), "@KafkaListener 方法不应为候选: " + candidates);
        assertNull(findByName(uncertain, "onMessage"), "@KafkaListener 方法不应进入 uncertain: " + uncertain);
        JsonObject excludedBy = dead.getAsJsonObject("excluded_by");
        assertNotNull(excludedBy, dead.toString());
        // framework_entrypoint 同时统计方法级框架入口（@KafkaListener onMessage）与类型级框架组件（@Service GreeterImpl）
        assertTrue(excludedBy.has("framework_entrypoint") && excludedBy.get("framework_entrypoint").getAsInt() >= 2,
                "expected framework_entrypoint exclusions for @KafkaListener method and @Service type: " + excludedBy);

        // @Service 标注的 GreeterImpl 类本身也是框架类型 → 静默排除
        assertNull(findByQualifiedName(candidates, "com.example.GreeterImpl"), "@Service 类型应为框架排除: " + candidates);
    }

    // ==================== 断言辅助 ====================

    private JsonObject findReferencesById(long id) throws Exception {
        return tool("find_references", "{\"symbol_id\":" + id + ",\"limit\":50}");
    }

    private long symbolId(String qualifiedName) throws Exception {
        JsonObject r = tool("find_symbol", "{\"query\":\"" + qualifiedName + "\",\"limit\":50}");
        for (JsonElement e : r.getAsJsonArray("symbols")) {
            JsonObject s = e.getAsJsonObject();
            if (qualifiedName.equals(s.get("qualified_name").getAsString())) {
                return s.get("id").getAsLong();
            }
        }
        fail("未找到符号: " + qualifiedName + " in " + r);
        return -1;
    }

    private static JsonObject findByName(JsonArray list, String name) {
        for (JsonElement e : list) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("name") && name.equals(o.get("name").getAsString())) return o;
        }
        return null;
    }

    private static JsonObject findByQualifiedName(JsonArray list, String qualifiedName) {
        for (JsonElement e : list) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("qualified_name") && qualifiedName.equals(o.get("qualified_name").getAsString())) return o;
        }
        return null;
    }

    private static JsonObject findUncertain(JsonArray list, String qualifiedName) {
        return findByQualifiedName(list, qualifiedName);
    }

    // ==================== 夹具 ====================

    private void writeFixtureFiles() throws Exception {
        write("src/main/java/com/example/Greeter.java", """
            package com.example;

            public interface Greeter {
                String greet(String name);
            }
            """);
        write("src/main/java/com/example/GreeterImpl.java", """
            package com.example;

            import org.springframework.stereotype.Service;

            @Service
            public class GreeterImpl implements Greeter {
                @Override
                public String greet(String name) {
                    return "hi " + name;
                }
            }
            """);
        write("src/main/java/com/example/Base.java", """
            package com.example;

            public class Base {
                public void ping() {
                }
            }
            """);
        write("src/main/java/com/example/Child.java", """
            package com.example;

            public class Child extends Base {
                @Override
                public void ping() {
                    super.ping();
                }
            }
            """);
        write("src/main/java/com/example/Service.java", """
            package com.example;

            import org.springframework.stereotype.Service;

            @Service
            public class Service {
                private final Greeter greeter;

                public Service(Greeter greeter) {
                    this.greeter = greeter;
                }

                public void exercise(Child c) {
                    greeter.greet("x");
                    c.ping();
                }
            }
            """);
        write("src/main/java/com/example/Vault.java", """
            package com.example;

            public class Vault {
                public String refresh() {
                    return "";
                }

                String neverTouched() {
                    return "";
                }
            }
            """);
        write("src/main/java/com/example/ConfigHolder.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Value;

            public class ConfigHolder {
                @Value("#{vault.refresh()}")
                private String secret;
            }
            """);
        write("src/main/java/com/example/Consumer.java", """
            package com.example;

            import org.springframework.kafka.annotation.KafkaListener;

            public class Consumer {
                @KafkaListener(topics = "t")
                public void onMessage(String m) {
                }
            }
            """);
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
                // 与后台进度通知交错的行，忽略后继续找响应行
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
