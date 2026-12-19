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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1 端到端测试：AST 用法（symbol_usages）→ 查询时解析 → find_references / detect_dead_code 证据。
 * 覆盖：receiver 类型精确解析、重载参数个数收窄、this/字段类型/方法引用/lambda 归属、同名多候选歧义、
 * 未知 receiver 退化名称级解析（外部类型不制造“确定未使用”）、字段证据、旧索引回退不在本测试范围（见 McpFindReferencesTest）。
 */
class UsageEvidenceTest {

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
    void receiverTypeResolvesExactAndOnlyTheMatchingOverload() throws Exception {
        waitForIndex();

        long aRunId = symbolId("com.example.A.run");
        JsonObject aRun = findReferencesById(aRunId);
        JsonObject ref = singleProductionRef(aRun);
        assertEquals("exact", ref.get("resolution").getAsString(), ref.toString());
        assertEquals("receiver_type", ref.get("basis").getAsString(), ref.toString());
        assertEquals("CALL", ref.get("ref_kind").getAsString(), ref.toString());
        assertEquals("production", ref.get("scope").getAsString(), ref.toString());
        assertFalse(ref.get("ambiguous").getAsBoolean(), ref.toString());
        assertTrue(ref.get("from_file").getAsString().endsWith("Caller.java"), ref.toString());
        assertEquals("com.example.Caller.go", ref.get("caller_symbol").getAsString(), ref.toString());
        assertEquals("A", ref.get("receiver_type").getAsString(), ref.toString());
        assertEquals(1, aRun.get("exact_count").getAsInt(), aRun.toString());
        assertEquals(0, aRun.get("ambiguous_count").getAsInt(), aRun.toString());
        assertEquals("symbol_usages", aRun.get("evidence_mode").getAsString(), aRun.toString());

        // B.run 也由 b.run() 精确解析，两个同名方法各自拿到自己的 receiver_type 证据
        JsonObject bRun = findReferencesById(symbolId("com.example.B.run"));
        JsonObject bRef = singleProductionRef(bRun);
        assertEquals("exact", bRef.get("resolution").getAsString(), bRef.toString());
        assertEquals("receiver_type", bRef.get("basis").getAsString(), bRef.toString());
        assertEquals("B", bRef.get("receiver_type").getAsString(), bRef.toString());

        // 重载：a.log("x") 只命中 A.log(String)，1 参数；不命中 A.log(String,int) 与 B.log(String)
        List<JsonObject> aLogs = symbolsByQualifiedName("com.example.A.log");
        assertEquals(2, aLogs.size(), aLogs.toString());
        JsonObject oneArg = aLogs.stream().filter(s -> arity(s) == 1).findFirst().orElseThrow();
        JsonObject twoArg = aLogs.stream().filter(s -> arity(s) == 2).findFirst().orElseThrow();
        JsonObject oneArgRefs = findReferencesById(oneArg.get("id").getAsLong());
        JsonObject logRef = singleProductionRef(oneArgRefs);
        assertEquals("exact", logRef.get("resolution").getAsString(), logRef.toString());
        assertEquals("receiver_type", logRef.get("basis").getAsString(), logRef.toString());
        assertEquals(1, logRef.get("arg_count").getAsInt(), logRef.toString());
        assertEquals("com.example.A.log", logRef.get("target").getAsString(), logRef.toString());
        JsonObject twoArgRefs = findReferencesById(twoArg.get("id").getAsLong());
        assertEquals(0, twoArgRefs.getAsJsonArray("references").size(), twoArgRefs.toString());
        JsonObject bLogRefs = findReferencesById(symbolId("com.example.B.log"));
        assertEquals(0, bLogRefs.getAsJsonArray("references").size(), bLogRefs.toString());
    }

    @Test
    void thisFieldTypeMethodReferenceAndLambdaAllCountAsExactProductionUsage() throws Exception {
        waitForIndex();
        JsonObject dead = tool("detect_dead_code", "{\"include_fields\":true,\"include_uncertain\":true}");
        JsonObject summary = dead.getAsJsonObject("summary");
        assertTrue(summary.get("usages_indexed").getAsInt() > 0, dead.toString());
        JsonArray candidates = dead.getAsJsonArray("dead_code");

        // 全部已被精确解析为生产使用：不得作为候选，也不得进入 uncertain
        assertNull(findByName(candidates, "helper"), "this.helper() 应精确命中: " + candidates);
        assertNull(findByName(candidates, "helper2"), "裸名 helper2() 应归属自身类型: " + candidates);
        assertNull(findByName(candidates, "helperInLambda"), "lambda 体内的调用归属外层方法，是真实使用: " + candidates);
        assertNull(findByName(candidates, "callback"), "this::callback 方法引用是真实使用: " + candidates);
        assertNull(findByName(candidates, "onlyHere"), "字段类型上的调用 field.onlyHere() 应解析为精确: " + candidates);
        JsonArray uncertain = dead.getAsJsonArray("uncertain");
        assertNotNull(uncertain, "include_uncertain=true 应输出 uncertain: " + dead.keySet());
        assertNull(findByName(uncertain, "helper"), "exact 使用不应进入 uncertain: " + uncertain);
        assertNull(findByName(uncertain, "helperInLambda"), "exact 使用不应进入 uncertain: " + uncertain);
        assertNull(findByName(uncertain, "callback"), "exact 使用不应进入 uncertain: " + uncertain);

        // A.value 被 a.value = 1 精确使用；B.value 无使用证据但名字在 CALL 中出现（text_mention_only → uncertain）；
        // 只有从未在代码文本里出现过的 B.lonely 才是干净的字段候选。
        assertNull(findByName(candidates, "value"), "value 字段不应进入候选（A.value 已精确使用，B.value 仅文本提及）: " + candidates);
        JsonArray lonelyItems = findByNameInAny(candidates, "lonely");
        assertEquals(1, lonelyItems.size(), "仅 B.lonely 应为字段候选: " + candidates);
        JsonObject lonely = lonelyItems.get(0).getAsJsonObject();
        assertEquals("com.example.B.lonely", lonely.get("qualified_name").getAsString(), lonely.toString());
        assertEquals("no_usage_evidence", lonely.get("reason").getAsString(), lonely.toString());
        assertEquals("high", lonely.get("confidence").getAsString(), lonely.toString());
        JsonObject bValue = findUncertain(uncertain, "com.example.B.value");
        assertNotNull(bValue, "B.value 只有文本提及，应在 uncertain: " + uncertain);
        assertEquals("text_mention_only", bValue.get("reason").getAsString(), bValue.toString());

        // find_references 也能看到方法引用 / 字段访问 / lambda 归属
        JsonObject callbackRefs = findReferencesById(symbolId("com.example.Caller.callback"));
        JsonObject callbackRef = singleProductionRef(callbackRefs);
        assertEquals("METHOD_REF", callbackRef.get("ref_kind").getAsString(), callbackRef.toString());
        assertEquals("exact", callbackRef.get("resolution").getAsString(), callbackRef.toString());
        assertEquals("com.example.Caller.go", callbackRef.get("caller_symbol").getAsString(), callbackRef.toString());

        JsonObject helperRefs = findReferencesById(symbolId("com.example.Caller.helper"));
        JsonObject helperRef = singleProductionRef(helperRefs);
        assertEquals("receiver_type", helperRef.get("basis").getAsString(), helperRef.toString());
        assertEquals("com.example.Caller", helperRef.get("receiver_type").getAsString(), helperRef.toString());

        JsonObject helper2Refs = findReferencesById(symbolId("com.example.Caller.helper2"));
        JsonObject helper2Ref = singleProductionRef(helper2Refs);
        assertEquals("this_or_owner_type", helper2Ref.get("basis").getAsString(), helper2Ref.toString());

        JsonObject lambdaRefs = findReferencesById(symbolId("com.example.Caller.helperInLambda"));
        JsonObject lambdaRef = singleProductionRef(lambdaRefs);
        assertEquals("exact", lambdaRef.get("resolution").getAsString(), lambdaRef.toString());
        assertEquals("com.example.Caller.go", lambdaRef.get("caller_symbol").getAsString(), lambdaRef.toString());
    }

    @Test
    void ambiguousNameLevelUsagesBecomeUncertainInsteadOfCandidatesOrProofs() throws Exception {
        waitForIndex();
        JsonObject dead = tool("detect_dead_code", "{\"include_fields\":true,\"include_uncertain\":true}");
        JsonArray candidates = dead.getAsJsonArray("dead_code");
        JsonArray uncertain = dead.getAsJsonArray("uncertain");
        JsonObject summary = dead.getAsJsonObject("summary");

        // Duo1.shared / Duo2.shared：getService().shared() 的 receiver 类型无法推断 → 名称级多候选 → ambiguous
        JsonObject shared1 = findUncertain(uncertain, "com.example.Duo1.shared");
        assertNotNull(shared1, "Duo1.shared 应进入 uncertain: " + uncertain);
        assertEquals("ambiguous_usage", shared1.get("reason").getAsString(), shared1.toString());
        assertEquals("low", shared1.get("confidence").getAsString(), shared1.toString());
        assertTrue(shared1.getAsJsonObject("evidence").get("ambiguous_usages").getAsInt() >= 1, shared1.toString());
        assertTrue(shared1.getAsJsonObject("evidence").get("resolution_bases").toString().contains("same_name_multiple_candidates"), shared1.toString());
        JsonObject shared2 = findUncertain(uncertain, "com.example.Duo2.shared");
        assertNotNull(shared2, "Duo2.shared 应进入 uncertain: " + uncertain);
        assertEquals("ambiguous_usage", shared2.get("reason").getAsString(), shared2.toString());
        assertNull(findByName(candidates, "shared"), "歧义证据的方法不能作为死代码候选: " + candidates);

        // 字段同样按歧义处理（getSomething().counter）
        JsonObject counter1 = findUncertain(uncertain, "com.example.Duo1.counter");
        assertNotNull(counter1, "Duo1.counter 应进入 uncertain: " + uncertain);
        assertEquals("ambiguous_usage", counter1.get("reason").getAsString(), counter1.toString());
        JsonObject counter2 = findUncertain(uncertain, "com.example.Duo2.counter");
        assertNotNull(counter2, "Duo2.counter 应进入 uncertain: " + uncertain);
        assertNull(findByName(candidates, "counter"), "歧义字段不能作为候选: " + candidates);

        assertTrue(summary.get("uncertain_total").getAsInt() >= 4, summary.toString());
        assertTrue(summary.get("uncertain_by_reason").getAsJsonObject().get("ambiguous_usage").getAsInt() >= 4, summary.toString());

        // 默认（不展开 uncertain）时这两个方法既不在候选也不在输出中
        JsonObject compact = tool("detect_dead_code", "{}");
        assertFalse(compact.has("uncertain"), compact.keySet().toString());
        assertNull(findByName(compact.getAsJsonArray("dead_code"), "shared"), compact.toString());

        // find_references：对 Duo1.shared，歧义用法逐候选各出一条，resolution=ambiguous 且不构成使用证明
        JsonObject refs = findReferencesById(symbolId("com.example.Duo1.shared"));
        JsonObject ref = singleProductionRef(refs);
        assertEquals("ambiguous", ref.get("resolution").getAsString(), ref.toString());
        assertTrue(ref.get("ambiguous").getAsBoolean(), ref.toString());
        assertEquals("same_name_multiple_candidates", ref.get("basis").getAsString(), ref.toString());
        assertEquals(1, refs.get("ambiguous_count").getAsInt(), refs.toString());
        assertEquals(0, refs.get("exact_count").getAsInt(), refs.toString());
        assertTrue(refs.get("notice").getAsString().contains("AMBIGUOUS"), refs.toString());
    }

    // ==================== 断言辅助 ====================

    private static JsonObject singleProductionRef(JsonObject refs) {
        JsonArray arr = refs.getAsJsonArray("references");
        assertEquals(1, arr.size(), refs.toString());
        JsonObject ref = arr.get(0).getAsJsonObject();
        assertEquals("production", ref.get("scope").getAsString(), ref.toString());
        assertTrue(ref.get("from_file").getAsString().contains("Caller.java") || ref.get("from_file").getAsString().contains("Vague.java"), ref.toString());
        assertFalse(ref.get("context").getAsString().isEmpty(), ref.toString());
        return ref;
    }

    private JsonObject findReferencesById(long id) throws Exception {
        return tool("find_references", "{\"symbol_id\":" + id + ",\"limit\":50}");
    }

    private List<JsonObject> symbolsByQualifiedName(String qualifiedName) throws Exception {
        JsonObject r = tool("find_symbol", "{\"query\":\"" + qualifiedName + "\",\"limit\":50}");
        List<JsonObject> out = new java.util.ArrayList<>();
        for (JsonElement e : r.getAsJsonArray("symbols")) {
            JsonObject s = e.getAsJsonObject();
            if (qualifiedName.equals(s.get("qualified_name").getAsString())) out.add(s);
        }
        return out;
    }

    /** 方法签名的参数个数（仅用于测试夹具里的简单签名）。 */
    private static int arity(JsonObject symbol) {
        String sig = symbol.has("signature") ? symbol.get("signature").getAsString() : "";
        int l = sig.indexOf('(');
        int r = sig.lastIndexOf(')');
        if (l < 0 || r <= l) return 0;
        String params = sig.substring(l + 1, r).trim();
        if (params.isEmpty()) return 0;
        int count = 1;
        for (int i = 0; i < params.length(); i++) if (params.charAt(i) == ',') count++;
        return count;
    }

    private long symbolId(String qualifiedName) throws Exception {
        JsonObject r = tool("find_symbol", "{\"query\":\"" + qualifiedName + "\",\"limit\":50}");
        for (JsonElement e : r.getAsJsonArray("symbols")) {
            JsonObject s = e.getAsJsonObject();
            if (qualifiedName.equals(s.get("qualified_name").getAsString())) {
                // 注意：重载（如 A.log）会在同一 qualified_name 下出现多个符号，不能用本方法；
                // 重载场景请用 symbolsByQualifiedName 收集全部 id。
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

    private static JsonArray findByNameInAny(JsonArray list, String name) {
        JsonArray out = new JsonArray();
        for (JsonElement e : list) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("name") && name.equals(o.get("name").getAsString())) out.add(o);
        }
        return out;
    }

    private static JsonObject findUncertain(JsonArray list, String qualifiedName) {
        for (JsonElement e : list) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("qualified_name") && qualifiedName.equals(o.get("qualified_name").getAsString())) return o;
        }
        return null;
    }

    // ==================== 夹具 ====================

    private void writeFixtureFiles() throws Exception {
        // 说明：A.log 有两个重载；find_references(symbol_name) 查询会对两个重载做名称匹配
        write("src/main/java/com/example/A.java", """
            package com.example;

            public class A {
                private int value;

                public void run() {
                }

                public void log(String s) {
                }

                public void log(String s, int n) {
                }

                public void onlyHere() {
                }
            }
            """);
        write("src/main/java/com/example/B.java", """
            package com.example;

            public class B {
                private int value;
                private int lonely;

                public void run() {
                }

                public void log(String s) {
                }
            }
            """);
        write("src/main/java/com/example/Caller.java", """
            package com.example;

            import java.util.List;

            public class Caller {
                private A field;

                public void go(A a, B b) {
                    a.run();
                    b.run();
                    a.log("x");
                    this.helper();
                    helper2();
                    field.onlyHere();
                    a.value = 1;
                    Runnable r = () -> helperInLambda();
                    List.of("x").forEach(this::callback);
                }

                public void helper() {
                }

                public void helper2() {
                }

                public void helperInLambda() {
                }

                public void callback(String s) {
                }

                public void unusedCaller() {
                }
            }
            """);
        write("src/main/java/com/example/Duo1.java", """
            package com.example;

            public class Duo1 {
                private int counter;

                public void shared() {
                }
            }
            """);
        write("src/main/java/com/example/Duo2.java", """
            package com.example;

            public class Duo2 {
                private int counter;

                public void shared() {
                }
            }
            """);
        write("src/main/java/com/example/Vague.java", """
            package com.example;

            public class Vague {
                private Object getService() {
                    return null;
                }

                private Object getSomething() {
                    return null;
                }

                public void fire() {
                    getService().shared();
                }

                public void bump() {
                    getSomething().counter = 1;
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
