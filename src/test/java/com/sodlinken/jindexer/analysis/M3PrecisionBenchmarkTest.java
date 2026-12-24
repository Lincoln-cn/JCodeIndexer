package com.sodlinken.jindexer.analysis;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.audit.AuditCliService;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.mcp.McpServer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M3（3.2.0）精度基准的 JUnit 入口：在仓库内固定的 scripts/benchmark/fixture 上，
 * 通过真实的 Indexer + StorageService + AuditCliService 服务层运行，并对照
 * scripts/benchmark/ground-truth.json 校验 high 精确率/召回代理、框架归类、读写不对称
 * 与配置审计的期望集合。与 scripts/benchmark/run-benchmark.ps1 使用同一份样本与真值，
 * 因此本地离线即可复现基准数字（无需子进程与打包）。
 */
class M3PrecisionBenchmarkTest {

    private static final Path FIXTURE = Path.of("scripts", "benchmark", "fixture").toAbsolutePath().normalize();
    private static final Path GROUND_TRUTH = Path.of("scripts", "benchmark", "ground-truth.json").toAbsolutePath().normalize();

    @TempDir
    Path workDir;

    // ==================== 基准：audit CLI 服务层 ====================

    @Test
    void precisionBenchmarkMatchesGroundTruth() throws Exception {
        assertTrue(Files.isDirectory(FIXTURE), "样本目录不存在: " + FIXTURE);
        assertTrue(Files.isRegularFile(GROUND_TRUTH), "真值文件不存在: " + GROUND_TRUTH);
        JsonObject truth = JsonParser.parseString(Files.readString(GROUND_TRUTH, StandardCharsets.UTF_8)).getAsJsonObject();

        Path project = workDir.resolve("project");
        copyFixture(project);
        Config config = newConfig(project);
        indexNow(config);

        Path outDir = workDir.resolve("out");
        AuditCliService.Request req = AuditCliService.parseArgs(new String[]{
            "all", "--project-root", project.toString(), "--data-dir", config.getDataDir().toString(),
            "--format", "json", "--out", outDir.toString()});
        AuditCliService.Result result = AuditCliService.run(req);
        assertTrue(result.ok(), "audit all 失败: " + result.message());
        JsonObject report = toJson(result.report());

        // 报告元信息与状态
        assertEquals(1, report.get("report_schema_version").getAsInt());
        JsonObject metadata = report.getAsJsonObject("metadata");
        JsonObject index = metadata.getAsJsonObject("index");
        assertEquals("fresh", index.get("state").getAsString(), index.toString());
        assertNotNull(Instant.parse(metadata.get("generated_at").getAsString()), metadata.toString());

        JsonArray findings = report.getAsJsonArray("findings");
        Map<String, List<JsonObject>> byType = new LinkedHashMap<>();
        for (JsonElement el : findings) {
            JsonObject f = el.getAsJsonObject();
            byType.computeIfAbsent(f.get("type").getAsString(), k -> new ArrayList<>()).add(f);
        }

        // ---------- 死代码 high：TP/FP/FN、precision、recall_proxy ----------
        JsonObject deadTruth = truth.getAsJsonObject("dead_code");
        Set<String> highExpected = stringSet(deadTruth.getAsJsonArray("high_expected"));
        Set<String> highEligibleTruth = stringSet(deadTruth.getAsJsonArray("high_eligible_truth"));

        Set<String> highActual = new TreeSet<>();
        Set<String> mediumActual = new TreeSet<>();
        for (JsonObject f : byType.getOrDefault("dead_code", List.of())) {
            String qn = f.get("qualified_name").getAsString();
            String confidence = f.get("confidence").getAsString();
            if ("high".equals(confidence)) highActual.add(qn);
            else mediumActual.add(qn);
        }
        Set<String> tp = new TreeSet<>(highActual);
        tp.retainAll(highEligibleTruth);
        Set<String> fp = new TreeSet<>(highActual);
        fp.removeAll(highEligibleTruth);
        Set<String> fn = new TreeSet<>(highEligibleTruth);
        fn.removeAll(highActual);

        assertEquals(highExpected, highActual, "high 候选应与人工真值一致: TP=" + tp + " FP=" + fp + " FN=" + fn);
        assertEquals(4, tp.size(), "TP");
        assertTrue(fp.isEmpty(), "high 不应有误报: " + fp);
        assertEquals(Set.of("bench.BenchDto.internalNote", "bench.BenchRecord.hiddenHelper"), fn,
            "FN 应是设计上保守排除的 Lombok 类方法与 record 私有方法");
        double precision = (double) tp.size() / (tp.size() + fp.size());
        double recallProxy = (double) tp.size() / highEligibleTruth.size();
        assertEquals(1.0000, precision, "precision = TP/(TP+FP)");
        assertEquals(0.6667, recallProxy, 0.0001, "recall_proxy = TP/(TP+FN)");

        assertEquals(stringSet(deadTruth.getAsJsonArray("public_surface_expected_medium")), mediumActual,
            "medium 候选应只包含 public/protected 真未用符号");

        // ---------- uncertain：reason 映射 ----------
        Map<String, String> uncertainExpected = stringMap(deadTruth.getAsJsonObject("uncertain_expected"));
        Map<String, String> uncertainActual = new TreeMap2();
        for (JsonObject f : byType.getOrDefault("dead_code_uncertain", List.of())) {
            uncertainActual.put(f.get("qualified_name").getAsString(), f.get("reason").getAsString());
        }
        assertEquals(uncertainExpected, uncertainActual, "uncertain 候选与 reason 映射");

        // ---------- framework_usage：归类映射 ----------
        Map<String, String> fwExpected = stringMap(truth.getAsJsonObject("framework_usage"));
        Map<String, String> fwActual = new TreeMap2();
        for (JsonObject f : byType.getOrDefault("framework_usage", List.of())) {
            fwActual.put(f.get("qualified_name").getAsString(), f.get("reason").getAsString());
        }
        assertEquals(fwExpected, fwActual, "framework_usage 归类映射（17 条）");
        assertEquals(17, fwExpected.size());

        // ---------- read_write_asymmetry：仅真半接线 ----------
        Set<String> asymActual = new TreeSet<>();
        for (JsonObject f : byType.getOrDefault("read_write_asymmetry", List.of())) {
            asymActual.add(f.get("qualified_name").getAsString());
        }
        assertEquals(stringSet(truth.getAsJsonArray("read_write_asymmetry_expected")), asymActual,
            "半接线候选应只剩真正只接线读取侧的组件");

        // ---------- 配置审计 ----------
        Set<String> unboundActual = new TreeSet<>();
        for (JsonObject f : byType.getOrDefault("config_unbound", List.of())) {
            unboundActual.add(f.getAsJsonObject("details").get("normalized_key").getAsString());
        }
        assertEquals(stringSet(truth.getAsJsonArray("config_unbound_expected")), unboundActual,
            "unbound 应只剩真实无绑定键（Map/嵌套 POJO 子键不应误报）");

        Set<String> unreadActual = new TreeSet<>();
        for (JsonObject f : byType.getOrDefault("config_bound_but_unread", List.of())) {
            JsonObject details = f.getAsJsonObject("details");
            unreadActual.add(details.get("owner_qualified_name").getAsString() + "#" + f.get("name").getAsString());
        }
        assertEquals(stringSet(truth.getAsJsonArray("config_bound_but_unread_expected")), unreadActual,
            "unread 应只剩真实未读字段（Lombok 生成的读取方法不应误报）");

        // ---------- 摘要计数 ----------
        JsonObject expectedSummary = truth.getAsJsonObject("expected_summary");
        JsonObject summary = report.getAsJsonObject("summary");
        assertEquals(expectedSummary.get("findings_total").getAsInt(), summary.get("findings_total").getAsInt(),
            summary.toString());
        JsonObject byTypeCounts = summary.getAsJsonObject("by_type");
        for (Map.Entry<String, JsonElement> e : expectedSummary.getAsJsonObject("by_type").entrySet()) {
            String type = e.getKey();
            int actual = byTypeCounts.has(type) ? byTypeCounts.get(type).getAsInt() : 0;
            assertEquals(e.getValue().getAsInt(), actual, "by_type." + type);
        }
        assertEquals(expectedSummary.get("dead_code_high_total").getAsInt(), highActual.size());
        assertEquals(expectedSummary.get("dead_code_medium_total").getAsInt(), mediumActual.size());
        assertEquals(expectedSummary.get("half_wired_components_total").getAsInt(),
            summary.getAsJsonObject("half_wired").get("components_total").getAsInt(), summary.toString());
        // 3.2.0：audit 报告开始单列 framework_usage 类型与摘要
        assertEquals(fwExpected.size(), summary.get("framework_usage_total").getAsInt(), summary.toString());

        // 每条 finding 都有 file:line 证据与核实命令
        for (JsonElement el : findings) {
            JsonObject f = el.getAsJsonObject();
            assertTrue(f.has("file") && f.has("line"), f.toString());
            assertFalse(f.getAsJsonArray("evidence").isEmpty(), "缺少证据: " + f);
            assertTrue(f.has("verify_commands"), f.toString());
        }
    }

    // ==================== 基准：MCP 服务层与报告同一口径 ====================

    @Test
    void mcpServiceLayerProducesSameCalibratedResultsOnFixture() throws Exception {
        Path project = workDir.resolve("project");
        copyFixture(project);
        Config config = newConfig(project);
        indexNow(config);

        try (DatabaseManager db = new DatabaseManager(config.getDbPath())) {
            db.initialize();
            StorageService storage = new StorageService(db);
            McpServer.DeadCodeAudit dead = McpServer.computeDeadCodeAudit(config, storage, "bench", false, false, true);
            assertEquals(8, dead.report().candidateCount(), "dead_code 候选总数 = high 4 + medium 4");
            assertEquals(4, dead.report().candidates().stream()
                .filter(d -> DeadCodeDetector.CONFIDENCE_HIGH.equals(d.confidence())).count());
            assertEquals(4, dead.report().candidates().stream()
                .filter(d -> DeadCodeDetector.CONFIDENCE_MEDIUM.equals(d.confidence())).count());
            assertEquals(5, dead.report().uncertain().size());
            assertEquals(17, dead.frameworkUsage().size(), "framework_usage 归类条数");
            assertEquals(1, dead.asymmetry().size(), "半接线只保留真半接线组件");
            assertEquals("HalfWired", dead.asymmetry().get(0).className());

            Map<String, String> fw = new LinkedHashMap<>();
            for (DeadCodeDetector.DeadCodeInfo d : dead.frameworkUsage()) fw.put(d.qualifiedName(), d.reason());
            assertEquals(stringMap(JsonParser.parseString(Files.readString(GROUND_TRUTH, StandardCharsets.UTF_8))
                .getAsJsonObject().getAsJsonObject("framework_usage")), fw);

            Map<String, Object> cfgAudit = McpServer.computeConfigTreeAudit(storage, "bench", Integer.MAX_VALUE);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> unbound = (List<Map<String, Object>>) cfgAudit.get("unbound_config_keys");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> unread = (List<Map<String, Object>>) cfgAudit.get("bound_but_unread_fields");
            assertEquals(Set.of("bench.unbound-key", "bench-typo.provider"), unbound.stream()
                .map(m -> String.valueOf(m.get("normalized_key"))).collect(java.util.stream.Collectors.toSet()), unbound.toString());
            assertEquals(2, unread.size(), unread.toString());
            assertEquals(Set.of("orphan", "token"), unread.stream().map(m -> String.valueOf(m.get("field_name")))
                .collect(java.util.stream.Collectors.toSet()));
            assertFalse(unread.stream().anyMatch(m -> "bench.LombokProps".equals(m.get("owner_qualified_name"))
                || String.valueOf(m.get("owner_qualified_name")).contains("LombokProps")), "Lombok 生成方法读取的字段不应报 unread: " + unread);
        }
    }

    // ==================== helpers ====================

    private static Config newConfig(Path project) {
        Config config = new Config();
        config.setProjectRoot(project);
        config.setDataDir(project.resolve(".jindexer"));
        config.setWatchEnabled(false);
        return config;
    }

    private static void indexNow(Config config) throws Exception {
        try (DatabaseManager db = new DatabaseManager(config.getDbPath())) {
            db.initialize();
            new Indexer(config, new StorageService(db), db).index();
        }
    }

    private static void copyFixture(Path target) throws IOException {
        Files.createDirectories(target);
        try (var walk = Files.walk(FIXTURE)) {
            for (Path p : walk.sorted().toList()) {
                Path rel = FIXTURE.relativize(p);
                Path dst = target.resolve(rel.toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dst);
                } else {
                    Files.createDirectories(dst.getParent());
                    Files.copy(p, dst, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static JsonObject toJson(Map<String, Object> map) {
        return JsonParser.parseString(new Gson().toJson(map)).getAsJsonObject();
    }

    private static Set<String> stringSet(JsonArray arr) {
        Set<String> out = new TreeSet<>();
        for (JsonElement e : arr) out.add(e.getAsString());
        return out;
    }

    private static Map<String, String> stringMap(JsonObject obj) {
        Map<String, String> out = new TreeMap2();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) out.put(e.getKey(), e.getValue().getAsString());
        return out;
    }

    /** 保持与相等断言无关的顺序：TreeMap 以稳定输出失败信息。 */
    private static final class TreeMap2 extends java.util.TreeMap<String, String> {
    }
}
