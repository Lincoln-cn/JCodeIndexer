package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.util.Version;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端：真实 McpServer 的控制面与 MCP 工具共享同一任务表。
 * 控制面触发 reindex → MCP index_status 能看到同一个 job；MCP reindex → 控制面 /v1/status 能看到。
 */
class McpControlPlaneTest {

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

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;
    private int port;
    private String token;
    private String projectName;

    @BeforeEach
    void setUp() throws Exception {
        Path java = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(java.getParent());
        Files.writeString(java, """
            package demo;
            public class App {
                public String greet() {
                    return helper();
                }
                private String helper() {
                    return "hi";
                }
            }
            """, StandardCharsets.UTF_8);

        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));

        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        server = new McpServer(config);
        projectName = projectDir.getFileName().toString();
        server.startControlServer();

        Path controlFile = projectDir.resolve(".jindexer/control.json");
        assertTrue(Files.isRegularFile(controlFile), "控制面启动后应在 dataDir 写出 control.json");
        JsonObject info = JsonParser.parseString(Files.readString(controlFile, StandardCharsets.UTF_8)).getAsJsonObject();
        port = info.get("port").getAsInt();
        token = info.get("token").getAsString();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void controlReindexJobIsVisibleThroughMcpIndexStatus() throws Exception {
        JsonObject overview = getJson("/v1/overview");
        assertEquals(Version.getVersion(), overview.get("version").getAsString());
        assertEquals(1, overview.get("total").getAsInt());
        JsonObject first = overview.getAsJsonArray("projects").get(0).getAsJsonObject();
        assertEquals(projectName, first.get("name").getAsString());
        assertEquals(projectDir.toString(), first.get("root").getAsString());
        assertEquals(0, first.get("symbols").getAsInt());

        HttpResponse<String> trigger = post("/v1/reindex", "{}");
        assertEquals(200, trigger.statusCode(), trigger.body());
        JsonObject accepted = JsonParser.parseString(trigger.body()).getAsJsonObject();
        assertEquals("accepted", accepted.get("status").getAsString());
        String jobId = accepted.getAsJsonObject("job").get("job_id").getAsString();
        assertFalse(jobId.isBlank());

        JsonObject finalStatus = pollControlStatus(jobId);
        assertTrue(finalStatus.get("symbols").getAsInt() >= 1, "控制面触发的索引应写入真实数据库: " + finalStatus);
        assertEquals("succeeded", finalStatus.getAsJsonObject("job").get("status").getAsString());
        assertFalse(finalStatus.get("indexing").getAsBoolean());

        // MCP 工具 index_status 必须看到同一个任务（同一任务表）
        JsonObject mcpStatus = tool("index_status", "{\"job_id\":\"" + jobId + "\"}");
        assertEquals(jobId, mcpStatus.getAsJsonObject("job").get("job_id").getAsString());
        assertEquals("succeeded", mcpStatus.getAsJsonObject("job").get("status").getAsString());
        assertEquals(finalStatus.get("symbols").getAsInt(), mcpStatus.get("symbols").getAsInt());
    }

    @Test
    void mcpReindexJobIsVisibleThroughControlStatus() throws Exception {
        JsonObject accepted = tool("reindex", "{}");
        assertEquals("accepted", accepted.get("status").getAsString());
        String jobId = accepted.get("job_id").getAsString();

        JsonObject status = getJson("/v1/status?project=" + projectName + "&job_id=" + jobId);
        assertEquals(projectName, status.get("project").getAsString());
        assertEquals(jobId, status.getAsJsonObject("job").get("job_id").getAsString());
        assertEquals("manual", status.getAsJsonObject("job").get("trigger").getAsString(),
            "MCP 工具触发的任务 trigger 应为 manual: " + status);

        JsonObject finalStatus = pollControlStatus(jobId);
        assertEquals("succeeded", finalStatus.getAsJsonObject("job").get("status").getAsString());
        assertTrue(finalStatus.get("symbols").getAsInt() >= 1, finalStatus.toString());

        // 默认项目（不传 project）
        JsonObject defaultStatus = getJson("/v1/status");
        assertEquals(projectName, defaultStatus.get("project").getAsString());
        assertEquals(jobId, defaultStatus.getAsJsonObject("job").get("job_id").getAsString());
    }

    @Test
    void controlRejectsUnknownProjectAndUnknownJobIsReported() throws Exception {
        HttpResponse<String> bad = post("/v1/reindex", "{\"project\":\"nope\"}");
        assertEquals(400, bad.statusCode(), bad.body());
        JsonObject error = JsonParser.parseString(bad.body()).getAsJsonObject();
        assertEquals("bad_request", error.get("error").getAsString());
        assertTrue(error.get("message").getAsString().contains("项目不存在"), error.toString());

        HttpResponse<String> badStatus = send("GET", "/v1/status?project=nope", null);
        assertEquals(400, badStatus.statusCode(), badStatus.body());

        JsonObject status = getJson("/v1/status?job_id=does-not-exist");
        assertTrue(status.has("job_error"), status.toString());
        assertTrue(status.get("job").isJsonNull(), status.toString());
    }

    @Test
    void shutdownRemovesControlFileAndStopsListening() throws Exception {
        Path controlFile = projectDir.resolve(".jindexer/control.json");
        assertTrue(Files.isRegularFile(controlFile));
        server.shutdown();
        server = null;
        assertFalse(Files.exists(controlFile), "shutdown 后应删除控制文件");
        // 端口不再接受 HTTP 请求
        HttpResponse<String> after = send("GET", "/v1/health", null);
        assertEquals(-1, after.statusCode(), "关闭后不应再响应 HTTP 请求");
    }

    @Test
    void maintenanceReceiptIsReturnedByControlPlaneAndVisibleThroughIndexStatusAndHealth() throws Exception {
        // 维护接口不需要先建索引：哪怕空库也应返回完整回执
        HttpResponse<String> response = post("/v1/maintenance", "{\"action\":\"checkpoint_truncate\"}");
        assertEquals(200, response.statusCode(), response.body());
        JsonObject receipt = JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals(projectName, receipt.get("project").getAsString(), receipt.toString());
        assertEquals("checkpoint_truncate", receipt.get("action").getAsString());
        assertEquals("manual", receipt.get("trigger").getAsString());
        assertEquals("done", receipt.get("status").getAsString(), receipt.toString());
        assertEquals(false, receipt.get("busy").getAsBoolean(), receipt.toString());
        assertTrue(receipt.has("before"));
        assertTrue(receipt.has("after"));
        assertTrue(receipt.has("reclaimedBytes"));
        assertTrue(receipt.has("durationMs"));
        assertTrue(receipt.has("finishedAt"));

        // MCP index_status 看到同一份维护回执与存储指标
        JsonObject status = tool("index_status", "{}");
        JsonObject maintenance = status.getAsJsonObject("maintenance");
        assertNotNull(maintenance, "index_status 应包含 maintenance: " + status);
        assertEquals("idle", maintenance.get("state").getAsString());
        JsonObject last = maintenance.getAsJsonObject("last");
        assertEquals("checkpoint_truncate", last.get("action").getAsString());
        assertEquals("done", last.get("status").getAsString());
        assertEquals(receipt.get("finishedAt").getAsString(), last.get("finishedAt").getAsString());
        JsonObject storage = status.getAsJsonObject("storage");
        assertNotNull(storage, "index_status 应包含 storage: " + status);
        assertTrue(storage.get("dbBytes").getAsLong() > 0, storage.toString());
        assertEquals(0L, storage.get("walBytes").getAsLong(), storage.toString());
        assertEquals(storage.get("dbBytes").getAsLong() + storage.get("walBytes").getAsLong()
            + storage.get("shmBytes").getAsLong(), storage.get("totalBytes").getAsLong(), storage.toString());
        assertTrue(storage.has("pageSize"));
        assertTrue(storage.has("pageCount"));
        assertTrue(storage.has("freelistPages"));
        assertTrue(storage.has("freeBytesEstimate"));

        // health 的 project_stats 也带 storage / maintenance
        JsonObject health = tool("health", "{}");
        JsonArray stats = health.getAsJsonArray("project_stats");
        JsonObject stat = stats.get(0).getAsJsonObject();
        assertEquals(projectName, stat.get("name").getAsString());
        assertEquals("idle", stat.getAsJsonObject("maintenance").get("state").getAsString());
        assertEquals(0L, stat.getAsJsonObject("storage").get("walBytes").getAsLong());

        // 参数校验与 405
        assertEquals(400, post("/v1/maintenance", "{}").statusCode());
        assertEquals(400, post("/v1/maintenance", "not-json").statusCode());
        HttpResponse<String> wrongMethod = send("GET", "/v1/maintenance", null);
        assertEquals(405, wrongMethod.statusCode(), wrongMethod.body());
    }

    // ==================== helpers ====================

    private JsonObject pollControlStatus(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        JsonObject last = null;
        while (System.currentTimeMillis() < deadline) {
            last = getJson("/v1/status?job_id=" + jobId);
            JsonObject job = last.has("job") && last.get("job").isJsonObject() ? last.getAsJsonObject("job") : null;
            if (job != null) {
                String s = job.get("status").getAsString();
                if ("failed".equals(s)) fail("后台索引失败: " + last);
                if ("succeeded".equals(s) && !last.get("indexing").getAsBoolean()) return last;
            }
            Thread.sleep(100);
        }
        fail("等待控制面任务超时: " + last);
        return last;
    }

    private HttpResponse<String> send(String method, String pathAndQuery, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
            .timeout(Duration.ofSeconds(10));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/json");
            builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        try {
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.ConnectException e) {
            return new HttpResponse<>() {
                @Override public int statusCode() { return -1; }
                @Override public HttpRequest request() { return null; }
                @Override public java.util.Optional<HttpResponse<String>> previousResponse() { return java.util.Optional.empty(); }
                @Override public java.net.http.HttpHeaders headers() { return java.net.http.HttpHeaders.of(java.util.Map.of(), (a, b) -> true); }
                @Override public String body() { return ""; }
                @Override public java.util.Optional<javax.net.ssl.SSLSession> sslSession() { return java.util.Optional.empty(); }
                @Override public URI uri() { return URI.create("http://127.0.0.1:" + port + pathAndQuery); }
                @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
            };
        }
    }

    private JsonObject getJson(String pathAndQuery) throws Exception {
        HttpResponse<String> r = send("GET", pathAndQuery, null);
        assertEquals(200, r.statusCode(), "GET " + pathAndQuery + " -> " + r.body());
        return JsonParser.parseString(r.body()).getAsJsonObject();
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return send("POST", path, body);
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
}
