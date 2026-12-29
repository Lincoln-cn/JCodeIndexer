package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * #43 补丁回归：/v1/overview 在单个项目读库被写锁/慢读拖住时，必须在控制面只读硬超时前
 * 按项目隔离降级并返回 200（degraded + state=stale + fresh=false + negative_claim_safe=false），
 * 而不是整包 503 control_timeout；/v1/status 等仍可明确返回 503 并带 retryable/retry_after_ms。
 */
class OverviewBudgetMcpTest {

    private static final long OVERVIEW_BUDGET_MS = 400L;

    @TempDir
    Path tempDir;

    private McpServer server;
    private DatabaseManager lockedDb;
    private CountDownLatch locked;
    private CountDownLatch release;
    private Thread holder;
    private String savedReadTimeout;

    @AfterEach
    void tearDown() {
        if (release != null) release.countDown();
        if (holder != null) {
            try {
                holder.join(5000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        if (server != null) {
            try {
                server.shutdown();
            } catch (Exception ignore) {
                // 清理失败不影响断言
            }
            server = null;
        }
        if (savedReadTimeout == null) {
            System.clearProperty("jcodeindex.control.readTimeoutMs");
        } else {
            System.setProperty("jcodeindex.control.readTimeoutMs", savedReadTimeout);
        }
    }

    @Test
    void overviewDegradesSlowProjectWithinBudgetAndKeepsSnapshotHonest() throws Exception {
        Path root = tempDir.resolve("demo");
        indexProject(root);
        Config cfg = configFor(root);
        server = new McpServer(cfg, 60_000L, () -> 10_000L, 0L, OVERVIEW_BUDGET_MS);

        Map<String, Object> first = server.controlOverview();
        assertEquals(Boolean.FALSE, first.get("degraded"), "空闲时 overview 正常读取数据库: " + first);
        Map<?, ?> firstItem = item(first, 0);
        assertEquals("fresh", firstItem.get("state"), firstItem.toString());
        assertEquals(Boolean.TRUE, firstItem.get("negative_claim_safe"), firstItem.toString());
        Object symbolsBefore = firstItem.get("symbols");
        assertNotNull(symbolsBefore, firstItem.toString());

        // 模拟“写者不是本进程 indexer / indexing 标志尚未置位”：只持有同一连接的 accessLock，
        // 不设置任何 indexing 标志。旧实现会一直同步等待该锁，整个 /v1/overview 被拖过 3s 硬超时返回 503。
        holdAccessLock(projectContext(server, "demo").dbManager());

        long started = System.nanoTime();
        Map<String, Object> degraded = server.controlOverview();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(elapsedMs < 2_500, "总览应在内部预算内返回，而不是等锁释放: " + elapsedMs + "ms");
        assertEquals(Boolean.TRUE, degraded.get("degraded"), degraded.toString());
        assertEquals("overview_timeout", degraded.get("degraded_reason"), degraded.toString());
        Map<?, ?> item = item(degraded, 0);
        assertEquals("stale", item.get("state"), "降级快照不得报告 fresh: " + item);
        assertEquals(Boolean.FALSE, item.get("fresh"), item.toString());
        assertEquals(Boolean.TRUE, item.get("degraded"), item.toString());
        assertEquals("overview_timeout", item.get("degraded_reason"), item.toString());
        assertEquals("overview_timeout", item.get("detection"), item.toString());
        assertEquals(Boolean.FALSE, item.get("negative_claim_safe"), "降级快照不得作为负向证据: " + item);
        assertEquals(Boolean.FALSE, item.get("indexing"), item.toString());
        assertEquals(Boolean.FALSE, item.get("refreshing"), item.toString());
        assertEquals(symbolsBefore, item.get("symbols"), "应保留最近一次成功快照的统计字段");
        assertEquals("demo", item.get("name"), item.toString());

        releaseLock();
        long deadline = System.currentTimeMillis() + 5000;
        Map<String, Object> restored = server.controlOverview();
        while (Boolean.TRUE.equals(restored.get("degraded")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            restored = server.controlOverview();
        }
        assertEquals(Boolean.FALSE, restored.get("degraded"), "锁释放后应恢复实时读取: " + restored);
        assertEquals("fresh", item(restored, 0).get("state"), restored.toString());
        assertEquals(Boolean.TRUE, item(restored, 0).get("negative_claim_safe"), restored.toString());
    }

    @Test
    void overviewIsolatesSlowProjectFromHealthyProject() throws Exception {
        Path slowRoot = tempDir.resolve("slowproj");
        Path fastRoot = tempDir.resolve("fastproj");
        indexProject(slowRoot);
        indexProject(fastRoot);

        Config cfg = new Config();
        cfg.setDataDir(Path.of(".jindexer"));
        cfg.setWatchEnabled(false);
        cfg.setAutoIndexOnStart(false);
        cfg.setProjects(List.of(new Config.Project("slowproj", slowRoot), new Config.Project("fastproj", fastRoot)));
        server = new McpServer(cfg, 60_000L, () -> 10_000L, 0L, OVERVIEW_BUDGET_MS);

        Map<String, Object> warm = server.controlOverview();
        assertEquals(Boolean.FALSE, warm.get("degraded"), "空闲时两个项目都应成功读取: " + warm);
        assertEquals(2, ((List<?>) warm.get("projects")).size(), warm.toString());

        holdAccessLock(projectContext(server, "slowproj").dbManager());

        long started = System.nanoTime();
        Map<String, Object> overview = server.controlOverview();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(elapsedMs < 2_500, "总览不应被单个慢项目拖过预算: " + elapsedMs + "ms");
        assertEquals(Boolean.TRUE, overview.get("degraded"), overview.toString());
        assertEquals("overview_timeout", overview.get("degraded_reason"), overview.toString());
        Map<?, ?> slow = findItem(overview, "slowproj");
        Map<?, ?> fast = findItem(overview, "fastproj");
        assertEquals(Boolean.TRUE, slow.get("degraded"), slow.toString());
        assertEquals("stale", slow.get("state"), slow.toString());
        assertEquals(Boolean.FALSE, slow.get("negative_claim_safe"), slow.toString());
        assertEquals("fresh", fast.get("state"), "健康项目仍应实时读取: " + fast);
        assertNotEquals(Boolean.TRUE, fast.get("degraded"), fast.toString());
        assertEquals("fastproj", fast.get("name"), fast.toString());

        releaseLock();
        long deadline = System.currentTimeMillis() + 5000;
        Map<String, Object> restored = server.controlOverview();
        while (Boolean.TRUE.equals(restored.get("degraded")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            restored = server.controlOverview();
        }
        assertEquals(Boolean.FALSE, restored.get("degraded"), restored.toString());
        assertEquals("fresh", findItem(restored, "slowproj").get("state"), restored.toString());
        assertEquals("fresh", findItem(restored, "fastproj").get("state"), restored.toString());
    }

    @Test
    void httpOverviewReturnsDegraded200WhileStatusReturnsRetryable503() throws Exception {
        Path root = tempDir.resolve("httpdemo");
        indexProject(root);
        Config cfg = configFor(root);
        server = new McpServer(cfg, 60_000L, () -> 10_000L, 0L, OVERVIEW_BUDGET_MS);

        savedReadTimeout = System.getProperty("jcodeindex.control.readTimeoutMs");
        System.setProperty("jcodeindex.control.readTimeoutMs", "1200");
        server.startControlServer();

        JsonObject control = JsonParser.parseString(Files.readString(cfg.getDataDir().resolve("control.json"))).getAsJsonObject();
        int port = control.get("port").getAsInt();
        String token = control.get("token").getAsString();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

        holdAccessLock(projectContext(server, "httpdemo").dbManager());

        long started = System.nanoTime();
        HttpResponse<String> overviewResp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/overview"))
            .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMs < 1200, "HTTP overview 应在服务端只读硬超时之前返回降级 200: " + elapsedMs + "ms");
        assertEquals(200, overviewResp.statusCode(), overviewResp.body());
        JsonObject overviewJson = JsonParser.parseString(overviewResp.body()).getAsJsonObject();
        assertEquals(Boolean.TRUE, overviewJson.get("degraded").getAsBoolean(), overviewResp.body());
        assertEquals("overview_timeout", overviewJson.get("degraded_reason").getAsString(), overviewResp.body());

        HttpResponse<String> statusResp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/status?project=httpdemo"))
            .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(503, statusResp.statusCode(), statusResp.body());
        JsonObject statusJson = JsonParser.parseString(statusResp.body()).getAsJsonObject();
        assertEquals("control_timeout", statusJson.get("error").getAsString(), statusResp.body());
        assertEquals(Boolean.TRUE, statusJson.get("retryable").getAsBoolean(), statusResp.body());
        assertTrue(statusJson.get("retry_after_ms").getAsLong() > 0, statusResp.body());
        assertEquals(1200L, statusJson.get("timeout_ms").getAsLong(), statusResp.body());
    }

    private void holdAccessLock(DatabaseManager db) throws Exception {
        lockedDb = db;
        locked = new CountDownLatch(1);
        release = new CountDownLatch(1);
        holder = new Thread(() -> {
            try {
                db.executeInTransaction(conn -> {
                    locked.countDown();
                    release.await(15, TimeUnit.SECONDS);
                    return null;
                });
            } catch (Exception ignore) {
                // 测试结束时释放
            }
        }, "overview-budget-test-lock-holder");
        holder.setDaemon(true);
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS), "测试写事务未能持有 accessLock");
    }

    private void releaseLock() throws Exception {
        release.countDown();
        holder.join(5000);
        assertFalse(holder.isAlive(), "锁持有线程应及时结束");
    }

    private static Config configFor(Path root) {
        Config c = new Config();
        c.setProjectRoot(root);
        c.setDataDir(root.resolve(".jindexer"));
        c.setWatchEnabled(false);
        c.setAutoIndexOnStart(false);
        return c;
    }

    private static void indexProject(Path root) throws Exception {
        Files.createDirectories(root.resolve("src/main/java/demo"));
        Files.writeString(root.resolve("src/main/java/demo/App.java"),
            "package demo;\npublic class App {\n    public String hello() { return \"hi\"; }\n}\n", StandardCharsets.UTF_8);
        Config c = configFor(root);
        DatabaseManager db = new DatabaseManager(c.getDbPath());
        try {
            db.initialize();
            new Indexer(c, new StorageService(db), db).index();
        } finally {
            db.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ProjectContext> projectsMap(McpServer server) throws Exception {
        Field f = McpServer.class.getDeclaredField("projects");
        f.setAccessible(true);
        return (Map<String, ProjectContext>) f.get(server);
    }

    private static ProjectContext projectContext(McpServer server, String name) throws Exception {
        ProjectContext ctx = projectsMap(server).get(name);
        assertNotNull(ctx, "未找到项目上下文: " + name);
        return ctx;
    }

    private static Map<?, ?> item(Map<String, Object> overview, int index) {
        return (Map<?, ?>) ((List<?>) overview.get("projects")).get(index);
    }

    private static Map<?, ?> findItem(Map<String, Object> overview, String name) {
        for (Object o : (List<?>) overview.get("projects")) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (name.equals(m.get("name")) || name.equals(m.get("project"))) {
                return m;
            }
        }
        fail("未找到项目项: " + name + " in " + overview);
        return Map.of();
    }
}
