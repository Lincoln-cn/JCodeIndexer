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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 采用率提升：jcode_impact changes 按工作区 git 变更自动聚焦变更符号并逐个给出 precheck 摘要，
 * 同时保留静态分析边界、索引非 fresh、无效基线与截断等安全提示。
 */
class ChangeImpactFacadeTest {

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
        write(".gitignore", ".jindexer/\ntarget/\n");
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
        git("init");
        git("config", "user.email", "test@example.com");
        git("config", "user.name", "JCodeIndex Test");
        git("add", ".");
        git("commit", "-m", "base");

        // 已跟踪源文件的未提交改动 + 一个未跟踪的新源文件；两者都不是提交，但都属于工作区相对 HEAD 的变更。
        write("src/main/java/com/example/GreeterCaller.java", """
            package com.example;
            public class GreeterCaller {
                private final Greeter greeter;
                public GreeterCaller(Greeter greeter) { this.greeter = greeter; }
                public String run() { return greeter.greet(); }
                public String changed() { return greeter.greet(); }
            }
            """);
        write("src/main/java/com/example/NewHelper.java", """
            package com.example;
            public class NewHelper {
                public String fresh() { return new GreeterImpl().greet(); }
            }
            """);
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

    private void git(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(projectDir.toString());
        for (String a : args) cmd.add(a);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "git " + String.join(" ", args) + " 失败: " + output);
    }

    private JsonObject rpc(String method, String paramsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 23);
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
                    && el.getAsJsonObject().get("id").getAsInt() == 23) {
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
    void changesMapsGitDiffToFocusedSymbolsWithOneCall() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"changes\",\"base\":\"HEAD\",\"limit\":4,\"summary_only\":true}");
        for (String key : new String[]{"answer", "counts", "changes", "impacts", "risks", "verify", "next_steps", "index", "truncated"}) {
            assertTrue(r.has(key), "changes 缺少 " + key + ": " + r);
        }
        assertFalse(r.has("evidence"), "summary_only 不应展开 evidence: " + r);
        assertTrue(r.get("answer").getAsString().contains("变更影响体检"), r.toString());
        assertTrue(r.get("answer").getAsString().contains("base=HEAD"), r.toString());
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals(2, counts.get("changed_files").getAsInt(), counts.toString());
        assertEquals(2, counts.get("changed_source_files").getAsInt(), counts.toString());
        assertEquals(0, counts.get("changed_test_files").getAsInt(), counts.toString());
        assertEquals(2, counts.get("source_files_scanned").getAsInt(), counts.toString());
        assertEquals(2, counts.get("source_files_indexed").getAsInt(), counts.toString());
        assertTrue(counts.get("indexed_symbols").getAsInt() >= 5, counts.toString());
        assertTrue(counts.get("focus_symbols_total").getAsInt() >= 5, counts.toString());
        assertEquals(4, counts.get("focus_symbols_returned").getAsInt(), counts.toString());
        assertTrue(counts.get("impacts_with_references").getAsInt() >= 1, counts.toString());

        JsonObject changes = r.getAsJsonObject("changes");
        assertEquals("HEAD", changes.get("base").getAsString(), changes.toString());
        JsonArray files = changes.getAsJsonArray("files");
        String filesText = files.toString();
        assertTrue(filesText.contains("GreeterCaller.java") && filesText.contains("NewHelper.java"), filesText);
        assertTrue(filesText.contains("\"category\":\"source\"") || filesText.contains("\"category\": \"source\""), filesText);

        JsonArray impacts = r.getAsJsonArray("impacts");
        assertEquals(4, impacts.size(), impacts.toString());
        boolean foundChanged = false;
        for (JsonElement e : impacts) {
            JsonObject it = e.getAsJsonObject();
            for (String key : new String[]{"name", "file", "line", "references_total", "implementations_total", "related_tests_total", "risk_flags", "summary"}) {
                assertTrue(it.has(key), "impact 缺少 " + key + ": " + it);
            }
            if ("changed".equals(it.get("name").getAsString())) {
                foundChanged = true;
                assertTrue(it.getAsJsonArray("risk_flags").toString().contains("references_zero_needs_verification"), it.toString());
            }
        }
        assertTrue(foundChanged, "应按行号顺序聚焦改动所在方法: " + impacts);
        assertTrue(r.get("truncated").getAsBoolean(), "focus_symbols_total > limit 时应标记 truncated: " + r);
        JsonObject idx = r.getAsJsonObject("index");
        assertEquals(projectDir.getFileName().toString(), idx.get("project").getAsString(), idx.toString());
        assertEquals(projectDir.toAbsolutePath().normalize().toString().replace('\\', '/'), idx.get("project_root").getAsString(), idx.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("无法覆盖反射、动态代理"), r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("还有"), "截断应提示剩余候选符号: " + r.getAsJsonArray("risks"));
        assertTrue(r.getAsJsonArray("next_steps").toString().contains("\"project\":\"" + projectDir.getFileName().toString() + "\""), r.toString());
        assertTrue(r.getAsJsonArray("verify").toString().contains("git diff --stat HEAD"), r.toString());
        assertTrue(r.get("next").isJsonNull(), r.toString());

        JsonObject list = rpc("tools/list", "{}");
        JsonObject schema = null;
        for (JsonElement e : list.getAsJsonObject("result").getAsJsonArray("tools")) {
            if ("jcode_impact".equals(e.getAsJsonObject().get("name").getAsString())) schema = e.getAsJsonObject();
        }
        assertNotNull(schema);
        assertTrue(schema.getAsJsonObject("inputSchema").getAsJsonObject("properties").has("base"), schema.toString());
        assertTrue(schema.get("description").getAsString().contains("changes") || schema.getAsJsonObject("inputSchema").toString().contains("changes"), schema.toString());
    }

    @Test
    void invalidBaseIsAnExplicitErrorNotZeroChanges() throws Exception {
        for (String bad : new String[]{"no-such-ref-xyz", "--output=evil.txt"}) {
            JsonObject response = callRaw("jcode_impact", "{\"mode\":\"changes\",\"base\":\"" + bad + "\"}");
            String text = response.toString();
            assertTrue(text.contains("无法读取 git 变更"), "无效 base 必须明确报错而不能返回零变更: " + text);
            assertFalse(text.contains("变更影响体检"), text);
        }
    }

    @Test
    void changesOnStaleIndexNeverPretendsSafeOrFresh() throws Exception {
        write("src/main/java/com/example/GreeterCaller.java", """
            package com.example;
            public class GreeterCaller {
                private final Greeter greeter;
                public GreeterCaller(Greeter greeter) { this.greeter = greeter; }
                public String run() { return greeter.greet(); }
                public String changedAgain() { return greeter.greet(); }
            }
            """);
        invalidateHealth();
        JsonObject r = tool("jcode_impact", "{\"mode\":\"changes\",\"base\":\"HEAD\",\"summary_only\":true}");
        assertNotEquals("fresh", r.getAsJsonObject("index").get("state").getAsString(), r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("不能作为确定性影响结论"), r.toString());
        assertTrue(r.get("answer").getAsString().contains("索引状态="), r.toString());
        for (JsonElement e : r.getAsJsonArray("impacts")) {
            assertTrue(e.getAsJsonObject().getAsJsonArray("risk_flags").toString().contains("index_not_fresh"), e.toString());
        }
    }
}
