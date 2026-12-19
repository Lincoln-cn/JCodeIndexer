package com.sodlinken.jindexer.cli;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.config.ConfigLoader;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 CLI 进程测试：验证 --no-auto-index-on-start / --auto-index-on-start false /
 * INDEXER_AUTO_INDEX_ON_START / config.yaml 的优先级与启动行为，以及真实进程内控制面
 * 与 MCP 工具共享同一任务表。项目使用单 Java 源文件，进程在 stdin EOF 后正常退出。
 */
class IndexingSwitchCliTest {

    private static final String BASE_CONFIG = "watch:\n  enabled: false\n";

    @TempDir
    Path projectDir;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private Path logFile;

    // ==================== 开关优先级 ====================

    @Test
    void defaultStartupStillAutoIndexesEmptyProject() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of());
        p.getOutputStream().close();

        assertTrue(p.waitFor(90, TimeUnit.SECONDS), "CLI 进程应在自动索引完成后退出");
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("trigger=auto"), "默认 auto_index_on_start=true 时启动应触发一次后台索引:\n" + out);
        assertTrue(out.contains("duration_ms="), "后台索引任务应执行完成:\n" + out);
        assertTrue(symbolsInProjectDb() >= 1, "自动索引结果应落库");
    }

    @Test
    void noAutoIndexFlagDisablesStartupIndexing() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(), "--no-auto-index-on-start");
        p.getOutputStream().close();

        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("auto_index_on_start=false"), "应记录命令行开关生效:\n" + out);
        assertFalse(out.contains("trigger=auto"), "关闭后不应触发任何启动自动索引任务:\n" + out);
        assertEquals(0, symbolsInProjectDb(), "关闭自动索引时项目库应为空");
    }

    @Test
    void autoIndexFlagWithFalseValueIsEquivalent() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(), "--auto-index-on-start", "false");
        p.getOutputStream().close();

        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("auto_index_on_start=false"), out);
        assertFalse(out.contains("trigger=auto"), out);
    }

    @Test
    void envFalseTakesPrecedenceOverCliTrue() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "false"), "--auto-index-on-start", "true");
        p.getOutputStream().close();

        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("auto_index_on_start=false"), "环境变量应优先于命令行:\n" + out);
        assertFalse(out.contains("trigger=auto"), out);
    }

    @Test
    void envTrueTakesPrecedenceOverCliNoFlag() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "true"), "--no-auto-index-on-start");
        p.getOutputStream().close();

        assertTrue(p.waitFor(90, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("trigger=auto"), "环境变量 true 应优先于 --no-auto-index-on-start:\n" + out);
    }

    @Test
    void yamlFalseDisablesStartupIndexingWhenNoOverride() throws Exception {
        writeConfig(BASE_CONFIG + "auto_index_on_start: false\n");
        Process p = start(Map.of());
        p.getOutputStream().close();

        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("auto_index_on_start=false"), "config.yaml 的 false 应生效:\n" + out);
        assertFalse(out.contains("trigger=auto"), out);
    }

    @Test
    void invalidEnvValueIsIgnoredSoCliStillApplies() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(ConfigLoader.ENV_AUTO_INDEX_ON_START, "banana"), "--no-auto-index-on-start");
        p.getOutputStream().close();

        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        String out = log();
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("auto_index_on_start=false"), "无效环境变量应被忽略，命令行开关照常生效:\n" + out);
        assertFalse(out.contains("trigger=auto"), out);
    }

    // ==================== 真实进程内控制面 ====================

    @Test
    void realProcessControlPlaneTriggersReindexVisibleThroughMcpTool() throws Exception {
        writeConfig(BASE_CONFIG);
        Process p = start(Map.of(), "--no-auto-index-on-start");
        try {
            Path controlFile = projectDir.resolve(".jindexer/control.json");
            long deadline = System.currentTimeMillis() + 30_000;
            while (!Files.isRegularFile(controlFile) && System.currentTimeMillis() < deadline) {
                assertTrue(p.isAlive(), "CLI 进程提前退出:\n" + log());
                Thread.sleep(50);
            }
            assertTrue(Files.isRegularFile(controlFile), "真实 MCP 进程应写出控制发现文件:\n" + log());
            JsonObject info = JsonParser.parseString(Files.readString(controlFile, StandardCharsets.UTF_8)).getAsJsonObject();
            int port = info.get("port").getAsInt();
            String token = info.get("token").getAsString();

            HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/health"))
                .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, health.statusCode(), health.body());
            JsonObject healthJson = JsonParser.parseString(health.body()).getAsJsonObject();
            assertTrue(healthJson.get("ok").getAsBoolean());
            assertEquals("jcodeindex-control", healthJson.get("service").getAsString());

            HttpResponse<String> trigger = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/reindex"))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, trigger.statusCode(), trigger.body());
            JsonObject accepted = JsonParser.parseString(trigger.body()).getAsJsonObject();
            assertEquals("accepted", accepted.get("status").getAsString(), trigger.body());
            String jobId = accepted.getAsJsonObject("job").get("job_id").getAsString();

            JsonObject finalStatus = pollStatus(port, token, jobId);
            assertEquals("succeeded", finalStatus.getAsJsonObject("job").get("status").getAsString(), finalStatus.toString());
            assertTrue(finalStatus.get("symbols").getAsInt() >= 1, finalStatus.toString());

            // 通过真实 MCP stdio 通道查询同一 job_id，确认两者共享任务表
            String request = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"index_status\",\"arguments\":{\"job_id\":\""
                + jobId + "\"}}}\n";
            OutputStream stdin = p.getOutputStream();
            stdin.write(request.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            JsonObject mcpResponse = waitForJsonRpcId(9, 30_000);
            assertNotNull(mcpResponse, "未等到 MCP tools/call 响应:\n" + log());
            String text = mcpResponse.getAsJsonObject("result").getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            JsonObject mcpStatus = JsonParser.parseString(text).getAsJsonObject();
            assertEquals(jobId, mcpStatus.getAsJsonObject("job").get("job_id").getAsString());
            assertEquals("succeeded", mcpStatus.getAsJsonObject("job").get("status").getAsString());
            assertEquals(finalStatus.get("symbols").getAsInt(), mcpStatus.get("symbols").getAsInt());
        } finally {
            p.getOutputStream().close();
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        }
        assertEquals(0, p.exitValue(), log());
        assertFalse(Files.exists(projectDir.resolve(".jindexer/control.json")), "进程正常退出后应清理控制文件");
    }

    // ==================== helpers ====================

    private void writeConfig(String yaml) throws Exception {
        Path configFile = projectDir.resolve(".jindexer/config.yaml");
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, yaml, StandardCharsets.UTF_8);
        Path java = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(java.getParent());
        Files.writeString(java, "package demo;\npublic class App {\n    public String greet() { return \"hi\"; }\n}\n", StandardCharsets.UTF_8);
    }

    private Process start(Map<String, String> env, String... extraArgs) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isBlank()) {
            cp = System.getProperty("java.class.path");
        }
        List<String> cmd = new ArrayList<>(Arrays.asList(
            java,
            "-Dfile.encoding=UTF-8",
            "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8",
            "-cp", cp,
            "com.sodlinken.jindexer.cli.CliMain",
            "--project-root", projectDir.toAbsolutePath().toString()));
        cmd.addAll(Arrays.asList(extraArgs));

        logFile = projectDir.resolve(".cli-out-" + System.nanoTime() + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(logFile.toFile());
        pb.environment().remove(ConfigLoader.ENV_AUTO_INDEX_ON_START);
        env.forEach((k, v) -> pb.environment().put(k, v));
        return pb.start();
    }

    private String log() throws Exception {
        return Files.readString(logFile, StandardCharsets.UTF_8);
    }

    private int symbolsInProjectDb() throws Exception {
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
            StorageService storage = new StorageService(db);
            return storage.getProjectStats()[0];
        } finally {
            db.close();
        }
    }

    private JsonObject pollStatus(int port, String token, String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 90_000;
        JsonObject last = null;
        while (System.currentTimeMillis() < deadline) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/v1/status?job_id=" + jobId))
                .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() == 200) {
                last = JsonParser.parseString(r.body()).getAsJsonObject();
                JsonObject job = last.has("job") && last.get("job").isJsonObject() ? last.getAsJsonObject("job") : null;
                if (job != null) {
                    String s = job.get("status").getAsString();
                    if ("failed".equals(s)) fail("后台索引失败: " + last);
                    if ("succeeded".equals(s)) return last;
                }
            }
            Thread.sleep(100);
        }
        fail("等待控制面状态超时: " + last + "\n" + log());
        return last;
    }

    private JsonObject waitForJsonRpcId(int id, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (String line : log().split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue;
                try {
                    JsonElement el = JsonParser.parseString(trimmed);
                    if (el.isJsonObject()) {
                        JsonObject obj = el.getAsJsonObject();
                        JsonElement idEl = obj.get("id");
                        if (idEl != null && idEl.isJsonPrimitive() && idEl.getAsJsonPrimitive().isNumber() && idEl.getAsInt() == id) {
                            return obj;
                        }
                    }
                } catch (Exception ignore) {
                    // 非完整 JSON 行（日志），忽略
                }
            }
            Thread.sleep(100);
        }
        return null;
    }
}
