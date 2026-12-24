package com.sodlinken.jindexer.audit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.config.ConfigException;
import com.sodlinken.jindexer.config.ConfigLoader;
import com.sodlinken.jindexer.indexer.IndexHealthAssessor;
import com.sodlinken.jindexer.mcp.McpServer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.GitInfo;
import com.sodlinken.jindexer.util.Version;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code audit} CLI 子命令的服务层入口：不依赖模型会话、不启动 stdio MCP 服务器，
 * 也不会触发任何索引构建。只读已存在的索引库（SQLite query_only 连接），
 * 复用 MCP {@code detect_dead_code} / {@code audit_config_tree} 的核心计算，
 * 生成带稳定 {@code report_schema_version=1} 的 JSON / Markdown 报告。
 *
 * <p>退出码：0 成功；2 参数错误；3 索引不可用；1 其他运行时错误（如报告写入失败）。</p>
 */
public final class AuditCliService {

    public static final int REPORT_SCHEMA_VERSION = 1;
    public static final int EXIT_OK = 0;
    public static final int EXIT_RUNTIME_ERROR = 1;
    public static final int EXIT_ARGS = 2;
    public static final int EXIT_INDEX_UNAVAILABLE = 3;

    private static final String DEFAULT_PROJECT_NAME = "project";

    private static final Gson COMPACT_GSON = new GsonBuilder()
        .serializeNulls().disableHtmlEscaping().create();
    private static final Gson PRETTY_GSON = new GsonBuilder()
        .setPrettyPrinting().serializeNulls().disableHtmlEscaping().create();

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter
        .ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault());

    private AuditCliService() {
    }

    // ------------------------------------------------------------------
    // 参数模型
    // ------------------------------------------------------------------

    public enum Kind {
        DEAD_CODE("dead-code"),
        CONFIG("config"),
        HALF_WIRED("half-wired"),
        ALL("all");

        private final String cliName;

        Kind(String cliName) {
            this.cliName = cliName;
        }

        public String cliName() {
            return cliName;
        }

        public static Kind parse(String raw) throws ArgumentException {
            for (Kind k : values()) {
                if (k.cliName.equals(raw)) return k;
            }
            throw new ArgumentException("未知审计类型: " + raw + "（可选: dead-code|config|half-wired|all）");
        }
    }

    public enum Format {
        MD("md"),
        JSON("json"),
        BOTH("both");

        private final String cliName;

        Format(String cliName) {
            this.cliName = cliName;
        }

        public String cliName() {
            return cliName;
        }

        public static Format parse(String raw) throws ArgumentException {
            for (Format f : values()) {
                if (f.cliName.equals(raw)) return f;
            }
            throw new ArgumentException("未知报告格式: " + raw + "（可选: md|json|both）");
        }
    }

    public static final class ArgumentException extends Exception {
        public ArgumentException(String message) {
            super(message);
        }
    }

    /**
     * 已解析并校验过的 audit 请求。
     */
    public record Request(Kind kind, Path projectRoot, Path dataDir, Format format, Path outDir, boolean includeFields) {
    }

    /**
     * audit 运行结果：退出码、生成的文件（绝对路径）、内存中的报告对象与失败时的说明。
     */
    public record Result(int exitCode, Kind kind, List<Path> files, Map<String, Object> report, String message) {
        public boolean ok() {
            return exitCode == EXIT_OK;
        }
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /**
     * CLI 适配层：解析参数、运行服务、把结果打印到 stdout/stderr，并返回进程退出码。
     */
    public static int execute(String[] auditArgs, PrintStream out, PrintStream err) {
        try {
            if (auditArgs == null) auditArgs = new String[0];
            for (String a : auditArgs) {
                if ("--help".equals(a) || "-h".equals(a)) {
                    out.println(usage());
                    return EXIT_OK;
                }
            }
            Request request;
            try {
                request = parseArgs(auditArgs);
            } catch (ArgumentException e) {
                err.println("[audit] 参数错误: " + e.getMessage());
                err.println(usage());
                return EXIT_ARGS;
            }
            Result result = run(request);
            if (result.exitCode() == EXIT_OK) {
                out.println(receipt(result, request, true));
            } else {
                err.println("[audit] " + (result.message() == null ? "审计失败" : result.message()));
                if (request.format() != Format.MD) {
                    out.println(receipt(result, request, false));
                }
            }
            return result.exitCode();
        } catch (Throwable t) {
            err.println("[audit] 未预期的错误: " + t);
            return EXIT_RUNTIME_ERROR;
        }
    }

    public static Request parseArgs(String[] args) throws ArgumentException {
        if (args == null || args.length == 0) {
            throw new ArgumentException("缺少审计类型。用法: audit dead-code|config|half-wired|all [options]");
        }
        Kind kind = null;
        Path projectRoot = null;
        Path dataDir = null;
        Path outDir = null;
        Format format = null;
        boolean includeFields = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--project-root" -> projectRoot = Path.of(requireValue(args, ++i, a));
                case "--data-dir" -> dataDir = Path.of(requireValue(args, ++i, a));
                case "--format" -> format = Format.parse(requireValue(args, ++i, a));
                case "--out" -> outDir = Path.of(requireValue(args, ++i, a));
                case "--include-fields" -> includeFields = true;
                default -> {
                    if (a != null && a.startsWith("-")) {
                        throw new ArgumentException("未知参数: " + a);
                    }
                    if (kind != null) {
                        throw new ArgumentException("只能指定一个审计类型，却收到多余参数: " + a);
                    }
                    kind = Kind.parse(a);
                }
            }
        }
        if (kind == null) {
            throw new ArgumentException("缺少审计类型。可选: dead-code|config|half-wired|all");
        }
        Path root = (projectRoot != null ? projectRoot : Path.of("")).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new ArgumentException("--project-root 不是已存在的目录: " + root);
        }
        Path data = (dataDir != null ? dataDir : root.resolve(".jindexer")).toAbsolutePath().normalize();
        Path out = (outDir != null ? outDir : root.resolve(".jindexer").resolve("reports")).toAbsolutePath().normalize();
        Format fmt = format != null ? format : (kind == Kind.ALL ? Format.BOTH : Format.JSON);
        return new Request(kind, root, data, fmt, out, includeFields);
    }

    public static String usage() {
        return "用法: java -jar " + jarName() + " audit <dead-code|config|half-wired|all> [options]\n"
            + "\n"
            + "选项:\n"
            + "  --project-root <dir>   项目根目录（默认: 当前目录）\n"
            + "  --data-dir <dir>       JCodeIndex 数据目录（默认: <project-root>/.jindexer）\n"
            + "  --format <md|json|both> 报告格式。默认: all → both；其他类型 → json\n"
            + "  --out <dir>            报告输出目录（默认: <project-root>/.jindexer/reports）\n"
            + "  --include-fields       死代码审计时把字段也纳入候选（等价 MCP detect_dead_code include_fields=true）\n"
            + "  --help, -h             显示本帮助\n"
            + "\n"
            + "说明:\n"
            + "  audit 只读取已存在的索引库，不会启动 MCP stdio 服务，也不会触发任何索引构建。\n"
            + "  报告写入 <out>/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}，stdout 输出一行 JSON 回执。\n"
            + "  退出码: 0 成功；2 参数错误；3 索引不可用（需先 initialize/reindex）；1 其他运行时错误。\n"
            + "  索引缺失或为空时请先运行: java -jar " + jarName()
            + " --project-root <dir> --data-dir <dir> --index（或通过 MCP 调用 initialize/reindex）。";
    }

    private static String jarName() {
        try {
            return "java-code-indexer-" + Version.getVersion() + ".jar";
        } catch (Throwable ignored) {
            return "java-code-indexer.jar";
        }
    }

    private static String requireValue(String[] args, int index, String option) throws ArgumentException {
        if (index >= args.length || args[index] == null || args[index].startsWith("--")) {
            throw new ArgumentException("选项缺少取值: " + option);
        }
        return args[index];
    }

    private static String receipt(Result result, Request request, boolean ok) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", ok);
        r.put("exit_code", result.exitCode());
        r.put("kind", request.kind().cliName());
        r.put("format", request.format().cliName());
        r.put("report_schema_version", REPORT_SCHEMA_VERSION);
        if (ok) {
            List<String> files = new ArrayList<>();
            for (Path p : result.files()) files.add(p.toString().replace('\\', '/'));
            r.put("files", files);
            Map<String, Object> report = result.report();
            if (report != null) {
                Map<String, Object> summary = map(report.get("summary"));
                r.put("findings_total", summary.get("findings_total"));
            }
            r.put("message", "");
        } else {
            r.put("files", List.of());
            r.put("error", result.exitCode() == EXIT_INDEX_UNAVAILABLE ? "index_unavailable" : "audit_failed");
            r.put("message", result.message());
        }
        return COMPACT_GSON.toJson(r);
    }

    // ------------------------------------------------------------------
    // 核心服务
    // ------------------------------------------------------------------

    /**
     * 运行一次审计。永不抛出检查异常：所有失败都映射为退出码与 message。
     */
    public static Result run(Request request) {
        Kind kind = request.kind();
        Path root = request.projectRoot().toAbsolutePath().normalize();
        Path dataDir = request.dataDir().toAbsolutePath().normalize();
        Path outDir = request.outDir().toAbsolutePath().normalize();

        if (!Files.isDirectory(root)) {
            return fail(EXIT_ARGS, kind, "--project-root 不是已存在的目录: " + root);
        }

        Config config;
        try {
            config = ConfigLoader.load(root, dataDir);
        } catch (ConfigException e) {
            return fail(EXIT_ARGS, kind, "配置无效: " + e.getMessage());
        }
        // audit 只读运行：强制关闭自动索引/刷新/监听，避免任何后台或启动期索引行为。
        config.setProjectRoot(root);
        config.setDataDir(dataDir);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false);
        config.setWatchEnabled(false);

        Path dbPath = config.getDbPath().toAbsolutePath().normalize();
        if (!Files.isRegularFile(dbPath)) {
            return fail(EXIT_INDEX_UNAVAILABLE, kind,
                "索引不可用：数据库文件不存在 (" + dbPath + ")。" + reindexHint());
        }

        DatabaseManager db = null;
        try {
            db = new DatabaseManager(dbPath);
            db.initializeReadOnly();
            StorageService storage = new StorageService(db);

            IndexHealthAssessor assessor = new IndexHealthAssessor(config, storage);
            Map<String, Object> health = assessor.assess(false);
            String state = String.valueOf(health.get("state"));
            String detection = String.valueOf(health.get("detection"));
            String unavailable = null;
            if ("unknown".equals(state)) {
                unavailable = "无法评估索引状态: " + health.get("message");
            } else if ("empty".equals(state)) {
                unavailable = "索引为空（0 符号 / 0 文件），没有可审计的数据。";
            } else if ("legacy".equals(detection)) {
                unavailable = "索引由旧格式创建，缺少条件装配、配置绑定、AST 用法等审计所需数据。";
            } else if (detection.startsWith("ast_usage_")) {
                unavailable = "索引的 AST 用法证据不完整（detection=" + detection + "），死代码/引用证据不可信。";
            } else if (!"fresh".equals(state) && !"stale".equals(state)) {
                unavailable = "索引状态不可用: state=" + state + "。";
            }
            if (unavailable != null) {
                return fail(EXIT_INDEX_UNAVAILABLE, kind, "索引不可用：" + unavailable + reindexHint());
            }

            String projectName = root.getFileName() == null ? DEFAULT_PROJECT_NAME : root.getFileName().toString();
            boolean wantDead = kind == Kind.DEAD_CODE || kind == Kind.ALL;
            boolean wantAsym = kind == Kind.HALF_WIRED || kind == Kind.ALL;
            boolean wantConfig = kind == Kind.CONFIG || kind == Kind.ALL;

            Map<String, Object> deadOut = null;
            if (wantDead || wantAsym) {
                // 与 MCP detect_dead_code 相同的核心计算；indexing=false 且 CLI 从不启动索引。
                McpServer.DeadCodeAudit audit = McpServer.computeDeadCodeAudit(
                    config, storage, projectName, false, request.includeFields(), true);
                deadOut = audit.output();
            }
            Map<String, Object> configOut = null;
            if (wantConfig) {
                // limit=Integer.MAX_VALUE：审计报告给出全量条目（total 与 returned 计数一致）。
                configOut = McpServer.computeConfigTreeAudit(storage, projectName, Integer.MAX_VALUE);
            }

            List<String> types = new ArrayList<>();
            if (wantDead) {
                types.add("dead_code");
                types.add("dead_code_uncertain");
                types.add("framework_usage");
            }
            if (wantAsym) types.add("read_write_asymmetry");
            if (wantConfig) {
                types.add("config_unbound");
                types.add("config_bound_but_unread");
            }
            Collector col = new Collector(types);
            if (deadOut != null && wantDead) collectDeadCode(col, deadOut);
            if (deadOut != null && wantAsym) collectAsymmetry(col, listOf(deadOut.get("read_write_asymmetry")));
            if (configOut != null) collectConfig(col, configOut);

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("report_schema_version", REPORT_SCHEMA_VERSION);
            report.put("kind", kind.cliName());

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("tool_version", Version.getVersion());
            metadata.put("generated_at", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
            metadata.put("project_root", normalizePath(root));
            metadata.put("data_dir", normalizePath(dataDir));
            metadata.put("git", gitMetadata(root));
            Map<String, Object> indexMeta = new LinkedHashMap<>(health);
            indexMeta.remove("changed_paths");
            metadata.put("index", indexMeta);
            report.put("metadata", metadata);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("findings_total", col.findings.size());
            summary.put("by_type", col.byType);
            if (wantDead && deadOut != null) summary.put("dead_code", deadOut.get("summary"));
            if (wantDead && deadOut != null) {
                Map<String, Object> ds = map(deadOut.get("summary"));
                summary.put("framework_usage_total", ds.get("framework_usage_total"));
            }
            if (wantAsym && deadOut != null) {
                Map<String, Object> hw = new LinkedHashMap<>();
                hw.put("components_total", listOf(deadOut.get("read_write_asymmetry")).size());
                summary.put("half_wired", hw);
            }
            if (configOut != null) summary.put("config", configOut.get("summary"));
            report.put("summary", summary);

            report.put("findings", col.findings);
            report.put("evidence", col.evidence);
            report.put("verify_commands", new ArrayList<>(col.commands));

            Map<String, Object> coverage = new LinkedHashMap<>();
            List<String> limits = new ArrayList<>();
            if (wantDead && deadOut != null) {
                Map<String, Object> dc = new LinkedHashMap<>();
                dc.put("statement", deadOut.get("coverage"));
                dc.put("include_fields", request.includeFields());
                dc.put("include_uncertain", true);
                Map<String, Object> ds = map(deadOut.get("summary"));
                dc.put("usage_evidence_complete", ds.get("usage_evidence_complete"));
                dc.put("framework_usage_total", ds.get("framework_usage_total"));
                dc.put("usages_indexed", ds.get("usages_indexed"));
                dc.put("ast_usage_version", ds.get("ast_usage_version"));
                dc.put("usage_status", ds.get("usage_status"));
                coverage.put("dead_code", dc);
                if (deadOut.get("notice") != null) limits.add(str(deadOut.get("notice")));
                limits.add(request.includeFields()
                    ? "死代码候选已包含字段（--include-fields）；注入字段/框架字段等仍按现有排除规则归入 framework_usage，不计入候选。"
                    : "死代码候选默认不包含字段（与 MCP detect_dead_code 默认 include_fields=false 一致）；需要字段级候选请加 --include-fields。");
                limits.add("uncertain 始终展开（等价 include_uncertain=true）：不确定条目只作为线索，不计入确定性候选。");
                limits.add("framework_usage 是框架/反射使用面的归类（Logback XML、Lombok、Jackson、@Autowired、@ConfigurationProperties 绑定等），不是死代码证据；只在 dead_code/uncertain 之外单列，不计入 findings_total 的负向判定。");
            }
            if (wantAsym && deadOut != null) {
                Map<String, Object> hw = new LinkedHashMap<>();
                hw.put("statement", "读写不对称基于索引内符号与 AST 符号用法：读取型方法有生产调用且写入型方法生产调用为 0 的类列入候选；测试调用与自调用不计入生产调用。");
                coverage.put("half_wired", hw);
                limits.add("半接线组件（read_write_asymmetry）只是候选：可能存在运行时注入、反射调用、跨模块未索引调用方或框架生成的写入路径，请用 verify_commands 人工复核。");
            }
            if (configOut != null) {
                Map<String, Object> cc = new LinkedHashMap<>();
                cc.put("statement", configOut.get("coverage"));
                coverage.put("config", cc);
                if (configOut.get("notice") != null) limits.add(str(configOut.get("notice")));
            }
            limits.add("静态候选不是证明：不覆盖反射、动态代理、SpEL/EL、模板、注解/字符串中的动态求值、生成代码与跨模块未索引调用方；删除或修改前必须人工复核。");
            if (!"fresh".equals(state)) {
                limits.add("生成报告时索引状态为 " + state + "（detection=" + detection + "）：审计结果基于当时索引内容，可能已落后于当前源码/配置；建议先 reindex 后重新生成。");
            }
            report.put("coverage", coverage);
            report.put("limits", limits);

            // 渲染并写出（JSON 在前、Markdown 在后；两者内容来自同一份内存报告，保证一致）
            String ts = FILE_TS.format(Instant.now());
            String base = ts + "-" + kind.cliName();
            List<Path> files = new ArrayList<>();
            try {
                Files.createDirectories(outDir);
                if (request.format() == Format.JSON || request.format() == Format.BOTH) {
                    Path jsonFile = outDir.resolve(base + ".json");
                    Files.writeString(jsonFile, PRETTY_GSON.toJson(report), StandardCharsets.UTF_8);
                    files.add(jsonFile);
                }
                if (request.format() == Format.MD || request.format() == Format.BOTH) {
                    Path mdFile = outDir.resolve(base + ".md");
                    Files.writeString(mdFile, renderMarkdown(report), StandardCharsets.UTF_8);
                    files.add(mdFile);
                }
            } catch (Exception e) {
                return new Result(EXIT_RUNTIME_ERROR, kind, List.of(), null, "写入报告失败 (" + outDir + "): " + e.getMessage());
            }
            return new Result(EXIT_OK, kind, files, report, "");
        } catch (SQLException e) {
            return fail(EXIT_INDEX_UNAVAILABLE, kind,
                "索引不可用：读取索引库失败（数据库损坏、版本不兼容或缺少审计所需表）: " + e.getMessage() + reindexHint());
        } catch (Exception e) {
            return new Result(EXIT_RUNTIME_ERROR, kind, List.of(), null, "审计运行失败: " + e);
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Exception ignored) {
                    // best-effort 关闭
                }
            }
        }
    }

    private static Result fail(int exitCode, Kind kind, String message) {
        return new Result(exitCode, kind, List.of(), null, message);
    }

    private static String reindexHint() {
        return " 请先完成 initialize/reindex 再运行 audit，例如: java -jar " + jarName()
            + " --project-root <项目根目录> --data-dir <数据目录> --index（或在 MCP 会话中调用 initialize / reindex 工具）。audit 不会自动触发索引。";
    }

    private static String normalizePath(Path p) {
        return p.toString().replace('\\', '/');
    }

    private static Map<String, Object> gitMetadata(Path root) {
        Map<String, Object> git = new LinkedHashMap<>();
        String commit = GitInfo.headCommit(root).orElse(null);
        List<String> dirty = commit == null ? null : GitInfo.worktreeDirtyEntries(root);
        git.put("commit", commit);
        git.put("dirty", dirty == null ? null : !dirty.isEmpty());
        git.put("dirty_digest", GitInfo.worktreeDigest(dirty));
        git.put("dirty_files", dirty == null ? null : dirty.size());
        return git;
    }

    // ------------------------------------------------------------------
    // 发现收集（统一 finding / evidence 结构）
    // ------------------------------------------------------------------

    private static final class Collector {
        final List<Map<String, Object>> findings = new ArrayList<>();
        final List<Map<String, Object>> evidence = new ArrayList<>();
        final LinkedHashSet<String> commands = new LinkedHashSet<>();
        final Map<String, Integer> byType = new LinkedHashMap<>();
        final Map<String, Integer> typeSeq = new LinkedHashMap<>();

        Collector(List<String> types) {
            for (String t : types) byType.put(t, 0);
        }

        void add(String type, String name, String qualifiedName, String file, Object line,
                 String confidence, String reason, List<Map<String, Object>> ev,
                 List<String> verifyCommands, Map<String, Object> details) {
            int seq = typeSeq.merge(type, 1, Integer::sum);
            String id = type + ":" + seq;
            List<Map<String, Object>> evidenceEntries = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (Map<String, Object> e : ev) {
                String f = str(e.get("file"));
                Object l = e.get("line");
                String role = str(e.get("role"));
                if (!seen.add(f + ":" + l + ":" + role)) continue;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("finding_id", id);
                entry.put("type", type);
                entry.put("file", f);
                entry.put("line", l);
                entry.put("role", role);
                String loc = e.get("location") != null ? str(e.get("location")) : (f + ":" + l);
                entry.put("location", loc);
                evidenceEntries.add(entry);
                evidence.add(entry);
            }
            Map<String, Object> finding = new LinkedHashMap<>();
            finding.put("id", id);
            finding.put("type", type);
            finding.put("name", name);
            finding.put("qualified_name", qualifiedName);
            finding.put("file", file);
            finding.put("line", line);
            finding.put("confidence", confidence);
            finding.put("reason", reason);
            List<String> cmds = verifyCommands == null ? List.of() : verifyCommands;
            finding.put("verify_commands", cmds);
            finding.put("evidence", evidenceEntries);
            finding.put("details", details);
            findings.add(finding);
            commands.addAll(cmds);
            byType.merge(type, 1, Integer::sum);
        }
    }

    private static void collectDeadCode(Collector col, Map<String, Object> out) {
        for (String key : List.of("dead_code", "uncertain", "framework_usage")) {
            String type = switch (key) {
                case "dead_code" -> "dead_code";
                case "uncertain" -> "dead_code_uncertain";
                default -> "framework_usage";
            };
            if (!out.containsKey(key)) continue;
            for (Object o : listOf(out.get(key))) {
                Map<String, Object> item = map(o);
                String file = str(item.get("file"));
                Object line = item.get("line");
                List<Map<String, Object>> ev = new ArrayList<>();
                ev.add(evEntry(file, line, "definition"));
                Map<String, Object> evidence = map(item.get("evidence"));
                for (Object loc : listOf(evidence.get("sample_locations"))) {
                    addRefEvidence(ev, str(loc), "usage_sample");
                }
                col.add(type, str(item.get("name")), str(item.get("qualified_name")), file, line,
                    str(item.get("confidence")), str(item.get("reason")), ev,
                    strList(item.get("verify_commands")), item);
            }
        }
    }

    private static void collectAsymmetry(Collector col, List<?> items) {
        for (Object o : items) {
            Map<String, Object> item = map(o);
            String file = str(item.get("file"));
            Object line = item.get("line");
            List<Map<String, Object>> ev = new ArrayList<>();
            ev.add(evEntry(file, line, "definition"));
            for (String mk : List.of("write_methods", "read_methods")) {
                String role = "write_methods".equals(mk) ? "write_method" : "read_method";
                for (Object mo : listOf(item.get(mk))) {
                    Map<String, Object> m = map(mo);
                    if (m.get("line") != null) ev.add(evEntry(file, m.get("line"), role));
                    for (Object loc : listOf(m.get("prod_call_locations"))) {
                        addRefEvidence(ev, str(loc), "prod_call");
                    }
                }
            }
            col.add("read_write_asymmetry", str(item.get("class_name")), str(item.get("qualified_name")),
                file, line, str(item.get("confidence")), str(item.get("reason")), ev,
                strList(item.get("verify_commands")), item);
        }
    }

    private static void collectConfig(Collector col, Map<String, Object> out) {
        for (String key : List.of("unbound_config_keys", "bound_but_unread_fields")) {
            boolean unbound = "unbound_config_keys".equals(key);
            String type = unbound ? "config_unbound" : "config_bound_but_unread";
            for (Object o : listOf(out.get(key))) {
                Map<String, Object> item = map(o);
                String file = str(item.get("file"));
                Object line = item.get("line");
                List<Map<String, Object>> ev = new ArrayList<>();
                ev.add(evEntry(file, line, "definition"));
                if (unbound) {
                    for (Object loc : listOf(item.get("locations"))) {
                        addRefEvidence(ev, str(loc), "occurrence");
                    }
                }
                String name = unbound ? str(item.get("key")) : str(item.get("field_name"));
                String qname;
                if (unbound) {
                    qname = str(item.get("normalized_key"));
                } else {
                    String owner = str(item.get("owner_qualified_name"));
                    qname = owner == null ? name : owner + "." + name;
                }
                col.add(type, name, qname, file, line, str(item.get("confidence")), str(item.get("reason")), ev,
                    strList(item.get("verify_commands")), item);
            }
        }
    }

    private static Map<String, Object> evEntry(String file, Object line, String role) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("file", file);
        e.put("line", line);
        e.put("role", role);
        return e;
    }

    /** 解析 "path/to/File.java:123" 形式的证据位置字符串为统一证据项。 */
    private static void addRefEvidence(List<Map<String, Object>> ev, String ref, String role) {
        if (ref == null || ref.isBlank()) return;
        int idx = ref.lastIndexOf(':');
        String file = ref;
        Object line = null;
        if (idx > 0) {
            String tail = ref.substring(idx + 1);
            try {
                line = Integer.parseInt(tail.trim());
                file = ref.substring(0, idx);
            } catch (NumberFormatException ignored) {
                // 不是 "path:line" 形式：整串作为 location 保留
            }
        }
        Map<String, Object> e = evEntry(file, line, role);
        e.put("location", ref);
        ev.add(e);
    }

    // ------------------------------------------------------------------
    // Markdown 渲染（人读）
    // ------------------------------------------------------------------

    private static String renderMarkdown(Map<String, Object> report) {
        StringBuilder sb = new StringBuilder();
        Map<String, Object> metadata = map(report.get("metadata"));
        Map<String, Object> git = map(metadata.get("git"));
        Map<String, Object> index = map(metadata.get("index"));
        Map<String, Object> summary = map(report.get("summary"));

        sb.append("# JCodeIndex 审计报告（").append(report.get("kind")).append("）\n\n");
        sb.append("- report_schema_version: `").append(report.get("report_schema_version")).append("`\n");
        sb.append("- tool_version: `").append(metadata.get("tool_version")).append("`\n");
        sb.append("- generated_at: `").append(metadata.get("generated_at")).append("`\n");
        sb.append("- project_root: `").append(metadata.get("project_root")).append("`\n");
        sb.append("- data_dir: `").append(metadata.get("data_dir")).append("`\n");
        sb.append("- git.commit: `").append(git.get("commit")).append("`\n");
        sb.append("- git.dirty: `").append(git.get("dirty")).append("`；git.dirty_digest: `")
            .append(git.get("dirty_digest")).append("`；git.dirty_files: `").append(git.get("dirty_files")).append("`\n");
        sb.append("- index.state: `").append(index.get("state")).append("`（detection=`")
            .append(index.get("detection")).append("`）");
        Object idxMsg = index.get("message");
        if (idxMsg != null && !String.valueOf(idxMsg).isBlank()) {
            sb.append(" — ").append(String.valueOf(idxMsg).replace('\n', ' '));
        }
        sb.append("\n");
        sb.append("- index.last_indexed_commit: `").append(index.get("last_indexed_commit"))
            .append("`；index.index_format_version: `").append(index.get("index_format_version")).append("`\n\n");

        sb.append("## 摘要\n\n");
        sb.append("- findings_total: **").append(summary.get("findings_total")).append("**\n");
        Map<String, Object> byType = map(summary.get("by_type"));
        for (Map.Entry<String, Object> e : byType.entrySet()) {
            sb.append("- `").append(e.getKey()).append("`: ").append(e.getValue()).append("\n");
        }
        sb.append("\n");

        sb.append("## 发现\n\n");
        List<Map<String, Object>> findings = mapList(report.get("findings"));
        if (findings.isEmpty()) {
            sb.append("本类型审计未发现候选。\n\n");
        }
        for (Map<String, Object> f : findings) {
            String title = f.get("qualified_name") != null ? str(f.get("qualified_name")) : str(f.get("name"));
            sb.append("### ").append(f.get("id")).append(" `").append(f.get("type")).append("` ").append(title).append("\n\n");
            sb.append("- 位置: `").append(f.get("file")).append(":").append(f.get("line")).append("`\n");
            sb.append("- 置信度: `").append(f.get("confidence")).append("`；原因: `").append(f.get("reason")).append("`\n");
            List<Map<String, Object>> ev = mapList(f.get("evidence"));
            if (!ev.isEmpty()) {
                sb.append("- 证据:\n");
                for (Map<String, Object> e : ev) {
                    sb.append("  - `").append(e.get("location")).append("`（").append(mdText(str(e.get("role")))).append("）\n");
                }
            }
            List<String> cmds = stringList(f.get("verify_commands"));
            if (!cmds.isEmpty()) {
                sb.append("- 核实命令:\n\n```sh\n");
                for (String c : cmds) sb.append(c).append("\n");
                sb.append("```\n");
            }
            sb.append("\n");
        }

        sb.append("## 证据表（file:line）\n\n");
        sb.append("| finding_id | type | file:line | role |\n|---|---|---|---|\n");
        for (Map<String, Object> e : mapList(report.get("evidence"))) {
            sb.append("| ").append(mdText(str(e.get("finding_id")))).append(" | ").append(mdText(str(e.get("type"))))
                .append(" | `").append(mdText(str(e.get("location")))).append("` | ").append(mdText(str(e.get("role")))).append(" |\n");
        }
        sb.append("\n");

        sb.append("## 核实命令（全部去重）\n\n");
        List<String> allCmds = stringList(report.get("verify_commands"));
        if (allCmds.isEmpty()) {
            sb.append("（无）\n");
        } else {
            sb.append("```sh\n");
            for (String c : allCmds) sb.append(c).append("\n");
            sb.append("```\n");
        }
        sb.append("\n");

        sb.append("## coverage（覆盖范围）\n\n```json\n");
        sb.append(PRETTY_GSON.toJson(report.get("coverage"))).append("\n```\n\n");

        sb.append("## limits（限制）\n\n");
        for (String l : stringList(report.get("limits"))) {
            sb.append("- ").append(l).append("\n");
        }
        return sb.toString();
    }

    private static String mdText(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    // ------------------------------------------------------------------
    // 类型工具
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        if (o instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return Map.of();
    }

    private static List<?> listOf(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    private static List<Map<String, Object>> mapList(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object e : listOf(o)) out.add(map(e));
        return out;
    }

    private static List<String> strList(Object o) {
        List<String> out = new ArrayList<>();
        for (Object e : listOf(o)) {
            if (e != null) out.add(String.valueOf(e));
        }
        return out;
    }

    private static List<String> stringList(Object o) {
        return strList(o);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
