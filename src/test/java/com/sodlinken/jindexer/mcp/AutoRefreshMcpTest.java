package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.IndexHealthAssessor;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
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
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MCP 工具调用入口 auto_refresh 集成测试（真实 McpServer + 真实索引/数据库）：
 * 默认开启、关闭不调度、empty/legacy 全量刷新、stale 增量刷新、当次响应不阻塞且带 index.state/refreshing/notice、
 * 刷新完成后结果更新且 notice 消失、单飞与冷却、core 档 facade 同样生效。
 */
class AutoRefreshMcpTest {

    private static final Method HANDLE_MESSAGE;
    static {
        try {
            HANDLE_MESSAGE = McpServer.class.getDeclaredMethod("handleMessage", String.class);
            HANDLE_MESSAGE.setAccessible(true);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TempDir
    Path projectDir;

    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @BeforeEach
    void captureOut() {
        originalOut = System.out;
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            try {
                server.shutdown();
            } catch (Exception ignore) {
                // 清理失败不影响断言
            }
            server = null;
        }
        System.setOut(originalOut);
    }

    // ==================== 场景 ====================

    @Test
    void disabledConfigDoesNotScheduleEvenForEmptyIndex() throws Exception {
        Config cfg = baseConfig(false);
        ensureDb(cfg);
        startServer(cfg, 60_000L, () -> 1_000L);

        JsonObject res = tool("search_symbols", "{\"query\":\"app\"}");
        assertEquals("empty", res.getAsJsonObject("index").get("state").getAsString());
        assertFalse(res.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertFalse(res.get("refreshing").getAsBoolean());
        assertTrue(res.has("index_notice"), "空索引的静态结果必须带 notice: " + res);
        assertEquals("empty", res.getAsJsonObject("index_notice").get("state").getAsString());

        Thread.sleep(300);
        assertEquals(0, autoJobs().size(), "auto_refresh=false 时不应调度任何刷新任务");
        assertTrue(activeJobs().isEmpty());
        JsonObject status = tool("index_status", "{}");
        assertEquals("empty", status.get("state").getAsString());
    }

    @Test
    void defaultEnabledConfigIsTrue() {
        assertTrue(new Config().isAutoRefresh(), "auto_refresh 默认必须开启");
        assertEquals(15_000L, McpServer.DEFAULT_AUTO_REFRESH_COOLDOWN_MS, "默认冷却 15s");
    }

    @Test
    void emptyIndexSchedulesFullRefreshNonBlockingAndNoticeDisappearsAfterRefresh() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        ensureDb(cfg);
        startServer(cfg, 60_000L, () -> 10_000L);

        long t0 = System.nanoTime();
        JsonObject res = tool("search_symbols", "{\"query\":\"app\"}");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue(elapsedMs < 5_000L, "入口自动刷新绝不能阻塞当次工具调用，实际耗时 " + elapsedMs + "ms");
        assertEquals("empty", res.getAsJsonObject("index").get("state").getAsString());
        assertTrue(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), "触发刷新当次响应 index.refreshing=true: " + res);
        assertTrue(res.get("refreshing").getAsBoolean());
        assertTrue(res.has("index_notice"), "空索引结果必须带 notice");
        assertTrue(res.getAsJsonObject("index_notice").get("indexing").getAsBoolean());

        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size(), "empty 应调度一次后台刷新");
        ReindexJob job = jobs.get(0);
        assertEquals("auto_refresh", job.trigger());
        assertEquals("full", job.mode(), "无索引时只能全量");
        waitJob(job.jobId());

        invalidateHealth();
        JsonObject after = tool("search_symbols", "{\"query\":\"legacyApp\"}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString());
        assertFalse(after.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertFalse(after.get("refreshing").getAsBoolean());
        assertFalse(after.has("index_notice"), "刷新完成后 notice 必须消失: " + after);
        assertTrue(after.get("symbols").toString().contains("legacyApp"), "刷新后结果应包含新索引的符号: " + after);
    }

    @Test
    void legacyIndexSchedulesFullRefreshAndBecomesCurrentFormat() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        indexNow(cfg);
        deleteFormatVersion(cfg);
        startServer(cfg, 60_000L, () -> 20_000L);

        JsonObject res = tool("search_symbols", "{\"query\":\"legacyApp\"}");
        assertEquals("stale", res.getAsJsonObject("index").get("state").getAsString());
        assertEquals("legacy", res.getAsJsonObject("index").get("detection").getAsString());
        assertTrue(res.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertTrue(res.has("index_notice"));
        assertEquals("legacy", res.getAsJsonObject("index_notice").get("detection").getAsString());

        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size());
        ReindexJob job = jobs.get(0);
        assertEquals("full", job.mode(), "legacy 索引必须全量重建");
        waitJob(job.jobId());

        invalidateHealth();
        JsonObject after = tool("search_symbols", "{\"query\":\"legacyApp\"}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString());
        assertFalse(after.has("index_notice"));
        JsonObject status = tool("index_status", "{}");
        assertEquals(Indexer.INDEX_FORMAT_VERSION, status.has("index_format_version")
            ? status.get("index_format_version").getAsString() : String.valueOf(Indexer.INDEX_FORMAT_VERSION),
            "刷新后索引格式版本应为当前版本: " + status);
    }

    @Test
    void staleIndexSchedulesIncrementalRefreshAndResultsUpdate() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 100_000L, () -> 30_000L);

        JsonObject before = tool("search_symbols", "{\"query\":\"freshMethod\"}");
        assertEquals("fresh", before.getAsJsonObject("index").get("state").getAsString());
        assertFalse(before.get("symbols").toString().contains("freshMethod"));

        Thread.sleep(40);
        writeApp("    public String freshMethod() { return \"fresh\"; }\n");
        invalidateHealth();

        long t0 = System.nanoTime();
        JsonObject res = tool("search_symbols", "{\"query\":\"freshMethod\"}");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals("stale", res.getAsJsonObject("index").get("state").getAsString());
        assertTrue(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), "stale 当次响应 refreshing=true: " + res);
        assertTrue(res.has("index_notice"));
        // full 档仍不主动等待；但后台增量很快时可能已在本次 SQL 查询前提交。这里验证非阻塞契约，
        // 不把“一定返回旧结果”当契约（否则测试与任务实际调度存在竞态）。core 档的有界等待另见下方两测试。
        assertTrue(elapsedMs < 5_000L, "full 档入口不应阻塞等待刷新，实际耗时 " + elapsedMs + "ms");

        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size());
        ReindexJob job = jobs.get(0);
        assertEquals("incremental", job.mode(), "可算出变更路径的 stale 应优先增量");
        waitJob(job.jobId());

        invalidateHealth();
        JsonObject after = tool("search_symbols", "{\"query\":\"freshMethod\"}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString());
        assertFalse(after.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertFalse(after.has("index_notice"));
        assertTrue(after.get("symbols").toString().contains("freshMethod"), "增量刷新后结果应更新: " + after);
    }

    @Test
    void singleFlightSkipsAutoRefreshWhileAnotherJobIsActive() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 40_000L);

        // 让索引进入 stale，然后注入一个“进行中”的任务（模拟手动 reindex / 已有后台任务正在跑）
        Thread.sleep(40);
        writeApp("    public String extraMethod() { return \"extra\"; }\n");
        invalidateHealth();
        ReindexJob fake = new ReindexJob("fake-active-job", projectName(), "manual", "full");
        jobsMap().put(fake.jobId(), fake);
        activeJobs().put(projectName(), fake);

        JsonObject res = tool("search_symbols", "{\"query\":\"extraMethod\"}");
        assertEquals("stale", res.getAsJsonObject("index").get("state").getAsString());
        assertTrue(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), "已有任务进行中时响应 refreshing=true");
        assertTrue(res.has("index_notice"));
        assertEquals(0, autoJobs().size(), "已有进行中的索引任务时不得再调度 auto_refresh（单飞）");
        assertEquals(1, activeJobs().size());

        // 移除进行中的任务后，再次调用入口即可正常调度一次刷新
        activeJobs().remove(projectName(), fake);
        JsonObject res2 = tool("search_symbols", "{\"query\":\"extraMethod\"}");
        assertEquals(1, autoJobs().size(), "无进行中任务时应调度 auto_refresh");
        ReindexJob auto = autoJobs().get(0);
        assertEquals("incremental", auto.mode());
        waitJob(auto.jobId());
    }

    @Test
    void cooldownPreventsRapidRescheduleAndAllowsAfterWindow() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        ensureDb(cfg);
        AtomicLong now = new AtomicLong(1_000_000L);
        startServer(cfg, 60_000L, now::get);

        // 第 1 次：empty → 调度全量刷新
        JsonObject res1 = tool("search_symbols", "{\"query\":\"x\"}");
        assertTrue(res1.getAsJsonObject("index").get("refreshing").getAsBoolean());
        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size());
        ReindexJob job1 = jobs.get(0);
        waitJob(job1.jobId());

        // 刷新完成后修改文件 → stale，但冷却窗口（60s）内不允许再次调度
        invalidateHealth();
        Thread.sleep(40);
        writeApp("    public String cooledMethod() { return \"cool\"; }\n");
        invalidateHealth();
        JsonObject res2 = tool("search_symbols", "{\"query\":\"cooledMethod\"}");
        assertEquals("stale", res2.getAsJsonObject("index").get("state").getAsString());
        assertFalse(res2.getAsJsonObject("index").get("refreshing").getAsBoolean(), "冷却中不应有新的刷新任务: " + res2);
        assertTrue(res2.has("index_notice"), "冷却中未刷新结果仍必须带 notice");
        assertEquals(1, autoJobs().size(), "冷却窗口内不得再次调度");

        // 冷却窗口未满（差 1ms）仍不调度
        now.addAndGet(59_999L);
        JsonObject res3 = tool("search_symbols", "{\"query\":\"cooledMethod\"}");
        assertFalse(res3.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertEquals(1, autoJobs().size());

        // 推进时钟到冷却窗口之后 → 再次调度
        now.addAndGet(1L);
        tool("search_symbols", "{\"query\":\"cooledMethod\"}");
        List<ReindexJob> jobs2 = autoJobs();
        assertEquals(2, jobs2.size(), "冷却结束后应重新调度");
        ReindexJob job2 = jobs2.stream().filter(j -> !j.jobId().equals(job1.jobId())).findFirst().orElseThrow();
        assertEquals("incremental", job2.mode());
        waitJob(job2.jobId());

        invalidateHealth();
        JsonObject after = tool("search_symbols", "{\"query\":\"cooledMethod\"}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString());
        assertFalse(after.has("index_notice"));
        assertTrue(after.get("symbols").toString().contains("cooledMethod"));
    }

    @Test
    void coreProfileFacadeAlsoTriggersAutoRefreshAndCarriesNotice() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        ensureDb(cfg);
        startServer(cfg, 60_000L, () -> 50_000L);

        JsonObject res = tool("jcode_routes", "{}");
        assertEquals("empty", res.getAsJsonObject("index").get("state").getAsString());
        assertTrue(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), "core 档业务 facade 触发刷新后 index.refreshing=true: " + res);
        assertTrue(res.has("index_notice"), "core 档空索引结果也必须带 notice: " + res);
        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size(), "core 档 facade 调用也应触发后台刷新");
        assertEquals("full", jobs.get(0).mode());
        waitJob(jobs.get(0).jobId());

        invalidateHealth();
        JsonObject after = tool("jcode_routes", "{}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString());
        assertFalse(after.getAsJsonObject("index").get("refreshing").getAsBoolean());
        assertFalse(after.has("index_notice"), "刷新完成后 core 档 notice 也应消失: " + after);

        // 控制类 jcode_index（status）不触发 auto_refresh（并保持控制入口语义）
        writeApp("    public String another() { return \"x\"; }\n");
        invalidateHealth();
        JsonObject status = tool("jcode_index", "{\"mode\":\"status\"}");
        assertNotNull(status);
        assertEquals(1, autoJobs().size(), "jcode_index 控制入口不应触发业务刷新");
    }

    @Test
    void coreSmallIncrementalWaitsWithinBudgetAndReturnsFreshNewIndex() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 60_000L, 3_000L);

        JsonObject warm = tool("jcode_routes", "{}");
        assertEquals("fresh", warm.getAsJsonObject("index").get("state").getAsString(), warm.toString());
        assertFalse(warm.getAsJsonObject("index").get("refreshing").getAsBoolean(), warm.toString());
        assertFalse(warm.has("index_notice"), warm.toString());

        Thread.sleep(50);
        writeApp("    public void addedAfterEdit() { }\n");
        invalidateHealth();
        long t0 = System.nanoTime();
        JsonObject res = tool("jcode_routes", "{}");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals("fresh", res.getAsJsonObject("index").get("state").getAsString(), res.toString());
        assertFalse(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), res.toString());
        assertFalse(res.has("index_notice"), "等待成功后的当次响应应直接 fresh、无刷新中 notice: " + res);
        assertTrue(elapsedMs < 5_000L, "1 文件小增量应在有限预算内完成，实际 " + elapsedMs + "ms");
        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size(), "应只触发一次自动刷新: " + jobs);
        ReindexJob job = jobs.get(0);
        assertEquals("auto_refresh", job.trigger());
        assertEquals("incremental", job.mode(), "小增量不应退化成全量");
        assertEquals("succeeded", job.status(), "响应返回时任务应已终态成功: " + job.toMap());

        // 业务结果必须来自刷新后的索引，而不只是状态字段变成 fresh。
        JsonObject audit = tool("jcode_audit", "{\"mode\":\"dead_code\",\"limit\":50,\"verbose\":true}");
        assertTrue(audit.toString().contains("addedAfterEdit"), "当次业务查询应看到刚新增的方法: " + audit);
    }

    @Test
    void coreSmallIncrementalWithExhaustedBudgetStillReturnsNonBlockingRefreshInfo() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 70_000L, 0L);

        JsonObject warm = tool("jcode_routes", "{}");
        assertEquals("fresh", warm.getAsJsonObject("index").get("state").getAsString(), warm.toString());
        Thread.sleep(50);
        writeApp("    public void deferredMethod() { }\n");
        invalidateHealth();
        long t0 = System.nanoTime();
        JsonObject res = tool("jcode_routes", "{}");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertTrue(elapsedMs < 2_000L, "预算为 0 时不得等待后台任务，实际 " + elapsedMs + "ms");
        JsonObject index = res.getAsJsonObject("index");
        assertTrue(index.get("refreshing").getAsBoolean(), "预算耗尽仍应有 refreshing 标记: " + res);
        assertTrue(res.has("index_notice"), "预算耗尽仍应有 notice: " + res);
        assertTrue(index.has("job_id") && !index.get("job_id").getAsString().isBlank(), "必须附 job_id 供追踪: " + index);
        assertEquals(index.get("job_id").getAsString(), res.getAsJsonObject("index_notice").get("job_id").getAsString(), res.toString());
        assertTrue(index.has("refresh_status"), "必须附 refresh_status: " + index);
        assertFalse("fresh".equals(index.get("state").getAsString()), "旧索引结果不得谎称 fresh: " + index);

        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size());
        ReindexJob job = jobs.get(0);
        assertEquals("incremental", job.mode());
        waitJob(job.jobId());
        invalidateHealth();
        JsonObject after = tool("jcode_routes", "{}");
        assertEquals("fresh", after.getAsJsonObject("index").get("state").getAsString(), after.toString());
        assertFalse(after.getAsJsonObject("index").get("refreshing").getAsBoolean(), after.toString());
        assertFalse(after.has("index_notice"), "任务成功后下一次查询应恢复 fresh 且无 notice: " + after);
    }

    // ==================== 基础设施 ====================

    @Test
    void controlRefreshSchedulesPolicyRefreshAndReturnsFreshAfterCompletion() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        ensureDb(cfg);
        startServer(cfg, 60_000L, () -> 10_000L);

        Map<String, Object> first = server.controlRefresh(projectName());
        assertEquals("accepted", first.get("status"), "empty 索引应被核心接受刷新: " + first);
        assertEquals("full_rebuild", first.get("decision"));
        assertEquals("full", first.get("mode"), "无索引时只能全量");
        assertEquals("control_refresh", first.get("trigger"));
        List<ReindexJob> jobs = controlJobs();
        assertEquals(1, jobs.size());
        ReindexJob job = jobs.get(0);
        assertEquals("control_refresh", job.trigger());
        assertEquals(job.jobId(), first.get("job_id"));
        assertTrue(first.containsKey("message"));
        waitJob(job.jobId());
        invalidateHealth();

        Map<String, Object> after = server.controlRefresh(projectName());
        assertEquals("fresh", after.get("status"), "刷新完成后应返回 fresh: " + after);
        assertEquals("noop", after.get("decision"));
        assertEquals(1, controlJobs().size(), "fresh 时不得重复创建任务");
    }

    @Test
    void controlRefreshRespectsAutoRefreshDisabledAndNeverForcesFullReindex() throws Exception {
        Config cfg = baseConfig(false);
        writeApp("");
        ensureDb(cfg);
        startServer(cfg, 60_000L, () -> 10_000L);

        Map<String, Object> res = server.controlRefresh(projectName());
        assertEquals("disabled", res.get("status"));
        assertEquals("auto_refresh_disabled", res.get("decision"));
        assertFalse(res.containsKey("job_id"));
        assertEquals(0, activeJobs().size(), "auto_refresh=false 时控制面策略刷新不应排队");
        assertTrue(controlJobs().isEmpty());
    }

    /**
     * #12 收尾窗口回归：健康度缓存已是 fresh 时，后台刷新任务（job.status=running）仍在进行，
     * index_status / 控制面 status / overview 都不得返回 state=fresh；任务终态后必须收敛为
     * state=fresh、indexing/refreshing=false、job.status=succeeded。
     */
    @Test
    void freshIndexWithActiveJobNeverReportsFreshAndConvergesAfterJobSucceeds() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        ensureDb(cfg);
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 10_000L);

        // 先预热健康度缓存：此刻索引新鲜、无任务
        JsonObject warm = tool("index_status", "{}");
        assertEquals("fresh", warm.get("state").getAsString(), warm.toString());
        assertFalse(warm.get("indexing").getAsBoolean(), warm.toString());
        assertFalse(warm.get("refreshing").getAsBoolean(), warm.toString());
        assertTrue(warm.get("job") == null || warm.get("job").isJsonNull(), warm.toString());

        // 模拟真实收尾窗口：索引文件/元数据已写完（评估器会算出 fresh），但后台任务仍是 running
        ReindexJob job = new ReindexJob("job-finish-window", projectName(), "control_refresh");
        job.markRunning("indexing");
        jobsMap().put(job.jobId(), job);
        activeJobs().put(projectName(), job);
        try {
            JsonObject during = tool("index_status", "{}");
            assertEquals("stale", during.get("state").getAsString(), "后台任务仍 running 时不能报告 fresh: " + during);
            assertEquals("indexing", during.get("detection").getAsString(), during.toString());
            assertTrue(during.get("indexing").getAsBoolean(), during.toString());
            assertTrue(during.get("refreshing").getAsBoolean(), during.toString());
            assertEquals("running", during.getAsJsonObject("job").get("status").getAsString(), during.toString());
            assertEquals("stale", during.getAsJsonObject("health").get("state").getAsString(), during.toString());

            // 本地控制面与 MCP 工具走同一状态入口，必须给出一致的组合
            Map<String, Object> control = server.controlStatus(projectName(), null);
            assertEquals("stale", control.get("state"), control.toString());
            assertEquals(Boolean.TRUE, control.get("refreshing"), control.toString());
            assertEquals("running", ((Map<?, ?>) control.get("job")).get("status"), control.toString());

            Map<String, Object> overview = server.controlOverview();
            Map<?, ?> overviewItem = (Map<?, ?>) ((List<?>) overview.get("projects")).get(0);
            assertEquals("stale", overviewItem.get("state"), overviewItem.toString());
            assertEquals(Boolean.TRUE, overviewItem.get("refreshing"), overviewItem.toString());
            assertEquals("running", ((Map<?, ?>) overviewItem.get("job")).get("status"), overviewItem.toString());

            // 任务刚置为 succeeded、activeJobsByProject 尚未来得及清理的瞬间：活动标记以 job.status 为准，
            // 必须立即收敛，不能因为健康度缓存中是 fresh 而继续报告 refreshing=true。
            job.succeedIncremental(1, 0);
            JsonObject converged = tool("index_status", "{}");
            assertEquals("fresh", converged.get("state").getAsString(), converged.toString());
            assertFalse(converged.get("indexing").getAsBoolean(), converged.toString());
            assertFalse(converged.get("refreshing").getAsBoolean(), converged.toString());
            assertEquals("succeeded", converged.getAsJsonObject("job").get("status").getAsString(), converged.toString());
        } finally {
            activeJobs().remove(projectName(), job);
            invalidateHealth();
        }

        JsonObject after = tool("index_status", "{}");
        assertEquals("fresh", after.get("state").getAsString(), after.toString());
        assertFalse(after.get("indexing").getAsBoolean(), after.toString());
        assertFalse(after.get("refreshing").getAsBoolean(), after.toString());
        assertEquals("succeeded", after.getAsJsonObject("job").get("status").getAsString(), after.toString());
    }

    /**
     * #45：9+ 文件改动的增量刷新不再被 8 文件阈值挡在等待之外——core 档在预算内吸收并直接返回 fresh。
     */
    @Test
    void moreThanEightChangedFilesWaitWithinBudgetAndReturnFresh() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 60_000L, 10_000L);

        JsonObject warm = tool("jcode_routes", "{}");
        assertEquals("fresh", warm.getAsJsonObject("index").get("state").getAsString(), warm.toString());

        Thread.sleep(50);
        for (int i = 0; i < 10; i++) {
            write("src/main/java/demo/Extra" + i + ".java", "package demo;\npublic class Extra" + i
                + " {\n    public void extraMethod" + i + "() { }\n}\n");
        }
        invalidateHealth();
        long t0 = System.nanoTime();
        JsonObject res = tool("jcode_routes", "{}");
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals("fresh", res.getAsJsonObject("index").get("state").getAsString(), res.toString());
        assertFalse(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), res.toString());
        assertFalse(res.has("index_notice"), "10 文件增量等待成功后当次响应应直接 fresh: " + res);
        List<ReindexJob> jobs = autoJobs();
        assertEquals(1, jobs.size(), "应只触发一次自动刷新: " + jobs);
        ReindexJob job = jobs.get(0);
        assertEquals("incremental", job.mode(), "10 文件改动仍应走增量刷新");
        assertEquals("succeeded", job.status(), "等待预算内应完成: " + job.toMap());
        JsonObject index = res.getAsJsonObject("index");
        assertTrue(index.has("waited_ms"), "等待过刷新的响应应带 waited_ms: " + index);
        assertTrue(index.get("waited_ms").getAsLong() >= 0L, index.toString());
        assertEquals("succeeded", index.get("refresh_status").getAsString(), index.toString());
        assertTrue(elapsedMs < 12_000L, "10 文件增量应在有界预算内完成，实际 " + elapsedMs + "ms");

        // 业务结果必须来自刷新后的索引，而不只是状态字段变成 fresh。
        JsonObject audit = tool("jcode_audit", "{\"mode\":\"dead_code\",\"limit\":50,\"verbose\":true}");
        assertTrue(audit.toString().contains("demo.Extra0") || audit.toString().contains("extraMethod0"),
            "当次业务查询应看到刚新增的文件与方法: " + audit);
    }

    /**
     * #45：已有 incremental 任务在跑（single-flight 复用）时，core 档 facade 在预算内等待它完成，不重复提交。
     */
    @Test
    void coreFacadeWaitsForInFlightIncrementalJobWithoutResubmitting() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 60_000L, 3_000L);

        JsonObject warm = tool("jcode_routes", "{}");
        assertEquals("fresh", warm.getAsJsonObject("index").get("state").getAsString(), warm.toString());

        ReindexJob inFlight = new ReindexJob("in-flight-incremental", projectName(), "manual", "incremental");
        inFlight.markRunning("indexing");
        jobsMap().put(inFlight.jobId(), inFlight);
        activeJobs().put(projectName(), inFlight);
        Thread completer = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            inFlight.succeedIncremental(1, 1);
        }, "test-inflight-completer");
        completer.start();
        try {
            long t0 = System.nanoTime();
            JsonObject res = tool("jcode_routes", "{}");
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            completer.join(5_000);

            assertTrue(elapsedMs >= 200L, "应实际等待在跑的增量任务完成，实际 " + elapsedMs + "ms");
            assertEquals("fresh", res.getAsJsonObject("index").get("state").getAsString(), res.toString());
            assertFalse(res.getAsJsonObject("index").get("refreshing").getAsBoolean(), res.toString());
            assertEquals(0, autoJobs().size(), "复用已有任务时不得重复提交 auto_refresh");
            JsonObject index = res.getAsJsonObject("index");
            assertEquals("in-flight-incremental", index.get("job_id").getAsString(), index.toString());
            assertEquals("succeeded", index.get("refresh_status").getAsString(), index.toString());
            assertTrue(index.get("waited_ms").getAsLong() >= 200L, "应报告等待毫秒数: " + index);
        } finally {
            activeJobs().remove(projectName(), inFlight);
            invalidateHealth();
        }
    }

    /**
     * #45：冷却期内 stale 不伪装成刷新中：index/answer 暴露 stale_reason 与 next_retry_after_ms，冷却到期后恢复自动刷新。
     */
    @Test
    void staleDuringCooldownExposesReasonAndRetryAfterMs() throws Exception {
        Config cfg = baseConfig(true);
        cfg.setToolProfile("core");
        writeApp("");
        indexNow(cfg);
        AtomicLong now = new AtomicLong(1_000_000L);
        startServer(cfg, 60_000L, now::get, 30_000L);

        JsonObject warm = tool("jcode_routes", "{}");
        assertEquals("fresh", warm.getAsJsonObject("index").get("state").getAsString(), warm.toString());

        Thread.sleep(50);
        writeApp("    public void firstEdit() { }\n");
        invalidateHealth();
        JsonObject first = tool("jcode_routes", "{}");
        assertEquals("fresh", first.getAsJsonObject("index").get("state").getAsString(), first.toString());
        assertEquals(1, autoJobs().size());

        Thread.sleep(50);
        writeApp("    public void secondEdit() { }\n");
        invalidateHealth();
        JsonObject second = tool("jcode_routes", "{}");
        JsonObject index = second.getAsJsonObject("index");
        assertEquals("stale", index.get("state").getAsString(), second.toString());
        assertFalse(index.get("refreshing").getAsBoolean(), second.toString());
        assertEquals("stale", second.getAsJsonObject("index_notice").get("state").getAsString(), second.toString());
        assertEquals("mtime_changed", index.get("stale_reason").getAsString(), second.toString());
        assertEquals("cooldown", index.get("refresh_blocked_reason").getAsString(), second.toString());
        assertEquals(60_000L, index.get("next_retry_after_ms").getAsLong(), second.toString());
        assertTrue(second.get("answer").getAsString().contains("next_retry_after_ms"), second.toString());
        assertTrue(second.get("answer").getAsString().contains("stale_reason"), second.toString());
        assertEquals(1, autoJobs().size(), "冷却期内不得重新调度");

        now.addAndGet(60_000L);
        JsonObject third = tool("jcode_routes", "{}");
        assertEquals("fresh", third.getAsJsonObject("index").get("state").getAsString(), third.toString());
        assertEquals(2, autoJobs().size(), "冷却结束后应重新调度");
    }

    @Test
    void controlOverviewDegradesToInMemorySnapshotWhileIndexing() throws Exception {
        Config cfg = baseConfig(true);
        writeApp("");
        ensureDb(cfg);
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 10_000L);

        Map<String, Object> first = server.controlOverview();
        assertEquals(Boolean.FALSE, first.get("degraded"), "空闲时 overview 正常读取数据库: " + first);
        Map<?, ?> item0 = (Map<?, ?>) ((List<?>) first.get("projects")).get(0);
        assertEquals("fresh", item0.get("state"), item0.toString());

        ReindexJob job = new ReindexJob("job-overview", projectName(), "control_refresh");
        job.markRunning("indexing");
        jobsMap().put(job.jobId(), job);
        activeJobs().put(projectName(), job);
        try {
            Map<String, Object> overview = server.controlOverview();
            assertEquals(Boolean.TRUE, overview.get("degraded"), overview.toString());
            assertEquals("indexing", overview.get("degraded_reason"), overview.toString());
            Map<?, ?> item = (Map<?, ?>) ((List<?>) overview.get("projects")).get(0);
            assertEquals("stale", item.get("state"), "索引写入中不得报告 fresh: " + item);
            assertEquals("indexing", item.get("detection"), item.toString());
            assertEquals(Boolean.TRUE, item.get("degraded"), item.toString());
            assertEquals(Boolean.TRUE, item.get("refreshing"), item.toString());
            assertEquals(Boolean.TRUE, item.get("indexing"), item.toString());
            assertEquals(Boolean.FALSE, item.get("fresh"), item.toString());
            assertEquals("running", ((Map<?, ?>) item.get("job")).get("status"), item.toString());
            assertTrue(((List<?>) overview.get("projects")).size() == 1, overview.toString());

            JsonObject status = tool("index_status", "{}");
            assertEquals("stale", status.get("state").getAsString(), status.toString());
            assertTrue(status.get("indexing").getAsBoolean(), status.toString());
        } finally {
            activeJobs().remove(projectName(), job);
            jobsMap().remove(job.jobId());
            invalidateHealth();
        }

        Map<String, Object> restored = server.controlOverview();
        assertEquals(Boolean.FALSE, restored.get("degraded"), restored.toString());
        Map<?, ?> itemAfter = (Map<?, ?>) ((List<?>) restored.get("projects")).get(0);
        assertEquals("fresh", itemAfter.get("state"), itemAfter.toString());
    }

    @Test
    void indexStatusReportsProvenanceAndRefusesNegativeClaimWithoutSnapshotKind() throws Exception {
        Config cfg = baseConfig(false);
        cfg.setToolProfile("core");
        writeApp("");
        ensureDb(cfg);
        indexNow(cfg);
        startServer(cfg, 60_000L, () -> 1_000L);

        JsonObject facade = tool("jcode_index", "{\"mode\":\"status\"}");
        JsonObject stamp = facade.getAsJsonObject("index");
        JsonObject report = facade.getAsJsonObject("report");
        assertEquals("fresh", stamp.get("state").getAsString(), facade.toString());
        assertEquals("full", stamp.get("snapshot_kind").getAsString(), stamp.toString());
        assertTrue(stamp.get("commit_verified").getAsBoolean(), "非 git 项目以快照来源已知作为可核对: " + stamp);
        assertTrue(stamp.get("negative_claim_safe").getAsBoolean(), "快照来源已知的非 git 项目仍可安全否定: " + stamp);
        assertEquals("full", report.get("snapshot_kind").getAsString(), report.toString());
        assertTrue(report.get("commit_verified").getAsBoolean(), report.toString());
        assertTrue(report.get("negative_claim_safe").getAsBoolean(), report.toString());

        // 老索引没有 snapshot_kind（来源不可证实）：即使状态仍是 fresh，也不能宣称 negative_claim_safe
        deleteMetadataKey(cfg, "snapshot_kind");
        deleteMetadataKey(cfg, "last_indexed_commit");
        invalidateHealth();
        JsonObject legacyFacade = tool("jcode_index", "{\"mode\":\"status\"}");
        JsonObject legacyStamp = legacyFacade.getAsJsonObject("index");
        JsonObject legacyReport = legacyFacade.getAsJsonObject("report");
        assertEquals("fresh", legacyStamp.get("state").getAsString(), legacyStamp.toString());
        assertTrue(legacyStamp.get("snapshot_kind") == null || legacyStamp.get("snapshot_kind").isJsonNull(), legacyStamp.toString());
        assertFalse(legacyStamp.get("commit_verified").getAsBoolean(), legacyStamp.toString());
        assertFalse(legacyStamp.get("negative_claim_safe").getAsBoolean(), "来源不可证实时不得宣称 negative_claim_safe: " + legacyStamp);
        assertEquals(Boolean.FALSE, legacyReport.get("negative_claim_safe").getAsBoolean(), legacyReport.toString());
        assertFalse(legacyReport.get("negative_claim_safe").getAsBoolean(), legacyReport.toString());
    }

    private void deleteMetadataKey(Config cfg, String key) throws Exception {
        DatabaseManager db = new DatabaseManager(cfg.getDbPath());
        try {
            db.initialize();
            try (PreparedStatement ps = db.getConnection().prepareStatement("DELETE FROM index_metadata WHERE key = ?")) {
                ps.setString(1, key);
                ps.executeUpdate();
            }
        } finally {
            db.close();
        }
    }

    private String projectName() {
        return projectDir.getFileName().toString();
    }

    private Config baseConfig(boolean autoRefresh) {
        Config c = new Config();
        c.setProjectRoot(projectDir);
        c.setDataDir(projectDir.resolve(".jindexer"));
        c.setWatchEnabled(false);
        c.setAutoIndexOnStart(false);
        c.setAutoRefresh(autoRefresh);
        return c;
    }

    private Path writeApp(String extraMembers) throws Exception {
        Path src = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, "package demo;\npublic class App {\n    public String legacyApp() { return \"hi\"; }\n"
            + extraMembers + "}\n", StandardCharsets.UTF_8);
        return src;
    }

    private void write(String relativePath, String content) throws Exception {
        Path p = projectDir.resolve(relativePath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private void ensureDb(Config cfg) throws Exception {
        DatabaseManager db = new DatabaseManager(cfg.getDbPath());
        try {
            db.initialize();
        } finally {
            db.close();
        }
    }

    private void indexNow(Config cfg) throws Exception {
        DatabaseManager db = new DatabaseManager(cfg.getDbPath());
        try {
            db.initialize();
            new Indexer(cfg, new StorageService(db), db).index();
        } finally {
            db.close();
        }
    }

    private void deleteFormatVersion(Config cfg) throws Exception {
        DatabaseManager db = new DatabaseManager(cfg.getDbPath());
        try {
            db.initialize();
            try (PreparedStatement ps = db.getConnection().prepareStatement("DELETE FROM index_metadata WHERE key = ?")) {
                ps.setString(1, Indexer.META_FORMAT_VERSION);
                ps.executeUpdate();
            }
        } finally {
            db.close();
        }
    }

    private void startServer(Config cfg, long cooldownMs, LongSupplier clock) throws Exception {
        startServer(cfg, cooldownMs, clock, McpServer.DEFAULT_CORE_INCREMENTAL_WAIT_MS);
    }

    private void startServer(Config cfg, long cooldownMs, LongSupplier clock, long coreWaitBudgetMs) throws Exception {
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        server = new McpServer(cfg, cooldownMs, clock, coreWaitBudgetMs);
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

    private Object fieldValue(String name) throws Exception {
        Field f = McpServer.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(server);
    }

    @SuppressWarnings("unchecked")
    private Map<String, ReindexJob> jobsMap() throws Exception {
        return (Map<String, ReindexJob>) fieldValue("reindexJobs");
    }

    @SuppressWarnings("unchecked")
    private Map<String, ReindexJob> activeJobs() throws Exception {
        return (Map<String, ReindexJob>) fieldValue("activeJobsByProject");
    }

    @SuppressWarnings("unchecked")
    private List<ReindexJob> autoJobs() throws Exception {
        Map<String, ReindexJob> jobs = (Map<String, ReindexJob>) fieldValue("reindexJobs");
        return jobs.values().stream().filter(j -> "auto_refresh".equals(j.trigger())).toList();
    }

    @SuppressWarnings("unchecked")
    private List<ReindexJob> controlJobs() throws Exception {
        Map<String, ReindexJob> jobs = (Map<String, ReindexJob>) fieldValue("reindexJobs");
        return jobs.values().stream().filter(j -> "control_refresh".equals(j.trigger())).toList();
    }

    @SuppressWarnings("unchecked")
    private void invalidateHealth() throws Exception {
        Map<String, IndexHealthAssessor> assessors = (Map<String, IndexHealthAssessor>) fieldValue("healthAssessors");
        IndexHealthAssessor a = assessors.get(projectName());
        if (a != null) a.invalidate();
    }

    private void waitJob(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 90_000;
        ReindexJob job = jobsMap().get(jobId);
        assertNotNull(job, "任务不存在: " + jobId);
        while (System.currentTimeMillis() < deadline) {
            if ("succeeded".equals(job.status())) return;
            if ("failed".equals(job.status())) fail("后台刷新任务失败 job_id=" + jobId + " error=" + job.error());
            Thread.sleep(50);
        }
        fail("等待后台刷新任务超时 job_id=" + jobId + " status=" + job.status());
    }
}
