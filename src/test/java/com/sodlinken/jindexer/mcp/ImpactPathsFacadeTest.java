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
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 3.7.0 C1 (#17)：jcode_impact mode=paths —— 传递影响与调用链。
 */
class ImpactPathsFacadeTest {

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
        write("src/main/java/com/example/Chain.java", """
            package com.example;
            public class Chain {
                public void a() { b(); }
                public void b() { c(); }
                public void c() { d(); }
                public void d() { }
            }
            """);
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
                public String greet() { return "hi"; }
            }
            """);
        write("src/main/java/com/example/GreeterCaller.java", """
            package com.example;
            public class GreeterCaller {
                private Greeter greeter;
                public GreeterCaller(Greeter greeter) { this.greeter = greeter; }
                public String run() { return greeter.greet(); }
            }
            """);
        write("src/main/java/com/example/BaseApi.java", """
            package com.example;
            public class BaseApi {
                public void handle() { }
            }
            """);
        write("src/main/java/com/example/SubApi.java", """
            package com.example;
            public class SubApi extends BaseApi {
                @Override
                public void handle() { }
            }
            """);
        write("src/main/java/com/example/CycleA.java", """
            package com.example;
            public class CycleA {
                private CycleB b;
                public void x() { b.y(); }
            }
            """);
        write("src/main/java/com/example/CycleB.java", """
            package com.example;
            public class CycleB {
                private CycleA a;
                public void y() { a.x(); }
            }
            """);
        write("src/main/java/com/example/Fan.java", """
            package com.example;
            public class Fan {
                public void target() { }
                public void c1() { target(); }
                public void c2() { target(); }
                public void c3() { target(); }
                public void c4() { target(); }
                public void c5() { target(); }
                public void c6() { target(); }
            }
            """);
        write("src/main/java/com/example/HelperProvider.java", """
            package com.example;
            public class HelperProvider {
                public void helper() { }
                public void lonely() { }
            }
            """);
        write("src/main/java/com/example/NameCaller.java", """
            package com.example;
            public class NameCaller {
                public void run() {
                    helper();
                    unknownThing();
                }
            }
            """);
        write("src/main/java/com/example/DemoController.java", """
            package com.example;

            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class DemoController {
                @GetMapping("/demo")
                public String ping() {
                    return respond();
                }

                private String respond() {
                    return "x";
                }
            }
            """);
        write("src/test/java/com/example/DemoControllerTest.java", """
            package com.example;
            public class DemoControllerTest {
                public void shouldPing() { new DemoController().ping(); }
            }
            """);
        StringBuilder bigFan = new StringBuilder("package com.example;\npublic class BigFan {\n    public void target() { }\n");
        for (int i = 1; i <= 260; i++) {
            bigFan.append("    public void m").append(i).append("() { target(); }\n");
        }
        bigFan.append("}\n");
        write("src/main/java/com/example/BigFan.java", bigFan.toString());
        server = startServer();
        awaitIndexed();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private McpServer startServer() throws Exception {
        outBuffer.reset();
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoRefresh(false);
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

    private static JsonObject pathFor(JsonObject response, String symbol) {
        for (JsonElement el : response.getAsJsonArray("paths")) {
            JsonObject p = el.getAsJsonObject();
            if (symbol.equals(p.get("symbol").getAsString())) return p;
        }
        return null;
    }

    // ------------------------------------------------------------------------------------

    @Test
    void callersAndCalleesWalkMultipleHopsWithEdges() throws Exception {
        JsonObject callers = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Chain.d\",\"direction\":\"callers\",\"depth\":3}");
        JsonObject counts = callers.getAsJsonObject("counts");
        assertEquals("callers", counts.get("direction").getAsString(), callers.toString());
        assertEquals(4, counts.get("paths_total").getAsInt(), callers.toString());
        assertEquals(3, counts.get("depth").getAsInt(), callers.toString());
        assertFalse(callers.get("truncated").getAsBoolean(), callers.toString());
        assertTrue(callers.get("next").isJsonNull(), callers.toString());
        for (String key : new String[]{"answer", "evidence", "counts", "paths", "entry_points", "cycles", "unresolved",
            "risks", "verify", "next", "index", "truncated", "report"}) {
            assertTrue(callers.has(key), "paths 缺少 " + key + ": " + callers);
        }
        JsonObject deepest = null;
        for (JsonElement el : callers.getAsJsonArray("paths")) {
            if (el.getAsJsonObject().get("depth").getAsInt() == 3) deepest = el.getAsJsonObject();
        }
        assertNotNull(deepest, callers.toString());
        assertEquals("com.example.Chain.d", deepest.get("root").getAsString());
        assertEquals("com.example.Chain.a", deepest.get("symbol").getAsString());
        JsonArray edges = deepest.getAsJsonArray("edges");
        assertEquals(3, edges.size(), edges.toString());
        JsonObject first = edges.get(0).getAsJsonObject();
        assertEquals("com.example.Chain.a", first.get("from").getAsString());
        assertEquals("com.example.Chain.b", first.get("to").getAsString());
        assertEquals("direct_call", first.get("kind").getAsString());
        assertEquals("exact", first.get("confidence").getAsString());
        assertEquals("src/main/java/com/example/Chain.java", first.get("file").getAsString());
        assertTrue(first.get("line").getAsInt() > 0);
        assertEquals("com.example.Chain.d", edges.get(2).getAsJsonObject().get("to").getAsString());
        assertEquals("exact", deepest.get("confidence").getAsString());
        assertFalse(callers.getAsJsonArray("evidence").isEmpty(), callers.toString());

        JsonObject callees = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Chain.a\",\"direction\":\"callees\",\"depth\":3}");
        assertEquals(4, callees.getAsJsonObject("counts").get("paths_total").getAsInt(), callees.toString());
        JsonObject deepestCallee = null;
        for (JsonElement el : callees.getAsJsonArray("paths")) {
            if (el.getAsJsonObject().get("depth").getAsInt() == 3) deepestCallee = el.getAsJsonObject();
        }
        assertNotNull(deepestCallee, callees.toString());
        assertEquals("com.example.Chain.d", deepestCallee.get("symbol").getAsString());
        JsonArray cedges = deepestCallee.getAsJsonArray("edges");
        assertEquals(3, cedges.size(), cedges.toString());
        assertEquals("com.example.Chain.a", cedges.get(0).getAsJsonObject().get("from").getAsString());
        assertEquals("com.example.Chain.d", cedges.get(2).getAsJsonObject().get("to").getAsString());
        assertTrue(callees.getAsJsonArray("risks").toString().contains("静态调用图"), callees.toString());
        assertTrue(callees.getAsJsonArray("verify").toString().contains("git grep -n -F 'a'"), callees.toString());

        JsonObject both = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Chain.c\",\"direction\":\"both\",\"depth\":2}");
        Set<String> bothSymbols = new HashSet<>();
        for (JsonElement el : both.getAsJsonArray("paths")) bothSymbols.add(el.getAsJsonObject().get("symbol").getAsString());
        assertTrue(bothSymbols.contains("com.example.Chain.a"), both.toString());
        assertTrue(bothSymbols.contains("com.example.Chain.d"), both.toString());
        assertEquals(4, bothSymbols.size(), both.toString());
        assertEquals(4, both.getAsJsonObject("counts").get("paths_total").getAsInt(), both.toString());
    }

    @Test
    void interfaceImplAndOverrideEdgesAreInferred() throws Exception {
        JsonObject callees = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Greeter.greet\",\"direction\":\"callees\",\"depth\":1}");
        JsonObject implPath = pathFor(callees, "com.example.GreeterImpl.greet");
        assertNotNull(implPath, callees.toString());
        JsonObject e = implPath.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("interface_impl", e.get("kind").getAsString(), e.toString());
        assertEquals("inferred", e.get("confidence").getAsString(), e.toString());
        assertEquals("com.example.Greeter.greet", e.get("from").getAsString());
        assertEquals("inferred", implPath.get("confidence").getAsString());
        assertEquals(1, callees.getAsJsonObject("counts").get("inferred_edges").getAsInt(), callees.toString());
        assertTrue(callees.getAsJsonArray("risks").toString().contains("inferred"), callees.toString());

        JsonObject overrideCallees = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.BaseApi.handle\",\"direction\":\"callees\",\"depth\":1}");
        JsonObject subPath = pathFor(overrideCallees, "com.example.SubApi.handle");
        assertNotNull(subPath, overrideCallees.toString());
        JsonObject oe = subPath.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("override", oe.get("kind").getAsString(), oe.toString());
        assertEquals("inferred", oe.get("confidence").getAsString(), oe.toString());

        JsonObject callers = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.GreeterImpl.greet\",\"direction\":\"callers\",\"depth\":2}");
        JsonObject runPath = pathFor(callers, "com.example.GreeterCaller.run");
        assertNotNull(runPath, callers.toString());
        assertEquals(2, runPath.get("depth").getAsInt(), runPath.toString());
        assertEquals("inferred", runPath.get("confidence").getAsString(), runPath.toString());
        JsonArray edges = runPath.getAsJsonArray("edges");
        assertEquals(2, edges.size(), edges.toString());
        assertEquals("com.example.GreeterCaller.run", edges.get(0).getAsJsonObject().get("from").getAsString());
        assertEquals("com.example.Greeter.greet", edges.get(0).getAsJsonObject().get("to").getAsString());
        assertEquals("com.example.Greeter.greet", edges.get(1).getAsJsonObject().get("from").getAsString());
        assertEquals("com.example.GreeterImpl.greet", edges.get(1).getAsJsonObject().get("to").getAsString());
        assertEquals("interface_impl", edges.get(1).getAsJsonObject().get("kind").getAsString());
    }

    @Test
    void cyclesTerminateAndAreReported() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.CycleA.x\",\"direction\":\"callers\",\"depth\":4}");
        JsonArray cycles = r.getAsJsonArray("cycles");
        assertTrue(cycles.size() >= 1, r.toString());
        assertTrue(r.getAsJsonObject("counts").get("cycles").getAsInt() >= 1, r.toString());
        assertTrue(r.getAsJsonObject("counts").get("paths_total").getAsInt() <= 4, r.toString());
        Set<String> syms = new HashSet<>();
        for (JsonElement el : r.getAsJsonArray("paths")) {
            JsonObject p = el.getAsJsonObject();
            assertTrue(p.get("depth").getAsInt() <= 4, p.toString());
            assertTrue(syms.add(p.get("symbol").getAsString()), "重复节点: " + p);
        }
        JsonObject c = cycles.get(0).getAsJsonObject();
        JsonArray e = c.getAsJsonArray("edges");
        assertTrue(e.size() >= 2, c.toString());
        assertEquals(e.get(e.size() - 1).getAsJsonObject().get("to").getAsString(),
            e.get(0).getAsJsonObject().get("from").getAsString(), c.toString());

        // callees 方向同样要能在环上安全终止
        JsonObject callees = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.CycleA.x\",\"direction\":\"callees\",\"depth\":4}");
        assertTrue(callees.getAsJsonArray("cycles").size() >= 1, callees.toString());
    }

    @Test
    void nameOnlyAndUnresolvedEdgesAreSurfaced() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.NameCaller.run\",\"direction\":\"callees\",\"depth\":1}");
        JsonObject nameOnly = pathFor(r, "com.example.HelperProvider.helper");
        assertNotNull(nameOnly, r.toString());
        JsonObject e = nameOnly.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("name_only", e.get("confidence").getAsString(), nameOnly.toString());
        assertEquals("direct_call", e.get("kind").getAsString(), nameOnly.toString());
        assertEquals("name_only", nameOnly.get("confidence").getAsString());
        assertTrue(r.getAsJsonObject("counts").get("name_only_edges").getAsInt() >= 1, r.toString());
        assertTrue(r.getAsJsonArray("unresolved").toString().contains("unknownThing"), r.toString());
        assertTrue(r.getAsJsonObject("counts").get("unresolved").getAsInt() >= 1, r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("name_only"), r.toString());
        assertTrue(r.get("answer").getAsString().contains("不能作为无影响证明"), r.toString());

        // 未知根：显式提示，不抛异常，不给出“无影响”结论
        JsonObject none = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.NoSuchThing\"}");
        assertEquals(0, none.getAsJsonObject("counts").get("paths_total").getAsInt(), none.toString());
        assertTrue(none.get("answer").getAsString().contains("未解析到名为"), none.toString());
        assertTrue(none.getAsJsonArray("risks").toString().contains("未匹配到索引内"), none.toString());
    }

    @Test
    void entryPointsAggregateRoutesAndTestMappings() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.DemoController.respond\",\"direction\":\"callers\",\"depth\":2}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertTrue(counts.get("entry_points").getAsInt() >= 1, r.toString());
        String ep = r.getAsJsonArray("entry_points").toString();
        assertTrue(ep.contains("http_route"), ep);
        assertTrue(ep.contains("/demo"), ep);
        JsonObject pingPath = pathFor(r, "com.example.DemoController.ping");
        assertNotNull(pingPath, r.toString());

        JsonObject callees = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.DemoController.ping\",\"direction\":\"callees\",\"depth\":1}");
        assertEquals(0, callees.getAsJsonObject("counts").get("entry_points").getAsInt(), callees.toString());
        assertTrue(callees.getAsJsonArray("risks").toString().contains("direction=callees"), callees.toString());
    }

    @Test
    void paginationSummaryOnlyAndValidation() throws Exception {
        JsonObject page1 = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"limit\":2}");
        assertEquals(7, page1.getAsJsonObject("counts").get("paths_total").getAsInt(), page1.toString());
        assertEquals(2, page1.getAsJsonObject("counts").get("paths_returned").getAsInt(), page1.toString());
        assertEquals(2, page1.getAsJsonArray("paths").size(), page1.toString());
        assertTrue(page1.get("answer").getAsString().contains("本页返回 2 条"), page1.toString());
        assertTrue(page1.getAsJsonObject("report").get("has_more").getAsBoolean(), page1.toString());
        assertTrue(page1.get("truncated").getAsBoolean(), page1.toString());
        assertEquals("limit", page1.get("truncated_reason").getAsString(), page1.toString());
        // #38：next 与 references/config/checks 等 facade 一致，是 {"cursor": "..."} 对象
        assertTrue(page1.get("next").isJsonObject(), "应返回 next 对象（含 cursor）: " + page1);
        JsonObject next1 = page1.getAsJsonObject("next");
        assertTrue(next1.has("cursor") && next1.get("cursor").isJsonPrimitive(), "应返回 next.cursor: " + page1);
        String cursor = next1.get("cursor").getAsString();
        Set<String> firstSymbols = new HashSet<>();
        for (JsonElement el : page1.getAsJsonArray("paths")) firstSymbols.add(el.getAsJsonObject().get("symbol").getAsString());

        JsonObject page2 = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"limit\":2,\"cursor\":\"" + cursor + "\"}");
        assertEquals(2, page2.getAsJsonArray("paths").size(), page2.toString());
        for (JsonElement el : page2.getAsJsonArray("paths")) {
            assertFalse(firstSymbols.contains(el.getAsJsonObject().get("symbol").getAsString()), "翻页不应重复: " + el);
        }
        assertEquals(7, page2.getAsJsonObject("counts").get("paths_total").getAsInt(), page2.toString());

        // cursor 绑定查询条件：改 depth 后必须明确报错
        JsonObject mismatch = callRaw("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":2,\"limit\":2,\"cursor\":\"" + cursor + "\"}");
        assertTrue(mismatch.toString().contains("cursor 与当前工具或查询条件不匹配"), mismatch.toString());

        JsonObject summary = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"summary_only\":true}");
        for (String key : new String[]{"answer", "counts", "risks", "verify", "next", "index", "truncated", "expanded", "detail_omitted"}) {
            assertTrue(summary.has(key), "summary_only 缺少 " + key + ": " + summary);
        }
        assertFalse(summary.has("paths"), summary.toString());
        assertFalse(summary.has("evidence"), summary.toString());
        assertFalse(summary.has("report"), summary.toString());
        assertEquals(0, summary.getAsJsonObject("counts").get("returned").getAsInt(), summary.toString());
        assertEquals(0, summary.getAsJsonObject("counts").get("paths_returned").getAsInt(), summary.toString());
        assertEquals(7, summary.getAsJsonObject("counts").get("paths_total").getAsInt(), summary.toString());
        assertFalse(summary.get("expanded").getAsBoolean(), summary.toString());
        assertTrue(summary.get("next").isJsonObject() && summary.getAsJsonObject("next").get("cursor").isJsonPrimitive(), summary.toString());
        // #35：摘要模式的 answer 不得与 counts.returned/paths_returned=0 自相矛盾
        String summaryAnswer = summary.get("answer").getAsString();
        assertFalse(summaryAnswer.contains("本页返回"), "summary_only 不应声称本页返回明细: " + summaryAnswer);
        assertTrue(summaryAnswer.contains("摘要模式"), summaryAnswer);
        assertTrue(summaryAnswer.contains("counts.returned=0"), summaryAnswer);
        JsonObject expanded = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"summary_only\":false,\"cursor\":\"" + summary.getAsJsonObject("next").get("cursor").getAsString() + "\"}");
        // summary_only 默认 limit=5，next 指向 offset=5，展开后只返回剩余 2 条
        assertEquals(2, expanded.getAsJsonArray("paths").size(), expanded.toString());
        assertEquals(2, expanded.getAsJsonObject("counts").get("returned").getAsInt(), expanded.toString());
        assertTrue(expanded.get("answer").getAsString().contains("本页返回 2 条"), expanded.toString());

        // #35：带 limit 的 summary_only 同样不得把局部页大小说成“本页返回”，但 total/has_more/next 要保留
        JsonObject summarySmall = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"limit\":2,\"summary_only\":true}");
        JsonObject smallCounts = summarySmall.getAsJsonObject("counts");
        assertEquals(0, smallCounts.get("returned").getAsInt(), summarySmall.toString());
        assertEquals(0, smallCounts.get("paths_returned").getAsInt(), summarySmall.toString());
        assertEquals(7, smallCounts.get("paths_total").getAsInt(), summarySmall.toString());
        assertTrue(smallCounts.get("has_more").getAsBoolean(), summarySmall.toString());
        assertTrue(summarySmall.get("truncated").getAsBoolean(), summarySmall.toString());
        assertEquals("limit", summarySmall.get("truncated_reason").getAsString(), summarySmall.toString());
        assertFalse(summarySmall.get("answer").getAsString().contains("本页返回"), summarySmall.toString());
        assertFalse(summarySmall.has("paths"), summarySmall.toString());
        assertTrue(summarySmall.get("next").isJsonObject() && summarySmall.getAsJsonObject("next").get("cursor").isJsonPrimitive(), summarySmall.toString());
        JsonObject smallExpanded = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"callers\",\"depth\":1,\"limit\":2,\"cursor\":\"" + summarySmall.getAsJsonObject("next").get("cursor").getAsString() + "\"}");
        assertEquals(2, smallExpanded.getAsJsonArray("paths").size(), smallExpanded.toString());
        assertEquals(2, smallExpanded.getAsJsonObject("counts").get("returned").getAsInt(), smallExpanded.toString());
        assertTrue(smallExpanded.get("answer").getAsString().contains("本页返回 2 条"), smallExpanded.toString());

        // 参数校验
        JsonObject badDir = callRaw("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"direction\":\"up\"}");
        assertTrue(badDir.toString().contains("direction 仅支持 callers|callees|both"), badDir.toString());
        JsonObject badDepth = callRaw("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Fan.target\",\"depth\":-1}");
        assertTrue(badDepth.toString().contains("depth 需在 0–5"), badDepth.toString());
        JsonObject noName = callRaw("jcode_impact", "{\"mode\":\"paths\"}");
        assertTrue(noName.toString().contains("需要 name"), noName.toString());
        JsonObject tooDeep = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.Chain.d\",\"direction\":\"callers\",\"depth\":99}");
        assertEquals(5, tooDeep.getAsJsonObject("counts").get("depth").getAsInt(), tooDeep.toString());

        // 工具 schema 与描述
        JsonObject list = rpc("tools/list", "{}");
        JsonArray tools = list.getAsJsonObject("result").getAsJsonArray("tools");
        JsonObject impact = null;
        for (JsonElement e : tools) if ("jcode_impact".equals(e.getAsJsonObject().get("name").getAsString())) impact = e.getAsJsonObject();
        assertNotNull(impact);
        String schema = impact.getAsJsonObject("inputSchema").toString();
        assertTrue(schema.contains("direction") && schema.contains("depth"), "schema 应包含 direction/depth: " + schema);
        assertTrue(schema.contains("paths"), "schema 描述应承诺 paths: " + schema);
    }

    @Test
    void nodeBudgetAndByteBudgetTrimAndFlagTruncation() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"paths\",\"name\":\"com.example.BigFan.target\",\"direction\":\"callers\",\"depth\":1,\"limit\":200}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertTrue(counts.get("node_budget_hit").getAsBoolean(), counts.toString());
        assertTrue(counts.get("paths_total").getAsInt() >= 190, counts.toString());
        assertTrue(counts.get("paths_total").getAsInt() <= 200, counts.toString());
        int returned = counts.get("paths_returned").getAsInt();
        assertTrue(returned >= 1 && returned < counts.get("paths_total").getAsInt(), counts.toString());
        assertTrue(r.get("truncated").getAsBoolean(), r.toString());
        assertEquals("byte_budget", r.get("truncated_reason").getAsString(), r.toString());
        assertEquals("byte_budget", r.getAsJsonObject("report").get("stop_reason").getAsString(), r.toString());
        assertTrue(r.get("answer").getAsString().contains("节点预算"), r.toString());
        assertTrue(r.get("next").isJsonObject() && r.getAsJsonObject("next").get("cursor").isJsonPrimitive(), r.toString());
    }
}
