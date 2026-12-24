package com.sodlinken.jindexer.mcp;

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
import java.sql.PreparedStatement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 旧版本建立的索引在 MCP 查询结果与 index_status 中必须明确标记为 legacy，并提示完整重建；
 * 重建后标记消失。
 */
class McpLegacyIndexNoticeTest {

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

    private Config config;
    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @BeforeEach
    void setUp() throws Exception {
        writeFixtureAndLegacyIndex();
        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void legacyIndexIsFlaggedInIndexStatusAndQueryNoticeUntilFullReindex() throws Exception {
        // 旧版本建立的索引：有符号、有 last_indexed_at，但没有 index_format_version
        JsonObject status = tool("index_status", "{}");
        assertEquals("stale", status.get("state").getAsString(), status.toString());
        assertEquals("legacy", status.get("detection").getAsString(), status.toString());
        assertTrue(!status.has("index_format_version") || status.get("index_format_version").isJsonNull(), status.toString());
        assertTrue(status.get("notice").getAsString().contains("旧版本"), status.toString());
        assertTrue(status.get("notice").getAsString().contains("reindex"), status.toString());
        assertTrue(status.get("symbols").getAsInt() >= 1, "旧索引仍有可查询的符号: " + status);
        assertTrue(!status.has("job") || status.get("job").isJsonNull(), "auto_index_on_start=false 时不应自动启动任务: " + status);

        // 查询结果仍返回原数据，但附带 legacy 提示，避免把空/缺字段当作不存在
        JsonObject hit = tool("search_symbols", "{\"query\":\"App\"}");
        assertTrue(hit.toString().contains("legacyApp"), "原有查询结果应保留: " + hit);
        assertTrue(hit.has("index_notice"), "旧索引查询结果必须带 index_notice: " + hit);
        JsonObject notice = hit.getAsJsonObject("index_notice");
        assertEquals("stale", notice.get("state").getAsString(), notice.toString());
        assertEquals("legacy", notice.get("detection").getAsString(), notice.toString());
        assertTrue(notice.get("message").getAsString().contains("reindex"), notice.toString());

        JsonObject missing = tool("find_conditional_beans", "{}");
        assertTrue(missing.has("index_notice"), "基于新数据的查询同样应带 legacy 提示: " + missing);

        // 完整重建一次后恢复就绪
        JsonObject accepted = tool("reindex", "{}");
        assertEquals("accepted", accepted.get("status").getAsString(), accepted.toString());
        String jobId = accepted.get("job_id").getAsString();

        JsonObject after = waitForJob(jobId);
        assertEquals("succeeded", after.getAsJsonObject("job").get("status").getAsString(), after.toString());
        assertEquals("fresh", after.get("state").getAsString(), after.toString());
        assertEquals(Indexer.INDEX_FORMAT_VERSION, after.get("index_format_version").getAsString(), after.toString());
        assertNotEquals("legacy", after.get("detection").getAsString(), after.toString());

        JsonObject refreshed = tool("search_symbols", "{\"query\":\"App\"}");
        assertTrue(refreshed.toString().contains("legacyApp"), refreshed.toString());
        assertFalse(refreshed.has("index_notice"), "重建后索引新鲜，不应再附加提示: " + refreshed);
    }

    // ==================== helpers ====================

    private void writeFixtureAndLegacyIndex() throws Exception {
        Path java = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(java.getParent());
        Files.writeString(java, "package demo;\npublic class App {\n    public String legacyApp() { return \"hi\"; }\n}\n",
            StandardCharsets.UTF_8);

        config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false); // 本测试验证 legacy 提示直到手动 reindex，不允许入口自动刷新抢先修复

        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
            StorageService storage = new StorageService(db);
            new Indexer(config, storage, db).index();
            // 模拟旧版本：移除新版才写入的格式版本标记
            try (PreparedStatement ps = db.getConnection().prepareStatement("DELETE FROM index_metadata WHERE key = ?")) {
                ps.setString(1, Indexer.META_FORMAT_VERSION);
                ps.executeUpdate();
            }
        } finally {
            db.close();
        }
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
                // 忽略与日志/通知交错的行
            }
        }
        assertNotNull(response, "未找到工具响应(" + name + "): " + out);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private JsonObject waitForJob(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        JsonObject status = null;
        while (System.currentTimeMillis() < deadline) {
            status = tool("index_status", "{\"job_id\":\"" + jobId + "\"}");
            JsonObject job = status.has("job") && status.get("job").isJsonObject() ? status.getAsJsonObject("job") : null;
            if (job != null) {
                String s = job.get("status").getAsString();
                if ("failed".equals(s)) fail("重建索引失败: " + status);
                if ("succeeded".equals(s)) return status;
            }
            Thread.sleep(100);
        }
        fail("等待重建索引超时: " + status);
        return status;
    }
}
