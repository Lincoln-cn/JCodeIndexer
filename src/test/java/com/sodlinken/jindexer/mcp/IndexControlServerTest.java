package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.indexer.ProjectBusyException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本地控制面协议测试：发现文件、令牌鉴权、统一任务入口路由、错误映射与清理。
 * 通过假的 {@link IndexControlApi} 验证 HTTP 层，不启动真实索引。
 */
class IndexControlServerTest {

    @TempDir
    Path dataDir;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger reindexCount = new AtomicInteger();
    private IndexControlServer server;

    private final IndexControlApi api = new IndexControlApi() {
        @Override
        public String version() {
            return "9.9.9-test";
        }

        @Override
        public Map<String, Object> overview() {
            calls.add("overview");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version", version());
            out.put("projects", List.of(Map.of("name", "demo")));
            return out;
        }

        @Override
        public Map<String, Object> status(String project, String jobId) {
            calls.add("status:" + project + ":" + jobId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("project", project == null ? "default-proj" : project);
            out.put("job_id_echo", jobId);
            out.put("notice", null);
            return out;
        }

        @Override
        public Map<String, Object> reindex(String project) {
            calls.add("reindex:" + project);
            int n = reindexCount.incrementAndGet();
            Map<String, Object> job = new LinkedHashMap<>();
            job.put("job_id", "job-" + n);
            job.put("status", "running");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "accepted");
            out.put("job", job);
            return out;
        }

        @Override
        public Map<String, Object> refresh(String project) {
            calls.add("refresh:" + project);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "accepted");
            out.put("decision", "incremental_refresh");
            out.put("mode", "incremental");
            out.put("trigger", "control_refresh");
            return out;
        }

        @Override
        public Map<String, Object> maintenance(String project, String action) {
            calls.add("maintenance:" + project + ":" + action);
            if ("busy_action".equals(action)) {
                throw new ProjectBusyException("项目正在执行索引或维护任务，无法执行 " + action + "，请稍后重试");
            }
            if ("unsupported_action".equals(action)) {
                throw new IllegalArgumentException("不支持的维护操作: " + action);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("project", project == null ? "default-proj" : project);
            out.put("action", action);
            out.put("trigger", "manual");
            out.put("status", "done");
            out.put("busy", false);
            out.put("reclaimedBytes", 4096L);
            return out;
        }
    };

    @BeforeEach
    void setUp() throws Exception {
        server = new IndexControlServer(api, dataDir);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
    }

    @Test
    void controlFileAdvertisesLoopbackPortTokenAndIsRemovedOnClose() throws Exception {
        Path file = dataDir.resolve("control.json");
        assertTrue(Files.isRegularFile(file), "启动后必须写出控制发现文件");
        JsonObject info = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals("jcodeindex-control", info.get("service").getAsString());
        assertEquals(1, info.get("protocol_version").getAsInt());
        assertEquals("9.9.9-test", info.get("version").getAsString());
        assertEquals(server.port(), info.get("port").getAsInt());
        assertTrue(info.get("port").getAsInt() > 0);
        assertEquals("127.0.0.1", info.get("host").getAsString());
        assertEquals(ProcessHandle.current().pid(), info.get("pid").getAsLong());
        assertEquals(64, info.get("token").getAsString().length(), "令牌应为 32 字节随机数的十六进制");
        assertTrue(info.has("started_at"));
        assertTrue(info.has("started_at_ms"));

        server.close();
        server = null;
        assertFalse(Files.exists(file), "正常关闭后应删除控制发现文件");
    }

    @Test
    void requestsRequireBearerToken() throws Exception {
        String token = token();
        HttpResponse<String> missing = get("/v1/health", null);
        assertEquals(401, missing.statusCode());
        assertEquals("unauthorized", JsonParser.parseString(missing.body()).getAsJsonObject().get("error").getAsString());

        HttpResponse<String> wrong = get("/v1/overview", "0".repeat(64));
        assertEquals(401, wrong.statusCode());
        assertTrue(calls.isEmpty(), "未授权请求不得触达索引控制接口");

        HttpResponse<String> ok = get("/v1/health", token);
        assertEquals(200, ok.statusCode());
        JsonObject health = JsonParser.parseString(ok.body()).getAsJsonObject();
        assertTrue(health.get("ok").getAsBoolean());
        assertEquals("jcodeindex-control", health.get("service").getAsString());
        assertEquals("9.9.9-test", health.get("version").getAsString());
        assertEquals(ProcessHandle.current().pid(), health.get("pid").getAsLong());
    }

    @Test
    void statusOverviewAndReindexRouteToUnifiedApi() throws Exception {
        String token = token();

        HttpResponse<String> overview = get("/v1/overview", token);
        assertEquals(200, overview.statusCode());
        assertEquals("demo", JsonParser.parseString(overview.body()).getAsJsonObject()
            .getAsJsonArray("projects").get(0).getAsJsonObject().get("name").getAsString());

        HttpResponse<String> status = get("/v1/status?project=demo&job_id=job-7", token);
        assertEquals(200, status.statusCode());
        JsonObject statusJson = JsonParser.parseString(status.body()).getAsJsonObject();
        assertEquals("demo", statusJson.get("project").getAsString());
        assertEquals("job-7", statusJson.get("job_id_echo").getAsString());
        assertTrue(statusJson.has("notice") && statusJson.get("notice").isJsonNull(), "显式 null 字段必须保留");

        HttpResponse<String> defaultStatus = get("/v1/status", token);
        assertEquals("default-proj", JsonParser.parseString(defaultStatus.body()).getAsJsonObject().get("project").getAsString());

        HttpResponse<String> reindex = post("/v1/reindex", token, "{\"project\":\"demo\"}");
        assertEquals(200, reindex.statusCode());
        JsonObject accepted = JsonParser.parseString(reindex.body()).getAsJsonObject();
        assertEquals("accepted", accepted.get("status").getAsString());
        assertEquals("job-1", accepted.getAsJsonObject("job").get("job_id").getAsString());

        HttpResponse<String> defaultReindex = post("/v1/reindex", token, "");
        assertEquals(200, defaultReindex.statusCode());
        assertEquals("job-2", JsonParser.parseString(defaultReindex.body()).getAsJsonObject()
            .getAsJsonObject("job").get("job_id").getAsString());

        assertTrue(calls.contains("overview"));
        assertTrue(calls.contains("status:demo:job-7"));
        assertTrue(calls.contains("status:null:null"));
        assertTrue(calls.contains("reindex:demo"));
        assertTrue(calls.contains("reindex:null"));
    }

    @Test
    void refreshRouteIsPostOnlyPassesProjectAndDefaultsToCoreProject() throws Exception {
        String token = token();
        HttpResponse<String> named = post("/v1/refresh", token, "{\"project\":\"demo\"}");
        assertEquals(200, named.statusCode(), named.body());
        JsonObject body = JsonParser.parseString(named.body()).getAsJsonObject();
        assertEquals("accepted", body.get("status").getAsString());
        assertEquals("incremental_refresh", body.get("decision").getAsString());
        assertEquals("control_refresh", body.get("trigger").getAsString());

        HttpResponse<String> emptyBody = post("/v1/refresh", token, "");
        assertEquals(200, emptyBody.statusCode(), emptyBody.body());
        assertTrue(calls.contains("refresh:demo"));
        assertTrue(calls.contains("refresh:null"), "空 body 应以 project=null 交给核心使用默认项目");

        HttpResponse<String> wrongMethod = get("/v1/refresh", token);
        assertEquals(405, wrongMethod.statusCode());
    }

    @Test
    void maintenanceRouteIsPostOnlyValidatesActionAndMapsBusyTo409() throws Exception {
        String token = token();

        HttpResponse<String> ok = post("/v1/maintenance", token, "{\"project\":\"demo\",\"action\":\"checkpoint_truncate\"}");
        assertEquals(200, ok.statusCode(), ok.body());
        JsonObject receipt = JsonParser.parseString(ok.body()).getAsJsonObject();
        assertEquals("demo", receipt.get("project").getAsString());
        assertEquals("checkpoint_truncate", receipt.get("action").getAsString());
        assertEquals("manual", receipt.get("trigger").getAsString());
        assertEquals("done", receipt.get("status").getAsString());
        assertFalse(receipt.get("busy").getAsBoolean());
        assertEquals(4096L, receipt.get("reclaimedBytes").getAsLong());

        HttpResponse<String> defaultProject = post("/v1/maintenance", token, "{\"action\":\"checkpoint_truncate\"}");
        assertEquals(200, defaultProject.statusCode(), defaultProject.body());
        assertEquals("default-proj", JsonParser.parseString(defaultProject.body()).getAsJsonObject().get("project").getAsString());

        HttpResponse<String> busy = post("/v1/maintenance", token, "{\"project\":\"demo\",\"action\":\"busy_action\"}");
        assertEquals(409, busy.statusCode(), busy.body());
        JsonObject busyJson = JsonParser.parseString(busy.body()).getAsJsonObject();
        assertEquals("project_busy", busyJson.get("error").getAsString());
        assertEquals("busy", busyJson.get("status").getAsString());
        assertTrue(busyJson.get("message").getAsString().contains("正在执行索引或维护任务"), busyJson.toString());

        HttpResponse<String> unsupported = post("/v1/maintenance", token, "{\"action\":\"unsupported_action\"}");
        assertEquals(400, unsupported.statusCode(), unsupported.body());
        assertEquals("bad_request", JsonParser.parseString(unsupported.body()).getAsJsonObject().get("error").getAsString());

        HttpResponse<String> getNotAllowed = get("/v1/maintenance", token);
        assertEquals(405, getNotAllowed.statusCode());
        assertTrue(getNotAllowed.headers().firstValue("Allow").orElse("").contains("POST"));

        HttpResponse<String> missingAction = post("/v1/maintenance", token, "{\"project\":\"demo\"}");
        assertEquals(400, missingAction.statusCode());
        assertEquals("bad_request", JsonParser.parseString(missingAction.body()).getAsJsonObject().get("error").getAsString());

        HttpResponse<String> numericAction = post("/v1/maintenance", token, "{\"action\":123}");
        assertEquals(400, numericAction.statusCode());

        HttpResponse<String> blankAction = post("/v1/maintenance", token, "{\"action\":\"  \"}");
        assertEquals(400, blankAction.statusCode());

        HttpResponse<String> nonStringProject = post("/v1/maintenance", token, "{\"project\":5,\"action\":\"checkpoint_truncate\"}");
        assertEquals(400, nonStringProject.statusCode());

        HttpResponse<String> emptyBody = post("/v1/maintenance", token, "");
        assertEquals(400, emptyBody.statusCode());

        assertTrue(calls.contains("maintenance:demo:checkpoint_truncate"));
        assertTrue(calls.contains("maintenance:null:checkpoint_truncate"));
        assertTrue(calls.contains("maintenance:demo:busy_action"));
        assertTrue(calls.contains("maintenance:null:unsupported_action"));
        assertEquals(4, calls.size(), "请求体校验失败的请求不应触达控制接口: " + calls);
    }

    @Test
    void rejectsUnknownRouteWrongMethodAndOversizedBody() throws Exception {
        String token = token();

        HttpResponse<String> unknown = get("/v1/nope", token);
        assertEquals(404, unknown.statusCode());
        assertEquals("not_found", JsonParser.parseString(unknown.body()).getAsJsonObject().get("error").getAsString());

        HttpResponse<String> wrongMethod = get("/v1/reindex", token);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("method_not_allowed", JsonParser.parseString(wrongMethod.body()).getAsJsonObject().get("error").getAsString());

        HttpResponse<String> wrongMethod2 = post("/v1/status", token, "{}");
        assertEquals(405, wrongMethod2.statusCode());

        HttpResponse<String> badJson = post("/v1/reindex", token, "{not-json");
        assertEquals(400, badJson.statusCode());
        assertEquals("bad_request", JsonParser.parseString(badJson.body()).getAsJsonObject().get("error").getAsString());

        String huge = "{\"project\":\"" + "x".repeat(IndexControlServer.MAX_BODY_BYTES) + "\"}";
        HttpResponse<String> oversized = post("/v1/reindex", token, huge);
        assertEquals(413, oversized.statusCode());
        assertTrue(calls.isEmpty(), "被拒绝的请求不得调用任务入口");
    }

    @Test
    void apiErrorsMapToBadRequestAndInternalError(@TempDir Path secondDir) throws Exception {
        IndexControlApi failing = new IndexControlApi() {
            @Override
            public String version() {
                return "9.9.9-test";
            }

            @Override
            public Map<String, Object> overview() {
                throw new IllegalStateException("boom");
            }

            @Override
            public Map<String, Object> status(String project, String jobId) {
                return Map.of();
            }

            @Override
            public Map<String, Object> reindex(String project) {
                throw new IllegalArgumentException("项目不存在: " + project);
            }
        };
        try (IndexControlServer other = new IndexControlServer(failing, secondDir)) {
            other.start();
            String otherToken = JsonParser.parseString(Files.readString(secondDir.resolve("control.json")))
                .getAsJsonObject().get("token").getAsString();

            HttpResponse<String> bad = send(other.port(), "POST", "/v1/reindex", otherToken, "{\"project\":\"missing\"}");
            assertEquals(400, bad.statusCode());
            JsonObject badJson = JsonParser.parseString(bad.body()).getAsJsonObject();
            assertEquals("bad_request", badJson.get("error").getAsString());
            assertTrue(badJson.get("message").getAsString().contains("项目不存在"));

            HttpResponse<String> failed = send(other.port(), "GET", "/v1/overview", otherToken, null);
            assertEquals(500, failed.statusCode());
            JsonObject failedJson = JsonParser.parseString(failed.body()).getAsJsonObject();
            assertEquals("internal_error", failedJson.get("error").getAsString());
            assertTrue(failedJson.get("message").getAsString().contains("boom"));
        }
    }

    private String token() throws Exception {
        return JsonParser.parseString(Files.readString(dataDir.resolve("control.json")))
            .getAsJsonObject().get("token").getAsString();
    }

    private HttpResponse<String> get(String pathAndQuery, String token) throws Exception {
        return send(server.port(), "GET", pathAndQuery, token, null);
    }

    private HttpResponse<String> post(String pathAndQuery, String token, String body) throws Exception {
        return send(server.port(), "POST", pathAndQuery, token, body == null ? "" : body);
    }

    private HttpResponse<String> send(int port, String method, String pathAndQuery, String token, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery))
            .timeout(Duration.ofSeconds(10));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/json");
            builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
