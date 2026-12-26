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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心 #15：jcode_impact precheck 一次调用返回三类影响摘要，并完整暴露静态分析边界。
 */
class ImpactPrecheckFacadeTest {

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
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        write("src/main/java/com/example/Greeter.java", """
            package com.example;
            public interface Greeter {
                String greet();
            }
            """);
        write("src/main/java/com/example/GreeterImpl.java", """
            package com.example;
            public class GreeterImpl implements Greeter {
                @Override
                public String greet() { return "hello"; }
            }
            """);
        write("src/main/java/com/example/GreeterCaller.java", """
            package com.example;
            public class GreeterCaller {
                private final Greeter greeter;
                public GreeterCaller(Greeter greeter) { this.greeter = greeter; }
                public String run() { return greeter.greet(); }
            }
            """);
        write("src/test/java/com/example/GreeterTest.java", """
            package com.example;
            public class GreeterTest {
                public String shouldGreet() { return new GreeterImpl().greet(); }
            }
            """);
        write("src/main/java/com/example/UnusedThing.java", """
            package com.example;
            public class UnusedThing {
                public void neverCalled() { }
            }
            """);
        server = startServer(false);
        awaitIndexed();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private McpServer startServer(boolean autoRefresh) throws Exception {
        outBuffer.reset();
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoRefresh(autoRefresh);
        config.setToolProfile("core");
        return new McpServer(config);
    }

    private void write(String relative, String content) throws Exception {
        Path p = projectDir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private JsonObject rpc(String method, String paramsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 17);
        request.addProperty("method", method);
        request.add("params", JsonParser.parseString(paramsJson));
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, request.toString());
        String out = outBuffer.toString(StandardCharsets.UTF_8);
        JsonObject response = null;
        for (String line : out.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                JsonElement el = JsonParser.parseString(line.trim());
                if (el.isJsonObject() && el.getAsJsonObject().has("id")
                    && el.getAsJsonObject().get("id").isJsonPrimitive()
                    && el.getAsJsonObject().get("id").getAsJsonPrimitive().isNumber()
                    && el.getAsJsonObject().get("id").getAsInt() == 17) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
            }
        }
        assertNotNull(response, "未找到响应: " + out);
        return response;
    }

    private JsonObject callRaw(String name, String argsJson) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", JsonParser.parseString(argsJson == null ? "{}" : argsJson));
        return rpc("tools/call", params.toString());
    }

    private JsonObject tool(String name, String argsJson) throws Exception {
        JsonObject response = callRaw(name, argsJson);
        assertFalse(response.has("error"), "工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        assertFalse(result.has("isError") && result.get("isError").getAsBoolean(), "工具返回错误(" + name + "): " + result);
        return JsonParser.parseString(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
    }

    private void awaitIndexed() throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        boolean started = false;
        while (System.currentTimeMillis() < deadline) {
            JsonObject report = tool("jcode_index", "{\"mode\":\"status\"}").getAsJsonObject("report");
            int symbols = report.has("symbols") && !report.get("symbols").isJsonNull() ? report.get("symbols").getAsInt() : 0;
            boolean indexing = report.has("indexing") && report.get("indexing").getAsBoolean();
            JsonObject job = report.has("job") && report.get("job").isJsonObject() ? report.getAsJsonObject("job") : null;
            if (job != null && "failed".equals(job.has("status") ? job.get("status").getAsString() : "")) fail("索引失败: " + report);
            if (symbols > 0 && !indexing) return;
            if (!started && job == null) {
                tool("jcode_index", "{\"mode\":\"reindex\"}");
                started = true;
            }
            Thread.sleep(200);
        }
        fail("索引等待超时");
    }

    @SuppressWarnings("unchecked")
    private void invalidateHealth() throws Exception {
        Field f = McpServer.class.getDeclaredField("healthAssessors");
        f.setAccessible(true);
        Map<String, com.sodlinken.jindexer.indexer.IndexHealthAssessor> map =
            (Map<String, com.sodlinken.jindexer.indexer.IndexHealthAssessor>) f.get(server);
        for (var assessor : map.values()) assessor.invalidate();
    }

    @Test
    void precheckReturnsThreeSectionsLimitsAndNextStepsInOneCall() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"Greeter\",\"limit\":3,\"verbose\":true}");
        for (String key : new String[]{"answer", "evidence", "counts", "references", "implementations",
            "related_tests", "risks", "verify", "next_steps", "index", "report", "truncated"}) {
            assertTrue(r.has(key), "precheck 缺少 " + key + ": " + r);
        }
        assertTrue(r.get("answer").getAsString().contains("改动前体检 Greeter"), r.toString());
        JsonObject counts = r.getAsJsonObject("counts");
        assertTrue(counts.get("references_total").getAsInt() >= 3, counts.toString());
        assertTrue(counts.get("references_exact").getAsInt() >= 1, counts.toString());
        assertTrue(counts.get("implementations_total").getAsInt() >= 1, counts.toString());
        assertTrue(counts.get("related_tests_total").getAsInt() >= 1, counts.toString());
        assertEquals("fresh", r.getAsJsonObject("index").get("state").getAsString(), r.toString());
        assertTrue(r.get("truncated").getAsBoolean(), "limit=3 只返回摘要，has_more 时 truncated 应为 true: " + r);
        assertTrue(r.get("answer").getAsString().contains("请先处理 risks"), r.toString());

        JsonObject refSection = r.getAsJsonObject("references");
        assertEquals(3, refSection.get("returned").getAsInt(), refSection.toString());
        assertTrue(refSection.get("has_more").getAsBoolean(), refSection.toString());
        JsonArray evidence = r.getAsJsonArray("evidence");
        assertFalse(evidence.isEmpty());
        assertTrue(evidence.size() <= 15);
        JsonArray steps = r.getAsJsonArray("next_steps");
        assertEquals(3, steps.size(), steps.toString());
        assertEquals("references", steps.get(0).getAsJsonObject().get("mode").getAsString());
        assertEquals("jcode_impact", steps.get(0).getAsJsonObject().get("tool").getAsString());
        assertEquals("implementations", steps.get(1).getAsJsonObject().get("mode").getAsString());
        assertEquals("tests", steps.get(2).getAsJsonObject().get("mode").getAsString());
        assertTrue(r.getAsJsonArray("verify").toString().contains("git grep -n -F 'Greeter'"), r.toString());
        assertTrue(r.getAsJsonObject("report").has("references"), r.toString());
        assertTrue(r.getAsJsonObject("report").has("implementations"), r.toString());
        assertTrue(r.getAsJsonObject("report").has("related_tests"), r.toString());
        assertTrue(r.getAsJsonArray("risks").size() >= 2);
        assertTrue(r.getAsJsonArray("risks").toString().contains("无法覆盖"), "应注明静态分析边界: " + r.getAsJsonArray("risks"));
        assertTrue(r.get("next").isJsonNull(), "precheck 不分页，next 应为 null: " + r);
    }

    @Test
    void summaryOnlyStripsPayloadButKeepsActionableSummaryAndNameIsValidated() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"Greeter\",\"summary_only\":true}");
        assertFalse(r.has("evidence"), r.toString());
        assertFalse(r.has("report"), r.toString());
        assertTrue(r.has("answer") && r.has("counts") && r.has("risks") && r.has("verify") && r.has("next_steps"));
        assertTrue(r.getAsJsonObject("index").has("state"));

        JsonObject missing = callRaw("jcode_impact", "{\"mode\":\"precheck\"}");
        assertTrue(missing.has("error") || (missing.has("result") && missing.getAsJsonObject("result").toString().contains("name")),
            "缺少 name 应明确报错: " + missing);
        assertTrue(missing.toString().contains("需要 name"), missing.toString());

        JsonObject list = rpc("tools/list", "{}");
        JsonArray tools = list.getAsJsonObject("result").getAsJsonArray("tools");
        JsonObject impact = null;
        for (JsonElement e : tools) if ("jcode_impact".equals(e.getAsJsonObject().get("name").getAsString())) impact = e.getAsJsonObject();
        assertNotNull(impact);
        assertEquals(6, tools.size());
        String schema = impact.getAsJsonObject("inputSchema").toString();
        assertTrue(schema.contains("precheck"), "schema 应承诺 precheck: " + schema);
        assertTrue(impact.get("description").getAsString().contains("precheck"), impact.toString());
    }

    @Test
    void nonFreshIndexIsRiskNotSafetyProof() throws Exception {
        // 让索引过期且不自动刷新：同样必须报告非 fresh，并禁止把零命中当确定性结论。
        server.shutdown();
        server = startServer(false);
        write("src/main/java/com/example/UnusedThing.java", """
            package com.example;
            public class UnusedThing {
                public void neverCalled() { }
                public void addedAfterIndex() { }
            }
            """);
        invalidateHealth();
        JsonObject r = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"NoSuchSymbol\"}");
        assertFalse("fresh".equals(r.getAsJsonObject("index").get("state").getAsString()), r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("不可作为影响范围的确定性结论"), r.toString());
        assertTrue(r.get("answer").getAsString().contains("不可作为确定性影响结论")
            || r.get("answer").getAsString().contains("不可作为确定性"), r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("零命中可能"), r.toString());
        assertTrue(r.getAsJsonArray("verify").toString().contains("git grep"), r.toString());
    }

    private static void assertSamePrecheck(JsonObject expected, JsonObject actual) {
        assertEquals(expected.get("answer").getAsString(), actual.get("answer").getAsString(), "answer 不一致");
        assertEquals(expected.getAsJsonObject("counts"), actual.getAsJsonObject("counts"), "counts 不一致");
        assertEquals(expected.getAsJsonObject("references"), actual.getAsJsonObject("references"), "references 不一致");
        assertEquals(expected.getAsJsonObject("implementations"), actual.getAsJsonObject("implementations"), "implementations 不一致");
        assertEquals(expected.getAsJsonObject("related_tests"), actual.getAsJsonObject("related_tests"), "related_tests 不一致");
        assertEquals(expected.getAsJsonArray("next_steps"), actual.getAsJsonArray("next_steps"), "next_steps 不一致");
    }

    /**
     * #36：仅用模式专属别名寻址（不传通用 name）时，三个子查询必须回退到入口校验过的 name，
     * 不得把缺失值写成 JsonNull 触发 -32603 内部错误；结果应与等价 name 调用一致。
     */
    @Test
    void modeSpecificAliasesFallBackToValidatedNameWithoutJsonNull() throws Exception {
        JsonObject nameGreeter = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"Greeter\",\"limit\":5}");
        JsonObject symbolGreeter = tool("jcode_impact", "{\"mode\":\"precheck\",\"symbol_name\":\"Greeter\",\"limit\":5}");
        JsonObject interfaceGreeter = tool("jcode_impact", "{\"mode\":\"precheck\",\"interface_name\":\"Greeter\",\"limit\":5}");
        assertSamePrecheck(nameGreeter, symbolGreeter);
        assertSamePrecheck(nameGreeter, interfaceGreeter);

        JsonObject nameImpl = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"GreeterImpl\",\"limit\":5}");
        JsonObject classImpl = tool("jcode_impact", "{\"mode\":\"precheck\",\"class_name\":\"GreeterImpl\",\"limit\":5}");
        assertSamePrecheck(nameImpl, classImpl);

        JsonObject nameMethod = tool("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"Greeter.greet\",\"limit\":5}");
        JsonObject symbolMethod = tool("jcode_impact", "{\"mode\":\"precheck\",\"symbol_name\":\"Greeter.greet\",\"limit\":5}");
        assertSamePrecheck(nameMethod, symbolMethod);

        // 别名调用实际返回了体检结构而非 JSON-RPC 错误 / JsonNull
        for (JsonObject r : new JsonObject[]{symbolGreeter, interfaceGreeter, classImpl, symbolMethod}) {
            assertFalse(r.toString().contains("JsonNull"), r.toString());
            assertTrue(r.has("answer") && r.has("counts") && r.has("references") && r.has("implementations")
                && r.has("related_tests") && r.has("risks") && r.has("verify"), r.toString());
            assertTrue(r.get("answer").getAsString().startsWith("改动前体检 "), r.toString());
        }
        assertEquals("Greeter", interfaceGreeter.getAsJsonArray("next_steps").get(0).getAsJsonObject().get("name").getAsString(),
            interfaceGreeter.toString());
        assertEquals("Greeter.greet", symbolMethod.getAsJsonArray("next_steps").get(1).getAsJsonObject().get("name").getAsString(),
            symbolMethod.toString());
    }
}
