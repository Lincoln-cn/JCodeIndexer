package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.analysis.ComplexityAnalyzer;
import com.sodlinken.jindexer.chunker.Chunker;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.config.ConfigLoader;
import com.sodlinken.jindexer.model.*;
import com.sodlinken.jindexer.parser.*;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.Sha1Util;
import com.sodlinken.jindexer.util.GitInfo;
import com.sodlinken.jindexer.util.ProjectScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Optional;

/**
 * 增量索引器（两阶段架构）
 * - Phase A: Virtual Threads 并行解析（无锁，CPU/IO 密集）
 * - Phase B: 批量写入数据库（大事务，减少锁竞争）
 * - 文件级增量：SHA-1 并行比对
 * - 支持 Java / Kotlin / Scala / Shell / YAML / Properties / .env / POM / Gradle 文件
 */
public class Indexer {

    private static final Logger log = LoggerFactory.getLogger(Indexer.class);

    /** index_metadata 中记录索引数据格式版本的键。 */
    public static final String META_FORMAT_VERSION = "index_format_version";
    /**
     * 当前索引格式版本。2 表示包含 last_indexed_commit、config_bindings（@ConfigurationProperties/@Value/
     * Environment 读取点）与方法引用调用边等数据；3 表示同时记录扫描范围指纹（scope_fingerprint）并按该范围清理
     * 索引（不在范围内或不支持的文件类型不会被索引）；5 表示嵌套类型改用 JVM 二进制名
     * （pkg.Outer$Inner）作为限定名，@Nested 测试的 test_class/selector 可直接作为
     * Surefire 选择器，方法/字段/注解/调用边的 owner 也保留外层类。旧版本建立的索引缺少
     * 这些数据，需要完整重建一次。
     */
    public static final String INDEX_FORMAT_VERSION = "5";

    /**
     * index_metadata 中记录 AST 用法数据版本（symbol_usages）的键。
     *
     * 格式版本表只说明“数据库结构已经升级”，并不表示历史文件已经重新解析过。
     * 旧索引升级时增量索引会因 SHA-1 未变而跳过所有文件，导致新表始终为空。
     * 因此这里用独立标记：首次升级（包括 2.6.0 已把格式写为 4 但未回填的索引）
     * 和以后任何改变用法数据语义的升级都必须完整重解析一次。
     */
    public static final String META_AST_USAGE_VERSION = "ast_usage_version";
    public static final String AST_USAGE_VERSION = "1";
    /**
     * 上一次索引中 AST 用法提取失败的 Java 文件清单（换行分隔，相对路径）。
     * 这些文件会在后续增量索引中被定向重试，而不必因为个别文件失败就让整仓永远全量重解析。
     */
    public static final String META_AST_USAGE_FAILED_FILES = "ast_usage_failed_files";

    /** index_metadata 中记录扫描范围指纹（ProjectScope#fingerprint）的键。 */
    public static final String META_SCOPE_FINGERPRINT = "scope_fingerprint";
    /** 建索引时工作区脏文件清单的摘要（git status --porcelain 排序后 SHA-256 前 16 位）。 */
    public static final String META_WORKTREE_DIGEST = "worktree_dirty_digest";
    /** 建索引时工作区脏文件数量。 */
    public static final String META_WORKTREE_DIRTY_FILES = "worktree_dirty_files";
    /**
     * #44：本次索引快照的来源（{@link #SNAPSHOT_FULL} / {@link #SNAPSHOT_REFRESH_INCREMENTAL} /
     * {@link #SNAPSHOT_WATCHER_INCREMENTAL}）。健康度用它判断「索引来源是否可核对」：
     * git 项目要求 last_indexed_commit == head_commit；非 git 项目没有 commit 可对，至少要有快照来源记录。
     */
    public static final String META_SNAPSHOT_KIND = "snapshot_kind";
    public static final String SNAPSHOT_FULL = "full";
    public static final String SNAPSHOT_REFRESH_INCREMENTAL = "refresh_incremental";
    public static final String SNAPSHOT_WATCHER_INCREMENTAL = "watcher_incremental";

    private final Config config;
    private final StorageService storage;
    private final DatabaseManager dbManager;
    private final JavaParserAdapter javaParser;
    private final KotlinParserAdapter kotlinParser;
    private final ScalaParserAdapter scalaParser;
    private final ShellParserAdapter shellParser;
    private final ConfigFileParser configFileParser;
    private final PomParser pomParser;
    private final GradleParser gradleParser;
    private final AntParser antParser;
    private final Chunker chunker;

    private volatile boolean indexing = false;
    /** 项目级维护锁：全量索引、文件监听增量索引与显式维护（如 WAL checkpoint）互斥。 */
    private final ReentrantLock maintenanceLock = new ReentrantLock();
    private final MaintenanceCoordinator maintenanceCoordinator;

    public Indexer(Config config, StorageService storage, DatabaseManager dbManager) {
        this.config = config;
        this.storage = storage;
        this.dbManager = dbManager;
        this.maintenanceCoordinator = new MaintenanceCoordinator(dbManager);
        this.javaParser = new JavaParserAdapter(config);
        this.kotlinParser = new KotlinParserAdapter(config);
        this.scalaParser = new ScalaParserAdapter(config);
        this.shellParser = new ShellParserAdapter(config);
        this.configFileParser = new ConfigFileParser();
        this.pomParser = new PomParser();
        this.gradleParser = new GradleParser();
        this.antParser = new AntParser();
        this.chunker = new Chunker();
    }

    /**
     * 执行增量索引
     */
    public IndexResult index() throws Exception {
        return index(ProgressListener.NONE);
    }

    /**
     * 执行增量索引（带进度回调）
     */
    public IndexResult index(ProgressListener progress) throws Exception {
        long startTime = System.currentTimeMillis();
        Path projectRoot = config.getProjectRoot();
        // 开始索引前重新读取扫描范围（include_patterns / exclude_patterns / respect_gitignore），
        // 配置变更无需重启进程即可生效；配置非法时抛出 ConfigException 且沿用上一次有效范围。
        ConfigLoader.reloadScope(config);
        ProjectScope scope = ProjectScope.forIndex(projectRoot, config);

        if (!maintenanceLock.tryLock()) {
            throw new ProjectBusyException("项目正在执行索引或维护任务，请稍后重试");
        }
        indexing = true;
        log.info("开始增量索引: {}", projectRoot);

        try {
            // 1. 扫描所有支持的文件
            progress.onPhaseStart("扫描文件", 0);

            List<Path> javaFiles = new ArrayList<>();
            List<Path> kotlinFiles = new ArrayList<>();
            List<Path> scalaFiles = new ArrayList<>();
            List<Path> shellFiles = new ArrayList<>();
            List<Path> configFileFiles = new ArrayList<>();
            List<Path> pomFiles = new ArrayList<>();
            List<Path> gradleFiles = new ArrayList<>();
            List<Path> antFiles = new ArrayList<>();

            scanFiles(projectRoot, scope, javaFiles, kotlinFiles, scalaFiles, shellFiles, configFileFiles, pomFiles, gradleFiles, antFiles);

            int totalFiles = javaFiles.size() + kotlinFiles.size() + scalaFiles.size() + shellFiles.size() + configFileFiles.size() + pomFiles.size() + gradleFiles.size() + antFiles.size();
            progress.onPhaseEnd("扫描文件");
            long tScanEnd = System.currentTimeMillis();
            log.info("扫描到 {} 个文件 (Java={}, Kotlin={}, Scala={}, Shell={}, Config={}, POM={}, Gradle={}, Ant={})",
                totalFiles, javaFiles.size(), kotlinFiles.size(), scalaFiles.size(), shellFiles.size(), configFileFiles.size(), pomFiles.size(), gradleFiles.size(), antFiles.size());

            // 2. 并行对比 SHA-1，找出需要更新的文件
            progress.onPhaseStart("比对哈希", totalFiles);

            List<Path> toUpdate = new ArrayList<>();
            List<String> toDelete = new ArrayList<>();
            Map<String, String> sha1Cache = new ConcurrentHashMap<>();

            // 结构升级不等于数据已经回填：格式版本变化，或 AST 用法版本尚未落账时，
            // 即使源码 SHA-1 没变也必须重新解析每个文件。回填标记一旦写入（即使个别 Java 文件
            // 提取失败，失败清单也会落账），后续索引只重试失败清单中的文件，不再整仓重解析。
            String indexedFormat = storage.getIndexMetadata(META_FORMAT_VERSION).orElse("");
            String indexedUsageVersion = storage.getIndexMetadata(META_AST_USAGE_VERSION).orElse("");
            boolean requiresFullParse = !INDEX_FORMAT_VERSION.equals(indexedFormat)
                || !AST_USAGE_VERSION.equals(indexedUsageVersion);
            // 上次回填时个别 Java 文件解析失败：只重试这些文件，不把整仓重新解析一遍。
            Set<String> pendingUsageRetry = parseStoredFileList(
                storage.getIndexMetadata(META_AST_USAGE_FAILED_FILES).orElse(""));
            if (requiresFullParse) {
                log.info("检测到索引格式或用法数据需要升级（format={} → {}，AST 用法={} → {}），本轮完整重解析所有文件",
                    indexedFormat.isEmpty() ? "未记录" : indexedFormat, INDEX_FORMAT_VERSION,
                    indexedUsageVersion.isEmpty() ? "未记录" : indexedUsageVersion, AST_USAGE_VERSION);
            }

            Set<String> currentFiles = ConcurrentHashMap.newKeySet();
            List<Path> allFiles = new ArrayList<>();
            allFiles.addAll(javaFiles);
            allFiles.addAll(kotlinFiles);
            allFiles.addAll(scalaFiles);
            allFiles.addAll(shellFiles);
            allFiles.addAll(configFileFiles);
            allFiles.addAll(pomFiles);
            allFiles.addAll(gradleFiles);
            allFiles.addAll(antFiles);

            // 预取所有 fileMeta（一次 SQL）
            Map<String, FileMeta> existingMeta = storage.findAllFileMeta();

            // 并行计算 SHA-1
            AtomicInteger hashProgress = new AtomicInteger(0);
            try (var hashExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> hashFutures = new ArrayList<>();
                for (Path file : allFiles) {
                    hashFutures.add(hashExecutor.submit(() -> {
                        String relativePath = projectRoot.relativize(file).toString().replace("\\", "/");
                        currentFiles.add(relativePath);
                        try {
                            String sha1 = Sha1Util.compute(file);
                            sha1Cache.put(relativePath, sha1);
                            FileMeta existing = existingMeta.get(relativePath);
                            if (requiresFullParse || pendingUsageRetry.contains(relativePath)
                                || existing == null || !existing.sha1().equals(sha1)) {
                                synchronized (toUpdate) {
                                    toUpdate.add(file);
                                }
                            }
                        } catch (Exception e) {
                            log.warn("SHA-1 计算失败: {}", relativePath, e);
                        }
                        progress.onProgress("比对哈希", hashProgress.incrementAndGet(), totalFiles);
                    }));
                }
                for (Future<?> f : hashFutures) {
                    try { f.get(); } catch (Exception e) { log.warn("SHA-1 任务失败", e); }
                }
            }
            progress.onPhaseEnd("比对哈希");
            long tHashEnd = System.currentTimeMillis();

            // 3. 删除已不存在的文件
            dbManager.executeInTransactionVoid(conn -> {
                try (var stmt = conn.prepareStatement("SELECT file_path FROM file_meta");
                     var rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String indexedPath = rs.getString("file_path");
                        if (!currentFiles.contains(indexedPath)) {
                            toDelete.add(indexedPath);
                        }
                    }
                }
                return null;
            });

            // 4. 批量删除过期文件的数据
            if (!toDelete.isEmpty()) {
                storage.deleteAllByFiles(toDelete);
                log.debug("删除过期文件: {} 个", toDelete.size());
            }

            // 5a. 并行解析所有变更文件（纯 CPU/IO，无 DB 操作）
            progress.onPhaseStart("解析文件", toUpdate.size());

            List<String> errors = Collections.synchronizedList(new ArrayList<String>());
            // 非 Java 文件（Kotlin/Scala/Shell 等）的解析失败降级为告警：不影响索引返回，也不阻塞 AST 用法回填标记。
            List<String> warnings = Collections.synchronizedList(new ArrayList<String>());
            // Java 文件解析/用法提取失败：本轮仍写入 ast_usage_version，但把这些文件记为待重试，
            // 后续索引只定向重试它们；期间健康度与 detect_dead_code 会把用法证据标为不完整。
            Set<String> astUsagePendingFiles = ConcurrentHashMap.newKeySet();
            List<FileParseResult> parseResults = new ArrayList<>();
            AtomicInteger parsed = new AtomicInteger(0);

            try (var parseExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<FileParseResult>> parseFutures = new ArrayList<>();
                for (Path file : toUpdate) {
                    parseFutures.add(parseExecutor.submit(() -> {
                        FileParseResult result = null;
                        try {
                            result = parseFile(projectRoot, file,
                                sha1Cache.get(projectRoot.relativize(file).toString().replace("\\", "/")));
                        } catch (Exception e) {
                            String relPath = projectRoot.relativize(file).toString().replace("\\", "/");
                            String message = relPath + ": " + e.getMessage();
                            if (isAstUsageSource(relPath)) {
                                errors.add(message);
                                astUsagePendingFiles.add(relPath);
                            } else {
                                warnings.add(message);
                            }
                            log.warn("解析文件失败: {}", relPath, e);
                        } finally {
                            progress.onProgress("解析文件", parsed.incrementAndGet(), toUpdate.size());
                        }
                        return result;
                    }));
                }
                for (Future<FileParseResult> f : parseFutures) {
                    try {
                        FileParseResult r = f.get();
                        if (r != null) parseResults.add(r);
                    } catch (Exception e) {
                        log.warn("等待解析任务完成失败", e);
                    }
                }
            }
            // 解析器（Java/Kotlin/Scala/Shell 等适配器）把失败记录在 ParseResult.errors 中而不是抛出：
            // 这里汇总并按语言分类，避免 Java 解析失败被静默忽略、也避免非 Java 告警阻塞回填标记。
            for (FileParseResult r : parseResults) {
                if (r.parseErrors() == null || r.parseErrors().isEmpty()) continue;
                String relPath = r.relativePath().replace("\\", "/");
                for (String pe : r.parseErrors()) {
                    String message = relPath + ": " + pe;
                    if (isAstUsageSource(relPath)) {
                        if (!errors.contains(message)) errors.add(message);
                        astUsagePendingFiles.add(relPath);
                    } else if (!warnings.contains(message)) {
                        warnings.add(message);
                    }
                }
            }
            progress.onPhaseEnd("解析文件");
            long tParseEnd = System.currentTimeMillis();

            // 5b. 两阶段写入数据库：先写所有符号，再写引用/调用/注解
            //     这样处理文件 B 时，文件 A 的符号已入库，引用可正确解析
            progress.onPhaseStart("写入索引", parseResults.size());

            int batchSize = 50;
            // Phase 1: 写入所有文件的符号
            for (int i = 0; i < parseResults.size(); i += batchSize) {
                int end = Math.min(i + batchSize, parseResults.size());
                List<FileParseResult> batch = parseResults.subList(i, end);
                dbManager.executeInTransactionVoid(conn -> {
                    for (FileParseResult result : batch) {
                        writeFileSymbols(result);
                    }
                    return null;
                });
                progress.onProgress("写入索引", Math.min(end, parseResults.size()), parseResults.size());
            }
            long tSymbolWriteEnd = System.currentTimeMillis();
            // Phase 2: 写入引用、调用、注解等
            for (int i = 0; i < parseResults.size(); i += batchSize) {
                int end = Math.min(i + batchSize, parseResults.size());
                List<FileParseResult> batch = parseResults.subList(i, end);
                dbManager.executeInTransactionVoid(conn -> {
                    for (FileParseResult result : batch) {
                        writeParsedFile(result);
                    }
                    return null;
                });
                progress.onProgress("写入索引", Math.min(end, parseResults.size()), parseResults.size());
            }
            progress.onPhaseEnd("写入索引");
            long tDetailWriteEnd = System.currentTimeMillis();

            // 6. 重新统计
            int[] stats = storage.getProjectStats();

            // 更新索引时间戳
            storage.upsertIndexMetadata("last_indexed_at", String.valueOf(System.currentTimeMillis()));
            // 记录本次完整扫描对应的 git HEAD，供 MCP 查询结果判断索引是否落后
            storage.upsertIndexMetadata("last_indexed_commit", GitInfo.headCommit(projectRoot).orElse(""));
            // 标记索引数据格式版本，供健康度评估识别旧版本建立的索引
            storage.upsertIndexMetadata(META_FORMAT_VERSION, INDEX_FORMAT_VERSION);
            // AST 用法回填语义（2.6.3 起）：
            // - ast_usage_version 表示"已对当前版本的全部 Java 文件尝试提取 AST 用法"；
            // - 个别 Java 文件提取失败不会再让标记永不落账（否则每次索引都会全量重解析），
            //   而是记录到 ast_usage_failed_files，下次索引只重试这些文件；
            // - 健康度 / detect_dead_code 会结合失败清单判断证据是否完整，不完整时不输出确定候选。
            storage.upsertIndexMetadata(META_AST_USAGE_VERSION, AST_USAGE_VERSION);
            if (astUsagePendingFiles.isEmpty()) {
                storage.deleteIndexMetadata(META_AST_USAGE_FAILED_FILES);
            } else {
                List<String> sortedPending = new ArrayList<>(astUsagePendingFiles);
                Collections.sort(sortedPending);
                storage.upsertIndexMetadata(META_AST_USAGE_FAILED_FILES, String.join("\n", sortedPending));
            }
            // 记录本次生效的扫描范围指纹，配置变化后健康度评估可识别需要重建
            storage.upsertIndexMetadata(META_SCOPE_FINGERPRINT, scope.fingerprint());
            // 记录建索引时的实际 HEAD 与工作区脏文件摘要（git status 排序后 SHA-256 前 16 位），
            // 后续健康度评估用它与当前 HEAD / 当前脏文件清单比对，切分支、合并或未提交改动都会触发重建提示。
            List<String> dirtyEntries = GitInfo.worktreeDirtyEntries(projectRoot);
            String dirtyDigest = GitInfo.worktreeDigest(dirtyEntries);
            storage.upsertIndexMetadata("last_indexed_commit", GitInfo.headCommit(projectRoot).orElse(""));
            if (dirtyDigest != null) {
                storage.upsertIndexMetadata(META_WORKTREE_DIGEST, dirtyDigest);
                storage.upsertIndexMetadata(META_WORKTREE_DIRTY_FILES, String.valueOf(dirtyEntries.size()));
            } else {
                storage.deleteIndexMetadata(META_WORKTREE_DIGEST);
                storage.deleteIndexMetadata(META_WORKTREE_DIRTY_FILES);
            }
            storage.upsertIndexMetadata(META_SNAPSHOT_KIND, SNAPSHOT_FULL);

            // 7. 完整扫描/重建结束后收缩 WAL 并记录回执（busy 或失败不影响索引结果）
            progress.onPhaseStart("清理 WAL", 0);
            Map<String, Object> maintenance = maintenanceCoordinator.checkpointTruncateInternal("auto_reindex");
            progress.onPhaseEnd("清理 WAL");
            long tEnd = System.currentTimeMillis();

            long durationMs = System.currentTimeMillis() - startTime;
            IndexResult result = new IndexResult(
                totalFiles, toUpdate.size(), toDelete.size(),
                stats[0], stats[1], stats[2], stats[3],
                stats[5], stats[6],
                durationMs, errors, warnings, new ArrayList<>(astUsagePendingFiles), maintenance
            );

            log.info("索引完成: 更新={} 删除={} 耗时={}ms 错误={} 告警={} AST用法待重试={} WAL清理={}",
                toUpdate.size(), toDelete.size(), durationMs, errors.size(), warnings.size(),
                astUsagePendingFiles.size(), maintenance.get("status"));
            log.info("阶段耗时(ms): 扫描={} 哈希={} 解析={} 符号写入={} 详情写入={} 收尾={} 合计={}",
                tScanEnd - startTime, tHashEnd - tScanEnd, tParseEnd - tHashEnd,
                tSymbolWriteEnd - tParseEnd, tDetailWriteEnd - tSymbolWriteEnd, tEnd - tDetailWriteEnd,
                tEnd - startTime);

            return result;
        } finally {
            indexing = false;
            maintenanceLock.unlock();
        }
    }

    /**
     * 阶段 A：解析单个文件（无 DB 操作，可并行）
     */
    private FileParseResult parseFile(Path projectRoot, Path filePath, String cachedSha1) throws Exception {
        String relativePath = projectRoot.relativize(filePath).toString().replace("\\", "/");
        String fileName = filePath.getFileName().toString().toLowerCase();

        String sha1 = (cachedSha1 != null) ? cachedSha1 : Sha1Util.compute(filePath);

        if (fileName.endsWith(".java")) {
            ParseResult parsed = javaParser.parse(relativePath, filePath);
            String packageName = "";
            for (Symbol s : parsed.symbols()) {
                if (s.kind() == Symbol.SymbolKind.CLASS) {
                    int lastDot = s.qualifiedName().lastIndexOf('.');
                    packageName = lastDot > 0 ? s.qualifiedName().substring(0, lastDot) : "";
                    break;
                }
            }
            List<Chunk> chunks = (parsed.cu() != null && parsed.lines() != null)
                ? chunker.chunkFile(relativePath, parsed.cu(), parsed.lines(), packageName)
                : chunker.chunkFile(relativePath, filePath, packageName);
            List<ConfigBinding> configBindings = parsed.cu() != null
                ? ConfigBindingExtractor.extract(parsed.cu(), relativePath)
                : List.of();
            return new FileParseResult(relativePath, fileName, sha1,
                parsed.symbols(), parsed.references(), parsed.calls(),
                chunks, List.of(), List.of(),
                parsed.annotations(), parsed.apiRoutes(), parsed.beanDependencies(),
                parsed.testMappings(), parsed.annotationRefs(), parsed.beanSources(),
                configBindings, parsed.symbolUsages(), parsed.errors());
        } else if (KotlinParserAdapter.isKotlinFile(fileName) && !GradleParser.isGradleFile(fileName)) {
            ParseResult parsed = kotlinParser.parse(relativePath, filePath);
            String packageName = "";
            for (Symbol s : parsed.symbols()) {
                if (s.kind() == Symbol.SymbolKind.CLASS) {
                    int lastDot = s.qualifiedName().lastIndexOf('.');
                    packageName = lastDot > 0 ? s.qualifiedName().substring(0, lastDot) : "";
                    break;
                }
            }
            List<Chunk> chunks = chunker.chunkFile(relativePath, filePath, packageName);
            return new FileParseResult(relativePath, fileName, sha1,
                parsed.symbols(), parsed.references(), parsed.calls(),
                chunks, List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), parsed.errors());
        } else if (ScalaParserAdapter.isScalaFile(fileName)) {
            ParseResult parsed = scalaParser.parse(relativePath, filePath);
            String packageName = "";
            for (Symbol s : parsed.symbols()) {
                if (s.kind() == Symbol.SymbolKind.CLASS) {
                    int lastDot = s.qualifiedName().lastIndexOf('.');
                    packageName = lastDot > 0 ? s.qualifiedName().substring(0, lastDot) : "";
                    break;
                }
            }
            List<Chunk> chunks = chunker.chunkFile(relativePath, filePath, packageName);
            return new FileParseResult(relativePath, fileName, sha1,
                parsed.symbols(), parsed.references(), parsed.calls(),
                chunks, List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), parsed.errors());
        } else if (ShellParserAdapter.isShellFile(fileName)) {
            ParseResult parsed = shellParser.parse(relativePath, filePath);
            List<Chunk> chunks = chunker.chunkFile(relativePath, filePath, "");
            return new FileParseResult(relativePath, fileName, sha1,
                parsed.symbols(), parsed.references(), parsed.calls(),
                chunks, List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), parsed.errors());
        } else if (PomParser.isPomFile(fileName)) {
            List<Dependency> deps = pomParser.parse(relativePath, filePath);
            return new FileParseResult(relativePath, fileName, sha1,
                List.of(), List.of(), List.of(), List.of(), List.of(), deps,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
        } else if (GradleParser.isGradleFile(fileName)) {
            List<Dependency> deps = gradleParser.parse(relativePath, filePath);
            return new FileParseResult(relativePath, fileName, sha1,
                List.of(), List.of(), List.of(), List.of(), List.of(), deps,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
        } else if (AntParser.isAntFile(fileName)) {
            List<Dependency> deps = antParser.parse(relativePath, filePath);
            return new FileParseResult(relativePath, fileName, sha1,
                List.of(), List.of(), List.of(), List.of(), List.of(), deps,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
        } else if (ConfigFileParser.isConfigFile(fileName)) {
            List<ConfigEntry> entries = configFileParser.parse(relativePath, filePath);
            return new FileParseResult(relativePath, fileName, sha1,
                List.of(), List.of(), List.of(), List.of(), entries, List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of());
        }
        return new FileParseResult(relativePath, fileName, sha1,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of());
    }

    /**
     * 仅写入符号（不含引用/调用/注解），用于两阶段写入的第一阶段。
     */
    private void writeFileSymbols(FileParseResult result) throws Exception {
        String relativePath = result.relativePath();
        List<Symbol> oldSymbols = storage.findSymbolsByFile(relativePath);
        Map<String, Symbol> oldSymbolMap = new LinkedHashMap<>();
        for (Symbol s : oldSymbols) {
            oldSymbolMap.put(symbolIdentityKey(s), s);
        }
        Map<String, Symbol> newSymbolMap = new LinkedHashMap<>();
        for (Symbol s : result.symbols()) {
            newSymbolMap.put(symbolIdentityKey(s), s);
        }
        List<Long> symbolIdsToDelete = new ArrayList<>();
        for (Map.Entry<String, Symbol> entry : oldSymbolMap.entrySet()) {
            if (!newSymbolMap.containsKey(entry.getKey())) {
                symbolIdsToDelete.add(entry.getValue().id());
            }
        }
        if (!symbolIdsToDelete.isEmpty()) storage.deleteSymbolsByIds(symbolIdsToDelete);
        List<Symbol> symbolsToInsert = new ArrayList<>();
        for (Map.Entry<String, Symbol> entry : newSymbolMap.entrySet()) {
            if (!oldSymbolMap.containsKey(entry.getKey())) {
                symbolsToInsert.add(entry.getValue());
            }
        }
        if (!symbolsToInsert.isEmpty()) storage.insertSymbols(symbolsToInsert);
    }

    /**
     * 文件内符号去重键。重载方法的 qualifiedName 相同（如 A.log），
     * 因此必须把签名纳入身份，否则同文件的重载会被合并成一个、其余重载从索引里丢失，
     * 依赖 arg_count 收窄的用法解析也会失效。
     */
    private static String symbolIdentityKey(Symbol s) {
        String signature = s.signature() != null ? s.signature().trim() : "";
        return s.qualifiedName() + "|" + s.kind() + "|" + signature;
    }

    /** 只有 Java 文件参与 AST 用法（symbol_usages）提取；其它语言/配置的解析失败不阻塞回填标记。 */
    private static boolean isAstUsageSource(String relativePath) {
        return relativePath != null && relativePath.toLowerCase(java.util.Locale.ROOT).endsWith(".java");
    }

    /** 读取 metadata 中换行分隔的待重试文件清单（忽略空行）。 */
    private static Set<String> parseStoredFileList(String stored) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (stored == null || stored.isBlank()) return out;
        for (String part : stored.split("\n")) {
            String p = part.trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    private void writeParsedFile(FileParseResult result) throws Exception {
        String relativePath = result.relativePath();

        // --- 符号 diff ---
        writeFileSymbols(result);

        // --- 引用：先删旧的，再解析 symbol_id 后批量插入 ---
        // 解析阶段已写入所有文件的符号，本阶段 symbols 表保持稳定；同一文件内同名引用只查一次。
        // 旧实现每次未命中都调用 searchSymbolsByName（LIKE '%name%' 全表扫描 + 排序），
        // 是 1000+ 文件仓库详情写入的主要瓶颈；这里改为精确查找（走 idx_symbols_name）。
        storage.deleteReferencesByFile(relativePath);
        List<Reference> refsToInsert = new ArrayList<>();
        Map<String, Long> refSymbolCache = new HashMap<>();
        for (Reference ref : result.references()) {
            String refName = extractReferenceName(ref.context());
            if (refName == null) continue;
            Long cached = refSymbolCache.get(refName);
            long symbolId;
            if (cached != null) {
                symbolId = cached;
            } else {
                symbolId = storage.findSymbolIdByQualifiedName(refName);
                if (symbolId <= 0) {
                    symbolId = storage.findSymbolIdBySimpleName(refName);
                }
                refSymbolCache.put(refName, symbolId);
            }
            if (symbolId > 0) {
                refsToInsert.add(new Reference(0, symbolId, ref.fromFile(), ref.fromLine(), ref.context()));
            }
        }
        if (!refsToInsert.isEmpty()) storage.insertReferences(refsToInsert);

        // --- 调用：先删旧的，再解析后批量插入 ---
        storage.deleteCallsByFile(relativePath);
        List<Symbol> fileSymbols = storage.findSymbolsByFile(relativePath);
        List<Call> callsToInsert = new ArrayList<>(result.calls().size());
        Map<String, Optional<Symbol>> calleeLookupCache = new HashMap<>();
        for (Call call : result.calls()) {
            String resolvedCallee = call.calleeMethod();
            String resolvedFile = call.calleeFile();
            if (call.calleeFile() == null || call.calleeFile().isEmpty()) {
                try {
                    Optional<Symbol> calleeSymbol = calleeLookupCache.get(resolvedCallee);
                    if (calleeSymbol == null) {
                        calleeSymbol = storage.findSymbolByQualifiedName(resolvedCallee);
                        calleeLookupCache.put(resolvedCallee, calleeSymbol);
                    }
                    if (calleeSymbol.isPresent()) {
                        resolvedCallee = calleeSymbol.get().qualifiedName();
                        resolvedFile = calleeSymbol.get().filePath();
                    } else {
                        Symbol sameFileCallee = resolveSameFileCallee(call.callerMethod(), resolvedCallee, fileSymbols);
                        if (sameFileCallee != null) {
                            resolvedCallee = sameFileCallee.qualifiedName();
                            resolvedFile = sameFileCallee.filePath();
                        }
                    }
                } catch (Exception e) {
                    // 查找失败时保持原值
                }
            }
            callsToInsert.add(new Call(call.id(), call.callerMethod(), call.callerFile(),
                call.callerLine(), resolvedCallee, resolvedFile));
        }
        if (!callsToInsert.isEmpty()) storage.insertCalls(callsToInsert);

        // --- 语法层用法（索引格式 4）：先删本文件的旧用法，再整批写入；目标在查询时解析 ---
        storage.deleteSymbolUsagesByFile(relativePath);
        if (!result.symbolUsages().isEmpty()) {
            storage.insertSymbolUsages(result.symbolUsages());
        }

        // --- 注解：先删旧的，再插入新的 ---
        storage.deleteAnnotationsByFile(relativePath);
        if (!result.annotations().isEmpty() && !result.annotationRefs().isEmpty()) {
            Map<String, Long> symbolIdMap = new LinkedHashMap<>();
            for (Symbol s : fileSymbols) {
                symbolIdMap.put(s.qualifiedName() + "|" + s.kind(), s.id());
            }
            List<Annotation> annotationsToInsert = new ArrayList<>();
            for (var ref : result.annotationRefs()) {
                if (ref.annotationIndex() < result.annotations().size()) {
                    Annotation ann = result.annotations().get(ref.annotationIndex());
                    Long symbolId = symbolIdMap.get(ref.ownerQualifiedName() + "|" + ref.ownerKind());
                    if (symbolId != null) {
                        annotationsToInsert.add(new Annotation(0, symbolId, ann.name(), ann.attributes()));
                    }
                }
            }
            if (!annotationsToInsert.isEmpty()) {
                storage.insertAnnotations(annotationsToInsert);
            }
        }

        // --- 配置绑定：先删旧的，再解析所属符号后插入 ---
        storage.deleteConfigBindingsByFile(relativePath);
        if (!result.configBindings().isEmpty()) {
            List<ConfigBinding> bindingsToInsert = new ArrayList<>();
            for (ConfigBinding binding : result.configBindings()) {
                long symbolId = resolveBindingSymbolId(binding, fileSymbols);
                bindingsToInsert.add(new ConfigBinding(0, symbolId, binding.configKey(), binding.fieldName(),
                    binding.bindingType(), relativePath, binding.startLine()));
            }
            storage.insertConfigBindings(bindingsToInsert);
        }

        // --- API 路由 ---
        storage.deleteApiRoutesByFile(relativePath);
        if (!result.apiRoutes().isEmpty()) {
            Map<String, Long> methodSymbolMap = new LinkedHashMap<>();
            for (Symbol s : fileSymbols) {
                methodSymbolMap.put(s.qualifiedName(), s.id());
            }
            List<ApiRoute> routesToInsert = new ArrayList<>();
            for (ApiRoute route : result.apiRoutes()) {
                long symbolId = route.httpMethod() != null ? routeHandlerSymbolId(fileSymbols, route) : -1;
                if (symbolId > 0) {
                    routesToInsert.add(new ApiRoute(0, symbolId, route.httpMethod(), route.path(),
                        route.basePath(), route.methodPath(), relativePath, route.startLine()));
                }
            }
            if (!routesToInsert.isEmpty()) storage.insertApiRoutes(routesToInsert);
        }

        // --- Bean 依赖 ---
        storage.deleteBeanDependenciesByFile(relativePath);
        if (!result.beanDependencies().isEmpty()) {
            Map<String, Long> beanSymbolMap = new LinkedHashMap<>();
            for (Symbol s : fileSymbols) {
                beanSymbolMap.put(s.qualifiedName(), s.id());
            }
            long classSymbolId = -1;
            for (Symbol s : fileSymbols) {
                if (s.kind() == Symbol.SymbolKind.CLASS) {
                    classSymbolId = s.id();
                    break;
                }
            }
            List<BeanDependency> depsToInsert = new ArrayList<>();
            for (BeanDependency dep : result.beanDependencies()) {
                long beanSymbolId = classSymbolId;
                Long dependsOnSymbolId = null;
                for (Symbol s : fileSymbols) {
                    if (s.name().equals(dep.dependsOnType()) || s.qualifiedName().equals(dep.dependsOnType())) {
                        dependsOnSymbolId = s.id();
                        break;
                    }
                }
                if (beanSymbolId > 0) {
                    depsToInsert.add(new BeanDependency(0, beanSymbolId, dependsOnSymbolId,
                        dep.dependsOnType(), dep.injectionType(), dep.fieldName(),
                        relativePath, dep.startLine()));
                }
            }
            if (!depsToInsert.isEmpty()) storage.insertBeanDependencies(depsToInsert);
        }

        // --- 测试映射 ---
        storage.deleteTestMappingsByFile(relativePath);
        if (!result.testMappings().isEmpty()) {
            List<TestMapping> mappingsToInsert = new ArrayList<>();
            for (TestMapping mapping : result.testMappings()) {
                Long testSymbolId = null;
                Long sourceSymbolId = null;
                for (Symbol s : fileSymbols) {
                    if (s.name().equals(mapping.testClassName())) {
                        testSymbolId = s.id();
                    }
                    if (s.name().equals(mapping.sourceClassName())) {
                        sourceSymbolId = s.id();
                    }
                }
                // test_symbol_id 是 NOT NULL 外键；解析器可能给不出匹配的测试类符号，
                // 此时不能写入哨兵 0，否则严格外键校验会让整批索引事务回滚。
                if (testSymbolId != null && testSymbolId > 0) {
                    mappingsToInsert.add(new TestMapping(0, testSymbolId, sourceSymbolId,
                        mapping.testClassName(), mapping.sourceClassName(),
                        mapping.mappingType(), relativePath));
                }
            }
            if (!mappingsToInsert.isEmpty()) storage.insertTestMappings(mappingsToInsert);
        }

        // --- 块 diff ---
        if (!result.chunks().isEmpty()) {
            List<Chunk> oldChunks = storage.findChunksByFile(relativePath);
            Map<String, Chunk> oldChunkMap = new LinkedHashMap<>();
            for (Chunk c : oldChunks) {
                oldChunkMap.put(c.type() + "|" + c.className() + "|" + c.name(), c);
            }
            Map<String, Chunk> newChunkMap = new LinkedHashMap<>();
            for (Chunk c : result.chunks()) {
                newChunkMap.put(c.type() + "|" + c.className() + "|" + c.name(), c);
            }
            List<Long> chunkIdsToDelete = new ArrayList<>();
            for (Map.Entry<String, Chunk> entry : oldChunkMap.entrySet()) {
                if (!newChunkMap.containsKey(entry.getKey())) {
                    chunkIdsToDelete.add(entry.getValue().id());
                }
            }
            if (!chunkIdsToDelete.isEmpty()) storage.deleteChunksByIds(chunkIdsToDelete);
            List<Chunk> chunksToInsert = new ArrayList<>();
            for (Map.Entry<String, Chunk> entry : newChunkMap.entrySet()) {
                if (!oldChunkMap.containsKey(entry.getKey())) {
                    chunksToInsert.add(entry.getValue());
                }
            }
            if (!chunksToInsert.isEmpty()) storage.insertChunks(chunksToInsert);
        }

        // --- 配置文件 diff ---
        if (!result.configEntries().isEmpty()) {
            writeConfigEntries(relativePath, result.configEntries());
        }

        // --- 依赖文件 diff ---
        if (!result.dependencies().isEmpty()) {
            writeDependencies(relativePath, result.dependencies());
        }

        // 更新文件元信息
        Path absPath = config.getProjectRoot().resolve(relativePath);
        long size = Files.size(absPath);
        long lastModified = Files.getLastModifiedTime(absPath).toMillis();
        FileMeta meta = new FileMeta(relativePath, size, lastModified, result.sha1(), 0, System.currentTimeMillis());
        storage.upsertFileMeta(meta);

        // --- 代码度量：计算复杂度并存储 ---
        calculateAndStoreCodeMetrics(relativePath, absPath, result.symbols(), result.chunks());

        log.debug("写入完成: {}", relativePath);
    }

    /**
     * 把“没有显式接收者类型”的调用（裸方法名、this.method）解析到当前文件的同名方法符号：
     * 优先调用者所在类的同名方法；否则仅当本文件只有一个同名 METHOD 时采用。
     * 其他对象上的调用（service.foo / Scope::foo）不做猜测，保留名称级调用边，
     * 由调用图做宽松匹配并明确标注可能误关联不同类的同名方法。
     */
    private Symbol resolveSameFileCallee(String callerMethod, String calleeName, List<Symbol> fileSymbols) {
        if (callerMethod == null || calleeName == null) return null;
        String simple;
        if (calleeName.startsWith("this.") && calleeName.length() > "this.".length()) {
            simple = calleeName.substring("this.".length());
        } else if (calleeName.matches("[A-Za-z_$][\\w$]*")) {
            simple = calleeName;
        } else {
            return null;
        }
        String callerClass = callerMethod.contains(".")
            ? callerMethod.substring(0, callerMethod.lastIndexOf('.')) : callerMethod;
        Symbol unique = null;
        int matches = 0;
        for (Symbol s : fileSymbols) {
            if (s.kind() != Symbol.SymbolKind.METHOD || !simple.equals(s.name())) continue;
            if (s.qualifiedName().equals(callerClass + "." + simple)) return s;
            unique = s;
            matches++;
        }
        return matches == 1 ? unique : null;
    }

    /**
     * 为配置绑定定位所属符号：@ConfigurationProperties / @Value 先按名称与行号邻近匹配字段或方法；
     * Environment 读取点按行号落在方法体内匹配。无法定位时返回 0（保留绑定记录，用 file:line 定位）。
     */
    private long resolveBindingSymbolId(ConfigBinding binding, List<Symbol> fileSymbols) {
        if (!ConfigBindingExtractor.TYPE_ENVIRONMENT.equals(binding.bindingType())) {
            Symbol best = null;
            int bestDistance = Integer.MAX_VALUE;
            for (Symbol s : fileSymbols) {
                if (!s.name().equals(binding.fieldName())) continue;
                if (s.kind() != Symbol.SymbolKind.FIELD && s.kind() != Symbol.SymbolKind.METHOD) continue;
                int distance = Math.abs(s.startLine() - binding.startLine());
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = s;
                }
            }
            if (best != null) return best.id();
        }
        Symbol best = null;
        int bestSpan = Integer.MAX_VALUE;
        for (Symbol s : fileSymbols) {
            if (s.kind() != Symbol.SymbolKind.METHOD) continue;
            if (binding.startLine() < s.startLine() || binding.startLine() > s.endLine()) continue;
            int span = s.endLine() - s.startLine();
            if (span < bestSpan) {
                bestSpan = span;
                best = s;
            }
        }
        return best != null ? best.id() : 0;
    }

    /**
     * 计算并存储代码度量（圈复杂度）
     */
    private void calculateAndStoreCodeMetrics(String relativePath, Path filePath,
                                               List<Symbol> symbols, List<Chunk> chunks) {
        try {
            String content = Files.readString(filePath);

            Map<String, List<Chunk>> classChunks = new LinkedHashMap<>();
            for (Chunk c : chunks) {
                if (c.className() != null && !c.className().isEmpty()) {
                    classChunks.computeIfAbsent(c.className(), k -> new ArrayList<>()).add(c);
                }
            }

            for (Symbol sym : symbols) {
                if (sym.kind() != Symbol.SymbolKind.CLASS) continue;

                String className = sym.name();
                List<Chunk> classChunkList = classChunks.getOrDefault(className, List.of());

                int methodCount = 0;
                int fieldCount = 0;
                int linesOfCode = 0;
                int totalComplexity = 0;

                for (Chunk c : classChunkList) {
                    if (c.type().name().equals("METHOD")) {
                        methodCount++;
                        linesOfCode += c.endLine() - c.startLine() + 1;
                        int cc = ComplexityAnalyzer.calculateCyclomaticComplexity(content, c.startLine(), c.endLine());
                        totalComplexity += cc;
                    } else if (c.type().name().equals("FIELD")) {
                        fieldCount++;
                    }
                }

                CodeMetrics metrics = new CodeMetrics(
                    0, null, relativePath, className,
                    "",
                    linesOfCode, methodCount, fieldCount,
                    totalComplexity, System.currentTimeMillis()
                );
                storage.upsertCodeMetrics(metrics);
            }
        } catch (Exception e) {
            log.debug("计算代码度量失败: {}", relativePath, e);
        }
    }

    /**
     * api_routes.symbol_id 指向真正的 handler METHOD（旧版本错误地指向 CLASS）。
     * 路由 startLine 与方法符号 startLine 来自同一 JavaParser 节点，优先精确匹配；对解析差异回退为
     * “起始行不晚于路由且包含该行的最内层方法”。查询侧仍需兼容旧索引里的 class symbolId。
     */
    private static long routeHandlerSymbolId(List<Symbol> fileSymbols, ApiRoute route) {
        Symbol best = null;
        for (Symbol s : fileSymbols) {
            if (s.kind() != Symbol.SymbolKind.METHOD) continue;
            if (s.startLine() == route.startLine()) return s.id();
            if (s.startLine() <= route.startLine() && s.endLine() >= route.startLine()
                    && (best == null || s.startLine() > best.startLine())) {
                best = s;
            }
        }
        return best != null ? best.id() : -1;
    }

    /**
     * 配置文件 diff 写入（纯 DB 操作）
     */
    private void writeConfigEntries(String relativePath, List<ConfigEntry> newEntries) throws Exception {
        List<ConfigEntry> oldEntries = storage.findConfigEntriesByFile(relativePath);

        Map<String, ConfigEntry> oldMap = new LinkedHashMap<>();
        for (ConfigEntry e : oldEntries) {
            oldMap.put(e.key(), e);
        }

        Map<String, ConfigEntry> newMap = new LinkedHashMap<>();
        for (ConfigEntry e : newEntries) {
            newMap.put(e.key(), e);
        }

        // 注意：config_entries 表对 (file_path, key) 没有唯一约束，insertConfigEntries 也是纯 INSERT。
        // 因此"值发生变化的已有 key"必须先删除旧行（含旧库里可能存在的重复行）再插入新行，否则会留下陈旧/重复配置项。
        // 旧库中 value IS NULL 的行是合法的（如空 volume、未加引号的 YAML on: 被解析为布尔键等），
        // 比较必须 null-safe（报告 2026-12-19 P0：old.value().equals(...) 对旧 NULL 行抛 NPE）。
        List<String> keysToDelete = new ArrayList<>();
        List<ConfigEntry> entriesToUpsert = new ArrayList<>();
        for (Map.Entry<String, ConfigEntry> entry : newMap.entrySet()) {
            ConfigEntry old = oldMap.get(entry.getKey());
            if (old == null) {
                entriesToUpsert.add(entry.getValue());
            } else if (!java.util.Objects.equals(old.value(), entry.getValue().value())) {
                keysToDelete.add(entry.getKey());
                entriesToUpsert.add(entry.getValue());
            }
        }
        for (String key : oldMap.keySet()) {
            if (!newMap.containsKey(key) && !keysToDelete.contains(key)) {
                keysToDelete.add(key);
            }
        }

        if (!keysToDelete.isEmpty()) {
            storage.deleteConfigEntriesByKeys(relativePath, keysToDelete);
        }
        if (!entriesToUpsert.isEmpty()) {
            storage.insertConfigEntries(entriesToUpsert);
        }
    }

    /**
     * 依赖文件 diff 写入（纯 DB 操作）
     */
    private void writeDependencies(String relativePath, List<Dependency> newDeps) throws Exception {
        List<Dependency> oldDeps = storage.findDependenciesByFile(relativePath);

        Map<String, Dependency> oldMap = new LinkedHashMap<>();
        for (Dependency d : oldDeps) {
            oldMap.put(d.groupId() + ":" + d.artifactId(), d);
        }

        Map<String, Dependency> newMap = new LinkedHashMap<>();
        for (Dependency d : newDeps) {
            newMap.put(d.groupId() + ":" + d.artifactId(), d);
        }

        List<String> keysToDelete = new ArrayList<>();
        for (String key : oldMap.keySet()) {
            if (!newMap.containsKey(key)) {
                keysToDelete.add(key);
            }
        }

        List<Dependency> depsToInsert = new ArrayList<>();
        for (Map.Entry<String, Dependency> entry : newMap.entrySet()) {
            if (!oldMap.containsKey(entry.getKey())) {
                depsToInsert.add(entry.getValue());
            }
        }

        if (!keysToDelete.isEmpty()) {
            storage.deleteDependenciesByKeys(relativePath, keysToDelete);
        }
        if (!depsToInsert.isEmpty()) {
            storage.insertDependencies(depsToInsert);
        }
    }

    /**
     * 扫描项目目录，按文件类型分类
     */
    private void scanFiles(Path root,
                           ProjectScope scope,
                           List<Path> javaFiles,
                           List<Path> kotlinFiles,
                           List<Path> scalaFiles,
                           List<Path> shellFiles,
                           List<Path> configFileFiles,
                           List<Path> pomFiles,
                           List<Path> gradleFiles,
                           List<Path> antFiles) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                String relativeDir = root.relativize(dir).toString().replace("\\", "/");
                if (scope.isExcludedDirectory(relativeDir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.size() > config.getMaxFileSizeKB() * 1024L) {
                    return FileVisitResult.CONTINUE;
                }

                String relativePath = root.relativize(file).toString().replace("\\", "/");
                // 统一范围：exclude_patterns / .gitignore 排除，include_patterns 白名单（默认覆盖全部已支持语言）
                if (!scope.isIndexable(relativePath)) {
                    return FileVisitResult.CONTINUE;
                }

                String fileName = file.getFileName().toString().toLowerCase();

                if (fileName.endsWith(".java")) {
                    javaFiles.add(file);
                } else if (!config.isIndexNonJavaSources()) {
                    // 默认只索引 Java 与配置/构建文件；Kotlin/Scala/Shell 需显式 index_non_java_sources=true
                    if (ConfigFileParser.isConfigFile(fileName)) {
                        configFileFiles.add(file);
                    } else if (PomParser.isPomFile(fileName)) {
                        pomFiles.add(file);
                    } else if (GradleParser.isGradleFile(fileName)) {
                        gradleFiles.add(file);
                    } else if (AntParser.isAntFile(fileName)) {
                        antFiles.add(file);
                    }
                } else if (KotlinParserAdapter.isKotlinFile(fileName) && !GradleParser.isGradleFile(fileName)) {
                    kotlinFiles.add(file);
                } else if (ScalaParserAdapter.isScalaFile(fileName)) {
                    scalaFiles.add(file);
                } else if (ShellParserAdapter.isShellFile(fileName)) {
                    shellFiles.add(file);
                } else if (ConfigFileParser.isConfigFile(fileName)) {
                    configFileFiles.add(file);
                } else if (PomParser.isPomFile(fileName)) {
                    pomFiles.add(file);
                } else if (GradleParser.isGradleFile(fileName)) {
                    gradleFiles.add(file);
                } else if (AntParser.isAntFile(fileName)) {
                    antFiles.add(file);
                }

                return FileVisitResult.CONTINUE;
            }
        });
    }

    public boolean isIndexing() {
        return indexing;
    }

    /** 维护状态与最近一次回执快照：{state: idle|checkpointing, last: 回执或 null}。 */
    public Map<String, Object> maintenanceSnapshot() {
        return maintenanceCoordinator.snapshot();
    }

    /**
     * 执行显式维护动作（与索引共享项目维护锁）。并发索引/维护进行中时抛出 {@link ProjectBusyException}。
     */
    public Map<String, Object> runMaintenance(String action) {
        return maintenanceCoordinator.run(action, maintenanceLock, "manual");
    }

    /**
     * 从引用上下文中提取被引用的类型/类名
     */
    private String extractReferenceName(String context) {
        if (context == null) return null;
        // "import com.foo.Bar" -> "com.foo.Bar"
        if (context.startsWith("import ")) {
            return context.substring(7).trim();
        }
        // "type Bar" -> "Bar"
        if (context.startsWith("type ")) {
            return context.substring(5).trim();
        }
        return context.trim();
    }

    /**
     * 增量索引指定的文件列表（用于 FileWatcher/EventFileWatcher 后台更新）
     *
     * @return 实际纳入处理（通过扫描范围过滤）的文件数；空列表或索引/维护进行中时返回 0
     */
    public int incrementalReindex(List<Path> files) {
        return runIncremental(files, false);
    }

    /**
     * 自动刷新用的增量索引：在 {@link #incrementalReindex(List)} 处理完检测出的全部变更文件后，
     * 把 HEAD / 工作区脏摘要 / 扫描范围指纹同步为完成时刻的真实值，使健康度评估能在刷新后判定为 fresh。
     * 仅适用于调用方已覆盖全部变更路径（含删除）的场景；其他情况应走 {@link #index()} 全量重建。
     *
     * @return 实际纳入处理的文件数；空列表或索引/维护进行中时返回 0
     */
    public int incrementalRefresh(List<Path> files) {
        return runIncremental(files, true);
    }

    private int runIncremental(List<Path> files, boolean syncReadinessMetadata) {
        if (files == null || files.isEmpty()) return 0;

        // 索引或显式维护（如 WAL checkpoint）进行中时跳过本次增量更新，下一次事件会重试
        if (!maintenanceLock.tryLock()) {
            log.warn("索引或维护正在进行中，跳过增量更新");
            return 0;
        }
        indexing = true;
        int scopedCount = 0;
        try {
            Path projectRoot = config.getProjectRoot();
            try {
                // 增量更新前尽量读取最新扫描范围；非法配置沿用上一次有效值，不阻塞文件监听
                ConfigLoader.reloadScope(config);
            } catch (Exception e) {
                log.warn("重新加载扫描范围配置失败，沿用上一次有效范围: {}", e.getMessage());
            }
            ProjectScope scope = ProjectScope.forIndex(projectRoot, config);
            Map<String, String> sha1Cache = new HashMap<>();

            List<Path> scopedFiles = new ArrayList<>();
            for (Path file : files) {
                try {
                    if (!file.toAbsolutePath().normalize().startsWith(projectRoot.toAbsolutePath().normalize())) {
                        continue;
                    }
                    String relativePath = projectRoot.relativize(file).toString().replace("\\", "/");
                    if (!scope.isIndexable(relativePath)) {
                        log.debug("跳过范围之外的增量文件: {}", relativePath);
                        continue;
                    }
                    scopedFiles.add(file);
                    sha1Cache.put(relativePath, Sha1Util.compute(file));
                } catch (Exception e) {
                    log.warn("计算 SHA-1 失败: {}", file, e);
                }
            }
            scopedCount = scopedFiles.size();

            // Phase A: 并行解析
            List<FileParseResult> parseResults = new ArrayList<>();
            for (Path file : scopedFiles) {
                try {
                    String relPath = projectRoot.relativize(file).toString().replace("\\", "/");
                    FileParseResult result = parseFile(projectRoot, file, sha1Cache.get(relPath));
                    parseResults.add(result);
                } catch (Exception e) {
                    log.error("解析文件失败: {}", file, e);
                }
            }

            // Phase B: 两阶段写入 - 先写所有符号，再写引用/调用/注解
            for (FileParseResult result : parseResults) {
                try {
                    dbManager.executeInTransactionVoid(conn -> {
                        writeFileSymbols(result);
                        return null;
                    });
                } catch (Exception e) {
                    if (DatabaseManager.isBusyError(e)) {
                        // 忙锁不是可跳过的单文件错误：静默继续会让任务以“成功”收尾但索引缺文件，交给 job 级重试
                        throw busyDuringIncremental(e);
                    }
                    log.error("写入符号失败: {}", result.relativePath(), e);
                }
            }
            for (FileParseResult result : parseResults) {
                try {
                    dbManager.executeInTransactionVoid(conn -> {
                        writeParsedFile(result);
                        return null;
                    });
                } catch (Exception e) {
                    if (DatabaseManager.isBusyError(e)) {
                        throw busyDuringIncremental(e);
                    }
                    log.error("写入文件失败: {}", result.relativePath(), e);
                }
            }

            // 清理已删除的文件
            cleanupDeletedFiles(projectRoot, scope);

            // 更新索引时间戳
            try {
                storage.upsertIndexMetadata("last_indexed_at", String.valueOf(System.currentTimeMillis()));
                // #44：局部增量不再清空 last_indexed_commit，避免健康度退化为永远 last_indexed_commit=null。
                // - watcher 增量（syncReadinessMetadata=false）：保留上一次全量/自动刷新记录的 base commit。
                //   * HEAD 未变（同一提交上的未提交编辑）：保留的 commit == HEAD，且下面同步当前工作区脏摘要/计数，
                //     健康度可以评估为 fresh，不再因「17 个脏文件 vs 8 个脏文件」的记录错位反复要求手动 reindex；
                //   * HEAD 已变（提交/切分支/合并）：保留的旧 commit != HEAD，健康度仍判 behindHead → stale，
                //     触发自动刷新做全量或补齐增量，来源重新对齐。
                //   * 此前从未记录过 commit（null）时保持 null，negative_claim_safe 由来源可核对性单独拒绝。
                // - 自动刷新增量（syncReadinessMetadata=true）：本次已覆盖检测出的全部变更路径，
                //   写回完成时刻的 HEAD / 扫描范围指纹 / 工作区脏摘要 / 格式版本，与全量索引末尾写入的元数据一致。
                List<String> dirtyEntries = GitInfo.worktreeDirtyEntries(projectRoot);
                String dirtyDigest = GitInfo.worktreeDigest(dirtyEntries);
                if (syncReadinessMetadata) {
                    storage.upsertIndexMetadata("last_indexed_commit", GitInfo.headCommit(projectRoot).orElse(""));
                    storage.upsertIndexMetadata(META_SCOPE_FINGERPRINT, scope.fingerprint());
                    storage.upsertIndexMetadata(META_FORMAT_VERSION, INDEX_FORMAT_VERSION);
                    storage.upsertIndexMetadata(META_AST_USAGE_VERSION, AST_USAGE_VERSION);
                    storage.upsertIndexMetadata(META_SNAPSHOT_KIND, SNAPSHOT_REFRESH_INCREMENTAL);
                } else {
                    storage.upsertIndexMetadata(META_SNAPSHOT_KIND, SNAPSHOT_WATCHER_INCREMENTAL);
                }
                // watcher 增量与自动刷新增量都同步工作区脏摘要/计数，消除「索引记录 N 个脏文件」的过期错位。
                if (dirtyDigest != null) {
                    storage.upsertIndexMetadata(META_WORKTREE_DIGEST, dirtyDigest);
                    storage.upsertIndexMetadata(META_WORKTREE_DIRTY_FILES, String.valueOf(dirtyEntries.size()));
                } else {
                    storage.deleteIndexMetadata(META_WORKTREE_DIGEST);
                    storage.deleteIndexMetadata(META_WORKTREE_DIRTY_FILES);
                }
            } catch (Exception e) {
                if (DatabaseManager.isBusyError(e)) {
                    throw busyDuringIncremental(e);
                }
                log.warn("更新索引时间戳失败", e);
            }
            // 注意：增量更新不执行 TRUNCATE checkpoint（文件监听/IDE 常驻连接下会频繁 busy），
            // WAL 增长由 PRAGMA wal_autocheckpoint=1000 控制；彻底收缩由显式维护 action=checkpoint_truncate 完成。

            log.info("增量索引完成: {} 个文件（提交 {}，范围外跳过 {}）", scopedFiles.size(), files.size(), files.size() - scopedFiles.size());
        } finally {
            indexing = false;
            maintenanceLock.unlock();
        }
        return scopedCount;
    }

    /** 增量刷新中的 SQLite 忙锁不能仅记录日志后继续，否则会以“成功”收尾；转为运行时异常交给后台 job 重试。 */
    private static RuntimeException busyDuringIncremental(Exception e) {
        return new IllegalStateException("增量刷新遇到 SQLite 忙锁，需要重试: " + e.getMessage(), e);
    }

    /**
     * 清理已删除的文件：检查 file_meta 中存在但磁盘上不存在的文件
     */
    private void cleanupDeletedFiles(Path projectRoot, ProjectScope scope) {
        try {
            var allFileMeta = storage.findAllFileMeta();
            int deleted = 0;
            for (var meta : allFileMeta.values()) {
                Path filePath = projectRoot.resolve(meta.filePath());
                boolean outOfScope = scope != null && !scope.isIndexable(meta.filePath());
                if (!java.nio.file.Files.exists(filePath) || outOfScope) {
                    storage.deleteAllByFile(meta.filePath());
                    deleted++;
                }
            }
            if (deleted > 0) {
                log.info("清理了 {} 个已删除文件的索引", deleted);
            }
        } catch (Exception e) {
            log.warn("清理删除文件失败", e);
        }
    }

}
