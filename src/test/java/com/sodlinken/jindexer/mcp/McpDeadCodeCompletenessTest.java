package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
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
 * 端到端：AST 用法证据不完整时，detect_dead_code 的 MCP 输出必须带 warning 并降级为 uncertain；
 * index_status 必须暴露 ast_usage_* 字段并把索引标为 stale。
 */
class McpDeadCodeCompletenessTest {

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
    private Config config;
    private McpServer server;

    @BeforeEach
    void setUp() throws Exception {
        originalOut = System.out;
        Path src = projectDir.resolve("src/main/java/com/example/Orphan.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
            package com.example;
            public class Orphan {
                public void lonelyHelper() {
                }
            }
            """, StandardCharsets.UTF_8);
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));

        config = new Config();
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
    void incompleteAstUsageProducesWarningAndDegradesDeadCodeOverMcp() throws Exception {
        waitForIndex();

        JsonObject complete = tool("detect_dead_code", "{}");
        JsonObject completeSummary = complete.getAsJsonObject("summary");
        assertTrue(completeSummary.get("usage_evidence_complete").getAsBoolean(), complete.toString());
        assertEquals("complete", completeSummary.get("usage_status").getAsString(), complete.toString());
        assertFalse(complete.has("warning"), complete.toString());
        assertNotNull(findByName(complete.getAsJsonArray("dead_code"), "lonelyHelper"), complete.toString());

        // 模拟升级/回填过程中：索引格式已是 4 且有符号，但 ast_usage_version 元数据缺失
        try (DatabaseManager db = new DatabaseManager(config.getDbPath())) {
            db.initialize();
            new StorageService(db).deleteIndexMetadata(Indexer.META_AST_USAGE_VERSION);
        }

        JsonObject degraded = tool("detect_dead_code", "{}");
        JsonObject summary = degraded.getAsJsonObject("summary");
        assertFalse(summary.get("usage_evidence_complete").getAsBoolean(), degraded.toString());
        assertEquals("ast_usage_missing", summary.get("usage_status").getAsString(), degraded.toString());
        assertTrue(degraded.has("warning"), degraded.toString());
        assertTrue(degraded.get("warning").getAsString().contains("usage_index_incomplete"), degraded.toString());
        assertEquals(0, degraded.getAsJsonArray("dead_code").size(), degraded.toString());
        assertTrue(summary.getAsJsonObject("uncertain_by_reason").get("usage_index_incomplete").getAsInt() >= 1,
            degraded.toString());

        JsonObject expanded = tool("detect_dead_code", "{\"include_uncertain\":true}");
        JsonObject degradedItem = findByName(expanded.getAsJsonArray("uncertain"), "lonelyHelper");
        assertNotNull(degradedItem, "原本的候选应可在 uncertain（include_uncertain=true）中看到: " + expanded);
        assertEquals("usage_index_incomplete", degradedItem.get("reason").getAsString(), degradedItem.toString());
        assertEquals("low", degradedItem.get("confidence").getAsString(), degradedItem.toString());

        JsonObject status = tool("index_status", "{}");
        assertEquals("stale", status.get("state").getAsString(), status.toString());
        assertEquals("ast_usage_missing", status.get("detection").getAsString(), status.toString());
        assertFalse(status.get("ast_usage_complete").getAsBoolean(), status.toString());
        assertEquals("1", status.get("ast_usage_expected_version").getAsString(), status.toString());
        assertTrue(status.get("notice").getAsString().contains("AST 用法"), status.toString());
    }

    private static JsonObject findByName(JsonArray items, String name) {
        for (JsonElement e : items) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("name") && name.equals(o.get("name").getAsString())) return o;
        }
        return null;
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
