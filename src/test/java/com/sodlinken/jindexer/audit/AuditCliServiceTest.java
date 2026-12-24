package com.sodlinken.jindexer.audit;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.config.ConfigLoader;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * audit CLI 服务层测试：参数解析/校验、直接调用 run/execute、报告 schema 字段与写出文件、
 * 索引缺失/为空时的退出码 3，以及真实子进程下 CliMain audit 的参数错误(2)/索引不可用(3)/成功(0)。
 */
class AuditCliServiceTest {

    @TempDir
    Path projectDir;

    // ==================== 参数解析 ====================

    @Test
    void parseArgsDefaultsPerKind() throws Exception {
        Path root = projectDir.toAbsolutePath();
        AuditCliService.Request dead = AuditCliService.parseArgs(new String[]{"dead-code", "--project-root", root.toString()});
        assertEquals(AuditCliService.Kind.DEAD_CODE, dead.kind());
        assertEquals(AuditCliService.Format.JSON, dead.format(), "非 all 类型默认只生成 JSON");
        assertEquals(root.resolve(".jindexer"), dead.dataDir());
        assertEquals(root.resolve(".jindexer/reports"), dead.outDir());
        assertFalse(dead.includeFields());

        AuditCliService.Request all = AuditCliService.parseArgs(new String[]{"all", "--project-root", root.toString()});
        assertEquals(AuditCliService.Kind.ALL, all.kind());
        assertEquals(AuditCliService.Format.BOTH, all.format(), "all 默认同时生成 md 与 json");

        Path customOut = Files.createDirectories(projectDir.resolve("custom-out"));
        AuditCliService.Request cfg = AuditCliService.parseArgs(new String[]{
            "config", "--project-root", root.toString(), "--data-dir", projectDir.resolve("d").toString(),
            "--format", "md", "--out", customOut.toString()});
        assertEquals(AuditCliService.Format.MD, cfg.format());
        assertEquals(customOut, cfg.outDir());
        assertEquals(projectDir.resolve("d").toAbsolutePath().normalize(), cfg.dataDir());

        AuditCliService.Request hw = AuditCliService.parseArgs(new String[]{"half-wired", "--project-root", root.toString(), "--include-fields"});
        assertTrue(hw.includeFields());
    }

    @Test
    void parseArgsRejectsInvalidInputWithArgumentException() throws Exception {
        String root = projectDir.toAbsolutePath().toString();
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(null));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[0]));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"unknown", "--project-root", root}));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"--project-root", root}), "缺少审计类型");
        // 省略 --project-root 时默认使用当前目录（已存在，因此合法）
        assertEquals(Path.of("").toAbsolutePath().normalize(), AuditCliService.parseArgs(new String[]{"dead-code"}).projectRoot());
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"dead-code", "--project-root", root, "--format", "yaml"}));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"dead-code", "--project-root", root, "--bogus"}));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"dead-code", "--project-root"}));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"dead-code", "--project-root", projectDir.resolve("no-such-dir").toString()}));
        assertThrows(AuditCliService.ArgumentException.class, () -> AuditCliService.parseArgs(new String[]{"dead-code", "config", "--project-root", root}), "只能指定一个审计类型");
    }

    @Test
    void executeHelpPrintsUsageAndReturnsZero() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = AuditCliService.execute(new String[]{"--help"},
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code);
        String text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("audit <dead-code|config|half-wired|all>"), text);
        assertTrue(text.contains("--project-root"), text);
        assertTrue(text.contains("--format"), text);
        assertTrue(text.contains("退出码: 0 成功；2 参数错误；3 索引不可用"), text);
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void executeArgumentErrorReturnsTwoAndWritesStderr() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = AuditCliService.execute(new String[]{"dead-code", "--format", "xml"},
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(2, code);
        String errText = err.toString(StandardCharsets.UTF_8);
        assertTrue(errText.contains("[audit] 参数错误"), errText);
        assertTrue(errText.contains("--format"), errText);
        assertEquals("", out.toString(StandardCharsets.UTF_8), "参数错误时 stdout 不应有回执");
    }

    // ==================== 索引不可用 ====================

    @Test
    void missingIndexExitsThreeWithHintAndDoesNotCreateDatabase() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = AuditCliService.execute(new String[]{
                "dead-code", "--project-root", projectDir.toString(), "--format", "json"}, 
            new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(3, code, err.toString(StandardCharsets.UTF_8));
        assertFalse(Files.exists(projectDir.resolve(".jindexer/index.db")), "audit 不得创建索引库");
        String receipt = out.toString(StandardCharsets.UTF_8).trim();
        JsonObject json = JsonParser.parseString(receipt).getAsJsonObject();
        assertFalse(json.get("ok").getAsBoolean());
        assertEquals(3, json.get("exit_code").getAsInt());
        assertEquals("index_unavailable", json.get("error").getAsString());
        assertEquals(1, json.get("report_schema_version").getAsInt());
        String errText = err.toString(StandardCharsets.UTF_8);
        assertTrue(errText.contains("索引不可用"), errText);
        assertTrue(errText.contains("reindex") && errText.contains("initialize"), errText);
        assertTrue(errText.contains("不会自动触发索引"), errText);
    }

    @Test
    void emptyIndexExitsThree() throws Exception {
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
        } finally {
            db.close();
        }
        AuditCliService.Result result = AuditCliService.run(new AuditCliService.Request(
            AuditCliService.Kind.CONFIG, projectDir, projectDir.resolve(".jindexer"),
            AuditCliService.Format.JSON, projectDir.resolve("reports"), false));
        assertEquals(3, result.exitCode(), result.message());
        assertTrue(result.message().contains("索引为空") || result.message().contains("索引不可用"), result.message());
        assertTrue(result.files().isEmpty());
    }

    // ==================== 真实索引 + 报告结构 ====================

    @Test
    void deadCodeJsonReportHasStableSchemaAndWritesFile() throws Exception {
        writeProject();
        indexNow();

        AuditCliService.Request req = AuditCliService.parseArgs(new String[]{
            "dead-code", "--project-root", projectDir.toString(), "--data-dir", projectDir.resolve(".jindexer").toString(),
            "--format", "json"});
        AuditCliService.Result result = AuditCliService.run(req);
        assertTrue(result.ok(), result.message());
        assertEquals(0, result.exitCode());
        assertEquals(1, result.files().size(), "只指定 json 时只生成一个文件: " + result.files());
        Path jsonFile = result.files().get(0);
        assertEquals(req.outDir(), jsonFile.getParent(), "默认写到 <project>/.jindexer/reports");
        assertTrue(jsonFile.getFileName().toString().matches("\\d{8}-\\d{6}-\\d{3}-dead-code\\.json"), jsonFile.getFileName().toString());
        assertFalse(Files.exists(req.outDir().resolve(jsonFile.getFileName().toString().replace(".json", ".md"))), "未指定 md 不应生成 md");

        JsonObject report = JsonParser.parseString(Files.readString(jsonFile, StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(1, report.get("report_schema_version").getAsInt());
        assertEquals("dead-code", report.get("kind").getAsString());

        JsonObject metadata = report.getAsJsonObject("metadata");
        assertTrue(metadata.has("tool_version") && !metadata.get("tool_version").getAsString().isBlank());
        assertNotNull(Instant.parse(metadata.get("generated_at").getAsString()));
        assertEquals(projectDir.toAbsolutePath().normalize().toString().replace('\\', '/'), metadata.get("project_root").getAsString());
        JsonObject git = metadata.getAsJsonObject("git");
        assertTrue(git.has("commit") && git.has("dirty") && git.has("dirty_digest") && git.has("dirty_files"), git.toString());
        JsonObject index = metadata.getAsJsonObject("index");
        assertEquals("fresh", index.get("state").getAsString());
        assertTrue(index.has("detection"));
        assertFalse(index.has("changed_paths"), "metadata.index 不应内嵌 changed_paths");

        JsonObject summary = report.getAsJsonObject("summary");
        JsonArray findings = report.getAsJsonArray("findings");
        assertEquals(findings.size(), summary.get("findings_total").getAsInt());
        JsonObject byType = summary.getAsJsonObject("by_type");
        int sum = 0;
        for (Map.Entry<String, JsonElement> e : byType.entrySet()) sum += e.getValue().getAsInt();
        assertEquals(findings.size(), sum, "by_type 计数之和应等于 findings_total");
        assertTrue(byType.has("dead_code") && byType.has("dead_code_uncertain"), byType.toString());
        assertTrue(summary.has("dead_code"), "dead-code 报告应包含死代码摘要");

        JsonArray evidence = report.getAsJsonArray("evidence");
        for (JsonElement fe : findings) {
            JsonObject f = fe.getAsJsonObject();
            for (String key : List.of("id", "type", "name", "qualified_name", "file", "line", "confidence", "reason", "verify_commands", "evidence", "details")) {
                assertTrue(f.has(key), "finding 缺少字段 " + key + ": " + f);
            }
            assertFalse(f.getAsJsonArray("evidence").isEmpty(), "每个 finding 至少有一条 definition 证据: " + f);
        }
        for (JsonElement ee : evidence) {
            JsonObject e = ee.getAsJsonObject();
            for (String key : List.of("finding_id", "type", "file", "line", "role", "location")) {
                assertTrue(e.has(key), "evidence 缺少字段 " + key + ": " + e);
            }
            assertTrue(e.get("location").isJsonPrimitive() && e.get("location").getAsString().length() > 0, e.toString());
        }
        assertTrue(report.has("verify_commands") && report.get("verify_commands").isJsonArray());

        JsonObject coverage = report.getAsJsonObject("coverage");
        assertTrue(coverage.has("dead_code"), coverage.toString());
        assertFalse(coverage.getAsJsonObject("dead_code").get("include_fields").getAsBoolean());
        JsonArray limits = report.getAsJsonArray("limits");
        assertTrue(limits.size() >= 2, limits.toString());
        assertTrue(limits.toString().contains("静态候选不是证明"));
    }

    @Test
    void allKindProducesJsonAndMdConsistentlyAndIncludeFieldsIsRecorded() throws Exception {
        writeProject();
        indexNow();

        Path outDir = projectDir.resolve("report-out");
        AuditCliService.Request req = AuditCliService.parseArgs(new String[]{
            "all", "--project-root", projectDir.toString(), "--data-dir", projectDir.resolve(".jindexer").toString(),
            "--out", outDir.toString(), "--include-fields"});
        AuditCliService.Result result = AuditCliService.run(req);
        assertTrue(result.ok(), result.message());
        assertEquals(2, result.files().size(), "all 默认格式 both 应生成 json 与 md 两个文件: " + result.files());
        String jsonName = result.files().stream().filter(p -> p.toString().endsWith(".json")).findFirst().orElseThrow().getFileName().toString();
        String mdName = result.files().stream().filter(p -> p.toString().endsWith(".md")).findFirst().orElseThrow().getFileName().toString();
        assertTrue(jsonName.matches("\\d{8}-\\d{6}-\\d{3}-all\\.json"), jsonName);
        assertEquals(jsonName.replace(".json", ".md"), mdName, "json 与 md 应同名前缀");

        JsonObject report = JsonParser.parseString(Files.readString(outDir.resolve(jsonName), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals("all", report.get("kind").getAsString());
        JsonObject summary = report.getAsJsonObject("summary");
        JsonObject byType = summary.getAsJsonObject("by_type");
        for (String t : List.of("dead_code", "dead_code_uncertain", "read_write_asymmetry", "config_unbound", "config_bound_but_unread")) {
            assertTrue(byType.has(t), "all 报告 by_type 应包含 " + t + ": " + byType);
        }
        assertTrue(summary.has("dead_code") && summary.has("half_wired") && summary.has("config"));
        JsonObject coverage = report.getAsJsonObject("coverage");
        assertTrue(coverage.has("dead_code") && coverage.has("half_wired") && coverage.has("config"));
        assertTrue(coverage.getAsJsonObject("dead_code").get("include_fields").getAsBoolean());
        assertEquals(summary.getAsJsonObject("half_wired").get("components_total").getAsInt(), byType.get("read_write_asymmetry").getAsInt());
        assertFalse(report.getAsJsonArray("limits").isEmpty());

        String md = Files.readString(outDir.resolve(mdName), StandardCharsets.UTF_8);
        assertTrue(md.contains("# JCodeIndex 审计报告（all）"), md.substring(0, Math.min(200, md.length())));
        assertTrue(md.contains("- report_schema_version: `1`"));
        assertTrue(md.contains("## 摘要"));
        assertTrue(md.contains("## 证据表（file:line）"));
        assertTrue(md.contains("## 核实命令（全部去重）"));
        assertTrue(md.contains("## coverage（覆盖范围）"));
        assertTrue(md.contains("## limits（限制）"));
        assertTrue(md.contains("findings_total: **" + summary.get("findings_total").getAsInt() + "**"));
    }

    @Test
    void configAndHalfWiredKindsFilterCoverageAndOutputFormat() throws Exception {
        writeProject();
        indexNow();

        AuditCliService.Result cfg = AuditCliService.run(AuditCliService.parseArgs(new String[]{
            "config", "--project-root", projectDir.toString(), "--format", "md", "--out", projectDir.resolve("reports-config").toString()}));
        assertTrue(cfg.ok(), cfg.message());
        assertEquals("config", cfg.report().get("kind"));
        Path cfgMd = cfg.files().get(0);
        assertTrue(cfgMd.getFileName().toString().endsWith("-config.md"), cfgMd.toString());
        String cfgText = Files.readString(cfgMd, StandardCharsets.UTF_8);
        assertTrue(cfgText.contains("# JCodeIndex 审计报告（config）"), cfgText.substring(0, 120));
        Map<?, ?> cfgByType = (Map<?, ?>) ((Map<?, ?>) cfg.report().get("summary")).get("by_type");
        assertEquals(2, cfgByType.size(), "config 报告只应包含 config_unbound/config_bound_but_unread: " + cfgByType.keySet());
        assertTrue(((Map<?, ?>) cfg.report().get("coverage")).keySet().equals(java.util.Set.of("config")));

        AuditCliService.Result hw = AuditCliService.run(AuditCliService.parseArgs(new String[]{
            "half-wired", "--project-root", projectDir.toString(), "--out", projectDir.resolve("reports-hw").toString()}));
        assertTrue(hw.ok(), hw.message());
        assertEquals("half-wired", hw.report().get("kind"));
        assertTrue(hw.files().get(0).getFileName().toString().endsWith("-half-wired.json"));
        Map<?, ?> hwCoverage = (Map<?, ?>) hw.report().get("coverage");
        assertTrue(hwCoverage.containsKey("half_wired"));
        assertFalse(hwCoverage.containsKey("dead_code"));
        assertFalse(hwCoverage.containsKey("config"));
        Map<?, ?> hwByType = (Map<?, ?>) ((Map<?, ?>) hw.report().get("summary")).get("by_type");
        assertEquals(java.util.Set.of("read_write_asymmetry"), hwByType.keySet());
    }

    // ==================== 真实子进程 CLI ====================

    @Test
    void realCliSubprocessReportsArgumentErrorsAndIndexUnavailable() throws Exception {
        CliResult badArgs = runCli("audit", "dead-code", "--project-root", projectDir.toString(), "--format", "yaml");
        assertEquals(2, badArgs.code, badArgs.out + "\n" + badArgs.err);
        assertTrue(badArgs.err.contains("[audit] 参数错误"), badArgs.err);
        assertEquals("", badArgs.out.trim(), "参数错误时 stdout 应为空");

        CliResult missingKind = runCli("audit", "--project-root", projectDir.toString());
        assertEquals(2, missingKind.code, missingKind.out + "\n" + missingKind.err);
        assertTrue(missingKind.err.contains("缺少审计类型"), missingKind.err);

        CliResult missingIndex = runCli("audit", "dead-code", "--project-root", projectDir.toString(),
            "--data-dir", projectDir.resolve(".jindexer").toString(), "--format", "json", "--out", projectDir.resolve("cp-out").toString());
        assertEquals(3, missingIndex.code, missingIndex.out + "\n" + missingIndex.err);
        assertFalse(Files.exists(projectDir.resolve(".jindexer/index.db")), "真实子进程 audit 也不得创建索引库");
        assertTrue(missingIndex.err.contains("索引不可用"), missingIndex.err);
        assertTrue(missingIndex.err.contains("reindex"), missingIndex.err);
        JsonObject receipt = JsonParser.parseString(firstJsonLine(missingIndex.out)).getAsJsonObject();
        assertEquals(3, receipt.get("exit_code").getAsInt());
        assertEquals("index_unavailable", receipt.get("error").getAsString());
    }

    @Test
    void realCliSubprocessSucceedsAfterIndexAndMatchesExitCodes() throws Exception {
        writeProject();
        indexNow();

        Path outDir = projectDir.resolve("cli-reports");
        CliResult ok = runCli("audit", "all", "--project-root", projectDir.toString(),
            "--data-dir", projectDir.resolve(".jindexer").toString(), "--format", "both", "--out", outDir.toString());
        assertEquals(0, ok.code, ok.out + "\n" + ok.err);
        JsonObject receipt = JsonParser.parseString(firstJsonLine(ok.out)).getAsJsonObject();
        assertTrue(receipt.get("ok").getAsBoolean(), receipt.toString());
        assertEquals(0, receipt.get("exit_code").getAsInt());
        assertEquals("all", receipt.get("kind").getAsString());
        assertEquals("both", receipt.get("format").getAsString());
        assertEquals(1, receipt.get("report_schema_version").getAsInt());
        JsonArray files = receipt.getAsJsonArray("files");
        assertEquals(2, files.size(), receipt.toString());
        for (JsonElement fe : files) {
            Path p = Path.of(fe.getAsString());
            assertTrue(Files.isRegularFile(p), "回执中的报告文件应存在: " + p);
            assertTrue(p.startsWith(outDir.toAbsolutePath().normalize()), p.toString());
        }
        JsonObject report = JsonParser.parseString(Files.readString(
            Path.of(files.get(0).getAsString()), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(1, report.get("report_schema_version").getAsInt());
        assertEquals(receipt.get("findings_total").getAsInt(), report.getAsJsonObject("summary").get("findings_total").getAsInt());

        CliResult help = runCli("audit", "--help");
        assertEquals(0, help.code, help.out + "\n" + help.err);
        assertTrue(help.out.contains("audit <dead-code|config|half-wired|all>"), help.out);
    }

    // ==================== helpers ====================

    private static final class CliResult {
        final int code;
        final String out;
        final String err;

        CliResult(int code, String out, String err) {
            this.code = code;
            this.out = out;
            this.err = err;
        }
    }

    private CliResult runCli(String... args) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path");
        if (cp == null || cp.isBlank()) cp = System.getProperty("java.class.path");
        List<String> cmd = new ArrayList<>(Arrays.asList(java, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8", "-cp", cp, "com.sodlinken.jindexer.cli.CliMain"));
        cmd.addAll(Arrays.asList(args));
        Path logDir = Files.createDirectories(projectDir.resolve(".cli-Logs"));
        long n = System.nanoTime();
        Path outFile = logDir.resolve("out-" + n + ".log");
        Path errFile = logDir.resolve("err-" + n + ".log");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectDir.toFile());
        pb.redirectOutput(outFile.toFile());
        pb.redirectError(errFile.toFile());
        pb.environment().remove(ConfigLoader.ENV_AUTO_INDEX_ON_START);
        pb.environment().remove(ConfigLoader.ENV_AUTO_REFRESH);
        Process p = pb.start();
        try {
            assertTrue(p.waitFor(90, TimeUnit.SECONDS), "audit CLI 子进程超时: " + args);
            return new CliResult(p.exitValue(), Files.readString(outFile, StandardCharsets.UTF_8),
                Files.readString(errFile, StandardCharsets.UTF_8));
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    private static String firstJsonLine(String text) {
        for (String line : text.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("{")) return t;
        }
        fail("stdout 中未找到 JSON 回执: " + text);
        return null;
    }

    private void writeProject() throws Exception {
        Path javaDir = projectDir.resolve("src/main/java/demo");
        Files.createDirectories(javaDir);
        Files.writeString(javaDir.resolve("App.java"), """
            package demo;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;
            @RestController
            public class App {
                private final Helper helper;
                public App(Helper helper) { this.helper = helper; }
                @GetMapping("/api/hello")
                public String hello() { return helper.readOnly(); }
                public String neverCalled() { return "dead"; }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(javaDir.resolve("Helper.java"), """
            package demo;
            public class Helper {
                public String readOnly() { return "r"; }
                public void writeOnly() { this.flushed = true; }
                private boolean flushed;
            }
            """, StandardCharsets.UTF_8);
        Path resDir = projectDir.resolve("src/main/resources");
        Files.createDirectories(resDir);
        Files.writeString(resDir.resolve("application.yml"), "demo:\n  unbound-key: x\n  known-key: y\n", StandardCharsets.UTF_8);
    }

    private void indexNow() throws Exception {
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
            new Indexer(config, new StorageService(db), db).index();
        } finally {
            db.close();
        }
    }
}
