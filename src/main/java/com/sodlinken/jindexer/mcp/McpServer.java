package com.sodlinken.jindexer.mcp;

import com.google.gson.*;
import com.sodlinken.jindexer.analysis.ConfigBehaviorAnalyzer;
import com.sodlinken.jindexer.analysis.ConditionalBeanEvaluator;
import com.sodlinken.jindexer.analysis.DeadCodeDetector;
import com.sodlinken.jindexer.analysis.ImpactPathsAnalyzer;
import com.sodlinken.jindexer.analysis.ImpactTestsAnalyzer;
import com.sodlinken.jindexer.analysis.UsageResolver;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.EventFileWatcher;
import com.sodlinken.jindexer.indexer.IndexHealthAssessor;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.indexer.ModuleDiscovery;
import com.sodlinken.jindexer.indexer.PollingFileWatcher;
import com.sodlinken.jindexer.indexer.ProgressListener;
import com.sodlinken.jindexer.model.*;
import com.sodlinken.jindexer.parser.ConfigBindingExtractor;
import com.sodlinken.jindexer.search.CodeSearchEngine;
import com.sodlinken.jindexer.search.SearchProvider;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.GitInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * MCP Server：JSON-RPC over stdio 实现
 * 支持单项目和多项目模式，注册9个工具
 */
public class McpServer {

    private static final Logger log = LoggerFactory.getLogger(McpServer.class);
    private static final Gson gson = new GsonBuilder().create();
    /** 信封需要显式输出 "next": null / "commit": null 等字段（Gson 默认会丢弃 Map 中的 null 值）。 */
    private static final Gson FACADE_GSON = new GsonBuilder().serializeNulls().create();

    private final Config config;
    private final Map<String, ProjectContext> projects = new LinkedHashMap<>();
    private final Map<String, Object> fileWatchers = new LinkedHashMap<>(); // EventFileWatcher 或 PollingFileWatcher
    private final Map<String, IndexHealthAssessor> healthAssessors = new LinkedHashMap<>();
    private final Map<String, ReindexJob> reindexJobs = new ConcurrentHashMap<>();
    private final Map<String, ReindexJob> activeJobsByProject = new ConcurrentHashMap<>();
    /** #43：最近一次成功生成的 overview 项目快照（仅内存）。索引写入期间 /v1/overview 降级返回它，不触碰 SQLite。 */
    private final Map<String, Map<String, Object>> lastOverviewSnapshots = new ConcurrentHashMap<>();
    /**
     * #43 补丁：/v1/overview 的内部总时间预算（毫秒）。小于控制面 HTTP 只读硬超时，
     * 让总览在任何单个项目读库/健康度评估被拖慢时仍能按项目隔离降级并返回 200，而不是整包 503。
     * 0 表示不设内部预算（沿用旧的逐项目同步读取）。
     */
    private final long overviewBudgetMs;
    /** 总览内部预算相对控制面只读硬超时的安全余量（留给 JSON 序列化与 HTTP 写出）。 */
    private static final long OVERVIEW_TIMEOUT_MARGIN_MS = 250L;
    /** 自动刷新冷却：同一项目两次自动调度尝试的最小间隔（毫秒）。 */
    static final long DEFAULT_AUTO_REFRESH_COOLDOWN_MS = 15_000L;
    /** core 档入口对增量刷新可吸收的默认等待预算（毫秒）。#45 起对任意规模的增量生效，不再按变更文件数限流。 */
    static final long DEFAULT_CORE_INCREMENTAL_WAIT_MS = 3_000L;
    /** 超过该等待预算上限的配置会被截断，避免单次工具调用被长时间阻塞。 */
    static final long MAX_CORE_INCREMENTAL_WAIT_MS = 30_000L;
    /** #45：后台刷新仍在进行时给调用方的建议重试间隔（毫秒，仅作 next_retry_after_ms 的提示值）。 */
    static final long REFRESH_RUNNING_RETRY_HINT_MS = 1_000L;
    /** 后台任务因 SQLite 忙锁整体重跑的最大尝试次数（含首次）。 */
    private static final int JOB_BUSY_MAX_ATTEMPTS = 3;
    /** 后台任务忙锁重跑的基础退避毫秒数，按已失败次数线性递增。 */
    private static final long JOB_BUSY_BACKOFF_MS = 250L;
    private final long autoRefreshCooldownMs;
    private final java.util.function.LongSupplier autoRefreshClock;
    private final long coreIncrementalWaitMs;
    private final Map<String, Long> autoRefreshLastAttemptAt = new ConcurrentHashMap<>();
    /** detection 取值中可以用增量刷新覆盖的类型；其余（legacy/scope_changed/ast 元数据缺失等）走全量。 */
    private static final Set<String> INCREMENTAL_REFRESH_DETECTIONS = Set.of(
        "git_commit_and_mtime", "worktree_changed", "mtime");
    /** 索引状态类工具不附加 index_notice（它们本身就是状态/索引控制入口，不返回查询结果） */
    private static final Set<String> NO_NOTICE_TOOLS = Set.of(
        "health", "index_status", "list_projects", "list_modules", "reindex", "search_all_projects");
    private String defaultProjectName;
    private final long startTime = System.currentTimeMillis();
    /** 本地索引控制面（仅回环地址，供 IDE 插件/控制台与 MCP 工具共享同一任务表） */
    private volatile IndexControlServer controlServer;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final DataInputStream dataIn;
    private final BufferedWriter writer;
    private volatile boolean running = true;
    private volatile boolean initialized = false;
    private final java.util.concurrent.atomic.AtomicInteger pendingTasks = new java.util.concurrent.atomic.AtomicInteger(0);

    public McpServer(Config config) {
        this(config, DEFAULT_AUTO_REFRESH_COOLDOWN_MS, System::currentTimeMillis);
    }

    /** 测试用：可注入自动刷新冷却时长与时钟（包级可见）。 */
    McpServer(Config config, long autoRefreshCooldownMs, java.util.function.LongSupplier autoRefreshClock) {
        this(config, autoRefreshCooldownMs, autoRefreshClock, DEFAULT_CORE_INCREMENTAL_WAIT_MS);
    }

    /** 测试用：额外注入 core 档小增量刷新的有限等待预算（毫秒，内部有硬上限）。 */
    McpServer(Config config, long autoRefreshCooldownMs, java.util.function.LongSupplier autoRefreshClock,
              long coreIncrementalWaitMs) {
        this(config, autoRefreshCooldownMs, autoRefreshClock, coreIncrementalWaitMs, resolveOverviewBudgetMs());
    }

    /** 测试用：显式注入 /v1/overview 的内部时间预算（毫秒，<=0 表示关闭内部预算）。 */
    McpServer(Config config, long autoRefreshCooldownMs, java.util.function.LongSupplier autoRefreshClock,
              long coreIncrementalWaitMs, long overviewBudgetMs) {
        this.config = config;
        this.autoRefreshCooldownMs = autoRefreshCooldownMs;
        this.autoRefreshClock = autoRefreshClock;
        this.coreIncrementalWaitMs = Math.max(0L, Math.min(coreIncrementalWaitMs, MAX_CORE_INCREMENTAL_WAIT_MS));
        this.overviewBudgetMs = Math.max(0L, overviewBudgetMs);

        if (config.isMultiProject()) {
            // 多项目模式：每个项目使用自己的 .jindexer/ 作为数据目录
            String dataDirName = config.getDataDir().getFileName().toString(); // "jindexer" or ".jindexer"
            for (Config.Project proj : config.getProjects()) {
                Config projConfig = createProjectConfig(proj.root(), dataDirName);
                log.info("加载项目 {}: root={}, dbPath={}", proj.name(), proj.root(), projConfig.getDbPath());
                projects.put(proj.name(), ProjectContext.create(projConfig));
            }
            defaultProjectName = config.getProjects().get(0).name();
            log.info("多项目模式: {} 个项目, 默认项目={}", projects.size(), defaultProjectName);
        } else if (config.isAutoDiscover()) {
            // 自动发现多模块模式
            String dataDirName = config.getDataDir().getFileName().toString();
            java.util.List<Path> modules = ModuleDiscovery.discover(config);
            for (int i = 0; i < modules.size(); i++) {
                Path modulePath = modules.get(i);
                String name = modulePath.equals(config.getProjectRoot()) ? "root" : modulePath.getFileName().toString();
                Config projConfig = createProjectConfig(modulePath, dataDirName);
                log.info("自动发现模块 {}: root={}", name, modulePath);
                projects.put(name, ProjectContext.create(projConfig));
            }
            defaultProjectName = projects.keySet().iterator().next();
            log.info("自动发现模式: {} 个模块, 默认模块={}", projects.size(), defaultProjectName);
        } else {
            // 单项目模式（向后兼容）：以项目根目录名作为项目名
            Path root = config.getProjectRoot();
            String name = root != null && root.getFileName() != null ? root.getFileName().toString() : "default";
            projects.put(name, ProjectContext.create(config));
            defaultProjectName = name;
            log.info("单项目模式: projectName={}, projectRoot={}", name, config.getProjectRoot());
        }

        // 每个项目一个索引健康度评估器（空索引 / HEAD 落后 / 工作区变更提示）
        for (var entry : projects.entrySet()) {
            healthAssessors.put(entry.getKey(), new IndexHealthAssessor(entry.getValue().config(), entry.getValue().storage()));
        }

        // 初始化文件监听器
        initFileWatchers();

        this.dataIn = new DataInputStream(System.in);
        this.writer = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
    }

    /**
     * 为每个项目创建文件监听器
     */
    private void initFileWatchers() {
        if (!config.isWatchEnabled()) return;

        for (var entry : projects.entrySet()) {
            String projectName = entry.getKey();
            ProjectContext ctx = entry.getValue();
            Indexer indexer = ctx.indexer();

            if ("event".equals(config.getWatchMode())) {
                EventFileWatcher watcher = new EventFileWatcher(ctx.config(), indexer, ctx.storage());
                fileWatchers.put(projectName, watcher);
            } else {
                PollingFileWatcher watcher = new PollingFileWatcher(ctx.config(), indexer, ctx.storage());
                fileWatchers.put(projectName, watcher);
            }
        }
    }

    /**
     * 为子模块创建 Config
     */
    private Config createProjectConfig(Path modulePath, String dataDirName) {
        Config projConfig = new Config();
        projConfig.setProjectRoot(modulePath);
        projConfig.setDataDir(modulePath.resolve(dataDirName));
        projConfig.setDbName(config.getDbName());
        projConfig.setExtractJavadoc(config.isExtractJavadoc());
        projConfig.setFollowSymlinks(config.isFollowSymlinks());
        projConfig.setMaxFileSizeKB(config.getMaxFileSizeKB());
        projConfig.setIndexingThreads(config.getIndexingThreads());
        projConfig.setWatchEnabled(config.isWatchEnabled());
        projConfig.setWatchMode(config.getWatchMode());
        projConfig.setWatchIntervalSeconds(config.getWatchIntervalSeconds());
        projConfig.setWatchDebounceMs(config.getWatchDebounceMs());
        projConfig.setWatchExclude(config.getWatchExclude());
        projConfig.setIncludePatterns(config.getIncludePatterns());
        projConfig.setExcludePatterns(config.getExcludePatterns());
        projConfig.setRespectGitignore(config.isRespectGitignore());
        projConfig.setAutoIndexOnStart(config.isAutoIndexOnStart());
        projConfig.setAutoRefresh(config.isAutoRefresh());
        projConfig.setIndexNonJavaSources(config.isIndexNonJavaSources());
        return projConfig;
    }

    /**
     * 启动所有文件监听器
     */
    private void startFileWatchers() {
        for (var entry : fileWatchers.entrySet()) {
            String projectName = entry.getKey();
            Object watcher = entry.getValue();
            try {
                if (watcher instanceof EventFileWatcher efw) {
                    efw.start();
                } else if (watcher instanceof PollingFileWatcher pfw) {
                    pfw.start();
                }
                log.info("项目 '{}' 文件监听器已启动", projectName);
            } catch (Exception e) {
                log.warn("项目 '{}' 文件监听器启动失败: {}", projectName, e.getMessage());
            }
        }
    }

    /**
     * 停止所有文件监听器
     */
    private void stopFileWatchers() {
        for (var entry : fileWatchers.entrySet()) {
            String projectName = entry.getKey();
            Object watcher = entry.getValue();
            try {
                if (watcher instanceof EventFileWatcher efw) {
                    efw.stop();
                } else if (watcher instanceof PollingFileWatcher pfw) {
                    pfw.stop();
                }
                log.info("项目 '{}' 文件监听器已停止", projectName);
            } catch (Exception e) {
                log.warn("项目 '{}' 文件监听器停止失败: {}", projectName, e.getMessage());
            }
        }
        fileWatchers.clear();
    }

    /**
     * 启动 MCP 服务
     */
    public void start() {
        try {
            log.info("MCP Server 已启动, {} 个项目已加载", projects.size());

            // 本地索引控制面：供 IDE 插件/控制台查询状态、触发重建索引（与 MCP 工具同源）
            startControlServer();

            // 启动文件监听器
            startFileWatchers();

            // 空索引的项目在后台自动建立索引（不阻塞 MCP 主消息循环）
            autoIndexEmptyProjects();

            // 主消息循环：按 MCP 规范读取 Content-Length 帧
            while (running) {
                String message = readMessage();
                if (message == null) break;

                // 异步处理请求
                pendingTasks.incrementAndGet();
                executor.submit(() -> {
                    try {
                        handleMessage(message);
                    } finally {
                        pendingTasks.decrementAndGet();
                    }
                });
            }

            // 等待所有异步工具执行完成
            long deadline = System.currentTimeMillis() + 120_000;
            while (pendingTasks.get() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
            }
            if (pendingTasks.get() > 0) {
                log.warn("仍有 {} 个异步任务未完成，强制关闭", pendingTasks.get());
            }
        } catch (Exception e) {
            log.error("MCP Server 运行异常", e);
        } finally {
            shutdown();
        }
    }

    /**
     * 读取一条 MCP 消息。支持两种格式：
     * 1. Content-Length 帧：Content-Length: N\r\n\r\n + N bytes JSON body
     * 2. 裸 JSON 行：一行 JSON + 换行符（MCP stdio 规范）
     */
    private String readMessage() {
        try {
            String line;
            while ((line = dataIn.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }

                // 检查是否为 Content-Length 头
                if (trimmed.toLowerCase().startsWith("content-length:")) {
                    int contentLength = Integer.parseInt(trimmed.substring(15).trim());
                    // 防止 OOM：限制最大消息大小为 10MB
                    if (contentLength > 10 * 1024 * 1024) {
                        log.warn("消息过大: {} bytes，跳过", contentLength);
                        // 读取并丢弃
                        byte[] skip = new byte[Math.min(contentLength, 4096)];
                        int remaining = contentLength;
                        while (remaining > 0) {
                            int read = dataIn.read(skip, 0, Math.min(remaining, skip.length));
                            if (read == -1) break;
                            remaining -= read;
                        }
                        return null;
                    }
                    // 读取剩余的头（跳过空行分隔符）
                    String headerLine;
                    while ((headerLine = dataIn.readLine()) != null) {
                        if (headerLine.trim().isEmpty()) break;
                    }
                    // 读取 body
                    byte[] body = new byte[contentLength];
                    dataIn.readFully(body);
                    return new String(body, StandardCharsets.UTF_8);
                }

                // 非 Content-Length 行 → 视为完整的 JSON 消息
                return trimmed;
            }
            return null;
        } catch (EOFException e) {
            return null;
        } catch (Exception e) {
            log.error("读取消息失败", e);
            return null;
        }
    }

    private void handleMessage(String message) {
        try {
            JsonObject json = JsonParser.parseString(message).getAsJsonObject();
            String method = json.has("method") ? json.get("method").getAsString() : null;
            JsonElement idElement = json.get("id");

            if (method == null) return;

            // MCP 规范：无 id 的消息是通知（notification），不应返回响应
            if (idElement == null) {
                if ("notifications/initialized".equals(method)) {
                    initialized = true;
                    log.info("客户端已发送 notifications/initialized");
                } else {
                    log.debug("忽略通知消息: {}", method);
                }
                return;
            }

            JsonObject params = json.has("params") ? json.getAsJsonObject("params") : new JsonObject();

            switch (method) {
                case "initialize" -> handleInitialize(idElement, params);
                case "tools/list" -> handleToolsList(idElement);
                case "tools/call" -> handleToolsCall(idElement, params);
                case "resources/list" -> handleResourcesList(idElement);
                case "resources/read" -> handleResourcesRead(idElement, params);
                case "ping" -> sendResult(idElement, Map.of());
                default -> sendError(idElement, -32601, "Method not found: " + method);
            }
        } catch (Exception e) {
            log.error("处理消息失败", e);
            sendError(null, -32603, "Internal error: " + e.getMessage());
        }
    }

    private void handleInitialize(JsonElement id, JsonObject params) {
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", "2024-11-05");

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "java-code-indexer");
        serverInfo.addProperty("version", com.sodlinken.jindexer.util.Version.getVersion());
        result.add("serverInfo", serverInfo);

        JsonObject capabilities = new JsonObject();
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", false);
        capabilities.add("tools", tools);

        JsonObject resources = new JsonObject();
        resources.addProperty("listChanged", false);
        capabilities.add("resources", resources);

        // reindex 时会发送 notifications/progress，声明 progress capability
        capabilities.add("progress", new JsonObject());

        result.add("capabilities", capabilities);

        sendResult(id, result);
    }

    // ==================== 多项目路由 ====================

    /**
     * 从 arguments 中解析目标项目，返回 ProjectContext
     */
    private ProjectContext resolveProject(JsonObject args) {
        String projectName = resolveProjectName(args);
        ProjectContext ctx = projects.get(projectName);
        if (ctx == null) {
            throw new IllegalArgumentException("项目不存在: " + projectName + "，可用项目: " + projects.keySet());
        }
        return ctx;
    }

    private void handleResourcesList(JsonElement id) {
        JsonArray resourcesArray = new JsonArray();

        // 索引统计资源
        JsonObject statsResource = new JsonObject();
        statsResource.addProperty("uri", "indexer://stats");
        statsResource.addProperty("name", "Index Statistics");
        statsResource.addProperty("description", "Current index statistics for all projects");
        statsResource.addProperty("mimeType", "application/json");
        resourcesArray.add(statsResource);

        // 项目列表资源
        JsonObject projectsResource = new JsonObject();
        projectsResource.addProperty("uri", "indexer://projects");
        projectsResource.addProperty("name", "Project List");
        projectsResource.addProperty("description", "All indexed projects");
        projectsResource.addProperty("mimeType", "application/json");
        resourcesArray.add(projectsResource);

        JsonObject result = new JsonObject();
        result.add("resources", resourcesArray);
        sendResult(id, result);
    }

    private void handleResourcesRead(JsonElement id, JsonObject params) {
        String uri = params.has("uri") ? params.get("uri").getAsString() : "";

        try {
            Object content;
            switch (uri) {
                case "indexer://stats" -> content = gatherAllStats();
                case "indexer://projects" -> content = gatherProjectList();
                default -> {
                    sendError(id, -32602, "Unknown resource: " + uri);
                    return;
                }
            }

            JsonObject result = new JsonObject();
            JsonArray contents = new JsonArray();
            JsonObject contentObj = new JsonObject();
            contentObj.addProperty("uri", uri);
            contentObj.addProperty("mimeType", "application/json");
            contentObj.addProperty("text", gson.toJson(content));
            contents.add(contentObj);
            result.add("contents", contents);
            sendResult(id, result);
        } catch (Exception e) {
            sendError(id, -32603, "Failed to read resource: " + e.getMessage());
        }
    }

    private Map<String, Object> gatherAllStats() throws Exception {
        List<Map<String, Object>> projectStats = new ArrayList<>();
        for (var entry : projects.entrySet()) {
            ProjectContext ctx = entry.getValue();
            int[] stats = ctx.storage().getProjectStats();
            projectStats.add(Map.of(
                "name", entry.getKey(),
                "symbols", stats[0],
                "references", stats[1],
                "calls", stats[2],
                "chunks", stats[3]
            ));
        }
        return Map.of("projects", projectStats, "total_projects", projectStats.size());
    }

    private Map<String, Object> gatherProjectList() {
        List<Map<String, Object>> projectList = new ArrayList<>();
        for (var entry : projects.entrySet()) {
            ProjectContext ctx = entry.getValue();
            projectList.add(Map.of(
                "name", entry.getKey(),
                "root", ctx.config().getProjectRoot().toString()
            ));
        }
        return Map.of("projects", projectList, "total", projectList.size());
    }

    private void handleToolsList(JsonElement id) {
        JsonArray toolsArray = new JsonArray();

        boolean multiProject = projects.size() > 1;

        // 项目参数定义（多项目时所有项目作用域工具必须显式传入；不允许静默回退到第一个项目）
        Map<String, Object> projectParam = new LinkedHashMap<>();
        projectParam.put("type", "string");
        projectParam.put("description", "目标项目（多项目模式下必需：必须显式传当前工作区对应的配置别名；也可传已配置项目根目录的绝对路径、唯一相对路径后缀或唯一目录名；单项目模式可省略）。缺失/空白会返回 PROJECT_REQUIRED 并列出可用项目。");
        projectParam.put("required", Boolean.TRUE);

        // 1. list_projects（仅多项目模式下可用）
        if (multiProject) {
            Map<String, Object> listProjectsParams = new LinkedHashMap<>();
            toolsArray.add(createTool(
                "list_projects",
                "列出所有已索引的项目及其状态。每项包含 name/root/data_dir，以及索引就绪度字段：state（fresh/stale/empty/unknown）、indexing、last_indexed_commit、head_commit、changed_files、detection 与 notice（非空时需先处理索引问题再下结论）；state 不是 fresh 时还会附带 index_notice。",
                listProjectsParams
            ));
        }

        // 1b. list_modules（始终注册；仅在 auto_discover 模式启用时返回模块数据）
        Map<String, Object> listModulesParams = new LinkedHashMap<>();
        toolsArray.add(createTool(
            "list_modules",
            "列出自动发现的所有子模块（Maven/Gradle 多模块项目；仅在 auto_discover 模式启用时返回数据）",
            listModulesParams
        ));

        // 2. find_symbol
        Map<String, Object> findSymbolParams = new LinkedHashMap<>();
        findSymbolParams.put("query", Map.of("type", "string", "description", "符号名称或限定名，支持 * 通配符（如 UserService*, *Controller）"));
        findSymbolParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) findSymbolParams.put("project", projectParam);
        toolsArray.add(createTool("find_symbol",
            "【快速定位代码】按名称查找类、方法、字段。比 grep 更高效，返回结构化结果（含文件路径、行号、签名）。使用场景：查找某个类/方法在哪里定义，快速定位代码位置。",
            findSymbolParams));

        // 3. find_references
        Map<String, Object> findRefParams = new LinkedHashMap<>();
        findRefParams.put("symbol_id", Map.of("type", "integer", "description", "符号 ID（精确匹配）"));
        findRefParams.put("symbol_name", Map.of("type", "string", "description", "符号名称或限定名（模糊匹配，支持 * 通配符）"));
        findRefParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 50));
        if (multiProject) findRefParams.put("project", projectParam);
        toolsArray.add(createTool("find_references",
            "【影响分析】查找某个类/方法/字段被哪些地方引用。使用场景：修改代码前评估影响范围，了解哪些地方依赖这个符号。"
                + "结果来自 symbol_usages 的 AST 用法在查询时解析：每条含 ref_kind（CALL/METHOD_REF/FIELD_ACCESS/NAME_USE/TYPE_USE/CTOR 等）、qualifier、receiver_type、arg_count、caller_symbol、"
                + "resolution=exact|ambiguous、basis 与 scope（production/test）；exact 表示按 receiver 类型/同类成员/唯一同名候选+参数个数确定到该符号；"
                + "ambiguous 表示仍有多个同名候选，每个候选各出现一条记录，不构成使用证明；unresolved_same_name_usages>0 表示存在同名但无法解析的候选，不能据此断言未被使用。"
                + "旧索引没有 symbol_usages 时回退到 code_references 并在 evidence_mode 标明。支持 offset/limit/detail/fields/max_result_bytes。",
            findRefParams));

        // 4. get_call_graph
        Map<String, Object> callGraphParams = new LinkedHashMap<>();
        callGraphParams.put("method_name", Map.of("type", "string", "description", "方法限定名（如 com.example.Service.save）"));
        callGraphParams.put("direction", Map.of("type", "string", "description", "callers（谁调用了我）| callees（我调用了谁）| both（双向）", "default", "both"));
        callGraphParams.put("filter", Map.of("type", "string", "description", "过滤类型: all（全部）| project（仅项目内方法）| jdk（仅JDK方法）", "default", "all"));
        callGraphParams.put("limit", Map.of("type", "integer", "description", "最大返回数（每个方向）", "default", 50));
        if (multiProject) callGraphParams.put("project", projectParam);
        toolsArray.add(createTool("get_call_graph",
            "【调用链分析】追踪方法的调用关系：谁调用了这个方法（callers），这个方法调用了谁（callees）。使用场景：理解代码执行流程，调试时追踪调用链路。",
            callGraphParams));

        // 5. search_code
        Map<String, Object> searchCodeParams = new LinkedHashMap<>();
        searchCodeParams.put("query", Map.of("type", "string", "description", "搜索内容：默认（regex=false）为不区分大小写的子串，支持 *（任意字符序列）与 ?（单个字符）通配，其他字符按字面量处理（如 *Service、spring*）；regex=true 时为 Java 正则（区分大小写，可用 (?i) 忽略大小写）"));
        searchCodeParams.put("source", Map.of("type", "string", "description", "扫描范围：all（默认）=已索引的 symbols/chunks + 工作区文本文件的逐行命中 matches；index=只扫索引（最快，反映索引内容）；files=只扫工作区文本文件（不依赖索引是否建立或最新，空索引项目也能搜到代码）。工作区扫描不跟随符号链接，默认排除 target/build/.git/node_modules/.jindexer/.idea，并服从项目 .gitignore 与 exclude_patterns（respect_gitignore=false 可关闭 .gitignore；include/exclude 只能进一步收窄；实际范围见结果 search_scope）；跳过 >2 MiB 的文件与二进制文件；达到上限时在 workspace_scan.truncated/stop_reason 中明示。", "default", "all"));
        searchCodeParams.put("limit", Map.of("type", "integer", "description", "分页大小：symbols、chunks、matches 三个列表各自最多返回 limit 条（默认 20，上限 200）", "default", 20));
        searchCodeParams.put("offset", Map.of("type", "integer", "description", "分页偏移：跳过每个列表的前 offset 条；用返回的 next_offset 取下一页（默认 0）", "default", 0));
        searchCodeParams.put("regex", Map.of("type", "boolean", "description", "true 时按 Java 正则匹配（在字段中部分匹配）；默认 false（子串/通配符）", "default", false));
        searchCodeParams.put("include", Map.of("type", "string", "description", "只搜索匹配这些路径模式的文件，逗号分隔（任一命中即可），作用于索引符号/代码块与工作区文件。不含通配符=相对路径子串；含通配符但不含 / =只匹配文件名，如 OrderService*.java、*.kt；含 / =从项目根匹配完整相对路径：* 不跨目录、? 匹配单层单字符、** 跨任意层（**/ 可匹配零层），如 src/main/**、**/OrderService.java"));
        searchCodeParams.put("exclude", Map.of("type", "string", "description", "排除匹配这些路径模式的文件，逗号分隔，语法同 include。target、build、.git、node_modules、.jindexer、.idea 目录下的内容始终被默认排除（默认排除优先于 include）；.gitignore 忽略与 config exclude_patterns 排除的路径也不会被扫描"));
        if (multiProject) searchCodeParams.put("project", projectParam);
        toolsArray.add(createTool("search_code",
            "【代码检索】按子串/通配符（regex=false）或 Java 正则（regex=true）检索代码：默认 source=all 同时扫描已索引的 symbols/chunks 与工作区文本文件，返回精确命中总数、分页和 file:line。工作区命中在 matches[]（每条：file、line、column、file_line、scope、text），因此索引为空或落后时也能搜到代码；index 只扫索引，files 只扫工作区文件。支持 include/exclude 路径过滤；每条结果附 scope（production/test，按路径启发式判定）与 file_line。工作区文本扫描默认服从项目 .gitignore 与 exclude_patterns（include_patterns 只限制索引，不限制文本检索），实际规则见 search_scope；被忽略/排除的路径不会被扫描，如需检索请先调整 config.yaml 并 reindex。说明：本工具做本地扫描（不经 FTS）；total = total_symbols + total_chunks + total_matches，同一位置可能在多个列表各计一次，offset/limit 分别作用于三个列表；matches 每行只记第一个匹配、只记起始行，text 为整行（去行尾空白、最多 300 字符）；workspace_scan 报告扫描覆盖（files_scanned、files_skipped_large/binary/unreadable、bytes_scanned、truncated、stop_reason），sources 列出实际扫描的语料。只有子串查询才返回 highlights（通配符/正则为空数组）。",
            searchCodeParams));

        // 6. get_file_info
        Map<String, Object> fileInfoParams = new LinkedHashMap<>();
        fileInfoParams.put("file_path", Map.of("type", "string", "description", "文件相对路径（如 src/main/java/com/example/Service.java）"));
        if (multiProject) fileInfoParams.put("project", projectParam);
        toolsArray.add(createTool("get_file_info",
            "【文件概览】获取指定文件的所有符号、代码块和调用关系。使用场景：快速了解一个文件的结构，包含哪些类/方法/字段。",
            fileInfoParams));

        // 7. search_config
        Map<String, Object> searchConfigParams = new LinkedHashMap<>();
        searchConfigParams.put("query", Map.of("type", "string", "description", "搜索关键词（匹配配置文件的 key/value/content）"));
        searchConfigParams.put("config_type", Map.of("type", "string", "description", "配置类型过滤: YAML | PROPERTIES | ENV"));
        searchConfigParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) searchConfigParams.put("project", projectParam);
        toolsArray.add(createTool("search_config",
            "【配置搜索】搜索 YAML/Properties/ENV 配置文件。使用场景：查找某个配置项在哪里定义，查看配置值是什么。",
            searchConfigParams));

        // 9. find_dependencies
        Map<String, Object> findDepsParams = new LinkedHashMap<>();
        findDepsParams.put("query", Map.of("type", "string", "description", "搜索关键词（匹配 artifactId/groupId/version，如 spring, mybatis）。省略或传 * 返回所有依赖"));
        findDepsParams.put("dep_type", Map.of("type", "string", "description", "依赖类型过滤: POM | GRADLE | IVY（Ant/Ivy）"));
        findDepsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) findDepsParams.put("project", projectParam);
        toolsArray.add(createTool("find_dependencies",
            "【依赖分析】查找项目的 Maven/Gradle/Ant(Ivy) 依赖。解析 pom.xml、build.gradle(.kts)、ivy.xml 以及 build.xml 内的 Ivy <dependency> 声明（静态启发式；不执行 Ant/Gradle）。使用场景：确认某个库是否已引入，查看依赖版本，分析依赖关系。",
            findDepsParams));

        // 10. health（健康检查）
        Map<String, Object> healthParams = new LinkedHashMap<>();
        toolsArray.add(createTool("health",
            "【状态检查】查看索引服务器状态、统计信息与每个项目的索引就绪度。project_stats[] 每项含原有统计（symbols、files、chunks、references、calls 等）以及 state（fresh/stale/empty/unknown）、indexing、last_indexed_commit、head_commit、changed_files、detection、index_format_version、notice（空表示无需处理；非空为可读提示），并在需要提示时附带 index_notice。顶层含 projects、ready_projects、empty_projects、stale_projects、indexing_projects。使用场景：查询前确认索引是否就绪——state=empty/unknown 时 symbols/chunks 等索引结果不可信，应改用 search_code(source=files/all) 或先 reindex；health 本身永远可调用。",
            healthParams));

        // 11. search_all_projects（多项目搜索，仅多项目模式下可用）
        if (multiProject) {
            Map<String, Object> searchAllParams = new LinkedHashMap<>();
            searchAllParams.put("query", Map.of("type", "string", "description", "搜索内容：同 search_code（子串/通配符，regex=true 时为 Java 正则）"));
            searchAllParams.put("regex", Map.of("type", "boolean", "description", "true 时按 Java 正则匹配；默认 false（子串/通配符）", "default", false));
            searchAllParams.put("include", Map.of("type", "string", "description", "路径包含模式，语法同 search_code.include（作用于每个项目）"));
            searchAllParams.put("exclude", Map.of("type", "string", "description", "路径排除模式，语法同 search_code.exclude（作用于每个项目）"));
            searchAllParams.put("source", Map.of("type", "string", "description", "扫描范围：all（默认，索引 + 工作区文本文件）/ index / files，语义同 search_code.source", "default", "all"));
            searchAllParams.put("offset", Map.of("type", "integer", "description", "每个项目的分页偏移（默认 0）", "default", 0));
            searchAllParams.put("limit", Map.of("type", "integer", "description", "每个项目每个列表（symbols/chunks/matches）的最大返回数（默认 10，上限 200）", "default", 10));
            toolsArray.add(createTool("search_all_projects", "跨所有项目的代码检索（与 search_code 共用同一检索引擎与结果结构）。对每个项目返回与 search_code 相同的字段（project、symbols、chunks、matches、total、by_scope、sources、workspace_scan 等），bad state 的项目附带 index_notice；单个项目失败只在该项目的 error 字段中体现，不影响其它项目。顶层 results、total（各项目 total 之和）、returned、projects_total、projects_searched、errors 列出失败项目。", searchAllParams));
        }

        // 12. find_implementations（查找接口实现）
        Map<String, Object> findImplParams = new LinkedHashMap<>();
        findImplParams.put("interface_name", Map.of("type", "string", "description", "接口名称或限定名（如 UserService, WebFilter）"));
        findImplParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) findImplParams.put("project", projectParam);
        toolsArray.add(createTool("find_implementations",
            "【接口实现分析】查找接口的所有实现类。使用场景：了解接口有哪些实现，分析依赖注入的可能实现，重构时评估影响。",
            findImplParams));

        // 13. find_overrides（查找方法重写）
        Map<String, Object> findOverridesParams = new LinkedHashMap<>();
        findOverridesParams.put("method_name", Map.of("type", "string", "description", "方法名（如 save, toString）"));
        findOverridesParams.put("class_name", Map.of("type", "string", "description", "父类限定名（如 java.lang.Object, com.example.BaseService）"));
        findOverridesParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) findOverridesParams.put("project", projectParam);
        toolsArray.add(createTool("find_overrides",
            "【重写分析】查找方法在子类中的所有重写实现。使用场景：理解多态行为，查看某个方法被哪些子类重写。",
            findOverridesParams));

        // 14. find_usages（查找字段使用）
        Map<String, Object> findUsagesParams = new LinkedHashMap<>();
        findUsagesParams.put("field_name", Map.of("type", "string", "description", "字段限定名（如 userService, config.path）"));
        findUsagesParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 50));
        if (multiProject) findUsagesParams.put("project", projectParam);
        toolsArray.add(createTool("find_usages",
            "【使用分析】查找字段/变量的所有读写位置。使用场景：重构时了解字段被哪些地方读取或修改。",
            findUsagesParams));

        // 15. find_annotations（查找符号的所有注解）
        Map<String, Object> findAnnotationsParams = new LinkedHashMap<>();
        findAnnotationsParams.put("symbol_name", Map.of("type", "string", "description", "符号名称或限定名（如 UserService, save）"));
        if (multiProject) findAnnotationsParams.put("project", projectParam);
        toolsArray.add(createTool("find_annotations",
            "【注解查询】查看某个类/方法/字段上有哪些注解。使用场景：了解代码的元数据配置，如 Spring 注解、Lombok 注解等。",
            findAnnotationsParams));

        // 16. find_by_annotation（查找带特定注解的符号）
        Map<String, Object> findByAnnotationParams = new LinkedHashMap<>();
        findByAnnotationParams.put("annotation_name", Map.of("type", "string", "description", "注解名（如 RestController, Service, Component）"));
        findByAnnotationParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) findByAnnotationParams.put("project", projectParam);
        toolsArray.add(createTool("find_by_annotation",
            "【注解搜索】查找所有使用了特定注解的代码。使用场景：找出所有 Controller、Service、Repository 等。",
            findByAnnotationParams));

        // 17. find_api_routes（查找 API 路由映射）
        Map<String, Object> findApiRoutesParams = new LinkedHashMap<>();
        findApiRoutesParams.put("query", Map.of("type", "string", "description", "路径关键词（如 /api, /users, /health）"));
        findApiRoutesParams.put("http_method", Map.of("type", "string", "description", "HTTP 方法过滤: GET/POST/PUT/DELETE/PATCH"));
        findApiRoutesParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 50));
        if (multiProject) findApiRoutesParams.put("project", projectParam);
        toolsArray.add(createTool("find_api_routes",
            "【API 路由分析】查找 Spring Boot 应用的所有 API 端点。使用场景：了解应用有哪些 API，查看路由映射关系。",
            findApiRoutesParams));

        // 18. find_route（根据 HTTP 方法和路径查找路由）
        Map<String, Object> findRouteParams = new LinkedHashMap<>();
        findRouteParams.put("http_method", Map.of("type", "string", "description", "HTTP 方法: GET/POST/PUT/DELETE/PATCH"));
        findRouteParams.put("path", Map.of("type", "string", "description", "URL 路径（如 /api/users/123, /actuator/health）"));
        if (multiProject) findRouteParams.put("project", projectParam);
        toolsArray.add(createTool("find_route",
            "【路由定位】根据 HTTP 方法和路径精确查找对应的 Controller 方法。使用场景：调试 API 请求，找到处理特定请求的代码。",
            findRouteParams));

        // 19. get_type_hierarchy（获取类的继承层次结构）
        Map<String, Object> typeHierarchyParams = new LinkedHashMap<>();
        typeHierarchyParams.put("class_name", Map.of("type", "string", "description", "类名或限定名（如 UserService, ArrayList）"));
        typeHierarchyParams.put("direction", Map.of("type", "string", "description", "up（父类链）| down（子类树）| both（双向）", "default", "both"));
        typeHierarchyParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 50));
        if (multiProject) typeHierarchyParams.put("project", projectParam);
        toolsArray.add(createTool("get_type_hierarchy",
            "【继承分析】查看类的完整继承层次：父类链（extends）和子类树（implements）。使用场景：理解类的继承关系，分析多态设计。",
            typeHierarchyParams));

        // 20. get_bean_dependencies（查找 Bean 的依赖）
        Map<String, Object> beanDepsParams = new LinkedHashMap<>();
        beanDepsParams.put("bean_name", Map.of("type", "string", "description", "Bean 名称或限定名（如 UserService, OrderService）"));
        beanDepsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) beanDepsParams.put("project", projectParam);
        toolsArray.add(createTool("get_bean_dependencies",
            "【依赖注入分析】查看某个 Spring Bean 注入了哪些其他 Bean。使用场景：理解 Bean 的依赖关系，排查循环依赖问题。",
            beanDepsParams));

        // 21. get_bean_dependents（查找依赖该 Bean 的其他 Bean）
        Map<String, Object> beanDependentsParams = new LinkedHashMap<>();
        beanDependentsParams.put("bean_name", Map.of("type", "string", "description", "Bean 名称或限定名（如 UserService, UserRepository）"));
        beanDependentsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) beanDependentsParams.put("project", projectParam);
        toolsArray.add(createTool("get_bean_dependents",
            "【反向依赖分析】查看哪些 Bean 注入了指定的 Bean。使用场景：修改某个 Bean 前评估影响范围。",
            beanDependentsParams));

        // 21b. find_bean_sources（查找 Bean 定义来源）
        Map<String, Object> beanSourcesParams = new LinkedHashMap<>();
        beanSourcesParams.put("type_name", Map.of("type", "string", "description", "Bean 类型名（如 UserService）"));
        beanSourcesParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) beanSourcesParams.put("project", projectParam);
        toolsArray.add(createTool("find_bean_sources",
            "【Bean 来源追踪】查找 Bean 的定义位置（@Bean 方法 or @Component 类）。使用场景：追踪 Bean 从哪里创建。",
            beanSourcesParams));

        // 21c. find_config_bindings（查找配置绑定）
        Map<String, Object> configBindingsParams = new LinkedHashMap<>();
        configBindingsParams.put("config_prefix", Map.of("type", "string", "description", "配置前缀（如 app.user）"));
        configBindingsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) configBindingsParams.put("project", projectParam);
        toolsArray.add(createTool("find_config_bindings",
            "【配置绑定追踪】按配置前缀查找配置项绑定与读取点：@ConfigurationProperties 字段、@Value 占位符、Environment.getProperty 读取，输出 file:line。使用场景：查看某个配置前缀绑定到哪些类、被哪些代码读取。",
            configBindingsParams));

        // 21d. find_conditional_beans（条件装配评估）
        Map<String, Object> conditionalParams = new LinkedHashMap<>();
        conditionalParams.put("config_overrides", Map.of("type", "string", "description", "假设配置，格式 key=value，多个用逗号分隔（如 app.jwt.enabled=false）。仅 @ConditionalOnProperty 据此评估；未列出的属性返回 unknown"));
        conditionalParams.put("filter", Map.of("type", "string", "description", "按类名/限定名/注解名过滤（可选，大小写不敏感）"));
        conditionalParams.put("limit", Map.of("type", "integer", "description", "beans 明细最大返回条数（summary 始终统计全部）", "default", 100));
        conditionalParams.put("include_unknown", Map.of("type", "boolean", "description", "是否在 beans/unknown 中展开 unknown 明细；默认 false 只返回 present/absent，unknown 仅折叠计数（summary.unknown / unknown_total）", "default", false));
        if (multiProject) conditionalParams.put("project", projectParam);
        toolsArray.add(createTool("find_conditional_beans",
            "【条件装配评估】列出带 @ConditionalOnProperty/@ConditionalOnMissingBean/@ConditionalOnBean/@Profile 等条件注解的 Bean 候选，并按假设配置评估其是否存在：absent=条件不满足会缺席，present=条件满足，unknown=依赖运行时或未提供假设无法判断。只对 @ConditionalOnProperty 做确定性评估（支持 prefix/name/value/havingValue/matchIfMissing、多属性 AND），其余条件注解返回 unknown 并说明原因。默认只返回 present/absent 明细，unknown 折叠为计数（summary.unknown/unknown_total）以免输出过大；需要查看 unknown 明细或名单时传 include_unknown=true。务必配合 config_overrides 给出假设配置（如 app.jwt.enabled=false），否则 @ConditionalOnProperty 的条件多为 unknown。方法级条件继承所在类的类级条件，带条件的类中的 @Bean 方法也会列出。注意：第三方 jar 中的自动配置类、@ComponentScan 引用的外部注册不在索引范围。",
            conditionalParams));

        // 21e. trace_config_key（配置键追踪）
        Map<String, Object> traceConfigParams = new LinkedHashMap<>();
        traceConfigParams.put("config_key", Map.of("type", "string", "description", "配置键（如 app.jwt.enabled），也支持只传父前缀列出其下子键"));
        traceConfigParams.put("limit", Map.of("type", "integer", "description", "各部分最大返回条数", "default", 50));
        if (multiProject) traceConfigParams.put("project", projectParam);
        toolsArray.add(createTool("trace_config_key",
            "【配置键追踪】给定配置键，串联 YAML/Properties/.env 中的定义（config_entries）、@ConfigurationProperties 字段绑定与 @Value / Environment 读取点（bindings），输出 file:line。键名按 Spring relaxed binding 规范化后比较（camelCase 与 kebab-case 视为同一键），支持父键/子键前缀关联。覆盖范围：只含静态可解析的字面量；常量拼接、嵌套占位符、通过 java.util.Properties 或自定义封装读取的配置不在覆盖范围，空结果需结合 grep/运行态复核。",
            traceConfigParams));

        // 21f. audit_config_tree（配置树静态审计：未被消费的键 / 已绑定但无人读取的字段）
        Map<String, Object> auditConfigParams = new LinkedHashMap<>();
        auditConfigParams.put("limit", Map.of("type", "integer", "description", "每类最大返回条数（默认 50，上限 200）", "default", 50));
        if (multiProject) auditConfigParams.put("project", projectParam);
        toolsArray.add(createTool("audit_config_tree",
            "【配置树静态审计】补 trace_config_key 覆盖不到的两类“能设、能回显、没人读”问题："
                + "unbound_config_keys = YAML/Properties/.env 中存在、但没有任何 @ConfigurationProperties 字段 / @Value / Environment 静态绑定消费的键（等价 NoUnboundElementsBindHandler 的静态版，但基于静态绑定表，不能感知 @ConfigurationPropertiesScan/第三方自动配置或自定义 Binder 消费）；"
                + "bound_but_unread_fields = 已被 @ConfigurationProperties 绑定的字段，在生产代码里既没有结构化字段读取、也没有其 getter（含 Lombok 风格 getX/isX 名称）或 record 同名访问器的生产调用。"
                + "只统计已索引生产源码（排除 /test/ 路径）；反射读取、SpEL、模板、未索引模块、继承字段与嵌套对象内部字段可能造成误报，条目置信度 medium，必须人工复核。",
            auditConfigParams));

        // 21g. trace_config_chain（C3：配置到行为链路：配置项 → 绑定字段 → 静态读取点 → 调用图 → 行为入口）
        Map<String, Object> traceConfigChainParams = new LinkedHashMap<>();
        traceConfigChainParams.put("config_key", Map.of("type", "string", "description", "配置键（如 app.jwt.enabled），按 Spring relaxed binding 规范化后比较（camelCase/kebab-case/snake_case 视为同一键），支持父键/子键前缀关联"));
        traceConfigChainParams.put("direction", Map.of("type", "string", "enum", List.of("callers", "callees", "both"), "description", "调用图方向：callers（默认，读取点→调用方→行为入口 http_route/scheduled/event_listener/messaging_listener）| callees（读取点调用了什么，入口为读取方法本身 config_reader）| both", "default", "callers"));
        traceConfigChainParams.put("depth", Map.of("type", "integer", "description", "调用图展开深度 0–5（默认 3，超过 5 截到 5）", "default", 3));
        traceConfigChainParams.put("limit", Map.of("type", "integer", "description", "chains 分页大小（默认 5，上限 200）", "default", 5));
        traceConfigChainParams.put("summary_only", Map.of("type", "boolean", "description", "只返回 answer/counts/verify/index 等摘要，不展开 chains 明细", "default", false));
        traceConfigChainParams.put("cursor", Map.of("type", "string", "description", "分页游标（由上一次结果的 next.cursor 返回，原样传回）"));
        traceConfigChainParams.put("verbose", Map.of("type", "boolean", "description", "true 时返回底层完整分页结果（含 coverage 等）", "default", false));
        traceConfigChainParams.put("detail", Map.of("type", "string", "description", "brief（默认）或 full（等同 verbose:true）", "default", "brief"));
        traceConfigChainParams.put("fields", Map.of("type", "array", "items", Map.of("type", "string"), "description", "可选：按字段名裁剪 chains 条目（只做条目级浅过滤）"));
        traceConfigChainParams.put("max_result_bytes", Map.of("type", "integer", "description", "可选：响应字节预算（1024..524288，默认 12288 或配置上限）"));
        if (multiProject) traceConfigChainParams.put("project", projectParam);
        toolsArray.add(createTool("trace_config_chain",
            "【配置到行为链路】给定配置键，沿 配置项条目 → @ConfigurationProperties/@Value/Environment 绑定字段 → 静态读取点（getter 调用/字段直读/Environment 读取）→ 调用图 → 注解行为入口（http_route/scheduled/event_listener/messaging_listener）输出强关联链路 chains（含 steps file:line、depth、confidence、entry_point），并列出 conditional_usages（@ConditionalOnProperty 条件关系，inferred；未给假设配置时评估为 unknown）与 gaps（no_static_reader / no_entry_within_depth / dynamic_unknown / binding_unresolved，对应到具体 binding）。"
                + "四层语义严格区分：配置项存在 ≠ 绑定字段存在 ≠ 字段被静态读取 ≠ 运行时生效；parent_prefix/child_binding/child_condition 只表示前缀或子项匹配，不证明叶子键存在；value_reads=0 不等于运行时未使用。"
                + "静态覆盖不含 SpEL、反射、动态代理、自定义封装读取（Properties/Binder/条件表达式）与框架隐式调用；record 隐式访问器按名称+接收者类型推断为 inferred。"
                + "direction=callees 列出读取点下游可达方法，entry_point.kind=config_reader 表示链路起点是配置读取方法本身（非注解行为入口）。只读、不改索引 schema。",
            traceConfigChainParams));

        // 27. complexity_report（复杂度分析）
        Map<String, Object> complexityParams = new LinkedHashMap<>();
        complexityParams.put("class_name", Map.of("type", "string", "description", "类名或限定名（如 UserService）"));
        complexityParams.put("file_path", Map.of("type", "string", "description", "文件路径（可选，与 class_name 二选一）"));
        if (multiProject) complexityParams.put("project", projectParam);
        toolsArray.add(createTool("complexity_report",
            "【代码度量】获取类或文件的复杂度报告：圈复杂度、认知复杂度。使用场景：评估代码复杂度，识别高风险方法。",
            complexityParams));

        // 28. detect_dead_code（死代码检测）
        Map<String, Object> deadCodeParams = new LinkedHashMap<>();
        deadCodeParams.put("limit", Map.of("type", "integer", "description", "最大返回条数（1-500）", "default", 50));
        deadCodeParams.put("include_fields", Map.of("type", "boolean", "description", "是否把字段也列为候选（默认 false：字段受序列化/依赖注入/反射影响最大，默认折叠）", "default", false));
        deadCodeParams.put("include_uncertain", Map.of("type", "boolean", "description", "是否展开证据不足的 uncertain 符号（默认 false，仅计数）", "default", false));
        deadCodeParams.put("min_confidence", Map.of("type", "string", "enum", List.of("low", "medium", "high"), "description", "最低置信度（默认 low；high 先看高信号项）。同时作用于 dead_code/uncertain", "default", "low"));
        deadCodeParams.put("reason", Map.of("type", "string", "description", "按稳定原因码精确过滤（如 used_only_by_tests、public_api_no_internal_usage、ambiguous_usage）；汇总原因分布见 summary.dead_code_reason_distribution / uncertain_top_reasons"));
        deadCodeParams.put("export", Map.of("type", "boolean", "description", "是否把完整未截断的候选清单（dead_code/uncertain/framework_usage/read_write_asymmetry 全量）导出为项目 .jindexer/exports/ 下的 JSON 文件；默认 false。适合大结果被字节预算截断时一次性取全", "default", false));
        if (multiProject) deadCodeParams.put("project", projectParam);
        toolsArray.add(createTool("detect_dead_code",
            "【死代码候选检测】只返回未被否证的候选，绝不是“死代码清单”。索引格式 4 起证据来自 symbol_usages：AST 提取的方法/字段/类型用法在查询时按 receiver 声明类型、同类/父类成员、参数个数解析为 exact 或 ambiguous；"
                + "exact 生产使用直接排除（含接口/父类方法经子类型分派展开到覆盖方法，resolution_bases 标注 +subtype_dispatch）；ambiguous/仅测试/仅注解字符串提及/仅文本提及/仅自引用进入 uncertain 并附 resolution_bases（如 receiver_type、unique_name_overload、this_or_owner_type）。summary 给出 usages_indexed/unresolved_usages/external_usages；旧索引回退 calls 表。"
                + "排除顺序：非 Java 源码/测试源码 → 接口与重写方法（@Override/实现/族谱）→ record/enum → Lombok 类与合成访问器 → 框架入口（规则数据化：@Bean/@Scheduled/@EventListener/@*Mapping/@ConfigurationProperties/@SpringBootApplication/@WebServlet/@ServerEndpoint/@KafkaListener/@JmsListener 等）→ 注入/持久化/配置绑定字段 → 默认折叠字段（include_fields=true 展开）。判定依据是结构化引用、AST symbol_usages、以及索引内 Java 源码的全仓词法扫描（先剥离注释、字符串与符号声明本身；注解实参字符串如 SpEL/EL 另行抽取为低置信线索）。已确认被引用/调用 → 已使用不列出；仅有模糊证据（仅测试引用、仅注解字符串提及 annotation_string_mention、仅文本提及、仅名称级调用、仅自身引用）→ 默认折叠的 uncertain（低置信，计 uncertain_total/uncertain_by_reason，include_uncertain=true 展开）；证据干净但为 public/protected API 面的符号 → medium（public_api_no_internal_usage），非 API 面（private/包级）→ high（no_usage_evidence，文本扫描不完整时降为 medium）。返回 confidence/evidence（含 annotation_string_mentions）/excluded_by/text_scan/coverage；不存在任何 confident-absent 类别；反射求值、动态代理、模板、跨模块/未索引源码不在覆盖范围内，删除前必须结合调用图 coverage、grep 与运行态复核。证据完整性门槛（2.6.3）：若索引正在后台更新、ast_usage_version 缺失/不匹配、或上次索引有 Java 文件 AST 用法提取失败（ast_usage_pending_files 非空），则 summary.usage_evidence_complete=false、usage_status 标出原因，原本的 dead_code 候选全部降级为 uncertain（reason=usage_index_incomplete, confidence=low），响应附带 warning，不给出确定性未使用结论；此时 index_status 也会报告 stale 且 detection=ast_usage_missing / ast_usage_incomplete。",
            deadCodeParams));

        // 29. find_circular_deps（循环依赖检测）
        Map<String, Object> circularDepsParams = new LinkedHashMap<>();
        circularDepsParams.put("class_name", Map.of("type", "string", "description", "起始类名（可选）"));
        circularDepsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) circularDepsParams.put("project", projectParam);
        toolsArray.add(createTool("find_circular_deps",
            "【循环依赖检测】检测类间的循环依赖。使用场景：架构分析，识别循环引用。",
            circularDepsParams));

        // 22. find_related_tests（查找与源代码相关的测试类）
        Map<String, Object> relatedTestsParams = new LinkedHashMap<>();
        relatedTestsParams.put("class_name", Map.of("type", "string", "description", "源类名或限定名（如 UserService, OrderController）"));
        relatedTestsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 10));
        if (multiProject) relatedTestsParams.put("project", projectParam);
        toolsArray.add(createTool("find_related_tests",
            "【测试关联】查找与源代码相关的测试类。使用场景：修改代码后知道需要运行哪些测试，了解测试覆盖情况。",
            relatedTestsParams));

        // 23. reindex（手动触发全量重新索引，异步执行）
        Map<String, Object> reindexParams = new LinkedHashMap<>();
        if (multiProject) reindexParams.put("project", projectParam);
        toolsArray.add(createTool("reindex",
            "【重新索引（异步）】触发项目全量重新索引。立即返回 job_id 与 status=accepted，索引在后台执行，不会超时；用 index_status（可带 job_id）轮询 phase/current/total 与最终 status=succeeded|failed。重复调用会复用正在进行中的任务。使用场景：索引为空、索引落后或结果可疑时。",
            reindexParams));

        // 24. index_status（查看索引状态）
        Map<String, Object> indexStatusParams = new LinkedHashMap<>();
        indexStatusParams.put("job_id", Map.of("type", "string", "description", "reindex 返回的 job_id（可选；不传则返回该项目最近一次任务的状态）"));
        if (multiProject) indexStatusParams.put("project", projectParam);
        toolsArray.add(createTool("index_status",
            "【索引状态】查看索引统计与新鲜度：last_indexed_at、last_indexed_commit、head_commit、changed_files、detection、state（empty|stale|fresh|unknown）、indexing、notice，AST 用法证据完整性（ast_usage_version、ast_usage_complete、ast_usage_pending_files、ast_usage_pending_sample；detection 可为 ast_usage_missing / ast_usage_incomplete），以及后台索引任务 job 的 status/phase/current/total/errors/warnings/ast_usage_pending_files。审计前先调用本工具确认索引就绪：空索引、索引落后或 AST 用法证据不完整时，空结果不代表没有调用/引用。",
            indexStatusParams));

        // 25. search_symbols（增强符号搜索）
        Map<String, Object> searchSymbolsParams = new LinkedHashMap<>();
        searchSymbolsParams.put("query", Map.of("type", "string", "description", "搜索关键词（支持 * 通配符，如 *Service, getUser*）"));
        searchSymbolsParams.put("kind", Map.of("type", "string", "description", "符号类型过滤: CLASS/METHOD/FIELD（可选）"));
        searchSymbolsParams.put("annotation", Map.of("type", "string", "description", "按注解过滤（如 RestController, Service, Component）（可选）"));
        searchSymbolsParams.put("limit", Map.of("type", "integer", "description", "最大返回数", "default", 20));
        if (multiProject) searchSymbolsParams.put("project", projectParam);
        toolsArray.add(createTool("search_symbols",
            "【高级符号搜索】增强的符号搜索，支持按类型和注解过滤。使用场景：查找所有 Controller（kind=CLASS, annotation=RestController），或查找所有 getter 方法（kind=METHOD, query=get*）。",
            searchSymbolsParams));

        // 26. get_code_metrics（获取代码度量）
        Map<String, Object> codeMetricsParams = new LinkedHashMap<>();
        codeMetricsParams.put("class_name", Map.of("type", "string", "description", "类名或限定名（如 UserService, com.example.OrderService）"));
        codeMetricsParams.put("file_path", Map.of("type", "string", "description", "文件路径（可选，与 class_name 二选一）"));
        if (multiProject) codeMetricsParams.put("project", projectParam);
        toolsArray.add(createTool("get_code_metrics",
            "【代码度量】获取类或文件的代码度量信息：代码行数、方法数、字段数、复杂度估算。使用场景：评估代码复杂度，识别大型类，代码审查前了解规模。",
            codeMetricsParams));

        // 统一输出协议：为所有列表型工具补充公共分页/投影参数（已有的不覆盖）
        for (JsonElement te : toolsArray) {
            JsonObject tool = te.getAsJsonObject();
            String tn = tool.get("name").getAsString();
            // search_code 自带 offset/limit 与引擎级分页，不套用通用投影/字节预算参数
            if (!OutputShaper.handles(tn) || "search_code".equals(tn)) continue;
            JsonObject props = tool.getAsJsonObject("inputSchema").getAsJsonObject("properties");
            if (!props.has("offset")) {
                JsonObject p = new JsonObject();
                p.addProperty("type", "integer");
                p.addProperty("description", "分页偏移（默认 0）；用 next_offset 取下一页");
                p.addProperty("default", 0);
                props.add("offset", p);
            }
            if (!props.has("limit")) {
                JsonObject p = new JsonObject();
                p.addProperty("type", "integer");
                p.addProperty("description", "每页条数（超上限会截断并在结果中标注 limit_clamped）");
                props.add("limit", p);
            }
            JsonObject detail = new JsonObject();
            detail.addProperty("type", "string");
            detail.addProperty("description", "输出详细度：compact（默认，精简长文本与低价值字段，降低上下文占用）或 full（完整字段；显式传入时兼容旧输出）");
            detail.addProperty("default", "compact");
            props.add("detail", detail);
            JsonObject fields = new JsonObject();
            fields.addProperty("type", "array");
            JsonObject items = new JsonObject();
            items.addProperty("type", "string");
            fields.add("items", items);
            fields.addProperty("description", "字段投影白名单（字符串数组，或逗号分隔字符串）；身份字段 name/qualified_name/file/line 等始终保留，未知字段名报 invalid_fields 错误");
            props.add("fields", fields);
            JsonObject mrb = new JsonObject();
            mrb.addProperty("type", "integer");
            mrb.addProperty("description", "单次响应列表的 UTF-8 字节预算（" + OutputShaper.MIN_BYTES + ".." + OutputShaper.MAX_BYTES + "，默认取服务端配置 config.yaml 的 max_result_bytes，未配置时 32768）；不足时 stop_reason=byte_budget、has_more=true，可用 next_offset 续取");
            props.add("max_result_bytes", mrb);
            if ("detect_dead_code".equals(tn)) {
                JsonObject iu = new JsonObject();
                iu.addProperty("type", "boolean");
                iu.addProperty("description", "是否展开证据不足的 uncertain 符号（默认 false，只返回 uncertain_total/uncertain_by_reason 计数）");
                iu.addProperty("default", false);
                props.add("include_uncertain", iu);
            }
        }

        // M1 3.0.0: core 档只暴露 6 个任务型 facade（full 档保持原有工具不变）
        if ("core".equalsIgnoreCase(config.getToolProfile())) {
            toolsArray = buildCoreFacadeTools(multiProject, projectParam);
        }

        JsonObject result = new JsonObject();
        result.add("tools", toolsArray);
        sendResult(id, result);
    }

    private void handleToolsCall(JsonElement id, JsonObject params) {
        String toolName = params.has("name") && params.get("name").isJsonPrimitive()
            ? params.get("name").getAsString() : "";
        try {
            if (toolName.isBlank()) {
                throw new IllegalArgumentException("tools/call 缺少必填参数 name");
            }
            JsonObject arguments;
            if (!params.has("arguments") || params.get("arguments").isJsonNull()) {
                arguments = new JsonObject();
            } else if (params.get("arguments").isJsonObject()) {
                arguments = params.getAsJsonObject("arguments");
            } else {
                throw new IllegalArgumentException("tools/call 的 arguments 必须是 JSON 对象");
            }
            String progressToken = extractProgressToken(params);
            if ("core".equalsIgnoreCase(config.getToolProfile())) {
                if (!CORE_FACADE_TOOLS.contains(toolName)) {
                    sendError(id, -32602, "tool_not_available_in_core_profile: " + toolName);
                    return;
                }
                handleCoreFacadeCall(id, toolName, arguments, progressToken);
                return;
            }
            if (CORE_FACADE_TOOLS.contains(toolName)) {
                sendError(id, -32602, "tool_not_available_in_full_profile: " + toolName);
                return;
            }
            // 工具调用入口：检测索引健康度，按需在后台调度自动刷新（不阻塞本次调用）
            boolean autoRefreshTriggered = autoRefreshOnEntry(toolName, arguments);
            // 列表型工具：处理函数读取完整列表（limit 提升），原始 limit/offset 交给 OutputShaper 统一分页
            JsonObject callArgs = OutputShaper.inflatedArgs(toolName, arguments);
            Map<String, Object> result = switch (toolName) {
                case "list_projects" -> callListProjects(callArgs);
                case "list_modules" -> callListModules(callArgs);
                case "find_symbol" -> callFindSymbol(callArgs);
                case "find_references" -> callFindReferences(callArgs);
                case "get_call_graph" -> callGetCallGraph(callArgs);
                case "search_code" -> callSearchCode(callArgs);
                case "get_file_info" -> callGetFileInfo(callArgs);
                case "search_config" -> callSearchConfig(callArgs);
                case "find_dependencies" -> callFindDependencies(callArgs);
                case "health" -> callHealth(callArgs);
                case "search_all_projects" -> callSearchAllProjects(callArgs);
                case "find_implementations" -> callFindImplementations(callArgs);
                case "find_overrides" -> callFindOverrides(callArgs);
                case "find_usages" -> callFindUsages(callArgs);
                case "find_annotations" -> callFindAnnotations(callArgs);
                case "find_by_annotation" -> callFindByAnnotation(callArgs);
                case "find_api_routes" -> callFindApiRoutes(callArgs);
                case "find_route" -> callFindRoute(callArgs);
                case "get_type_hierarchy" -> callGetTypeHierarchy(callArgs);
                case "get_bean_dependencies" -> callGetBeanDependencies(callArgs);
                case "get_bean_dependents" -> callGetBeanDependents(callArgs);
                case "find_bean_sources" -> callFindBeanSources(callArgs);
                case "find_config_bindings" -> callFindConfigBindings(callArgs);
                case "find_conditional_beans" -> callFindConditionalBeans(callArgs);
                case "trace_config_key" -> callTraceConfigKey(callArgs);
                case "audit_config_tree" -> callAuditConfigTree(callArgs);
                case "trace_config_chain" -> callTraceConfigChain(callArgs);
                case "complexity_report" -> callComplexityReport(callArgs);
                case "detect_dead_code" -> callDetectDeadCode(callArgs);
                case "find_circular_deps" -> callFindCircularDeps(callArgs);
                case "find_related_tests" -> callFindRelatedTests(callArgs);
                case "reindex" -> callReindex(callArgs, progressToken);
                case "index_status" -> callIndexStatus(callArgs);
                case "search_symbols" -> callSearchSymbols(callArgs);
                case "get_code_metrics" -> callGetCodeMetrics(callArgs);
                default -> Map.of("error", "Unknown tool: " + toolName);
            };
            var shaped = OutputShaper.shape(toolName, result, arguments, config.getMaxResultBytes());
            sendToolResult(id, decorateIndexNotice(toolName, shaped, autoRefreshTriggered));
        } catch (IllegalArgumentException e) {
            // #46：参数校验失败是调用方错误，映射为 JSON-RPC -32602 Invalid params，不再包装成服务端内部错误；
            // 日志降为 debug，避免用户漏传参数时刷 ERROR 栈。
            log.debug("工具参数错误: {}: {}", toolName, e.getMessage());
            sendInvalidParamsError(id, e);
        } catch (Exception e) {
            log.error("工具执行失败: {}", toolName, e);
            sendError(id, -32603, "Tool execution failed: " + e.getMessage());
        }
    }

    /**
     * 从 tools/call 的 params._meta.progressToken 取客户端提供的进度令牌（可为字符串或数字）。
     * 未提供时返回 null：此时不发送 notifications/progress。
     */
    private String extractProgressToken(JsonObject params) {
        if (params == null || !params.has("_meta")) return null;
        JsonElement meta = params.get("_meta");
        if (meta == null || !meta.isJsonObject()) return null;
        JsonElement token = meta.getAsJsonObject().get("progressToken");
        if (token == null || token.isJsonNull()) return null;
        String value = token.getAsString();
        return value.isEmpty() ? null : value;
    }

    // ==================== Tool Implementations ====================

    private Map<String, Object> callListProjects(JsonObject args) {
        List<Map<String, Object>> projectList = new ArrayList<>();
        int ready = 0;
        for (var entry : projects.entrySet()) {
            ProjectContext ctx = entry.getValue();
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("name", entry.getKey());
            info.put("root", ctx.config().getProjectRoot().toString());
            info.put("data_dir", ctx.config().getDataDir().toString());
            attachIndexReadiness(entry.getKey(), ctx, info);
            if ("fresh".equals(info.get("state")) && !Boolean.TRUE.equals(info.get("indexing"))) ready++;
            projectList.add(info);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projects", projectList);
        out.put("total", projectList.size());
        out.put("ready", ready);
        out.put("not_ready", projectList.size() - ready);
        out.put("default_project", defaultProjectName);
        return out;
    }

    private Map<String, Object> callListModules(JsonObject args) {
        List<Map<String, Object>> moduleList = new ArrayList<>();
        for (var entry : projects.entrySet()) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("name", entry.getKey());
            info.put("path", entry.getValue().config().getProjectRoot().toString());
            moduleList.add(info);
        }
        return Map.of(
            "modules", moduleList,
            "total", moduleList.size()
        );
    }

    private Map<String, Object> callFindSymbol(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String query = args.get("query").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var symbols = "*".equals(query) ? storage.listAllSymbols(limit) : storage.searchSymbolsByName(query, limit);
        return Map.of(
            "project", resolveProjectName(args),
            "symbols", symbols.stream().map(s -> Map.of(
                "id", s.id(),
                "name", s.name(),
                "qualified_name", s.qualifiedName(),
                "kind", s.kind().name(),
                "file", s.filePath(),
                "line", s.startLine(),
                "signature", s.signature() != null ? s.signature() : ""
            )).toList(),
            "total", symbols.size()
        );
    }

    private Map<String, Object> callFindReferences(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        if (!args.has("symbol_id") && !args.has("symbol_name")) {
            return Map.of("error", "必须提供 symbol_id 或 symbol_name 参数");
        }
        List<SymbolUsage> allUsages = storage.findAllSymbolUsages();
        if (allUsages.isEmpty()) {
            // 旧索引（索引格式 < 4 或没有 Java 用法）：回退到 code_references，保持向后兼容
            return legacyFindReferences(args, ctx, storage);
        }

        String projectName = resolveProjectName(args);
        List<Symbol> allSymbols = storage.listAllSymbols(Integer.MAX_VALUE);
        List<Symbol> targets;
        String queryDesc;
        if (args.has("symbol_id")) {
            long symbolId = args.get("symbol_id").getAsLong();
            targets = allSymbols.stream().filter(s -> s.id() == symbolId).toList();
            queryDesc = "symbol_id=" + symbolId;
        } else {
            String pattern = args.get("symbol_name").getAsString();
            targets = allSymbols.stream().filter(s -> namePatternMatches(s, pattern)).toList();
            queryDesc = "symbol_name=" + pattern;
        }

        UsageResolver.Result resolved = new UsageResolver(allSymbols, allUsages).resolveAll();
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Symbol target : targets) {
            for (UsageResolver.Resolved r : resolved.forSymbol(target.id())) {
                refs.add(usageReferenceItem(r, target));
            }
        }
        refs.sort(Comparator.comparing((Map<String, Object> m) -> String.valueOf(m.get("from_file")))
                .thenComparingInt(m -> ((Number) m.get("from_line")).intValue())
                .thenComparingLong(m -> ((Number) m.get("symbol_id")).longValue()));

        int exactCount = 0;
        int ambiguousCount = 0;
        for (Map<String, Object> m : refs) {
            if ("exact".equals(m.get("resolution"))) exactCount++;
            else if ("ambiguous".equals(m.get("resolution"))) ambiguousCount++;
        }
        Set<String> targetNames = new HashSet<>();
        for (Symbol t : targets) targetNames.add(t.name());
        int unresolvedSameName = 0;
        for (UsageResolver.Resolved r : resolved.resolutions()) {
            if (r.kind() == UsageResolver.ResolutionKind.UNRESOLVED && targetNames.contains(r.usage().refName())) {
                unresolvedSameName++;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("query", queryDesc);
        out.put("symbols_matched", targets.stream().map(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("name", s.name());
            m.put("qualified_name", s.qualifiedName());
            m.put("kind", s.kind().name());
            m.put("file", s.filePath());
            m.put("line", s.startLine());
            return m;
        }).toList());
        out.put("references", refs);
        out.put("total", refs.size());
        out.put("exact_count", exactCount);
        out.put("ambiguous_count", ambiguousCount);
        out.put("unresolved_same_name_usages", unresolvedSameName);
        out.put("usages_indexed", allUsages.size());
        out.put("evidence_mode", "symbol_usages");
        out.put("notice", "引用来自 AST 用法在查询时的目标解析：EXACT 表示按 receiver 类型/同类成员/唯一同名候选且参数个数匹配后确定到该符号；"
                + "AMBIGUOUS 表示名称与参数个数仍有多个同名候选，references 中每个候选各出现一次，不构成对任一候选已使用的证明；"
                + "仅字符串/注解文本提及不在此列表；unresolved_same_name_usages 为同名但无法解析的候选数，>0 时不能据此断言该符号未被使用。");
        return out;
    }

    private Map<String, Object> legacyFindReferences(JsonObject args, ProjectContext ctx, StorageService storage) throws Exception {
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 50;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", resolveProjectName(args));
        out.put("evidence_mode", "code_references");
        if (args.has("symbol_id")) {
            long symbolId = args.get("symbol_id").getAsLong();
            var references = storage.findReferencesBySymbol(symbolId);
            out.put("references", references.stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.id());
                m.put("from_file", r.fromFile());
                m.put("from_line", r.fromLine());
                m.put("context", r.context() != null ? r.context() : "");
                return m;
            }).toList());
            out.put("total", references.size());
        } else {
            String namePattern = args.get("symbol_name").getAsString();
            var references = storage.findReferencesBySymbolName(namePattern, limit);
            out.put("references", references.stream().map(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.id());
                m.put("symbol_id", r.symbolId());
                m.put("from_file", r.fromFile());
                m.put("from_line", r.fromLine());
                m.put("context", r.context() != null ? r.context() : "");
                return m;
            }).toList());
            out.put("total", references.size());
        }
        out.put("notice", "当前索引没有 symbol_usages（旧索引格式），引用来自 code_references（名称级匹配，无法区分重载与同名符号，也不区分生产/测试）。"
                + "建议完整 reindex 升级到索引格式 4 以获得 exact/ambiguous 解析。");
        return out;
    }

    private Map<String, Object> usageReferenceItem(UsageResolver.Resolved r, Symbol target) {
        SymbolUsage u = r.usage();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("symbol_id", target.id());
        m.put("target", target.qualifiedName());
        m.put("from_file", u.fromFile());
        m.put("from_line", u.fromLine());
        m.put("ref_kind", u.refKind());
        m.put("ref_name", u.refName());
        m.put("qualifier", u.qualifier());
        m.put("receiver_type", u.receiverType());
        m.put("arg_count", u.argCount());
        m.put("caller_symbol", u.callerSymbol());
        m.put("context", u.context() != null ? u.context() : "");
        m.put("resolution", r.kind() == UsageResolver.ResolutionKind.EXACT ? "exact" : "ambiguous");
        m.put("ambiguous", r.kind() == UsageResolver.ResolutionKind.AMBIGUOUS);
        m.put("basis", r.basis());
        String from = u.fromFile() == null ? "" : u.fromFile().replace('\\', '/');
        m.put("scope", isTestPath(from) ? "test" : "production");
        return m;
    }

    private static boolean isTestPath(String path) {
        String p = "/" + path.replace('\\', '/');
        return p.contains("/src/test/") || p.contains("/test/java/") || p.contains("/tests/") || p.endsWith("Test.java") || p.endsWith("Tests.java");
    }

    private static boolean namePatternMatches(Symbol s, String pattern) {
        if (pattern.contains("*")) {
            String regex = ".*" + pattern.replace(".", "\\.").replace("$", "\\$").replace("*", ".*") + ".*";
            return (s.name() != null && s.name().matches(regex)) || (s.qualifiedName() != null && s.qualifiedName().matches(regex));
        }
        return (s.name() != null && s.name().contains(pattern)) || (s.qualifiedName() != null && s.qualifiedName().contains(pattern));
    }

    private Map<String, Object> callGetCallGraph(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String methodName = args.get("method_name").getAsString();
        String direction = args.has("direction") ? args.get("direction").getAsString() : "both";
        String filter = args.has("filter") ? args.get("filter").getAsString() : "all";
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 50;

        boolean includeCallers = "callers".equals(direction) || "both".equals(direction);
        boolean includeCallees = "callees".equals(direction) || "both".equals(direction);

        var calls = storage.findCallsByMethod(methodName);
        String simpleName = simpleMethodName(methodName);
        boolean looseUsed = false;

        // 调用方：先精确匹配 callee_method = methodName；为空时按简单方法名宽松匹配名称级调用边
        List<Call> callers = new ArrayList<>();
        if (includeCallers) {
            for (Call c : calls) {
                if (c.calleeMethod().equals(methodName)) callers.add(c);
            }
            if (callers.isEmpty()) {
                Set<Long> seenIds = new HashSet<>();
                for (Call c : storage.findCallsByCalleeSimpleName(simpleName)) {
                    if (seenIds.add(c.id())) {
                        callers.add(c);
                        looseUsed = true;
                    }
                }
            }
        }
        // 被调用方：先精确匹配 caller_method = methodName；仅当传入短方法名时按调用方简单名宽松匹配
        List<Call> callees = new ArrayList<>();
        if (includeCallees) {
            for (Call c : calls) {
                if (c.callerMethod().equals(methodName)) callees.add(c);
            }
            if (callees.isEmpty() && !methodName.contains(".")) {
                Set<Long> seenIds = new HashSet<>();
                for (Call c : storage.findCallsByCallerSimpleName(simpleName)) {
                    if (c.callerMethod().equals(methodName)) continue;
                    if (seenIds.add(c.id())) {
                        callees.add(c);
                        looseUsed = true;
                    }
                }
            }
        }

        // 应用过滤
        if ("project".equals(filter)) {
            callers.removeIf(c -> isJdkMethod(c.callerMethod()));
            callees.removeIf(c -> isJdkMethod(c.calleeMethod()));
        } else if ("jdk".equals(filter)) {
            callers.removeIf(c -> !isJdkMethod(c.callerMethod()));
            callees.removeIf(c -> !isJdkMethod(c.calleeMethod()));
        }

        // 应用限制
        List<Call> callersLimited = callers.size() > limit ? new ArrayList<>(callers.subList(0, limit)) : callers;
        List<Call> calleesLimited = callees.size() > limit ? new ArrayList<>(callees.subList(0, limit)) : callees;
        String matchMode = looseUsed ? "loose_name_only" : (callers.isEmpty() && callees.isEmpty() ? "none" : "exact");

        // 查找当前方法所在的文件
        String callerFilePath = null;
        var callerSymbol = storage.findSymbolByQualifiedName(methodName);
        if (callerSymbol.isPresent()) {
            callerFilePath = callerSymbol.get().filePath();
        }
        final String finalCallerFile = callerFilePath;

        List<Map<String, Object>> callerList = callersLimited.stream().map(c -> {
                String file = c.callerFile();
                if (file == null || file.isEmpty() || "unknown".equals(file)) {
                    try {
                        var sym = storage.findSymbolByQualifiedName(c.callerMethod());
                        if (sym.isPresent()) file = sym.get().filePath();
                    } catch (Exception e) {}
                }
                boolean exact = c.calleeMethod().equals(methodName);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("method", c.callerMethod());
                item.put("file", file != null ? file : "unknown");
                item.put("line", c.callerLine());
                item.put("match", exact ? "exact" : "unresolved_name_match");
                if (!exact) item.put("stored_callee", c.calleeMethod());
                return item;
            }).toList();
        List<Map<String, Object>> calleeList = calleesLimited.stream().map(c -> {
                String calleeFile = c.calleeFile();
                String calleeType = null;

                if (calleeFile == null || calleeFile.isEmpty() || "unknown".equals(calleeFile)) {
                    // 尝试完全限定名查找
                    try {
                        var calleeSymbol = storage.findSymbolByQualifiedName(c.calleeMethod());
                        if (calleeSymbol.isPresent()) {
                            calleeFile = calleeSymbol.get().filePath();
                        } else {
                            // 尝试在当前文件的同级符号中查找
                            String calleeName = simpleMethodName(c.calleeMethod());
                            if (finalCallerFile != null) {
                                var sameFileSymbols = storage.findSymbolsByFile(finalCallerFile);
                                for (var s : sameFileSymbols) {
                                    if (s.name().equals(calleeName) && s.kind() == Symbol.SymbolKind.METHOD) {
                                        calleeFile = s.filePath();
                                        break;
                                    }
                                }
                            }
                            // 如果还没找到，搜索项目中同名方法
                            if (calleeFile == null || calleeFile.isEmpty() || "unknown".equals(calleeFile)) {
                                var candidates = storage.searchSymbolsByName(calleeName, 5);
                                for (var s : candidates) {
                                    if (s.name().equals(calleeName) && s.kind() == Symbol.SymbolKind.METHOD) {
                                        calleeFile = s.filePath();
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {}

                    // 如果仍然 unknown，提供类型提示
                    if (calleeFile == null || calleeFile.isEmpty() || "unknown".equals(calleeFile)) {
                        calleeType = inferCalleeType(c.calleeMethod());
                    }
                }

                boolean resolved = calleeFile != null && !calleeFile.isEmpty() && !"unknown".equals(calleeFile);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("method", c.calleeMethod());
                result.put("file", resolved ? calleeFile : "unknown");
                result.put("line", c.callerLine());
                result.put("kind", c.calleeMethod().contains("::") ? "method_reference" : "method_call");
                result.put("resolved_file", resolved);
                if (calleeType != null) {
                    result.put("type", calleeType);
                }
                return result;
            }).toList();

        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("complete", false);
        coverage.put("method_resolution", "name_based_partial");
        coverage.put("includes", List.of(
            "方法体内的方法调用表达式（含 lambda 体内的调用，归属于定义 lambda 的外层方法）",
            "方法引用 Scope::method（记录为名称级调用边，kind=method_reference）",
            "裸方法名与 this.method 调用在同一文件内解析到同名方法符号"
        ));
        coverage.put("limitations", List.of(
            "未做完整类型解析：变量/链式调用（如 service.foo()）当精确限定名查不到时，callee 只以名称级保存，可能未指向真实声明或只指向同名方法",
            "接口/抽象类的多态调用只指向声明处，不展开到实现类；重载方法共用同一限定名",
            "反射、字符串拼装、配置驱动（如 @Scheduled 入口）等动态调用不产生调用边",
            "响应式回调中的 lambda：其体内调用归属于定义它的外层方法，而不是回调最终执行者；回调发生时机无法从静态调用图判断"
        ));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", resolveProjectName(args));
        out.put("method", methodName);
        out.put("filter", filter);
        out.put("limit", limit);
        out.put("match_mode", matchMode);
        out.put("callers", callerList);
        out.put("callees", calleeList);
        out.put("total", callersLimited.size() + calleesLimited.size());
        out.put("coverage", coverage);
        List<String> notices = new ArrayList<>();
        if ("loose_name_only".equals(matchMode)) {
            notices.add("精确限定名没有命中，结果按简单方法名宽松匹配（match_mode=loose_name_only），可能包含不同类的同名方法，请核对 file/line。");
        }
        if (includeCallers && callerList.isEmpty()) {
            notices.add("未找到调用方记录；这不代表没有调用方：可能调用以未解析名称保存、位于未索引文件，或经由反射/动态代理触发，请结合 grep 或运行态验证。");
        }
        if (includeCallees && calleeList.isEmpty()) {
            notices.add("未找到从该方法出发的调用记录；可能调用以未解析名称保存、位于未索引文件，或经由反射/动态代理/回调触发，请先确认 index_status 并就绪后再复核。");
        }
        if (!notices.isEmpty()) out.put("notice", String.join(" ", notices));
        return out;
    }

    /**
     * 从完全限定名或短名称中提取简单方法名
     */
    private String extractSimpleName(String name) {
        if (name == null) return "";
        int lastDot = name.lastIndexOf('.');
        return lastDot >= 0 ? name.substring(lastDot + 1) : name;
    }

    /**
     * 提取简单方法名：兼容方法引用 Scope::method 与 a.b.method 限定名。
     */
    private String simpleMethodName(String name) {
        if (name == null) return "";
        String s = name;
        int idx = s.lastIndexOf("::");
        if (idx >= 0) s = s.substring(idx + 2);
        int lastDot = s.lastIndexOf('.');
        return lastDot >= 0 ? s.substring(lastDot + 1) : s;
    }

    /**
     * 推断 callee 的类型，为大模型提供更友好的提示
     */
    private String inferCalleeType(String calleeMethod) {
        if (calleeMethod == null || calleeMethod.isEmpty()) {
            return "UNKNOWN";
        }

        // JDK 标准库方法
        if (calleeMethod.startsWith("java.") || calleeMethod.startsWith("javax.") ||
            calleeMethod.startsWith("jdk.")) {
            return "JDK";
        }

        // Kotlin/Scala 标准库
        if (calleeMethod.startsWith("kotlin.") || calleeMethod.startsWith("kotlinx.") ||
            calleeMethod.startsWith("scala.") || calleeMethod.startsWith("scala.meta.")) {
            return "KOTLIN_SCALA_STD";
        }

        // 日志框架
        if (calleeMethod.startsWith("org.slf4j.") || calleeMethod.startsWith("ch.qos.logback.") ||
            calleeMethod.startsWith("org.apache.logging.")) {
            return "LOGGING";
        }

        // Lambda 表达式（包含 ->）
        if (calleeMethod.contains("->") || calleeMethod.contains("lambda")) {
            return "LAMBDA";
        }

        // Stream 操作
        if (calleeMethod.contains("stream()") || calleeMethod.contains(".filter") ||
            calleeMethod.contains(".map") || calleeMethod.contains(".flatMap") ||
            calleeMethod.contains(".reduce") || calleeMethod.contains(".collect") ||
            calleeMethod.contains(".forEach")) {
            return "STREAM";
        }

        // Optional 操作
        if (calleeMethod.contains("Optional") || calleeMethod.endsWith(".isPresent()") ||
            calleeMethod.endsWith(".get()") || calleeMethod.contains(".orElse")) {
            return "OPTIONAL";
        }

        // 常见静态方法模式
        if (calleeMethod.equals("Map.of") || calleeMethod.equals("Map.ofEntries") ||
            calleeMethod.equals("Map.copyOf") || calleeMethod.equals("Map.entry") ||
            calleeMethod.equals("List.of") || calleeMethod.equals("List.copyOf") ||
            calleeMethod.equals("Set.of") || calleeMethod.equals("Set.copyOf") ||
            calleeMethod.equals("List.of") || calleeMethod.equals("Arrays.asList") ||
            calleeMethod.equals("Arrays.stream") || calleeMethod.equals("Collections.unmodifiableList") ||
            calleeMethod.equals("Objects.requireNonNull") || calleeMethod.equals("Objects.equals") ||
            calleeMethod.equals("String.format") || calleeMethod.equals("String.join") ||
            calleeMethod.equals("Integer.parseInt") || calleeMethod.equals("Long.parseLong") ||
            calleeMethod.equals("System.currentTimeMillis")) {
            return "STATIC_METHOD";
        }

        // 字符串字面量方法
        if (calleeMethod.startsWith("\"") || calleeMethod.contains("\".")) {
            return "STRING_LITERAL";
        }

        // 数字字面量方法
        if (calleeMethod.matches("\\d+\\..*")) {
            return "NUMBER_LITERAL";
        }

        // 链式调用（包含多个点号和括号）
        if (calleeMethod.contains("(") && calleeMethod.contains(").")) {
            return "CHAIN_CALL";
        }

        // Record 访问器（以 .name(), .kind() 等结尾）
        if (calleeMethod.endsWith(".name()") || calleeMethod.endsWith(".kind()") ||
            calleeMethod.endsWith(".filePath()") || calleeMethod.endsWith(".startLine()") ||
            calleeMethod.endsWith(".endLine()") || calleeMethod.endsWith(".id()") ||
            calleeMethod.endsWith(".isEmpty()") || calleeMethod.endsWith(".size()")) {
            return "RECORD_ACCESSOR";
        }

        // 静态方法调用（类名.方法名，类名首字母大写）
        if (calleeMethod.matches("[A-Z][a-zA-Z0-9_]*\\.[a-zA-Z_][a-zA-Z0-9_]*")) {
            return "STATIC_METHOD";
        }

        // 变量方法调用（单个标识符.方法名）
        if (calleeMethod.matches("[a-zA-Z_][a-zA-Z0-9_]*\\.[a-zA-Z_][a-zA-Z0-9_]*")) {
            return "VARIABLE_METHOD";
        }

        return "UNKNOWN";
    }

    /**
     * 判断是否为 JDK 内部方法
     */
    private boolean isJdkMethod(String methodName) {
        if (methodName == null) return false;
        return methodName.startsWith("java.") ||
               methodName.startsWith("javax.") ||
               methodName.startsWith("jdk.") ||
               methodName.startsWith("sun.") ||
               methodName.startsWith("com.sun.") ||
               methodName.startsWith("kotlin.") ||
               methodName.startsWith("kotlinx.") ||
               methodName.startsWith("scala.") ||
               methodName.startsWith("scala.meta.") ||
               methodName.startsWith("org.slf4j.") ||
               methodName.startsWith("ch.qos.logback.");
    }

    /**
     * search_code：基于 {@link CodeSearchEngine} 对索引中的符号与代码块做本地扫描。
     * 支持子串/通配符/正则、include/exclude 路径过滤、offset/limit 分页与生产/测试标注；
     * 返回的 total 是精确命中总数（不受分页影响）。
     */
    private Map<String, Object> callSearchCode(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        return buildSearchResult(resolveProjectName(args), ctx, args);
    }

    /**
     * search_code 与 search_all_projects 共用的检索实现：解析参数、调用 CodeSearchEngine.search
     * 并构造对外结果（symbols / chunks / matches / 统计 / 覆盖信息）。不附加 index_notice。
     */
    private Map<String, Object> buildSearchResult(String projectName, ProjectContext ctx, JsonObject args) throws Exception {
        String query = args.get("query").getAsString();
        boolean regex = args.has("regex") && !args.get("regex").isJsonNull() && args.get("regex").getAsBoolean();
        String include = args.has("include") && !args.get("include").isJsonNull() ? args.get("include").getAsString() : null;
        String exclude = args.has("exclude") && !args.get("exclude").isJsonNull() ? args.get("exclude").getAsString() : null;
        int offset = args.has("offset") && !args.get("offset").isJsonNull() ? args.get("offset").getAsInt() : 0;
        int limit = args.has("limit") && !args.get("limit").isJsonNull()
                ? args.get("limit").getAsInt() : CodeSearchEngine.DEFAULT_LIMIT;
        String sourceArg = args.has("source") && !args.get("source").isJsonNull() ? args.get("source").getAsString() : null;
        String source = CodeSearchEngine.normalizeSource(sourceArg);

        long startedAt = System.nanoTime();
        CodeSearchEngine.Page page = CodeSearchEngine.search(ctx.config().getProjectRoot(), ctx.storage(),
                new CodeSearchEngine.Request(query, regex, include, exclude, offset, limit, source), ctx.config());
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;

        boolean wildcard = !regex && (query.indexOf('*') >= 0 || query.indexOf('?') >= 0);
        // 只有字面子串查询的高亮位置是精确的：通配符和正则无法把匹配区间映射回原文，统一返回空数组
        boolean highlightLiteral = !regex && !wildcard;
        String mode = regex ? "regex" : (wildcard ? "wildcard" : "substring");

        List<Map<String, Object>> symbolMaps = new ArrayList<>();
        for (Symbol s : page.symbols()) {
            Map<String, Object> symbolMap = new LinkedHashMap<>();
            symbolMap.put("name", s.name());
            symbolMap.put("qualified_name", s.qualifiedName());
            symbolMap.put("kind", s.kind().name());
            symbolMap.put("file", s.filePath());
            symbolMap.put("line", s.startLine());
            symbolMap.put("file_line", s.filePath() + ":" + s.startLine());
            symbolMap.put("scope", CodeSearchEngine.isTestPath(s.filePath()) ? "test" : "production");
            symbolMap.put("highlights", highlightLiteral ? computeHighlights(s.name(), query) : List.of());
            symbolMaps.add(symbolMap);
        }
        List<Map<String, Object>> chunkMaps = new ArrayList<>();
        for (Chunk c : page.chunks()) {
            Map<String, Object> chunkMap = new LinkedHashMap<>();
            chunkMap.put("file", c.filePath());
            chunkMap.put("name", c.name() != null ? c.name() : "");
            chunkMap.put("type", c.type().name());
            chunkMap.put("line", c.startLine());
            chunkMap.put("file_line", c.filePath() + ":" + c.startLine());
            chunkMap.put("scope", CodeSearchEngine.isTestPath(c.filePath()) ? "test" : "production");
            // 为代码块内容添加高亮（字面子串查询）
            if (c.content() != null) {
                chunkMap.put("highlights", highlightLiteral ? computeHighlights(c.content(), query) : List.of());
            }
            chunkMaps.add(chunkMap);
        }
        List<Map<String, Object>> matchMaps = new ArrayList<>();
        for (CodeSearchEngine.LineMatch m : page.matches()) {
            Map<String, Object> matchMap = new LinkedHashMap<>();
            matchMap.put("file", m.filePath());
            matchMap.put("line", m.line());
            matchMap.put("column", m.column());
            matchMap.put("file_line", m.filePath() + ":" + m.line());
            matchMap.put("scope", CodeSearchEngine.isTestPath(m.filePath()) ? "test" : "production");
            matchMap.put("text", m.text());
            matchMaps.add(matchMap);
        }

        Map<String, Object> byScope = new LinkedHashMap<>();
        byScope.put("production", page.productionHits());
        byScope.put("test", page.testHits());

        CodeSearchEngine.ScanStats stats = page.scanStats();
        Map<String, Object> workspaceScan = new LinkedHashMap<>();
        workspaceScan.put("files_scanned", stats.filesScanned());
        workspaceScan.put("files_skipped_large", stats.filesSkippedLarge());
        workspaceScan.put("files_skipped_binary", stats.filesSkippedBinary());
        workspaceScan.put("files_skipped_unreadable", stats.filesSkippedUnreadable());
        workspaceScan.put("bytes_scanned", stats.bytesScanned());
        workspaceScan.put("truncated", stats.truncated());
        workspaceScan.put("stop_reason", stats.stopReason());

        List<String> sources = new ArrayList<>();
        if (!CodeSearchEngine.SOURCE_FILES.equals(source)) sources.add("index");
        if (!CodeSearchEngine.SOURCE_INDEX.equals(source) && ctx.config().getProjectRoot() != null) sources.add("files");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("source", source);
        out.put("symbols", symbolMaps);
        out.put("chunks", chunkMaps);
        out.put("matches", matchMaps);
        out.put("total", page.total());
        out.put("total_symbols", page.totalSymbols());
        out.put("total_chunks", page.totalChunks());
        out.put("total_matches", page.totalMatches());
        out.put("offset", page.offset());
        out.put("limit", page.limit());
        out.put("returned", symbolMaps.size() + chunkMaps.size() + matchMaps.size());
        out.put("returned_symbols", symbolMaps.size());
        out.put("returned_chunks", chunkMaps.size());
        out.put("returned_matches", matchMaps.size());
        out.put("has_more", page.hasMore());
        out.put("next_offset", page.nextOffset());
        out.put("by_scope", byScope);
        out.put("sources", sources);
        out.put("workspace_scan", workspaceScan);
        Map<String, Object> searchScope = new LinkedHashMap<>();
        boolean respectGitignore = ctx.config().isRespectGitignore();
        String[] configuredExcludes = ctx.config().getExcludePatterns();
        searchScope.put("gitignore_applied", respectGitignore);
        searchScope.put("config_exclude_patterns", configuredExcludes == null ? List.of() : Arrays.asList(configuredExcludes));
        searchScope.put("include_patterns_applied_to_text_scan", false);
        searchScope.put("note", "工作区文本检索（source=all/files）服从 .gitignore、内置排除目录与 exclude_patterns；"
                + "include_patterns 只在索引构建时限制进入索引的文件，不限制文本检索覆盖的未索引文本类型。"
                + "命中范围以 workspace_scan.truncated 为准，仍建议用 git grep 做最终核对。");
        out.put("search_scope", searchScope);
        out.put("mode", mode);
        out.put("scan", "local_scan");
        out.put("query_time_ms", elapsedMs);
        return out;
    }

    private Map<String, Object> callGetFileInfo(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String filePath = args.get("file_path").getAsString();
        
        // 统一路径分隔符为正斜杠
        filePath = filePath.replace("\\", "/");

        var symbols = storage.findSymbolsByFile(filePath);
        var chunks = storage.findChunksByFile(filePath);

        return Map.of(
            "project", resolveProjectName(args),
            "file", filePath,
            "symbol_count", symbols.size(),
            "chunk_count", chunks.size(),
            "symbols", symbols.stream().map(s -> Map.of(
                "name", s.name(),
                "qualified_name", s.qualifiedName(),
                "kind", s.kind().name(),
                "line", s.startLine(),
                "signature", s.signature() != null ? s.signature() : ""
            )).toList(),
            "chunks", chunks.stream().map(c -> Map.of(
                "type", c.type().name(),
                "name", c.name() != null ? c.name() : "",
                "line", c.startLine()
            )).toList(),
            "total", symbols.size() + chunks.size()
        );
    }

    private Map<String, Object> callSearchConfig(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        if (!args.has("query") || args.get("query").isJsonNull()) {
            throw new IllegalArgumentException("缺少必填参数: query（按字面子串匹配配置键/值/原文；匹配全部可传空字符串）");
        }
        String query = args.get("query").getAsString();
        String configType = null;
        if (args.has("config_type") && !args.get("config_type").isJsonNull()) {
            configType = args.get("config_type").getAsString().trim().toUpperCase(java.util.Locale.ROOT);
            if (!java.util.Set.of("YAML", "PROPERTIES", "ENV").contains(configType)) {
                throw new IllegalArgumentException("参数无效: config_type 必须是 YAML、PROPERTIES 或 ENV，实际为: " + configType);
            }
        }
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;
        if (limit <= 0) {
            throw new IllegalArgumentException("参数无效: limit 必须为正整数，实际为: " + limit);
        }

        // OutputShaper 会把 limit 放大后再按请求的页大小切片；这里返回完整匹配集，total 用独立 COUNT(*)。
        var entries = storage.searchConfigEntries(query, configType, limit, 0);
        int total = storage.countConfigEntries(query, configType);
        return Map.of(
            "project", resolveProjectName(args),
            "config_entries", entries.stream().map(e -> Map.of(
                "id", e.id(),
                "file", e.filePath(),
                "line", e.line(),
                "key", e.key(),
                "value", e.value() != null ? e.value() : "",
                "type", e.configType().name(),
                "content", e.content() != null ? e.content() : ""
            )).toList(),
            "total", total
        );
    }

    private Map<String, Object> callFindDependencies(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String query = args.has("query") && !args.get("query").isJsonNull() ? args.get("query").getAsString() : "*";
        String depType = null;
        if (args.has("dep_type") && !args.get("dep_type").isJsonNull()) {
            depType = args.get("dep_type").getAsString().trim().toUpperCase(java.util.Locale.ROOT);
            if (!java.util.Set.of("POM", "GRADLE", "IVY").contains(depType)) {
                throw new IllegalArgumentException("参数无效: dep_type 必须是 POM、GRADLE 或 IVY，实际为: " + depType);
            }
        }
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;
        if (limit <= 0) {
            throw new IllegalArgumentException("参数无效: limit 必须为正整数，实际为: " + limit);
        }

        var deps = storage.searchDependencies(query, depType, limit, 0);
        int total = storage.countDependencies(query, depType);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", resolveProjectName(args));
        out.put("dependencies", deps.stream().map(d -> Map.of(
                "id", d.id(),
                "file", d.filePath(),
                "line", d.line(),
                "group_id", d.groupId() != null ? d.groupId() : "",
                "artifact_id", d.artifactId(),
                "version", d.version() != null ? d.version() : "",
                "scope", d.scope(),
                "type", d.depType().name(),
                "classifier", d.classifier() != null ? d.classifier() : ""
            )).toList());
        out.put("total", total);
        java.nio.file.Path root = ctx.config().getProjectRoot();
        boolean antBuild = java.nio.file.Files.exists(root.resolve("build.xml"));
        boolean ivyFile = java.nio.file.Files.exists(root.resolve("ivy.xml"));
        boolean anyIvyDeps = !storage.searchDependencies("*", "IVY", 1, 0).isEmpty();
        if (antBuild || ivyFile || anyIvyDeps) {
            String source = ivyFile ? "ivy.xml" : (antBuild ? "build.xml" : "ivy.xml/build.xml");
            String notice = "检测到 Ant 构建（" + source + "）：依赖仅通过 Ivy <dependency org/name/rev/conf> 静态启发式解析；"
                + "不执行 Ant 任务、fileset/pathelement 等类路径声明不计入依赖，conf 到 scope 的映射为启发式。";
            if (total == 0) {
                notice += " 当前未解析到匹配依赖；请检查 ivy.xml/build.xml 中是否存在带 org/name/rev 属性的 <dependency> 声明。";
            }
            out.put("notice", notice);
        }
        return out;
    }

    private Map<String, Object> callFindImplementations(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String interfaceName = args.get("interface_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var implementations = storage.findImplementations(interfaceName, limit);
        return Map.of(
            "project", resolveProjectName(args),
            "interface", interfaceName,
            "implementations", implementations.stream().map(s -> Map.of(
                "id", s.id(),
                "name", s.name(),
                "qualified_name", s.qualifiedName(),
                "file", s.filePath(),
                "line", s.startLine(),
                "super_class", s.superClass() != null ? s.superClass() : "",
                "interfaces", s.interfaces() != null ? s.interfaces() : List.of()
            )).toList(),
            "total", implementations.size()
        );
    }

    private Map<String, Object> callFindOverrides(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String methodName = args.get("method_name").getAsString();
        String className = args.get("class_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var overrides = storage.findOverrides(methodName, className, limit);
        return Map.of(
            "project", resolveProjectName(args),
            "method", methodName,
            "parent_class", className,
            "overrides", overrides.stream().map(s -> Map.of(
                "id", s.id(),
                "name", s.name(),
                "qualified_name", s.qualifiedName(),
                "file", s.filePath(),
                "line", s.startLine(),
                "signature", s.signature() != null ? s.signature() : "",
                "return_type", s.returnType() != null ? s.returnType() : ""
            )).toList(),
            "total", overrides.size()
        );
    }

    private Map<String, Object> callFindUsages(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String fieldName = args.get("field_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 50;

        var usages = storage.findFieldUsages(fieldName, limit);
        return Map.of(
            "project", resolveProjectName(args),
            "field", fieldName,
            "usages", usages.stream().map(r -> Map.of(
                "id", r.id(),
                "file", r.fromFile(),
                "line", r.fromLine(),
                "context", r.context() != null ? r.context() : ""
            )).toList(),
            "total", usages.size()
        );
    }

    private Map<String, Object> callFindAnnotations(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String symbolName = args.get("symbol_name").getAsString();

        var annotations = storage.findAnnotationsBySymbolName(symbolName);
        return Map.of(
            "project", resolveProjectName(args),
            "symbol", symbolName,
            "annotations", annotations.stream().map(a -> Map.of(
                "id", a.id(),
                "name", a.name(),
                "attributes", a.attributes() != null ? a.attributes() : Map.of()
            )).toList(),
            "total", annotations.size()
        );
    }

    private Map<String, Object> callFindByAnnotation(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String annotationName = args.get("annotation_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var symbols = storage.findByAnnotation(annotationName, limit);
        return Map.of(
            "project", resolveProjectName(args),
            "annotation", annotationName,
            "symbols", symbols.stream().map(s -> Map.of(
                "id", s.id(),
                "name", s.name(),
                "qualified_name", s.qualifiedName(),
                "kind", s.kind().name(),
                "file", s.filePath(),
                "line", s.startLine()
            )).toList(),
            "total", symbols.size()
        );
    }

    // ==================== v1.6.0 Tools ====================

    private Map<String, Object> callFindApiRoutes(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String query = args.has("query") ? args.get("query").getAsString() : "";
        String httpMethod = args.has("http_method") ? args.get("http_method").getAsString() : null;
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 50;

        var routes = storage.searchApiRoutes(query, httpMethod, limit);
        Map<String, List<Symbol>> symbolsByFile = new HashMap<>();
        return Map.of(
            "project", resolveProjectName(args),
            "routes", routes.stream().map(r -> routeItem(storage, r, symbolsByFile)).toList(),
            "total", routes.size()
        );
    }

    /**
     * 把 api_routes 记录补全为可区分多条路由的 handler 证据。旧索引的 symbol_id 可能指向 CLASS，
     * 因此不信任该列，而是在同文件 METHOD 符号里按 startLine 精确匹配（兼容同一索引热升级）。
     */
    private static Map<String, Object> routeItem(StorageService storage, ApiRoute r, Map<String, List<Symbol>> cache) {
        List<Symbol> symbols;
        if (cache.containsKey(r.filePath())) {
            symbols = cache.get(r.filePath());
        } else {
            try {
                symbols = storage.findSymbolsByFile(r.filePath());
            } catch (Exception e) {
                symbols = List.of();
            }
            cache.put(r.filePath(), symbols);
        }
        Symbol handler = null;
        String controllerName = "";
        String controllerQualifiedName = "";
        for (Symbol s : symbols) {
            if (s.kind() == Symbol.SymbolKind.CLASS && controllerName.isEmpty()) {
                controllerName = s.name();
                controllerQualifiedName = s.qualifiedName();
            }
            if (s.kind() == Symbol.SymbolKind.METHOD) {
                if (s.startLine() == r.startLine()) {
                    handler = s;
                } else if (handler == null && s.startLine() <= r.startLine() && s.endLine() >= r.startLine()) {
                    handler = s;
                }
            }
        }
        if (handler != null && handler.parentClass() != null && !handler.parentClass().isBlank()) {
            controllerName = handler.parentClass();
        }
        String methodPath = r.methodPath() == null ? "" : r.methodPath();
        String basePath = r.basePath() == null ? "" : r.basePath();
        String fullPath = r.path() == null ? "" : r.path();
        String httpMethod = r.httpMethod() == null ? "" : r.httpMethod();
        String signature = handler != null && handler.signature() != null ? handler.signature() : "";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", "http_route");
        m.put("http_method", httpMethod);
        m.put("full_path", fullPath);
        m.put("path", fullPath);
        m.put("base_path", basePath);
        m.put("method_path", methodPath);
        m.put("controller", controllerName);
        m.put("controller_qualified_name", controllerQualifiedName);
        m.put("handler", handler != null ? handler.qualifiedName() : "");
        m.put("java_method", handler != null ? handler.name() : "");
        m.put("symbol", handler != null ? handler.qualifiedName() : (controllerQualifiedName.isEmpty() ? controllerName : controllerQualifiedName));
        m.put("handler_symbol_id", handler != null ? handler.id() : 0L);
        m.put("handler_resolved", handler != null);
        m.put("signature", signature);
        m.put("parameters", routeSignatureParameters(signature));
        m.put("return_type", handler != null && handler.returnType() != null ? handler.returnType() : "");
        m.put("file", r.filePath());
        m.put("line", r.startLine());
        m.put("note", handler != null
            ? httpMethod + " " + fullPath + " → " + handler.name() + "（" + controllerName + "）"
            : httpMethod + " " + fullPath + " → 未能解析 handler 方法（旧索引或解析降级）");
        return m;
    }

    /** 从 "ReturnType method(Type a, Map<String, X> b)" 签名中提取参数列表（忽略泛型里的逗号）。 */
    private static List<String> routeSignatureParameters(String signature) {
        if (signature == null) return List.of();
        int open = signature.indexOf('(');
        int close = signature.lastIndexOf(')');
        if (open < 0 || close <= open) return List.of();
        String inside = signature.substring(open + 1, close).trim();
        if (inside.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        int depth = 0, start = 0;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '<' || c == '(' || c == '[') depth++;
            else if ((c == '>' || c == ')' || c == ']') && depth > 0) depth--;
            else if (c == ',' && depth == 0) {
                out.add(inside.substring(start, i).trim());
                start = i + 1;
            }
        }
        out.add(inside.substring(start).trim());
        return out;
    }

    private Map<String, Object> callFindRoute(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String httpMethod = args.get("http_method").getAsString();
        String path = args.get("path").getAsString();

        // 精确匹配
        var routes = storage.searchApiRoutes(path, httpMethod, 10);
        
        // 如果没有精确匹配，尝试模糊匹配
        if (routes.isEmpty()) {
            routes = storage.searchApiRoutes(path.substring(1), httpMethod, 10);
        }

        if (routes.isEmpty()) {
            return Map.of(
                "project", resolveProjectName(args),
                "http_method", httpMethod,
                "path", path,
                "matched", false,
                "total", 0
            );
        }

        var route = routes.getFirst();
        String controllerName = "";
        try {
            var symbols = storage.findSymbolsByFile(route.filePath());
            for (var s : symbols) {
                if (s.kind() == Symbol.SymbolKind.CLASS) {
                    controllerName = s.name();
                }
            }
        } catch (Exception e) {
            // ignore
        }

        return Map.of(
            "project", resolveProjectName(args),
            "http_method", httpMethod,
            "path", path,
            "matched", true,
            "matched_route", route.path(),
            "controller", controllerName,
            "file", route.filePath(),
            "line", route.startLine(),
            "total", 1
        );
    }

    private Map<String, Object> callGetTypeHierarchy(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String className = args.get("class_name").getAsString();
        String direction = args.has("direction") ? args.get("direction").getAsString() : "both";
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 50;

        List<Symbol> parents = List.of();
        List<Symbol> children = List.of();

        if ("up".equals(direction) || "both".equals(direction)) {
            parents = storage.findTypeHierarchyUp(className, limit).stream()
                .filter(s -> !s.name().equals(className) && !s.qualifiedName().equals(className))
                .toList();
        }
        if ("down".equals(direction) || "both".equals(direction)) {
            children = storage.findTypeHierarchyDown(className, limit);
        }

        return Map.of(
            "project", resolveProjectName(args),
            "class", className,
            "parents", parents.stream().map(s -> Map.of(
                "name", s.name(),
                "qualified_name", s.qualifiedName() != null ? s.qualifiedName() : "",
                "type", s.superClass() != null && s.superClass().equals(className) ? "extends" : "implements"
            )).toList(),
            "children", children.stream().map(s -> Map.of(
                "name", s.name(),
                "qualified_name", s.qualifiedName() != null ? s.qualifiedName() : "",
                "type", className.equals(s.superClass()) ? "extends" : "implements"
            )).toList(),
            "depth", Math.max(parents.size(), children.size()),
            "total", parents.size() + children.size()
        );
    }

    private Map<String, Object> callGetBeanDependencies(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String beanName = args.get("bean_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        // 查找 Bean 的 symbolId
        var symbols = storage.searchSymbolsByName(beanName, 1);
        if (symbols.isEmpty()) {
            return Map.of(
                "project", resolveProjectName(args),
                "bean", beanName,
                "dependencies", List.of(),
                "total", 0
            );
        }

        long beanSymbolId = symbols.getFirst().id();
        var deps = storage.findBeanDependencies(beanSymbolId, limit);

        return Map.of(
            "project", resolveProjectName(args),
            "bean", beanName,
            "dependencies", deps.stream().map(d -> {
                String dependsOnName = d.dependsOnType();
                // 尝试获取被依赖方的详细信息
                if (d.dependsOnSymbolId() != null) {
                    try {
                        var depSymbols = storage.searchSymbolsByName(dependsOnName, 1);
                        if (!depSymbols.isEmpty()) {
                            dependsOnName = depSymbols.getFirst().qualifiedName();
                        }
                    } catch (Exception e) {
                        // ignore
                    }
                }
                return Map.of(
                    "type", dependsOnName,
                    "injection_type", d.injectionType(),
                    "field_name", d.fieldName() != null ? d.fieldName() : "",
                    "file", d.filePath(),
                    "line", d.startLine()
                );
            }).toList(),
            "total", deps.size()
        );
    }

    private Map<String, Object> callGetBeanDependents(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String beanName = args.get("bean_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        // 查找 Bean 的 symbolId
        var symbols = storage.searchSymbolsByName(beanName, 1);
        if (symbols.isEmpty()) {
            return Map.of(
                "project", resolveProjectName(args),
                "bean", beanName,
                "dependents", List.of(),
                "total", 0
            );
        }

        long beanSymbolId = symbols.getFirst().id();
        var dependents = storage.findBeanDependents(beanSymbolId, limit);

        return Map.of(
            "project", resolveProjectName(args),
            "bean", beanName,
            "dependents", dependents.stream().map(d -> {
                String beanFullName = beanName;
                // 尝试获取依赖方的详细信息
                try {
                    var beanSymbols = storage.findSymbolsByFile(d.filePath());
                    for (var s : beanSymbols) {
                        if (s.kind() == Symbol.SymbolKind.CLASS) {
                            beanFullName = s.name();
                            break;
                        }
                    }
                } catch (Exception e) {
                    // ignore
                }
                return Map.of(
                    "name", beanFullName,
                    "injection_type", d.injectionType(),
                    "file", d.filePath(),
                    "line", d.startLine()
                );
            }).toList(),
            "total", dependents.size()
        );
    }

    private Map<String, Object> callFindBeanSources(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String typeName = args.get("type_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var sources = storage.findBeanSourcesByType(typeName);

        return Map.of(
            "project", resolveProjectName(args),
            "type_name", typeName,
            "sources", sources.stream().map(s -> Map.of(
                "bean_name", s.beanName(),
                "source_type", s.sourceType(),
                "file", s.filePath(),
                "line", s.startLine()
            )).toList(),
            "total", sources.size()
        );
    }

    private Map<String, Object> callFindConfigBindings(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String prefix = args.get("config_prefix").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var bindings = storage.findConfigBindingsByPrefix(prefix);

        List<Map<String, Object>> items = new ArrayList<>();
        for (var b : bindings) {
            if (items.size() >= limit) break;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("config_key", b.configKey());
            item.put("field_name", b.fieldName());
            item.put("binding_type", b.bindingType());
            item.put("file", b.filePath());
            item.put("line", b.startLine());
            if (b.symbolId() > 0) {
                Optional<Symbol> owner = storage.findSymbolById(b.symbolId());
                if (owner.isPresent()) {
                    item.put("owner", owner.get().qualifiedName());
                    item.put("owner_kind", owner.get().kind().name());
                    if (owner.get().returnType() != null) item.put("field_type", owner.get().returnType());
                }
            }
            items.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", resolveProjectName(args));
        out.put("config_prefix", prefix);
        out.put("bindings", items);
        out.put("total", bindings.size());
        return out;
    }

    // ==================== 条件装配评估 ====================

    private Map<String, Object> callFindConditionalBeans(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String projectName = resolveProjectName(args);
        String overrides = args.has("config_overrides") && !args.get("config_overrides").isJsonNull()
            ? args.get("config_overrides").getAsString() : null;
        String filter = args.has("filter") && !args.get("filter").isJsonNull()
            ? args.get("filter").getAsString() : null;
        int limit = args.has("limit") ? Math.max(1, args.get("limit").getAsInt()) : 100;
        boolean includeUnknown = args.has("include_unknown") && !args.get("include_unknown").isJsonNull()
            && args.get("include_unknown").getAsBoolean();
        Map<String, String> assumptions = ConditionalBeanEvaluator.parseConfigOverrides(overrides);

        // 条件注解 + @Bean 注解（让带条件注解的类中的 @Bean 方法继承类级条件）
        List<String> lookupNames = new ArrayList<>(ConditionalBeanEvaluator.CONDITIONAL_ANNOTATIONS);
        lookupNames.add("Bean");
        List<Annotation> all = storage.findAnnotationsByNames(lookupNames);
        Map<Long, List<Annotation>> annotationsBySymbol = new LinkedHashMap<>();
        for (Annotation ann : all) {
            annotationsBySymbol.computeIfAbsent(ann.symbolId(), k -> new ArrayList<>()).add(ann);
        }

        Map<Long, Symbol> symbolCache = new HashMap<>();
        for (Long id : annotationsBySymbol.keySet()) {
            Optional<Symbol> sym = storage.findSymbolById(id);
            sym.ifPresent(s -> symbolCache.put(id, s));
        }

        // 候选：自身带条件注解的类/方法 + 可能继承类级条件的 @Bean 方法
        LinkedHashSet<Long> candidateIds = new LinkedHashSet<>();
        for (var e : annotationsBySymbol.entrySet()) {
            Symbol sym = symbolCache.get(e.getKey());
            if (sym == null) continue;
            boolean hasCondition = false;
            boolean isBeanMethod = false;
            for (Annotation ann : e.getValue()) {
                if (ConditionalBeanEvaluator.isConditionalAnnotation(ann.name())) hasCondition = true;
                if ("Bean".equals(ann.name())) isBeanMethod = true;
            }
            if (hasCondition || (isBeanMethod && sym.kind() == Symbol.SymbolKind.METHOD)) {
                candidateIds.add(e.getKey());
            }
        }

        Map<String, List<Symbol>> fileSymbolsCache = new HashMap<>();
        String filterLower = filter != null && !filter.isBlank() ? filter.toLowerCase(Locale.ROOT) : null;
        List<Map<String, Object>> details = new ArrayList<>();
        List<String> presentNames = new ArrayList<>();
        List<String> absentNames = new ArrayList<>();
        List<String> unknownNames = new ArrayList<>();
        int truncatedCount = 0;

        for (Long id : candidateIds) {
            Symbol sym = symbolCache.get(id);
            if (sym == null) continue;
            List<Map<String, Object>> conditionDetails = new ArrayList<>();
            List<ConditionalBeanEvaluator.ConditionEvaluation> evals = new ArrayList<>();
            // 自身条件注解
            for (Annotation ann : annotationsBySymbol.getOrDefault(id, List.of())) {
                if (!ConditionalBeanEvaluator.isConditionalAnnotation(ann.name())) continue;
                addConditionDetail(conditionDetails, evals, ann,
                    sym.kind() == Symbol.SymbolKind.CLASS ? "class" : "method", sym.qualifiedName(), assumptions);
            }
            // 继承所在类的类级条件
            if (sym.kind() == Symbol.SymbolKind.METHOD && sym.parentClass() != null && !sym.parentClass().isEmpty()) {
                List<Symbol> fileSymbols = fileSymbolsCache.computeIfAbsent(sym.filePath(), fp -> {
                    try {
                        return storage.findSymbolsByFile(fp);
                    } catch (Exception ex) {
                        return List.of();
                    }
                });
                for (Symbol cls : fileSymbols) {
                    if (cls.kind() == Symbol.SymbolKind.CLASS && cls.name().equals(sym.parentClass())) {
                        for (Annotation ann : annotationsBySymbol.getOrDefault(cls.id(), List.of())) {
                            if (!ConditionalBeanEvaluator.isConditionalAnnotation(ann.name())) continue;
                            addConditionDetail(conditionDetails, evals, ann, "class_inherited", cls.qualifiedName(), assumptions);
                        }
                        break;
                    }
                }
            }
            if (evals.isEmpty()) continue;
            String evaluation = ConditionalBeanEvaluator.aggregate(evals);

            if (filterLower != null) {
                boolean hit = sym.name().toLowerCase(Locale.ROOT).contains(filterLower)
                    || sym.qualifiedName().toLowerCase(Locale.ROOT).contains(filterLower);
                if (!hit) {
                    for (Map<String, Object> cd : conditionDetails) {
                        String annName = String.valueOf(cd.get("annotation")).toLowerCase(Locale.ROOT);
                        if (annName.contains(filterLower)) { hit = true; break; }
                    }
                }
                if (!hit) continue;
            }

            if (ConditionalBeanEvaluator.MATCH.equals(evaluation)) presentNames.add(sym.qualifiedName());
            else if (ConditionalBeanEvaluator.MISMATCH.equals(evaluation)) absentNames.add(sym.qualifiedName());
            else unknownNames.add(sym.qualifiedName());

            if (ConditionalBeanEvaluator.UNKNOWN.equals(evaluation) && !includeUnknown) {
                // unknown 明细默认折叠，只保留计数，避免几十 KB 的“全是 unknown”输出
                continue;
            }
            Map<String, Object> bean = new LinkedHashMap<>();
            bean.put("name", sym.name());
            bean.put("qualified_name", sym.qualifiedName());
            bean.put("kind", sym.kind().name());
            bean.put("file", sym.filePath());
            bean.put("line", sym.startLine());
            bean.put("evaluation", evaluation);
            bean.put("conditions", conditionDetails);
            details.add(bean);
        }

        // 排序：absent 优先（最需要关注），其次 unknown，最后 present
        details.sort((x, y) -> {
            int px = evaluationRank((String) x.get("evaluation"));
            int py = evaluationRank((String) y.get("evaluation"));
            if (px != py) return Integer.compare(px, py);
            return String.valueOf(x.get("qualified_name")).compareTo(String.valueOf(y.get("qualified_name")));
        });
        if (details.size() > limit) {
            truncatedCount = details.size() - limit;
            details = new ArrayList<>(details.subList(0, limit));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", presentNames.size() + absentNames.size() + unknownNames.size());
        summary.put("present", presentNames.size());
        summary.put("absent", absentNames.size());
        summary.put("unknown", unknownNames.size());
        summary.put("returned", details.size());
        summary.put("truncated", truncatedCount);
        summary.put("unknown_expanded", includeUnknown);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("assumptions", assumptions);
        out.put("summary", summary);
        out.put("present", presentNames.size() > limit ? presentNames.subList(0, limit) : presentNames);
        out.put("absent", absentNames.size() > limit ? absentNames.subList(0, limit) : absentNames);
        if (includeUnknown) {
            out.put("unknown", unknownNames.size() > limit ? unknownNames.subList(0, limit) : unknownNames);
        } else {
            // 默认折叠 unknown：不在 beans/unknown 中展开明细，只给计数（仍可在 summary.unknown 查看）
            out.put("unknown", List.of());
            out.put("unknown_total", unknownNames.size());
            out.put("unknown_folded", true);
            out.put("hint", unknownNames.isEmpty() ? "没有 unknown 条件；如需展开可传 include_unknown=true（当前无需）"
                : "unknown 明细已折叠（共 " + unknownNames.size() + " 条）：传 include_unknown=true 可展开查看；"
                + "先提供 config_overrides 假设配置（如 app.jwt.enabled=false）可让更多 @ConditionalOnProperty 条件变为 present/absent。");
        }
        out.put("beans", details);
        out.put("evaluable_annotations", List.of("ConditionalOnProperty"));
        out.put("coverage", "静态评估：仅 @ConditionalOnProperty 可按 config_overrides 确定判定（多属性 AND；havingValue 为空表示属性存在且不等于 false；matchIfMissing 在属性缺失时生效）。"
            + "未提供假设值的属性、@ConditionalOnMissingBean/@ConditionalOnBean/@ConditionalOnClass/@Profile 等依赖运行时的条件一律为 unknown，不代表 Bean 一定注册或一定缺席。"
            + "第三方 jar 自动配置与 @ComponentScan 引用的外部注册不在索引范围；需要运行时确认请结合 Spring 条件评估报告或启动日志。");
        return out;
    }

    private static int evaluationRank(String evaluation) {
        if (ConditionalBeanEvaluator.MISMATCH.equals(evaluation)) return 0;
        if (ConditionalBeanEvaluator.UNKNOWN.equals(evaluation)) return 1;
        return 2;
    }

    private void addConditionDetail(List<Map<String, Object>> details,
                                    List<ConditionalBeanEvaluator.ConditionEvaluation> evals,
                                    Annotation ann, String scope, String owner,
                                    Map<String, String> assumptions) {
        ConditionalBeanEvaluator.ConditionEvaluation r = ConditionalBeanEvaluator.evaluate(ann, assumptions);
        evals.add(r);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("annotation", ann.name());
        d.put("attributes", ann.attributes() != null ? ann.attributes() : Map.of());
        d.put("scope", scope);
        d.put("owner", owner);
        d.put("evaluation", r.evaluation());
        d.put("reason", r.reason());
        details.add(d);
    }

    // ==================== 配置键追踪 ====================

    private Map<String, Object> callTraceConfigKey(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String projectName = resolveProjectName(args);
        String rawKey = args.get("config_key").getAsString();
        if (rawKey.trim().isEmpty()) {
            throw new IllegalArgumentException("config_key 不能为空");
        }
        rawKey = rawKey.trim();
        int limit = args.has("limit") ? Math.max(1, args.get("limit").getAsInt()) : 50;
        String key = ConfigBindingExtractor.canonicalPropertyName(rawKey);

        List<Map<String, Object>> configEntries = new ArrayList<>();
        int entryMatchCount = 0;
        Map<String, Integer> entriesByMatch = new LinkedHashMap<>();
        for (ConfigEntry e : storage.findAllConfigEntries()) {
            String entryKey = normalizedEntryKey(e);
            String matchType = configMatchType(key, entryKey, false);
            if (matchType == null) continue;
            entryMatchCount++;
            entriesByMatch.merge(matchType, 1, Integer::sum);
            if (configEntries.size() >= limit) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", e.key());
            item.put("normalized_key", entryKey);
            item.put("match_type", matchType);
            item.put("match_label", configMatchLabel(matchType));
            item.put("value", e.value());
            item.put("config_type", e.configType().name());
            item.put("file", e.filePath());
            item.put("line", e.line());
            if (e.content() != null && !e.content().isEmpty()) item.put("content", e.content());
            configEntries.add(item);
        }

        List<Map<String, Object>> bindings = new ArrayList<>();
        int bindingMatchCount = 0;
        int cpCount = 0, valueCount = 0, envCount = 0;
        Map<String, Integer> bindingsByMatch = new LinkedHashMap<>();
        for (ConfigBinding b : storage.findAllConfigBindings()) {
            String bKey = ConfigBindingExtractor.canonicalPropertyName(b.configKey());
            String matchType = configMatchType(key, bKey, true);
            if (matchType == null) continue;
            bindingMatchCount++;
            bindingsByMatch.merge(matchType, 1, Integer::sum);
            if ("ConfigurationProperties".equals(b.bindingType())) cpCount++;
            else if ("Value".equals(b.bindingType())) valueCount++;
            else if ("Environment".equals(b.bindingType())) envCount++;
            if (bindings.size() >= limit) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("config_key", b.configKey());
            item.put("normalized_key", bKey);
            item.put("matched_key", bKey);
            item.put("match_type", matchType);
            item.put("match_label", configMatchLabel(matchType));
            if ("parent_prefix".equals(matchType)) {
                item.put("note", "父键前缀承接：未精确命中查询子键，未证明该子键存在");
            }
            item.put("field_name", b.fieldName());
            item.put("binding_type", b.bindingType());
            item.put("file", b.filePath());
            item.put("line", b.startLine());
            if (b.symbolId() > 0) {
                Optional<Symbol> owner = storage.findSymbolById(b.symbolId());
                if (owner.isPresent()) {
                    Symbol ownerSymbol = owner.get();
                    item.put("owner_qualified_name", ownerSymbol.qualifiedName());
                    item.put("owner_name", ownerSymbol.name());
                    item.put("owner_kind", ownerSymbol.kind().name());
                    // FIELD 符号的 qualifiedName 已是完整字段路径（类限定名 + 字段名），不能再拼一次 fieldName。
                    // Environment 读取点的所属符号是 METHOD，此时没有可用字段路径，只保留 owner_qualified_name。
                    if (ownerSymbol.kind() == Symbol.SymbolKind.FIELD && b.fieldName() != null && !b.fieldName().isBlank()) {
                        item.put("field_path", ownerSymbol.qualifiedName());
                    }
                    if (ownerSymbol.returnType() != null) item.put("type", ownerSymbol.returnType());
                    if (ownerSymbol.signature() != null) item.put("signature", ownerSymbol.signature());
                }
            }
            bindings.add(item);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("config_entries", entryMatchCount);
        summary.put("bindings", bindingMatchCount);
        summary.put("configuration_properties_bindings", cpCount);
        summary.put("value_reads", valueCount);
        summary.put("environment_reads", envCount);
        summary.put("config_entries_by_match", entriesByMatch);
        summary.put("bindings_by_match", bindingsByMatch);
        int exactKeyMatches = entriesByMatch.getOrDefault("exact", 0) + bindingsByMatch.getOrDefault("exact", 0);
        boolean onlyParentAssociation = entryMatchCount + bindingMatchCount > 0
            && exactKeyMatches == 0
            && entriesByMatch.keySet().stream().allMatch("parent_entry"::equals)
            && bindingsByMatch.keySet().stream().allMatch("parent_prefix"::equals)
            && (entriesByMatch.containsKey("parent_entry") || bindingsByMatch.containsKey("parent_prefix"));
        summary.put("exact_key_matches", exactKeyMatches);
        summary.put("parent_prefix_only", onlyParentAssociation);
        summary.put("value_reads_note", configValueReadsNote(valueCount));
        summary.put("config_entries_returned", configEntries.size());
        summary.put("bindings_returned", bindings.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("config_key", rawKey);
        out.put("normalized_key", key);
        out.put("config_entries", configEntries);
        out.put("bindings", bindings);
        out.put("summary", summary);
        out.put("coverage", "键名按 relaxed binding 规范化（点分段 + kebab-case），支持父键/子键前缀关联；.env 键按下划线转点号近似匹配。"
            + "bindings.match_type：exact=精确叶子键绑定，parent_prefix=父键前缀承接子键（查询子键、绑定在父配置对象；只证明父键关系，未精确命中该子键，未证明该叶子键存在），child_binding=查询父键、命中其子键绑定；config_entries.match_type 同样区分 exact / child_entry / parent_entry。"
            + "仅当存在 exact 命中时才证明查询键本身被静态配置或绑定；parent_prefix / parent_entry 是父级关联证据，不等于该子键存在、已配置或已读取。"
            + "覆盖范围仅限静态可解析内容：@ConfigurationProperties 字段（camelCase 自动转 kebab-case）、字段上的 @Value(\"${key:default}\")、"
            + "接收者名称含 env 的 getProperty/getRequiredProperty/containsProperty(\"key\") 字面量调用。"
            + "常量拼接、嵌套占位符、构造器参数/方法参数上的 @Value、通过 java.util.Properties 或自定义封装读取的配置、第三方 jar 不在覆盖范围；"
            + "空结果不能直接当作“未使用/未配置”，请结合 index_status 与 grep/运行态复核。");
        return out;
    }

    private static boolean entryMatches(ConfigEntry e, String normalizedKey) {
        return configMatchType(normalizedKey, normalizedEntryKey(e), false) != null;
    }

    /** 配置项规范化键；.env 的 APP_JWT_ENABLED 先转成 app.jwt.enabled 再规范化。 */
    private static String normalizedEntryKey(ConfigEntry e) {
        if (e.configType() == ConfigEntry.ConfigType.ENV) {
            String envKey = e.key() != null ? e.key().toLowerCase(Locale.ROOT).replace('_', '.') : "";
            return ConfigBindingExtractor.canonicalPropertyName(envKey);
        }
        return ConfigBindingExtractor.canonicalPropertyName(e.key());
    }

    /**
     * 配置追踪命中类型。bindings 为 true 时区分精确键、父键前缀承接（查询子键、绑定在父对象）与
     * 查询父键下挂的子键绑定；entries 为 false 时用 child_entry/parent_entry 避免与字段绑定混淆。
     */
    private static String configMatchType(String key, String candidateKey, boolean bindings) {
        if (key == null || candidateKey == null || key.isEmpty() || candidateKey.isEmpty()) return null;
        if (key.equals(candidateKey)) return "exact";
        if (candidateKey.startsWith(key + ".")) return bindings ? "child_binding" : "child_entry";
        if (key.startsWith(candidateKey + ".")) return bindings ? "parent_prefix" : "parent_entry";
        return null;
    }

    private static String configMatchLabel(String matchType) {
        return switch (matchType) {
            case "exact" -> "精确键匹配";
            case "parent_prefix" -> "父键前缀承接";
            case "child_binding" -> "查询父键下的子键绑定";
            case "child_entry" -> "查询父键下的子键配置项";
            case "parent_entry" -> "父键配置项（按查询子键关联）";
            default -> "相关键";
        };
    }

    private static String configValueReadsNote(int valueCount) {
        return "value_reads=" + valueCount + "：仅统计静态可解析的 @Value(\"${...}\") 读取点；"
            + (valueCount == 0 ? "0 表示当前静态可解析范围内未发现读取点，不等同于配置未被使用或未被读取。" : "环境读取请另看 environment_reads；配置绑定字段读取不在此计数内。")
            + " 配置绑定（bindings）只说明静态绑定关系，是否读取仍需结合字段用法、grep 或运行态复核。";
    }

    /**
     * 两个规范化配置键是否相关：相等，或一方是另一方的父键（以 "." 衔接）。
     */
    private static boolean relatedConfigKey(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        return a.equals(b) || b.startsWith(a + ".") || a.startsWith(b + ".");
    }

    /**
     * 配置树静态审计（2.7.0）：
     * 1) unbound_config_keys —— YAML/Properties/.env 中存在、但没有任何静态绑定消费的键；
     * 2) bound_but_unread_fields —— @ConfigurationProperties 已绑定字段，但生产源码里没有字段读取，也没有 getter/访问器调用。
     */
    private Map<String, Object> callAuditConfigTree(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        String projectName = resolveProjectName(args);
        int limit = args.has("limit") ? Math.max(1, args.get("limit").getAsInt()) : 50;
        return computeConfigTreeAudit(ctx.storage(), projectName, limit);
    }

    /** 配置树静态审计的核心计算（MCP audit_config_tree 与 audit CLI 共用，不依赖 MCP 会话状态）。 */
    public static Map<String, Object> computeConfigTreeAudit(StorageService storage, String projectName, int limit) throws Exception {
        List<ConfigEntry> entries = storage.findAllConfigEntries();
        List<ConfigBinding> bindings = storage.findAllConfigBindings();
        List<Symbol> allSymbols = storage.listAllSymbols(Integer.MAX_VALUE);
        Map<Long, Symbol> byId = new HashMap<>();
        for (Symbol s : allSymbols) byId.put(s.id(), s);

        // ---------- 1) 未被消费的配置键 ----------
        List<String> bindingKeys = new ArrayList<>();
        // 3.2.0：复杂类型（Map/List/嵌套配置对象等）字段的绑定键 —— 其下层任意键由 Binder 整体消费
        List<String> containerBindingKeys = new ArrayList<>();
        List<ConfigBinding> cpBindings = new ArrayList<>();
        for (ConfigBinding b : bindings) {
            String bKey = ConfigBindingExtractor.canonicalPropertyName(b.configKey() == null ? "" : b.configKey());
            if ("ConfigurationProperties".equals(b.bindingType())) {
                cpBindings.add(b);
                if (!bKey.isEmpty()) {
                    bindingKeys.add(bKey);
                    if (b.fieldName() != null && !b.fieldName().isBlank()) {
                        // 3.2.0：@ConfigurationProperties 字段绑定的 configKey 通常已包含字段段（bench.props.custom），
                        // 不能无条件再追加一次字段名（否则得到 bench.props.custom.custom，容器前缀无法匹配真实子键）。
                        String fieldSuffix = ConfigBindingExtractor.toKebabCase(b.fieldName());
                        String fieldKey = bKey.endsWith("." + fieldSuffix)
                            ? bKey
                            : ConfigBindingExtractor.canonicalPropertyName(bKey + "." + fieldSuffix);
                        bindingKeys.add(fieldKey);
                        Symbol fieldSym = configBoundField(b, allSymbols, byId);
                        if (fieldSym != null && isComplexConfigType(fieldSym.returnType())) {
                            containerBindingKeys.add(fieldKey);
                        }
                    }
                }
            } else if (!bKey.isEmpty()) {
                bindingKeys.add(bKey);
            }
        }
        // 按规范化键分组（.env 下划线键近似转换；同一键可能在多份 profile 配置里重复出现）
        Map<String, List<ConfigEntry>> entriesByNorm = new LinkedHashMap<>();
        for (ConfigEntry e : entries) {
            if (e.key() == null || e.key().isBlank()) continue;
            String nk;
            if (e.configType() == ConfigEntry.ConfigType.ENV) {
                nk = ConfigBindingExtractor.canonicalPropertyName(e.key().toLowerCase(Locale.ROOT).replace('_', '.'));
            } else {
                nk = ConfigBindingExtractor.canonicalPropertyName(e.key());
            }
            entriesByNorm.computeIfAbsent(nk, k -> new ArrayList<>()).add(e);
        }

        List<Map<String, Object>> unbound = new ArrayList<>();
        int unboundTotal = 0;
        for (Map.Entry<String, List<ConfigEntry>> en : entriesByNorm.entrySet()) {
            String nk = en.getKey();
            boolean consumed = false;
            for (String bk : bindingKeys) {
                // 方向性前缀：键本身被绑定，或该键是某个已绑定子键的父容器（如 app.jwt 是 app.jwt.enabled 的父键）
                if (bk.equals(nk) || bk.startsWith(nk + ".")) {
                    consumed = true;
                    break;
                }
            }
            if (!consumed) {
                // 3.2.0：Map/List/嵌套对象字段整体绑定 —— 其子键（bench.props.custom.dynamic-key 等）由 Binder 消费
                for (String ck : containerBindingKeys) {
                    if (nk.startsWith(ck + ".")) {
                        consumed = true;
                        break;
                    }
                }
            }
            if (consumed) continue;
            unboundTotal++;
            if (unbound.size() >= limit) continue;
            ConfigEntry first = en.getValue().get(0);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", first.key());
            item.put("normalized_key", nk);
            item.put("value", first.value());
            item.put("config_type", first.configType().name());
            item.put("file", first.filePath());
            item.put("line", first.line());
            List<String> locations = new ArrayList<>();
            for (ConfigEntry e : en.getValue()) {
                if (locations.size() >= 10) break;
                locations.add(e.filePath() + ":" + e.line());
            }
            item.put("occurrences", en.getValue().size());
            item.put("locations", locations);
            item.put("confidence", "medium");
            item.put("reason", "no_static_binding_consumer");
            item.put("confidence_reason", "该键存在于配置源中，但没有任何 @ConfigurationProperties 字段、@Value 或 Environment 字面量读取匹配它；"
                + "可能由 Binder、@ConfigurationPropertiesScan、第三方自动配置、Map/List 整体绑定或自定义 Properties 读取消费，需人工复核。");
            item.put("verify_commands", List.of(
                "git grep -n -F '" + shellQuoteEscape(first.key()) + "'",
                "git grep -n -F '" + shellQuoteEscape(nk) + "' -- '*.java'"));
            unbound.add(item);
        }

        // ---------- 2) 已绑定但无人读取的字段 ----------
        List<Map<String, Object>> unread = new ArrayList<>();
        int unreadTotal = 0;
        if (!cpBindings.isEmpty()) {
            List<com.sodlinken.jindexer.model.SymbolUsage> allUsages = storage.findAllSymbolUsages();
            UsageResolver.Result resolved = new UsageResolver(allSymbols, allUsages).resolveAll();
            Map<Long, Set<String>> configAnnsBySymbol = new HashMap<>();
            for (Annotation a : storage.findAnnotationsByNames(com.sodlinken.jindexer.analysis.FrameworkRules.allAnnotations())) {
                configAnnsBySymbol.computeIfAbsent(a.symbolId(), k -> new HashSet<>()).add(a.name());
            }
            Map<String, List<Symbol>> configClassesBySimpleName = new HashMap<>();
            for (Symbol s : allSymbols) {
                if (s.kind() == Symbol.SymbolKind.CLASS) configClassesBySimpleName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
            }

            for (ConfigBinding b : cpBindings) {
                if (b.fieldName() == null || b.fieldName().isBlank()) continue;
                Symbol owner = b.symbolId() > 0 ? byId.get(b.symbolId()) : null;
                if (owner == null) {
                    // symbolId 未命中时按 文件+行号+字段名 回退
                    for (Symbol s : allSymbols) {
                        if (s.kind() == Symbol.SymbolKind.FIELD && s.name().equals(b.fieldName())
                                && s.filePath() != null && s.filePath().equals(b.filePath())
                        && Math.abs(s.startLine() - b.startLine()) <= 2) { owner = s; break; }
                    }
                }
                // 3.2.0：Lombok 注解类由生成的 getter/equals/hashCode/toString 读取字段，不能报 bound_but_unread
                if (owner != null && isLombokOwned(owner, configClassesBySimpleName, configAnnsBySymbol)) continue;
                String ownerSimple = owner != null ? owner.name() : null;
                String cap = b.fieldName().substring(0, 1).toUpperCase(Locale.ROOT) + b.fieldName().substring(1);
                Set<String> getterNames = new LinkedHashSet<>();
                getterNames.add("get" + cap);
                getterNames.add("is" + cap);
                getterNames.add(b.fieldName());
                String setterName = "set" + cap;
                String ownerClassSimple = ownerSimple;
                if (owner != null && owner.qualifiedName() != null && owner.qualifiedName().contains(".")) {
                    String q = owner.qualifiedName();
                    ownerClassSimple = q.substring(q.lastIndexOf('.') + 1);
                }

                int fieldProdReads = 0;
                if (owner != null) {
                    for (UsageResolver.Resolved res : resolved.forSymbol(owner.id())) {
                        if (res.kind() != UsageResolver.ResolutionKind.EXACT) continue;
                        com.sodlinken.jindexer.model.SymbolUsage u = res.usage();
                        if (!u.isFieldUsage()) continue;
                        if (com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                        String caller = u.callerSymbol();
                        // 排除 getter/setter/构造器自身对字段的访问：setter 写入与绑定赋值不算“读取点”
                        if (caller != null && (getterNames.stream().anyMatch(g -> caller.equals(g) || caller.endsWith("." + g))
                                || caller.equals(setterName) || caller.endsWith("." + setterName)
                                || caller.equals("<init>") || caller.endsWith(".<init>")
                                || (ownerClassSimple != null && (caller.equals(ownerClassSimple) || caller.endsWith("." + ownerClassSimple))))) continue;
                        fieldProdReads++;
                    }
                }
                int getterProdCalls = 0;
                for (com.sodlinken.jindexer.model.SymbolUsage u : allUsages) {
                    if (!u.isMethodUsage()) continue;
                    if (!getterNames.contains(u.refName())) continue;
                    if (com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                    getterProdCalls++;
                }
                if (fieldProdReads + getterProdCalls > 0) continue;
                unreadTotal++;
                if (unread.size() >= limit) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("config_key", b.configKey());
                item.put("normalized_key", ConfigBindingExtractor.canonicalPropertyName(b.configKey() == null ? "" : b.configKey()));
                item.put("field_name", b.fieldName());
                item.put("binding_type", b.bindingType());
                item.put("owner_class", ownerSimple);
                item.put("owner_qualified_name", owner != null && owner.qualifiedName() != null ? owner.qualifiedName() : ownerSimple);
                item.put("file", b.filePath());
                item.put("line", b.startLine());
                item.put("getter_names", getterNames);
                item.put("field_prod_reads", fieldProdReads);
                item.put("getter_prod_calls", getterProdCalls);
                item.put("confidence", "medium");
                item.put("reason", "bound_but_no_getter_or_field_read");
                item.put("confidence_reason", "该字段由 @ConfigurationProperties 绑定，但已索引生产源码中既没有字段读取，也没有 getter/record 访问器调用；"
                    + "可能被反射、SpEL、模板、Lombok @Data 生成的 equals/hashCode/toString、MapStruct 或未索引模块读取，需人工复核。");
                item.put("verify_commands", List.of(
                    "git grep -n -w -F '" + shellQuoteEscape(b.fieldName()) + "' -- '*.java'",
                    "git grep -n -E '" + shellQuoteEscape("(get|is)" + cap.substring(1) + "\\s*\\(") + "' -- '*.java'"));
                unread.add(item);
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("distinct_config_keys", entriesByNorm.size());
        summary.put("bindings_total", bindings.size());
        summary.put("configuration_properties_fields", cpBindings.size());
        summary.put("unbound_config_keys_total", unboundTotal);
        summary.put("unbound_config_keys_returned", unbound.size());
        summary.put("bound_but_unread_fields_total", unreadTotal);
        summary.put("bound_but_unread_fields_returned", unread.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("summary", summary);
        out.put("unbound_config_keys", unbound);
        out.put("bound_but_unread_fields", unread);
        out.put("coverage", "静态审计：unbound 依据索引内配置条目与静态绑定表（@ConfigurationProperties 字段、@Value(\"${key}\")、Environment 字面量读取），"
            + "不感知 Binder/Map 整体绑定、@ConfigurationPropertiesScan、第三方自动配置与常量拼接的键；bound_but_unread 只统计已索引生产源码的精确字段读取与 getter/访问器按名调用，"
            + "不能覆盖反射、SpEL、模板、Lombok 生成方法内部使用或未索引模块。所有条目为 medium 置信候选，请先确认索引新鲜度并用 verify_commands 复核。");
        out.put("notice", "配置审计结果是静态候选而非证明：无绑定消费的键可能被框架/自定义代码消费；已绑定但零读取的字段可能是刻意保留的回显/元数据或由自动生成方法使用。");
        return out;
    }

    private static Symbol configBoundField(ConfigBinding b, List<Symbol> allSymbols, Map<Long, Symbol> byId) {
        Symbol s = b.symbolId() > 0 ? byId.get(b.symbolId()) : null;
        if (s != null && s.kind() == Symbol.SymbolKind.FIELD) return s;
        if (b.fieldName() == null || b.fieldName().isBlank()) return null;
        for (Symbol x : allSymbols) {
            if (x.kind() == Symbol.SymbolKind.FIELD && b.fieldName().equals(x.name())
                    && x.filePath() != null && x.filePath().equals(b.filePath())
                    && Math.abs(x.startLine() - b.startLine()) <= 2) return x;
        }
        return null;
    }

    private static final Set<String> SCALAR_CONFIG_TYPES = Set.of(
        "String", "byte", "short", "int", "long", "float", "double", "boolean", "char",
        "Byte", "Short", "Integer", "Long", "Float", "Double", "Boolean", "Character",
        "BigDecimal", "BigInteger", "Duration", "Instant", "LocalDate", "LocalDateTime", "LocalTime",
        "OffsetDateTime", "OffsetTime", "ZonedDateTime", "ZoneId", "Date", "UUID", "URI", "URL",
        "Charset", "Pattern", "Locale", "Class", "File", "Path", "Resource", "InetAddress");

    /** 3.2.0：Map/List/Set/数组/项目内嵌套对象等复杂配置字段的下层子键由 Binder 整体消费，不应报告为 unbound。 */
    private static boolean isComplexConfigType(String returnType) {
        if (returnType == null) return false;
        String t = returnType.trim();
        if (t.endsWith("[]")) return true;
        int lt = t.indexOf('<');
        String raw = lt >= 0 ? t.substring(0, lt).trim() : t;
        int dot = raw.lastIndexOf('.');
        if (dot >= 0) raw = raw.substring(dot + 1);
        if (raw.isEmpty()) return false;
        return !SCALAR_CONFIG_TYPES.contains(raw);
    }

    /** 3.2.0：配置字段所属类是 Lombok 注解类时，字段由生成的 getter/equals/hashCode/toString 读取。 */
    private static boolean isLombokOwned(Symbol fieldSymbol, Map<String, List<Symbol>> classesBySimpleName, Map<Long, Set<String>> annsBySymbol) {
        if (fieldSymbol.parentClass() == null) return false;
        List<Symbol> owners = classesBySimpleName.getOrDefault(fieldSymbol.parentClass(), List.of());
        Symbol ownerClass = null;
        if (owners.size() > 1 && fieldSymbol.qualifiedName() != null) {
            for (Symbol c : owners) {
                if (c.qualifiedName() != null && fieldSymbol.qualifiedName().startsWith(c.qualifiedName() + ".")) { ownerClass = c; break; }
            }
        }
        if (ownerClass == null && !owners.isEmpty()) ownerClass = owners.get(0);
        if (ownerClass == null) return false;
        return com.sodlinken.jindexer.analysis.FrameworkRules.matches(annsBySymbol.getOrDefault(ownerClass.id(), Set.of()),
            com.sodlinken.jindexer.analysis.FrameworkRules.Target.TYPE, com.sodlinken.jindexer.analysis.FrameworkRules.Category.LOMBOK);
    }

    private Map<String, Object> callComplexityReport(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String className = args.has("class_name") ? args.get("class_name").getAsString() : null;
        String filePath = args.has("file_path") ? args.get("file_path").getAsString() : null;

        // 获取方法列表：class_name 先定位类符号再按文件取方法；file_path 直接按文件查询
        List<Symbol> symbols;
        if (className != null) {
            var classSymbols = storage.searchSymbolsByName(className, 20);
            Optional<Symbol> classSym = classSymbols.stream()
                .filter(s -> s.kind() == Symbol.SymbolKind.CLASS)
                .findFirst();
            if (classSym.isEmpty()) {
                classSym = classSymbols.stream().findFirst();
            }
            symbols = classSym.isEmpty()
                ? List.of()
                : storage.findSymbolsByFile(classSym.get().filePath());
        } else {
            symbols = filePath != null ? storage.findSymbolsByFile(filePath) : List.of();
        }

        // 按文件缓存源码，避免同一文件反复读取
        Map<String, String> fileCache = new HashMap<>();
        List<Map<String, Object>> methods = new ArrayList<>();
        for (var sym : symbols) {
            if (sym.kind() != Symbol.SymbolKind.METHOD) continue;

            int cyclomatic = 0;
            int cognitive = 0;
            try {
                String content = fileCache.computeIfAbsent(sym.filePath(), fp -> {
                    try {
                        Path file = ctx.config().getProjectRoot().resolve(fp);
                        return Files.readString(file);
                    } catch (Exception e) {
                        return null;
                    }
                });
                if (content != null) {
                    String[] lines = content.split("\n", -1);
                    StringBuilder body = new StringBuilder();
                    for (int i = sym.startLine() - 1; i < Math.min(sym.endLine(), lines.length); i++) {
                        body.append(lines[i]).append("\n");
                    }
                    String methodBody = body.toString();
                    cyclomatic = com.sodlinken.jindexer.analysis.ComplexityAnalyzer.calculateCyclomaticComplexity(methodBody);
                    cognitive = com.sodlinken.jindexer.analysis.ComplexityAnalyzer.calculateCognitiveComplexity(methodBody);
                }
            } catch (Exception e) {
                // 源文件不可读时复杂度记为 0
            }
            methods.add(Map.of(
                "name", sym.name(),
                "qualified_name", sym.qualifiedName(),
                "file", sym.filePath(),
                "line", sym.startLine(),
                "cyclomatic_complexity", cyclomatic,
                "cognitive_complexity", cognitive
            ));
        }

        // 获取代码度量（包含复杂度）- 通过类名查找
        Optional<CodeMetrics> metrics = Optional.empty();
        if (className != null) {
            // 先查找符号获取文件路径
            var symOpt = storage.searchSymbolsByName(className, 1);
            if (!symOpt.isEmpty()) {
                String actualFilePath = symOpt.getFirst().filePath();
                metrics = storage.findCodeMetricsByFile(actualFilePath, className);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project", resolveProjectName(args));
        result.put("class_name", className != null ? className : "all");
        result.put("methods", methods);
        result.put("total", methods.size());

        // 添加复杂度信息
        if (metrics.isPresent()) {
            var m = metrics.get();
            result.put("lines_of_code", m.linesOfCode());
            result.put("method_count", m.methodCount());
            result.put("field_count", m.fieldCount());
            result.put("complexity_estimate", m.complexityEstimate());
        }

        return result;
    }

    private Map<String, Object> callDetectDeadCode(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String projectName = resolveProjectName(args);
        boolean includeFields = args.has("include_fields") && !args.get("include_fields").isJsonNull()
            && args.get("include_fields").getAsBoolean();
        boolean includeUncertain = args.has("include_uncertain") && !args.get("include_uncertain").isJsonNull()
            && args.get("include_uncertain").getAsBoolean();
        boolean export = args.has("export") && !args.get("export").isJsonNull()
            && args.get("export").getAsBoolean();
        String minConfidence = args.has("min_confidence") && !args.get("min_confidence").isJsonNull()
            ? args.get("min_confidence").getAsString() : null;
        String reason = args.has("reason") && !args.get("reason").isJsonNull()
            ? args.get("reason").getAsString() : null;

        boolean indexing = isProjectIndexing(projectName, ctx);
        DeadCodeAudit audit = computeDeadCodeAudit(ctx.config(), storage, projectName, indexing, includeFields,
            includeUncertain, minConfidence, reason);
        var report = audit.report();
        if (!report.usageEvidenceComplete()) {
            // 检测到用法证据不完整（如版本元数据缺失/待重试文件）时，立即让健康度缓存失效，
            // 避免随后的 index_status 仍返回 3 秒内缓存的 fresh 结果而与本次 warning 自相矛盾。
            IndexHealthAssessor assessor = healthAssessors.get(projectName);
            if (assessor != null) assessor.invalidate();
        }
        Map<String, Object> out = audit.output();
        if (export) {
            Map<String, Object> exportResult = writeDeadCodeExport(projectName, ctx, report, audit.asymmetry(), audit.frameworkUsage(), includeFields);
            if (exportResult != null) {
                if ((minConfidence != null && !minConfidence.isBlank()) || (reason != null && !reason.isBlank())) {
                    exportResult.put("unfiltered", true);
                    exportResult.put("hint", "导出文件始终包含未过滤的完整清单；本次查询的 min_confidence/reason 只过滤响应。可用 jq/python 按 reason_code/confidence 再筛选。");
                }
                out.put("export", exportResult);
            }
        }
        return out;
    }

    /** 死代码/半接线审计的核心结果（供 MCP 响应与 export 复用）。 */
    public record DeadCodeAudit(DeadCodeDetector.Report report,
                         List<com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.Component> asymmetry,
                         List<DeadCodeDetector.DeadCodeInfo> frameworkUsage,
                         Map<String, Object> output) {}

    /**
     * 死代码/半接线审计的核心计算（MCP detect_dead_code 与 audit CLI 共用，不依赖 MCP 会话状态）。
     */
    public static DeadCodeAudit computeDeadCodeAudit(Config projectConfig, StorageService storage, String projectName,
                                              boolean indexing, boolean includeFields, boolean includeUncertain) throws Exception {
        return computeDeadCodeAudit(projectConfig, storage, projectName, indexing, includeFields, includeUncertain, null, null);
    }

    /**
     * 带可选筛选的审计核心计算。minConfidence=high 只保留 high；medium 保留 high/medium；low/null 全保留。
     * reason 为稳定原因码的精确匹配。筛选同时作用于 dead_code 与（请求展开时的）uncertain。
     */
    public static DeadCodeAudit computeDeadCodeAudit(Config projectConfig, StorageService storage, String projectName,
                                              boolean indexing, boolean includeFields, boolean includeUncertain,
                                              String minConfidence, String reason) throws Exception {
        var detector = new com.sodlinken.jindexer.analysis.DeadCodeDetector(storage, projectConfig.getProjectRoot());
        var report = detector.analyze(includeFields, indexing);
        String effectiveMinConfidence = normalizeMinConfidence(minConfidence);
        String reasonCode = reason == null || reason.trim().isEmpty() ? null : reason.trim();
        java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> allCandidates =
            report.candidates() == null ? List.of() : report.candidates();
        java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> allUncertain =
            report.uncertain() == null ? List.of() : report.uncertain();
        java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> candidates =
            filterAuditItems(allCandidates, effectiveMinConfidence, reasonCode);
        java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> uncertain =
            filterAuditItems(allUncertain, effectiveMinConfidence, reasonCode);
        int highCount = (int) candidates.stream().filter(d -> DeadCodeDetector.CONFIDENCE_HIGH.equals(d.confidence())).count();
        int mediumCount = candidates.size() - highCount;
        int uncertainTotal = allUncertain.size();
        List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> frameworkUsage =
            report.frameworkUsage() == null ? List.of() : report.frameworkUsage();

        // 读写不对称：按类统计生产调用中读取型方法与写入型方法的调用情况（只计 AST 精确解析到方法的调用）
        List<Symbol> allSymbolsForAsymmetry = storage.listAllSymbols(Integer.MAX_VALUE);
        UsageResolver.Result usageForAsymmetry = new UsageResolver(allSymbolsForAsymmetry, storage.findAllSymbolUsages()).resolveAll();
        List<com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.Component> asymmetry =
            com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.analyze(allSymbolsForAsymmetry, usageForAsymmetry,
                frameworkConsumedWriteOwners(storage, allSymbolsForAsymmetry));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_candidates", candidates.size());
        summary.put("returned", candidates.size());
        summary.put("truncated", 0);
        summary.put("all_candidates_total", allCandidates.size());
        summary.put("filtered_out_candidates", allCandidates.size() - candidates.size());
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("min_confidence", effectiveMinConfidence);
        if (reasonCode != null) filters.put("reason", reasonCode);
        summary.put("filters", filters);
        summary.put("include_fields", includeFields);
        summary.put("include_uncertain", includeUncertain);
        summary.put("high_confidence", highCount);
        summary.put("medium_confidence", mediumCount);
        summary.put("uncertain_total", uncertainTotal);
        summary.put("uncertain_expanded", includeUncertain);
        summary.put("uncertain_filtered_total", uncertain.size());
        summary.put("uncertain_filtered_out", allUncertain.size() - uncertain.size());
        summary.put("uncertain_by_reason", report.uncertainByReason() == null ? Map.of() : report.uncertainByReason());
        summary.put("uncertain_top_reasons", auditReasonDistribution(allUncertain, 5));
        summary.put("uncertain_top_reason_share", auditTopReasonShare(allUncertain));
        summary.put("dead_code_by_reason", allCandidates.stream().collect(java.util.stream.Collectors.groupingBy(
            com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo::reason,
            LinkedHashMap::new, java.util.stream.Collectors.counting())));
        summary.put("dead_code_reason_distribution", auditReasonDistribution(allCandidates, Integer.MAX_VALUE));
        summary.put("framework_usage_total", frameworkUsage.size());
        summary.put("framework_usage_by_reason", frameworkUsage.stream().collect(java.util.stream.Collectors.groupingBy(
            com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo::reason,
            LinkedHashMap::new, java.util.stream.Collectors.counting())));
        summary.put("read_write_asymmetry_total", asymmetry.size());
        summary.put("scanned_symbols", report.scannedSymbols());
        summary.put("java_unreferenced_symbols", report.javaUnreferencedSymbols());
        summary.put("usages_indexed", report.usagesIndexed());
        summary.put("unresolved_usages", report.unresolvedUsages());
        summary.put("external_usages", report.externalUsages());
        summary.put("usage_status", report.usageStatus());
        summary.put("usage_evidence_complete", report.usageEvidenceComplete());
        summary.put("ast_usage_version", report.astUsageVersion());
        summary.put("ast_usage_expected_version", com.sodlinken.jindexer.indexer.Indexer.AST_USAGE_VERSION);
        summary.put("ast_usage_pending_files", report.astUsagePendingFiles());

        Map<String, Object> textScan = new LinkedHashMap<>();
        textScan.put("performed", report.textScan().performed());
        textScan.put("files_scanned", report.textScan().filesScanned());
        textScan.put("files_unreadable", report.textScan().filesUnreadable());
        textScan.put("complete", report.textScan().complete());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("evidence_mode", report.usagesIndexed() > 0 ? "symbol_usages" : "legacy_fallback");
        out.put("summary", summary);
        out.put("dead_code", candidates.stream().map(McpServer::deadCodeItem).toList());
        if (includeUncertain) out.put("uncertain", uncertain.stream().map(McpServer::deadCodeItem).toList());
        out.put("framework_usage", frameworkUsage.stream().map(McpServer::deadCodeItem).toList());
        out.put("read_write_asymmetry", asymmetry.stream().map(McpServer::asymmetryItem).toList());
        out.put("total", candidates.size());
        out.put("excluded_by", report.excludedBy());
        out.put("text_scan", textScan);
        out.put("coverage", report.coverage());
        if (!report.usageEvidenceComplete()) {
            String why;
            switch (report.usageStatus()) {
                case "indexing" -> why = "项目索引正在后台更新，AST 用法数据可能处于中间状态";
                case "ast_usage_missing" -> why = "索引缺少 ast_usage_version 元数据，AST 用法证据未回填";
                case "ast_usage_version_mismatch" -> why = "ast_usage_version=" + report.astUsageVersion()
                    + " 与当前期望 " + com.sodlinken.jindexer.indexer.Indexer.AST_USAGE_VERSION + " 不一致";
                case "ast_usage_pending_files" -> why = "上次索引有 " + report.astUsagePendingFiles()
                    + " 个 Java 文件的 AST 用法提取失败，增量索引会定向重试";
                default -> why = "usage_status=" + report.usageStatus();
            }
            out.put("warning", "AST 用法证据不完整（usage_status=" + report.usageStatus() + "）：" + why
                + "。没有用法证据不等于没有使用：dead_code 候选已全部降级为 uncertain（reason=usage_index_incomplete, confidence=low），"
                + "请先查看 index_status 并完成 reindex/修复解析错误后再重新评估。");
        }
        out.put("notice", "detect_dead_code 返回的是启发式候选，不是确定性结论：high/medium 仅表示在已索引源码中没有找到足以证明仍在使用的证据；"
            + "证据不足的符号单列在 uncertain（默认折叠，include_uncertain=true 展开）；被 Logback XML 反射 setter、@Autowired 字段、record/Lombok 访问器、Jackson 访问器、@ConfigurationProperties 绑定 setter 等框架机制使用的成员单列为 framework_usage（category=framework_or_reflective_usage，不计入 dead_code/medium）；"
            + "read_write_asymmetry 列出“读取型方法有生产调用、写入型方法生产调用为 0”的半接线组件。dead_code/uncertain/framework_usage 的每一项在 evidence 内附 prod_refs/test_refs/last_test，并附 confidence_reason 与 verify_commands（git grep 核实命令）。"
            + "注解字符串（SpEL/EL/类名等）中的同名标识符只作为低置信线索 annotation_string_mention，不计入 text_occurrences。反射求值、动态代理、模板、跨模块未索引调用方无法覆盖，删除前必须人工复核。");
        return new DeadCodeAudit(report, asymmetry, frameworkUsage, out);
    }

    private static String normalizeMinConfidence(String value) {
        String v = value == null || value.trim().isEmpty() ? "low" : value.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("low", "medium", "high").contains(v)) {
            throw new IllegalArgumentException("invalid_min_confidence: 仅支持 low、medium、high，收到 " + value);
        }
        return v;
    }

    private static int auditConfidenceRank(String confidence) {
        if (DeadCodeDetector.CONFIDENCE_HIGH.equals(confidence)) return 3;
        if (DeadCodeDetector.CONFIDENCE_MEDIUM.equals(confidence)) return 2;
        return 1;
    }

    private static java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> filterAuditItems(
            java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> items,
            String minConfidence, String reason) {
        int floor = auditConfidenceRank(minConfidence);
        return items.stream().filter(d -> auditConfidenceRank(d.confidence()) >= floor)
            .filter(d -> reason == null || reason.equals(d.reason())).toList();
    }

    private static java.util.List<Map<String, Object>> auditReasonDistribution(
            java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> items, int limit) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (var d : items) counts.merge(d.reason() == null ? "" : d.reason(), 1L, Long::sum);
        long total = items.size();
        java.util.List<Map.Entry<String, Long>> entries = new ArrayList<>(counts.entrySet());
        entries.sort((a, b) -> {
            int c = Long.compare(b.getValue(), a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        java.util.List<Map<String, Object>> out = new ArrayList<>();
        for (var e : entries) {
            if (out.size() >= limit) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reason", e.getKey());
            m.put("label", auditReasonLabel(e.getKey()));
            m.put("count", e.getValue());
            m.put("share_pct", total == 0 ? 0.0 : Math.round(e.getValue() * 1000.0 / total) / 10.0);
            out.add(m);
        }
        return out;
    }

    private static double auditTopReasonShare(java.util.List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> items) {
        if (items.isEmpty()) return 0.0;
        int top = items.stream().collect(java.util.stream.Collectors.groupingBy(
            d -> d.reason() == null ? "" : d.reason(), java.util.stream.Collectors.summingInt(d -> 1)))
            .values().stream().mapToInt(Integer::intValue).max().orElse(0);
        return Math.round(top * 1000.0 / items.size()) / 10.0;
    }

    static String auditReasonLabel(String reason) {
        String r = reason == null ? "" : reason;
        return switch (r) {
            case "public_api_no_internal_usage" -> "可能是对外 API（public/protected 无内部引用）";
            case "no_usage_evidence" -> "私有/包级成员无使用证据";
            case "ambiguous_usage" -> "存在歧义用法";
            case "used_only_by_tests" -> "仅测试使用";
            case "text_mention_only" -> "仅文本提及";
            case "self_reference_only" -> "仅自身引用";
            case "usage_index_incomplete" -> "用法索引不完整";
            case "annotation_string_mention" -> "仅注解字符串提及";
            case "string_literal_mention" -> "仅字符串字面量提及";
            case "injected_field" -> "依赖注入字段（框架使用）";
            case "record_accessor" -> "record 框架访问器";
            case "record_method" -> "record 方法";
            case "lombok_generated_accessor" -> "Lombok 生成或相关访问器";
            case "lombok_class_method" -> "Lombok 类方法";
            case "configuration_binding_accessor" -> "配置绑定访问器";
            case "configuration_bound_class_method" -> "配置绑定类方法";
            case "persistence_accessor" -> "持久化框架访问器";
            case "logback_reflection_setter" -> "Logback 反射 setter";
            case "logback_xml_class" -> "Logback XML 类";
            case "jackson_accessor" -> "Jackson 序列化访问器";
            case "jackson_annotated_field" -> "Jackson 注解字段";
            case "framework_entrypoint" -> "框架入口注解";
            case "explicit_used_by_annotation_attribute" -> "被注解属性引用";
            case "implicit_stream_or_optional_method_reference" -> "方法引用使用";
            case "used_by_config_or_route_metadata" -> "配置或路由元数据引用";
            default -> r.isEmpty() ? "未分类静态线索" : "其他静态线索：" + r;
        };
    }

    private static int auditReviewPriority(DeadCodeDetector.DeadCodeInfo d) {
        if (!DeadCodeDetector.CATEGORY_CANDIDATE.equals(d.category())) return 3;
        if (DeadCodeDetector.CONFIDENCE_HIGH.equals(d.confidence())) return 1;
        if (DeadCodeDetector.CONFIDENCE_MEDIUM.equals(d.confidence())) return 2;
        return 3;
    }

    private static String auditReviewBucket(DeadCodeDetector.DeadCodeInfo d) {
        if (DeadCodeDetector.CATEGORY_CANDIDATE.equals(d.category())) {
            if (DeadCodeDetector.CONFIDENCE_HIGH.equals(d.confidence())) return "likely_safe_to_delete";
            if (DeadCodeDetector.CONFIDENCE_MEDIUM.equals(d.confidence())) return "needs_review";
        }
        return "probably_still_used";
    }

    private static String auditReviewLabel(String bucket) {
        return switch (bucket) {
            case "likely_safe_to_delete" -> "可安全删除（静态高置信，删除前按 verify 复核）";
            case "needs_review" -> "需确认";
            default -> "大概率仍在用";
        };
    }

    /**
     * 3.2.0：由框架反射消费写入路径的类型（Lombok / Jackson 注解类、@ConfigurationProperties 类及其嵌套配置类）
     * 不参与 read_write_asymmetry 半接线候选。返回 qualifiedName 与简单名的并集。
     */
    private static Set<String> frameworkConsumedWriteOwners(StorageService storage, List<Symbol> allSymbols) throws Exception {
        Set<String> names = new HashSet<>();
        Set<String> annotationNames = new HashSet<>(com.sodlinken.jindexer.analysis.FrameworkRules.allAnnotations());
        annotationNames.addAll(DeadCodeDetector.JACKSON_ANNOTATIONS);
        Map<Long, Set<String>> annsBySymbol = new HashMap<>();
        for (Annotation a : storage.findAnnotationsByNames(annotationNames)) {
            annsBySymbol.computeIfAbsent(a.symbolId(), k -> new HashSet<>()).add(a.name());
        }
        Map<String, List<Symbol>> classesBySimpleName = new HashMap<>();
        for (Symbol s : allSymbols) {
            if (s.kind() == Symbol.SymbolKind.CLASS) classesBySimpleName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
        }
        Deque<Symbol> queue = new ArrayDeque<>();
        Set<Long> visited = new HashSet<>();
        for (Symbol c : allSymbols) {
            if (c.kind() != Symbol.SymbolKind.CLASS) continue;
            Set<String> a = annsBySymbol.getOrDefault(c.id(), Set.of());
            boolean lombok = com.sodlinken.jindexer.analysis.FrameworkRules.matches(a,
                com.sodlinken.jindexer.analysis.FrameworkRules.Target.TYPE, com.sodlinken.jindexer.analysis.FrameworkRules.Category.LOMBOK);
            boolean jackson = a.stream().anyMatch(DeadCodeDetector.JACKSON_ANNOTATIONS::contains);
            boolean persistence = com.sodlinken.jindexer.analysis.FrameworkRules.matches(a,
                com.sodlinken.jindexer.analysis.FrameworkRules.Target.TYPE, com.sodlinken.jindexer.analysis.FrameworkRules.Category.PERSISTENCE);
            boolean config = com.sodlinken.jindexer.analysis.FrameworkRules.matches(a,
                com.sodlinken.jindexer.analysis.FrameworkRules.Target.TYPE, com.sodlinken.jindexer.analysis.FrameworkRules.Category.CONFIG_BOUND);
            if (lombok || jackson || persistence || config) {
                addOwnerNames(names, c);
                if (config && visited.add(c.id())) queue.add(c);
            }
        }
        while (!queue.isEmpty()) {
            Symbol configCls = queue.poll();
            if (configCls.name() == null) continue;
            for (Symbol f : allSymbols) {
                if (f.kind() != Symbol.SymbolKind.FIELD || f.parentClass() == null) continue;
                String pc = f.parentClass();
                boolean owned = pc.equals(configCls.name())
                    || (configCls.qualifiedName() != null && (pc.equals(configCls.qualifiedName())
                        || configCls.qualifiedName().endsWith("." + pc)));
                if (!owned) continue;
                String raw = rawConfigTypeName(f.returnType());
                if (raw == null) continue;
                for (Symbol nested : classesBySimpleName.getOrDefault(raw, List.of())) {
                    addOwnerNames(names, nested);
                    if (visited.add(nested.id())) queue.add(nested);
                }
            }
        }
        return names;
    }

    private static void addOwnerNames(Set<String> names, Symbol cls) {
        if (cls.name() != null) names.add(cls.name());
        if (cls.qualifiedName() != null) names.add(cls.qualifiedName());
    }

    private static String rawConfigTypeName(String returnType) {
        if (returnType == null) return null;
        String t = returnType.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt).trim();
        while (t.endsWith("[]")) t = t.substring(0, t.length() - 2).trim();
        int dot = t.lastIndexOf('.');
        if (dot >= 0) t = t.substring(dot + 1);
        return t.isEmpty() ? null : t;
    }

    /** 把 detect_dead_code 的完整未截断结果写到 <projectRoot>/.jindexer/exports/ 下。 */
    private Map<String, Object> writeDeadCodeExport(String projectName, ProjectContext ctx,
                                                    com.sodlinken.jindexer.analysis.DeadCodeDetector.Report report,
                                                    List<com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.Component> asymmetry,
                                                    List<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo> frameworkUsage,
                                                    boolean includeFields) {
        try {
            Path root = ctx.config().getProjectRoot();
            Path dir = root.resolve(".jindexer").resolve("exports");
            Files.createDirectories(dir);
            String ts = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
            Path file = dir.resolve("dead-code-" + ts + ".json");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("project", projectName);
            payload.put("project_root", root.toString());
            payload.put("exported_at", java.time.OffsetDateTime.now().toString());
            payload.put("include_fields", includeFields);
            payload.put("summary", Map.of(
                "scanned_symbols", report.scannedSymbols(),
                "java_unreferenced_symbols", report.javaUnreferencedSymbols(),
                "usage_status", report.usageStatus(),
                "usage_evidence_complete", report.usageEvidenceComplete(),
                "dead_code_total", report.candidateCount(),
                "uncertain_total", report.uncertain() == null ? 0 : report.uncertain().size(),
                "framework_usage_total", frameworkUsage.size(),
                "read_write_asymmetry_total", asymmetry.size()));
            payload.put("usage_status", report.usageStatus());
            payload.put("totals", Map.of(
                "dead_code", report.candidateCount(),
                "uncertain", report.uncertain() == null ? 0 : report.uncertain().size(),
                "framework_usage", frameworkUsage.size(),
                "read_write_asymmetry", asymmetry.size()));
            payload.put("dead_code", (report.candidates() == null ? List.<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo>of() : report.candidates())
                .stream().map(McpServer::deadCodeItem).toList());
            payload.put("uncertain", (report.uncertain() == null ? List.<com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo>of() : report.uncertain())
                .stream().map(McpServer::deadCodeItem).toList());
            payload.put("framework_usage", frameworkUsage.stream().map(McpServer::deadCodeItem).toList());
            payload.put("read_write_asymmetry", asymmetry.stream().map(McpServer::asymmetryItem).toList());
            payload.put("excluded_by", report.excludedBy());
            byte[] bytes = gson.toJson(payload).getBytes(StandardCharsets.UTF_8);
            Files.write(file, bytes);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("file", file.toString());
            meta.put("relative_path", ".jindexer/exports/" + file.getFileName());
            meta.put("bytes", bytes.length);
            meta.put("lists", Map.of(
                "dead_code", report.candidateCount(),
                "uncertain", report.uncertain() == null ? 0 : report.uncertain().size(),
                "framework_usage", frameworkUsage.size(),
                "read_write_asymmetry", asymmetry.size()));
            meta.put("hint", "完整清单已写入文件（不受 max_result_bytes 与分页限制）；可用 jq/python 读取对应数组，或分页 offset/next_offset 继续取。");
            return meta;
        } catch (Exception e) {
            log.warn("导出完整候选清单失败", e);
            return Map.of("error", "export_failed: " + e.getMessage());
        }
    }

    public static Map<String, Object> asymmetryItem(com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.Component c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("class_name", c.className());
        m.put("qualified_name", c.qualifiedName());
        m.put("file", c.filePath());
        m.put("line", c.startLine());
        m.put("category", "read_write_asymmetry");
        m.put("confidence", c.confidence());
        m.put("confidence_reason", c.note());
        m.put("reason", c.reason());
        m.put("write_prod_calls", c.writeProdCalls());
        m.put("read_prod_calls", c.readProdCalls());
        m.put("write_test_calls", c.writeTestCalls());
        m.put("read_test_calls", c.readTestCalls());
        m.put("write_methods", c.writeMethods().stream().map(s -> methodStatItem(s)).toList());
        m.put("read_methods", c.readMethods().stream().map(s -> methodStatItem(s)).toList());
        m.put("verify_commands", List.of(
            "git grep -n -F '" + shellQuoteEscape(c.className()) + "'",
            "git grep -n -F '" + shellQuoteEscape(c.className()) + "' -- '*Test.java'"));
        return m;
    }

    static Map<String, Object> methodStatItem(com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.MethodStat s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", s.name());
        m.put("qualified_name", s.qualifiedName());
        m.put("line", s.line());
        m.put("method_kind", s.methodKind());
        m.put("prod_calls", s.prodCalls());
        m.put("test_calls", s.testCalls());
        m.put("prod_call_locations", s.prodLocations());
        return m;
    }

    private static String shellQuoteEscape(String s) {
        return s == null ? "" : s.replace("'", "'\\''");
    }

    public static Map<String, Object> deadCodeItem(com.sodlinken.jindexer.analysis.DeadCodeDetector.DeadCodeInfo d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.name());
        m.put("qualified_name", d.qualifiedName());
        m.put("kind", d.kind());
        m.put("file", d.filePath());
        m.put("line", d.startLine());
        m.put("reason", d.reason());
        m.put("reason_code", d.reason());
        m.put("reason_label", auditReasonLabel(d.reason()));
        m.put("confidence", d.confidence());
        m.put("category", d.category());
        m.put("review_priority", auditReviewPriority(d));
        String reviewBucket = auditReviewBucket(d);
        m.put("review_bucket", reviewBucket);
        m.put("review_label", auditReviewLabel(reviewBucket));
        m.put("text_occurrences", d.textOccurrences());
        if (d.isField()) m.put("is_field", true);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("exact_usages", d.exactUsages());
        evidence.put("ambiguous_usages", d.ambiguousUsages());
        evidence.put("test_usages", d.testUsages());
        evidence.put("prod_refs", d.exactUsages() + d.ambiguousUsages());
        evidence.put("test_refs", d.testUsages());
        String lastTest = null;
        if (d.sampleLocations() != null) {
            for (String loc : d.sampleLocations()) {
                String p = loc == null ? "" : loc;
                int idx = p.indexOf(':');
                String file = idx > 0 ? p.substring(0, idx) : p;
                if (com.sodlinken.jindexer.analysis.ReadWriteAsymmetryAnalyzer.isTestPath(file)) { lastTest = p; break; }
            }
        }
        evidence.put("last_test", lastTest);
        evidence.put("self_usages", d.selfUsages());
        evidence.put("annotation_string_mentions", d.annotationStringMentions());
        evidence.put("unresolved_same_name_usages", d.unresolvedSameNameUsages());
        evidence.put("resolution_bases", d.resolutionBases() == null ? List.of() : d.resolutionBases());
        evidence.put("sample_locations", d.sampleLocations() == null ? List.of() : d.sampleLocations());
        m.put("evidence", evidence);
        m.put("resolution_bases", d.resolutionBases() == null ? List.of() : d.resolutionBases());
        m.put("confidence_reason", confidenceReason(d.reason(), d.confidence()));
        m.put("verify_commands", List.of(
            "git grep -n -F '" + shellQuoteEscape(d.name()) + "'",
            "git grep -n -F '" + shellQuoteEscape(d.name()) + "' -- '*.java'"));
        return m;
    }

    private static String confidenceReason(String reason, String confidence) {
        String r = reason == null ? "" : reason;
        return switch (r) {
            case "public_api_no_internal_usage" ->
                "符号为 public/protected，可能是对外 API、跨模块调用方或反射入口；仅在已索引生产源码内没有找到精确或歧义证据，因此最高只能给 medium。";
            case "no_usage_evidence" ->
                "非对外可见的 private/包级成员，且文本扫描完整、零结构化引用/测试引用/词法提及；仍不覆盖反射、动态代理与未索引模块，因此是候选而非证明。";
            case "ambiguous_usage" ->
                "存在名称级或 receiver 类型不明确的 AST 用法，无法确认目标就是本符号；按“不把歧义当使用证明”降为低置信不确定。";
            case "used_only_by_tests" ->
                "只有测试源码中的精确用法，生产代码零引用；可能是测试专用 helper，也可能是生产接线缺失。";
            case "text_mention_only" ->
                "生产源码中除注释/字符串/声明外仍出现同名标识符，但无可解析的结构化用法；可能是日志、反射或模板中的动态使用。";
            case "self_reference_only" ->
                "只被自身（同符号递归/同类内部）引用，没有外部生产调用方。";
            case "usage_index_incomplete" ->
                "AST 用法证据不完整（索引更新中、版本不匹配或解析待重试），因此所有零证据候选都降级为 uncertain，不能给出确定性结论。";
            case "annotation_string_mention" ->
                "仅在注解实参字符串（SpEL/EL/类名等）中出现同名标识符，无可解析的结构化用法；可能是动态求值入口。";
            case "string_literal_mention" ->
                "仅在普通字符串/文本块字面量（日志、消息、反射字符串等）中出现同名标识符，无可解析的结构化用法；可能是动态调用/配置字符串，降为低置信不确定。";
            case "injected_field" -> "字段带 @Autowired/@Value/@Resource 等注入注解，由框架运行时注入，不是死代码。";
            case "record_accessor" -> "record 组件由编译器生成/按名反射访问的访问器，属于 record/Jackson 框架使用面。";
            case "record_method" -> "record 组件方法，可能被序列化/记录式访问使用。";
            case "lombok_generated_accessor" -> "Lombok 类上的 JavaBean 访问器由注解处理器生成或被框架/Jackson 反射调用。";
            case "lombok_class_method" -> "Lombok 注解类的方法，可能由生成的 builder/日志/委托调用。";
            case "configuration_binding_accessor" -> "@ConfigurationProperties 类的 setter 由 Spring Boot 配置绑定反射调用。";
            case "configuration_bound_class_method" -> "@ConfigurationProperties 类的方法，可能被绑定/元数据/验证框架使用。";
            case "persistence_accessor" -> "@Entity/@Document 等持久化类的访问器由 JPA/Jackson 等反射调用。";
            case "logback_reflection_setter" -> "类出现在 logback*.xml 中，其 set* 方法由 Logback 通过反射注入配置，不是死代码。";
            case "logback_xml_class" -> "类出现在 logback*.xml 的 class 属性中，由 Logback 反射实例化并调用 setter，属于框架使用面。";
            case "jackson_accessor" -> "类带 Jackson 注解，其 JavaBean 访问器由 Jackson 序列化/反序列化反射调用。";
            case "jackson_annotated_field" -> "字段带 Jackson 注解（@JsonProperty 等），由 Jackson 序列化/反序列化通过反射读写，属于框架使用面。";
            case "framework_entrypoint" -> "带 @Bean/@Scheduled/@EventListener/@RequestMapping 等框架入口注解，由框架回调。";
            case "explicit_used_by_annotation_attribute" -> "被其它符号的注解属性按名字引用。";
            case "implicit_stream_or_optional_method_reference" -> "作为方法引用在源码中出现。";
            case "used_by_config_or_route_metadata" -> "被配置/路由等元数据引用。";
            default -> "置信度=" + confidence + "，原因=" + r + "；基于已索引生产源码的静态证据，需结合 verify_commands 人工复核。";
        };
    }

    private Map<String, Object> callFindCircularDeps(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        var detector = new com.sodlinken.jindexer.analysis.CircularDependencyDetector(ctx.dbManager());

        String className = args.has("class_name") ? args.get("class_name").getAsString() : null;
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var cycles = className != null
            ? detector.detectForClass(className)
            : detector.detect();

        return Map.of(
            "project", resolveProjectName(args),
            "cycles", cycles.stream().limit(limit).map(c -> Map.of(
                "path", c.path(),
                "length", c.path().size()
            )).toList(),
            "total", cycles.size()
        );
    }

    private Map<String, Object> callFindRelatedTests(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String className = args.get("class_name").getAsString();
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 10;

        var mappings = storage.findTestMappingsBySource(className, limit);

        return Map.of(
            "project", resolveProjectName(args),
            "source_class", className,
            "related_tests", mappings.stream().map(m -> Map.of(
                "name", m.testClassName(),
                "file", m.filePath(),
                "mapping_type", m.mappingType()
            )).toList(),
            "total", mappings.size()
        );
    }

    /**
     * 异步触发全量索引：立即返回 job_id，后台虚拟线程执行。
     * 同一项目已有排队/运行中的任务时复用该任务（不会并发建索引）。
     */
    private Map<String, Object> callReindex(JsonObject args, String progressToken) throws Exception {
        String projectName = resolveProjectName(args);
        ReindexJob job = beginReindex(projectName, progressToken, "manual");

        Map<String, Object> out = new LinkedHashMap<>(job.toMap());
        out.put("status", "accepted");
        out.put("job", job.toMap());
        out.put("message", "索引已在后台启动（异步执行，不阻塞本次响应）。请调用 index_status 轮询进度，直到 job.status 变为 succeeded 或 failed；重复调用 reindex 会复用正在进行中的任务。");
        out.put("poll_with", "index_status");
        return out;
    }

    /**
     * 工具调用入口的自动刷新检测：IndexHealthAssessor 报告 stale/empty 且 auto_refresh=true 时，
     * 通过 ReindexJob 机制在后台提交刷新任务（增量优先；legacy / scope 变化 / 空索引等走全量）。
     * 绝不阻塞、绝不抛出异常影响当次工具调用。
     */
    private boolean autoRefreshOnEntry(String toolName, JsonObject args) {
        return autoRefreshOutcomeOnEntry(toolName, args).triggered();
    }

    /**
     * 入口自动刷新的结果。
     * <p>triggered：本次调用是否新提交了 auto_refresh 任务；job：本次新提交的任务，或（#45 single-flight 复用）
     * 已在进行、可有限等待的增量任务；waitableIncremental：该任务是否属于可在 core 档预算内等待的增量刷新；
     * waitedMs：本次调用在 await 上实际消耗的毫秒数（未等待为 0）。</p>
     */
    private record AutoRefreshOutcome(boolean triggered, ReindexJob job, boolean waitableIncremental, long waitedMs) {
        static final AutoRefreshOutcome NONE = new AutoRefreshOutcome(false, null, false, 0L);

        AutoRefreshOutcome withWaitedMs(long waitedMs) {
            return new AutoRefreshOutcome(triggered, job, waitableIncremental, waitedMs);
        }
    }

    private AutoRefreshOutcome autoRefreshOutcomeOnEntry(String toolName, JsonObject args) {
        if (!config.isAutoRefresh()) return AutoRefreshOutcome.NONE;
        if (NO_NOTICE_TOOLS.contains(toolName)) return AutoRefreshOutcome.NONE;
        try {
            String projectName = resolveProjectName(args);
            ProjectContext ctx = projects.get(projectName);
            IndexHealthAssessor assessor = healthAssessors.get(projectName);
            if (ctx == null || assessor == null) return AutoRefreshOutcome.NONE;
            // 已有任务在跑：不重复提交（single-flight）。#45：若已有任务是增量刷新（含本次会话先前的 auto_refresh
            // 或控制面发起的 incremental），core 档业务 facade 允许在预算内等待它完成，而不是直接返回旧索引。
            // 全量/空索引/手动 full 重建等重任务仍不等待，直接标记 refreshing。
            if (isProjectIndexing(projectName, ctx)) {
                ReindexJob active = activeJobsByProject.get(projectName);
                if (active != null && active.isActive() && "incremental".equals(active.mode())) {
                    return new AutoRefreshOutcome(false, active, true, 0L);
                }
                return AutoRefreshOutcome.NONE;
            }
            Map<String, Object> health = assessor.assess(false);
            ReindexJob job = maybeScheduleAutoRefresh(projectName, ctx, health);
            if (job == null) return AutoRefreshOutcome.NONE;
            // #45：去掉 <=8 个变更文件的等待上限——任意规模的增量自动刷新都在 core 档等待预算内吸收；
            // 全量刷新仍不等待。
            return new AutoRefreshOutcome(true, job, "incremental".equals(job.mode()), 0L);
        } catch (Exception e) {
            // 例如多项目模式下缺少 project 参数：不自动刷新，交由工具本身返回参数错误
            log.debug("自动刷新入口检测跳过 tool={}: {}", toolName, e.getMessage());
            return AutoRefreshOutcome.NONE;
        }
    }

    @SuppressWarnings("unchecked")
    private synchronized ReindexJob maybeScheduleAutoRefresh(String projectName, ProjectContext ctx, Map<String, Object> health) {
        if (!config.isAutoRefresh()) return null;
        String state = health.get("state") == null ? "unknown" : String.valueOf(health.get("state"));
        String detection = health.get("detection") == null ? "" : String.valueOf(health.get("detection"));
        if (!"stale".equals(state) && !"empty".equals(state)) return null;
        // 配置非法 / 评估失败（state=unknown）不自动刷新：刷新也不能修复，交由 notice 提示人工处理
        if ("config_error".equals(detection) || "error".equals(detection) || "unknown".equals(state)) return null;
        ReindexJob active = activeJobsByProject.get(projectName);
        if (active != null && active.isActive()) return null; // single-flight
        long now = autoRefreshClock.getAsLong();
        Long last = autoRefreshLastAttemptAt.get(projectName);
        if (last != null && now - last < autoRefreshCooldownMs) return null; // 冷却中

        String mode;
        List<Path> changedPaths = List.of();
        if ("stale".equals(state) && INCREMENTAL_REFRESH_DETECTIONS.contains(detection)) {
            changedPaths = changedPathsOf(ctx, health);
            // 能算出完整变更集合 → 增量；算不出（脏摘要变化但无路径 / git diff 不可用）→ 回退全量
            mode = changedPaths.isEmpty() ? "full" : "incremental";
        } else {
            // legacy / scope_changed / empty(无索引) / ast 用法元数据缺失 / 其他 stale → 全量
            mode = "full";
        }
        autoRefreshLastAttemptAt.put(projectName, now);
        ReindexJob job = submitReindexJob(projectName, null, "auto_refresh", mode, changedPaths);
        log.info("项目 '{}' 命中 auto_refresh：state={} detection={} mode={} job_id={}",
            projectName, state, detection, mode, job.jobId());
        return job;
    }

    /** 从健康度评估结果中取出本次检测到的完整变更路径（相对路径 → 绝对路径）。 */
    private static List<Path> changedPathsOf(ProjectContext ctx, Map<String, Object> health) {
        Object raw = health.get("changed_paths");
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        Path root = ctx.config().getProjectRoot();
        List<Path> out = new ArrayList<>();
        for (Object item : list) {
            if (item == null) continue;
            String rel = String.valueOf(item).trim();
            if (rel.isEmpty()) continue;
            try {
                out.add(root.resolve(rel).toAbsolutePath().normalize());
            } catch (Exception e) {
                log.debug("忽略无法解析的变更路径 {}: {}", rel, e.getMessage());
            }
        }
        return out;
    }

    /**
     * 创建并提交一个后台索引任务。调用方保证同一项目的任务互斥。
     */
    private synchronized ReindexJob beginReindex(String projectName, String progressToken, String trigger) {
        return submitReindexJob(projectName, progressToken, trigger, "full", null);
    }

    /**
     * 创建并提交一个后台索引任务（全量或增量）。调用方保证同一项目的任务互斥。
     */
    private synchronized ReindexJob submitReindexJob(String projectName, String progressToken, String trigger,
                                                    String mode, List<Path> incrementalPaths) {
        ProjectContext ctx = projects.get(projectName);
        if (ctx == null) {
            throw new IllegalArgumentException("项目不存在: " + projectName + " 可用项目: " + projects.keySet());
        }
        ReindexJob active = activeJobsByProject.get(projectName);
        if (active != null && active.isActive()) {
            log.info("项目 '{}' 已有进行中的索引任务 job_id={}，复用该任务", projectName, active.jobId());
            return active;
        }
        ReindexJob job = new ReindexJob(UUID.randomUUID().toString().replace("-", ""), projectName, trigger, mode);
        reindexJobs.put(job.jobId(), job);
        activeJobsByProject.put(projectName, job);
        try {
            executor.submit(() -> runReindexJob(job, ctx, progressToken, incrementalPaths));
        } catch (RuntimeException e) {
            job.markFailed("无法提交后台索引任务: " + e.getMessage());
            activeJobsByProject.remove(projectName, job);
            throw e;
        }
        return job;
    }

    /**
     * 后台任务主体：运行全量索引，把进度写到 job，并在客户端提供了 progressToken 时发送进度通知。
     */
    private void runReindexJob(ReindexJob job, ProjectContext ctx, String progressToken, List<Path> incrementalPaths) {
        String projectName = job.project();
        boolean incremental = "incremental".equals(job.mode());
        job.markRunning(incremental ? "incremental" : "starting");
        log.info("后台索引任务开始 job_id={} project={} trigger={} mode={}", job.jobId(), projectName, job.trigger(), job.mode());
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    executeReindexJob(job, ctx, progressToken, incrementalPaths, incremental);
                    return;
                } catch (Throwable e) {
                    if (!DatabaseManager.isBusyError(e) || attempt >= JOB_BUSY_MAX_ATTEMPTS) {
                        throw e;
                    }
                    // 写事务层已做过短退避重试；仍冒泡到这里的忙锁（例如长事务耗尽事务级重试，或自动提交写入
                    // 等待 busy_timeout 后失败）由后台任务整体重跑。索引写入全部是幂等的，重跑会重新比对哈希。
                    long delayMs = JOB_BUSY_BACKOFF_MS * attempt;
                    log.warn("后台索引任务遇到 SQLite 忙锁，等待 {} ms 后重跑 job_id={} project={}（第 {}/{} 次）: {}",
                            delayMs, job.jobId(), projectName, attempt, JOB_BUSY_MAX_ATTEMPTS, e.getMessage());
                    IndexHealthAssessor retryAssessor = healthAssessors.get(projectName);
                    if (retryAssessor != null) retryAssessor.invalidate();
                    job.update("等待数据库写锁重试（第 " + (attempt + 1) + "/" + JOB_BUSY_MAX_ATTEMPTS + " 次）", 0, 0);
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        e.addSuppressed(interrupted);
                        throw e;
                    }
                }
            }
        } catch (Throwable e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.error("后台索引任务失败 job_id={} project={}: {}", job.jobId(), projectName, message, e);
            IndexHealthAssessor failureAssessor = healthAssessors.get(projectName);
            if (failureAssessor != null) failureAssessor.invalidate();
            job.markFailed(message);
        } finally {
            activeJobsByProject.remove(projectName, job);
            IndexHealthAssessor assessor = healthAssessors.get(projectName);
            if (assessor != null) assessor.invalidate();
        }
    }

    /**
     * 执行一次后台索引/增量刷新。全量与增量刷新写入均具备幂等性，允许忙锁时由调用方整体重跑。
     */
    private void executeReindexJob(ReindexJob job, ProjectContext ctx, String progressToken,
                                   List<Path> incrementalPaths, boolean incremental) throws Exception {
        String projectName = job.project();
        if (incremental) {
            int processed = ctx.indexer().incrementalRefresh(incrementalPaths == null ? List.of() : incrementalPaths);
            IndexHealthAssessor successAssessor = healthAssessors.get(projectName);
            if (successAssessor != null) successAssessor.invalidate();
            if (processed == 0) {
                job.markFailed("增量刷新未处理任何文件（索引或维护进行中，变更文件可能已移出扫描范围）");
            } else {
                int symbols = 0;
                try {
                    symbols = ctx.storage().getProjectStats()[0];
                } catch (Exception ignore) {
                    // 统计失败不影响任务成功
                }
                job.succeedIncremental(processed, symbols);
                log.info("后台增量刷新完成 job_id={} project={} files={} duration_ms={}",
                    job.jobId(), projectName, processed, System.currentTimeMillis() - job.startedAt());
            }
            return;
        }
        IndexResult result = ctx.indexer().index(new ProgressListener() {
            @Override
            public void onPhaseStart(String phase, int total) {
                job.update(phase, 0, total);
                sendProgressNotification(progressToken, projectName, phase, 0, total);
            }
            @Override
            public void onProgress(String phase, int current, int total) {
                job.update(phase, current, total);
                sendProgressNotification(progressToken, projectName, phase, current, total);
            }
            @Override
            public void onPhaseEnd(String phase) {
                // 阶段内的进度已由 onProgress 上报，这里不重复发送
            }
            @Override
            public void onError(String message) {
                log.warn("后台索引项目 '{}' 报告错误: {}", projectName, message);
            }
        });
        // 先让健康度缓存失效，再把任务标记为 succeeded，避免状态轮询在成功瞬间读到索引中的旧缓存快照。
        IndexHealthAssessor successAssessor = healthAssessors.get(projectName);
        if (successAssessor != null) successAssessor.invalidate();
        job.succeed(result);
        log.info("后台索引任务完成 job_id={} project={} files={} symbols={} duration_ms={}",
            job.jobId(), projectName, result.totalFiles(), result.symbolCount(), System.currentTimeMillis() - job.startedAt());
    }

    private boolean isProjectIndexing(String projectName, ProjectContext ctx) {
        if (ctx.indexer().isIndexing()) return true;
        ReindexJob job = activeJobsByProject.get(projectName);
        return job != null && job.isActive();
    }

    /**
     * 在返回查询结果前附加索引提示：索引为空、落后于 HEAD、有未索引的工作区修改，或后台索引进行中。
     * 不修改原有字段，只追加 index_notice。
     */
    private Object decorateIndexNotice(String toolName, Object result, boolean autoRefreshTriggered) {
        if (!(result instanceof Map<?, ?> raw)) return result;
        if (NO_NOTICE_TOOLS.contains(toolName)) return result;
        Object projectValue = raw.get("project");
        if (!(projectValue instanceof String projectName)) return result;
        ProjectContext ctx = projects.get(projectName);
        IndexHealthAssessor assessor = healthAssessors.get(projectName);
        if (ctx == null || assessor == null) return result;
        try {
            // 当次调用刚提交自动刷新时，即使后台任务已极快结束，也把本次响应标记为 refreshing=true（明确告知调用方结果基于刷新前的索引）
            boolean indexing = isProjectIndexing(projectName, ctx) || autoRefreshTriggered;
            Map<String, Object> health = assessor.assess(indexing);
            Map<String, Object> copy = new LinkedHashMap<>();
            for (var entry : raw.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            // 无论是否新鲜，都附上一行“索引对应提交 vs 当前 HEAD”，让调用方在结果里一眼识别过期风险。
            copy.put("index_commit_line", indexCommitLine(health));
            // 结构化索引状态戳（full 档）：index.state 表示当次查询所依据的索引状态，index.refreshing 表示后台刷新是否在进行
            Map<String, Object> stamp = new LinkedHashMap<>();
            stamp.put("state", health.get("state") != null ? health.get("state") : "unknown");
            stamp.put("refreshing", indexing);
            stamp.put("detection", health.get("detection"));
            stamp.put("last_indexed_commit", health.get("last_indexed_commit"));
            stamp.put("head_commit", health.get("head_commit"));
            copy.put("index", stamp);
            copy.put("refreshing", indexing);
            if (assessor.needsNotice(health)) copy.put("index_notice", buildIndexNotice(health, indexing));
            return copy;
        } catch (Exception e) {
            // 健康度评估失败不能影响查询结果本身
            log.debug("附加索引提示失败: {}", e.getMessage());
            return result;
        }
    }

    /**
     * 由 IndexHealthAssessor 的评估结果构造 index_notice（与 index_status 的 health 结构保持同名字段）。
     */
    private Map<String, Object> buildIndexNotice(Map<String, Object> health, boolean indexing) {
        Map<String, Object> notice = new LinkedHashMap<>();
        notice.put("state", health.get("state"));
        notice.put("indexing", indexing);
        notice.put("detection", health.get("detection"));
        notice.put("index_format_version", health.get("index_format_version"));
        notice.put("last_indexed_commit", health.get("last_indexed_commit"));
        notice.put("head_commit", health.get("head_commit"));
        notice.put("changed_files", health.get("changed_files"));
        notice.put("ast_usage_version", health.get("ast_usage_version"));
        notice.put("ast_usage_complete", health.get("ast_usage_complete"));
        notice.put("ast_usage_pending_files", health.get("ast_usage_pending_files"));
        notice.put("index_worktree_digest", health.get("index_worktree_digest"));
        notice.put("current_worktree_digest", health.get("current_worktree_digest"));
        notice.put("indexed_worktree_dirty_files", health.get("indexed_worktree_dirty_files"));
        notice.put("current_worktree_dirty_files", health.get("current_worktree_dirty_files"));
        notice.put("index_commit_line", indexCommitLine(health));
        notice.put("message", noticeMessage(health, indexing));
        return notice;
    }

    /**
     * 单行索引新鲜度摘要：索引对应提交/脏文件摘要 vs 当前 HEAD/工作区摘要。
     * 始终可用于工具结果，不依赖索引是否 stale。
     */
    private static String indexCommitLine(Map<String, Object> health) {
        String indexed = shortShaOf(health.get("last_indexed_commit"));
        String head = shortShaOf(health.get("head_commit"));
        String indexedDigest = health.get("index_worktree_digest") == null ? null : String.valueOf(health.get("index_worktree_digest"));
        String currentDigest = health.get("current_worktree_digest") == null ? null : String.valueOf(health.get("current_worktree_digest"));
        Object indexedDirty = health.get("indexed_worktree_dirty_files");
        Object currentDirty = health.get("current_worktree_dirty_files");
        String indexedPart = worktreeSummaryForDisplay(indexedDigest, indexedDirty);
        String currentPart = worktreeSummaryForDisplay(currentDigest, currentDirty);
        String line = "索引对应提交 " + (indexed == null ? "未知" : indexed) + "（" + indexedPart + "） vs 当前 HEAD "
            + (head == null ? "未知" : head) + "（" + currentPart + "）";
        String state = String.valueOf(health.get("state"));
        boolean indexing = Boolean.TRUE.equals(health.get("indexing"));
        if (indexing) line += " —— 后台索引中";
        else if (!"fresh".equals(state)) line += " —— 索引状态 " + state + "，请先调用 reindex 重建索引";
        return line;
    }

    /**
     * 工作区摘要的人类可读形式。没有摘要表示不适用或未知；有摘要但没有条目数通常是旧索引缺字段，
     * 此时明确写“脏文件数未知”，不再输出含糊的“? 个”。JSON 字段仍保留 null（未知），
     * 与 0（干净）和正整数（脏条目数）区分。
     */
    private static String worktreeSummaryForDisplay(Object digest, Object dirtyFiles) {
        if (digest == null) return "无脏文件摘要（不适用或未知）";
        if (dirtyFiles == null) return "脏文件数未知/摘要 " + digest;
        return "脏文件 " + dirtyFiles + " 个/摘要 " + digest;
    }

    private static String shortShaOf(Object sha) {
        if (sha == null) return null;
        String s = String.valueOf(sha);
        if (s.isBlank()) return null;
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    private String noticeMessage(Map<String, Object> health, boolean indexing) {
        String message = health.get("message") == null ? "" : String.valueOf(health.get("message"));
        if (indexing) {
            String running = "后台索引进行中，当前结果可能不完整（可用 index_status 轮询进度）。";
            message = message.isEmpty() ? running : running + message;
        }
        return message;
    }

    /**
     * 把索引就绪度（state/indexing/提交与变更数/detection/notice 等）写入 target；不覆盖已有键以外的内容。
     * 非 fresh 或正在索引时附带 index_notice。评估永不抛异常，失败时 state=unknown 并给出 notice。
     */
    private void attachIndexReadiness(String projectName, ProjectContext ctx, Map<String, Object> target) {
        boolean indexing = isProjectIndexing(projectName, ctx);
        target.put("indexing", indexing);
        IndexHealthAssessor assessor = healthAssessors.get(projectName);
        if (assessor == null) {
            target.put("state", "unknown");
            target.put("notice", "无法评估索引新鲜度（缺少健康度评估器）");
            return;
        }
        Map<String, Object> health = assessor.assess(indexing);
        String state = health.get("state") == null ? "unknown" : String.valueOf(health.get("state"));
        target.put("state", state);
        target.put("last_indexed_commit", health.get("last_indexed_commit"));
        target.put("head_commit", health.get("head_commit"));
        target.put("changed_files", health.get("changed_files"));
        target.put("detection", health.get("detection"));
        target.put("index_format_version", health.get("index_format_version"));
        target.put("ast_usage_version", health.get("ast_usage_version"));
        target.put("ast_usage_complete", health.get("ast_usage_complete"));
        target.put("ast_usage_pending_files", health.get("ast_usage_pending_files"));
        target.put("index_worktree_digest", health.get("index_worktree_digest"));
        target.put("current_worktree_digest", health.get("current_worktree_digest"));
        target.put("indexed_worktree_dirty_files", health.get("indexed_worktree_dirty_files"));
        target.put("current_worktree_dirty_files", health.get("current_worktree_dirty_files"));
        target.put("index_commit_line", indexCommitLine(health));
        target.put("notice", noticeMessage(health, indexing));
        if (assessor.needsNotice(health)) {
            target.put("index_notice", buildIndexNotice(health, indexing));
        }
    }

    /**
     * MCP 服务启动时，对索引为空的项目在后台自动触发一次全量索引。
     * 可用配置 auto_index_on_start=false 关闭。
     */
    private void autoIndexEmptyProjects() {
        if (!config.isAutoIndexOnStart()) {
            log.info("auto_index_on_start=false，启动时不对空索引自动建索引");
            return;
        }
        for (var entry : projects.entrySet()) {
            String projectName = entry.getKey();
            try {
                int[] stats = entry.getValue().storage().getProjectStats();
                if (stats[0] == 0 && stats[4] == 0) {
                    ReindexJob job = beginReindex(projectName, null, "auto");
                    log.info("项目 '{}' 索引为空（0 符号 / 0 文件），已自动触发后台索引 job_id={}", projectName, job.jobId());
                }
            } catch (Exception e) {
                log.warn("项目 '{}' 自动索引检查失败: {}", projectName, e.getMessage());
            }
        }
    }

    private Map<String, Object> callIndexStatus(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        String projectName = resolveProjectName(args);
        StorageService storage = ctx.storage();

        Map<String, Object> stats = storage.getDetailedStats();
        String lastIndexed = storage.getIndexMetadata("last_indexed_at").orElse("unknown");
        boolean indexing = isProjectIndexing(projectName, ctx);
        IndexHealthAssessor assessor = healthAssessors.get(projectName);
        Map<String, Object> health = assessor != null ? assessor.assess(indexing) : new LinkedHashMap<>();
        // 并发轮询可能在任务刚进入终态的瞬间读到 indexing=true。若短暂之后活动标记已消失，
        // 立即丢弃“索引中”的快照并重新评估，避免把一次瞬时读取固化成 3 秒的 stale 缓存。
        if (assessor != null && indexing && !isProjectIndexing(projectName, ctx)) {
            indexing = false;
            assessor.invalidate();
            health = assessor.assess(false);
        }
        // 任务刚成功的瞬间，并发轮询可能把“仍在索引中”的旧快照重新写进 3 秒缓存；非索引中却读到 stale 时强制失效重算一次。
        if (assessor != null && !indexing && "stale".equals(health.get("state"))) {
            assessor.invalidate();
            health = assessor.assess(false);
        }

        // 先选任务，再把健康度与任务快照对齐：上面读完健康度之后，可能刚好有任务被提交（job 变 running），
        // 或所选任务仍在运行而健康度是在它提交前算出的 fresh。此时以活动任务为准重评，宁可报告 stale+刷新中，
        // 也不能返回 state=fresh 却 refreshing=false、job=running 的矛盾组合。
        String requestedJobId = args.has("job_id") && !args.get("job_id").isJsonNull() ? args.get("job_id").getAsString() : null;
        ReindexJob job = selectReindexJob(projectName, requestedJobId);
        if (job != null && job.isActive()) {
            if (assessor != null && (!indexing || "fresh".equals(health.get("state")))) {
                indexing = true;
                health = assessor.assess(true);
            }
        } else if (indexing && !isProjectIndexing(projectName, ctx)) {
            // 任务已进入终态/被移除，但活动标记读取发生在终态之前：丢弃索引中快照，按当前真实状态复评。
            indexing = false;
            if (assessor != null) {
                assessor.invalidate();
                health = assessor.assess(false);
            }
        }
        if (assessor != null) {
            // state 与 refreshing 必须来自同一份健康度快照（assess 保证 indexing=true 时不返回 fresh）。
            indexing = Boolean.TRUE.equals(health.get("indexing"));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", projectName);
        out.put("last_indexed_at", lastIndexed);
        out.put("symbols", stats.getOrDefault("symbols", 0));
        out.put("chunks", stats.getOrDefault("chunks", 0));
        out.put("files", stats.getOrDefault("files", 0));
        out.put("config_entries", stats.getOrDefault("config_entries", 0));
        out.put("dependencies", stats.getOrDefault("dependencies", 0));
        out.put("total", stats.getOrDefault("symbols", 0));

        // 索引新鲜度（空 / 落后于 git HEAD / 工作区有更新 / 新鲜）
        out.put("indexing", indexing);
        out.put("refreshing", indexing);
        out.put("state", health.get("state"));
        out.put("last_indexed_at_iso", health.get("last_indexed_at"));
        out.put("last_indexed_commit", health.get("last_indexed_commit"));
        out.put("head_commit", health.get("head_commit"));
        out.put("changed_files", health.get("changed_files"));
        out.put("changed_paths_sample", health.get("changed_paths_sample"));
        out.put("detection", health.get("detection"));
        out.put("index_format_version", health.get("index_format_version"));
        out.put("ast_usage_version", health.get("ast_usage_version"));
        out.put("ast_usage_expected_version", health.get("ast_usage_expected_version"));
        out.put("ast_usage_complete", health.get("ast_usage_complete"));
        out.put("ast_usage_pending_files", health.get("ast_usage_pending_files"));
        out.put("ast_usage_pending_sample", health.get("ast_usage_pending_sample"));
        out.put("index_worktree_digest", health.get("index_worktree_digest"));
        out.put("current_worktree_digest", health.get("current_worktree_digest"));
        out.put("indexed_worktree_dirty_files", health.get("indexed_worktree_dirty_files"));
        out.put("current_worktree_dirty_files", health.get("current_worktree_dirty_files"));
        // #44：快照来源与提交可核对性（只读观测），负向证据安全与否不再只看 fresh。
        out.put("snapshot_kind", health.get("snapshot_kind"));
        out.put("commit_verified", provenanceKnown(health));
        out.put("negative_claim_safe", computeNegativeClaimSafe(health, indexing));
        out.put("index_commit_line", indexCommitLine(health));
        out.put("notice", health.get("message"));
        // health 内部用于 auto_refresh 的完整变更路径列表不进入 index_status 响应，保持既有响应体积
        Map<String, Object> healthView = new LinkedHashMap<>(health);
        healthView.remove("changed_paths");
        out.put("health", healthView);

        // 存储占用与维护状态（只读观测）：WAL/SHM 体积、页信息、可回收空间估算与最近一次维护回执
        try {
            out.put("storage", ctx.dbManager().storageMetrics().toMap());
        } catch (Exception e) {
            log.debug("读取项目 '{}' 存储指标失败: {}", projectName, e.getMessage());
        }
        try {
            out.put("maintenance", ctx.indexer().maintenanceSnapshot());
        } catch (Exception e) {
            log.debug("读取项目 '{}' 维护状态失败: {}", projectName, e.getMessage());
        }

        // 最近一次（或指定 job_id 对应的）后台索引任务（job 在健康度对齐前已选好）
        out.put("job", job == null ? null : job.toMap());
        if (requestedJobId != null && !requestedJobId.isBlank() && job == null) {
            out.put("job_error", "未找到 job_id: " + requestedJobId);
        }
        return out;
    }

    /** 选择指定 job_id 的任务；未指定时选择该项目 startedAt 最新的后台任务。 */
    private ReindexJob selectReindexJob(String projectName, String requestedJobId) {
        if (requestedJobId != null && !requestedJobId.isBlank()) {
            return reindexJobs.get(requestedJobId);
        }
        ReindexJob job = null;
        for (ReindexJob candidate : reindexJobs.values()) {
            if (candidate.project().equals(projectName)
                && (job == null || candidate.startedAt() > job.startedAt())) {
                job = candidate;
            }
        }
        return job;
    }

    private Map<String, Object> callSearchSymbols(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();
        String query = args.get("query").getAsString();
        String kind = args.has("kind") ? args.get("kind").getAsString() : null;
        String annotation = args.has("annotation") ? args.get("annotation").getAsString() : null;
        int limit = args.has("limit") ? args.get("limit").getAsInt() : 20;

        var symbols = storage.searchSymbolsByName(query, limit * 2);

        // 过滤
        if (kind != null && !kind.isEmpty()) {
            symbols = symbols.stream()
                .filter(s -> s.kind().name().equalsIgnoreCase(kind))
                .toList();
        }

        if (annotation != null && !annotation.isEmpty()) {
            List<Symbol> filtered = new ArrayList<>();
            for (var s : symbols) {
                var anns = storage.findAnnotationsBySymbolName(s.name());
                if (anns.stream().anyMatch(a -> a.name().equalsIgnoreCase(annotation))) {
                    filtered.add(s);
                }
            }
            symbols = filtered;
        }

        // 限制结果数量
        if (symbols.size() > limit) {
            symbols = symbols.subList(0, limit);
        }

        return Map.of(
            "project", resolveProjectName(args),
            "symbols", symbols.stream().map(s -> {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("name", s.name());
                map.put("qualified_name", s.qualifiedName());
                map.put("kind", s.kind().name());
                map.put("file", s.filePath());
                map.put("line", s.startLine());
                // 获取注解
                try {
                    var anns = storage.findAnnotationsBySymbolName(s.name());
                    map.put("annotations", anns.stream().map(a -> a.name()).toList());
                } catch (Exception e) {
                    map.put("annotations", List.of());
                }
                return map;
            }).toList(),
            "total", symbols.size()
        );
    }

    private Map<String, Object> callGetCodeMetrics(JsonObject args) throws Exception {
        ProjectContext ctx = resolveProject(args);
        StorageService storage = ctx.storage();

        if (args.has("class_name")) {
            String className = args.get("class_name").getAsString();
            var symbols = storage.searchSymbolsByName(className, 1);
            if (symbols.isEmpty()) {
                return Map.of(
                    "project", resolveProjectName(args),
                    "class", className,
                    "found", false
                );
            }

            var sym = symbols.getFirst();
            // 查找对应的代码块来计算度量
            var chunks = storage.findChunksByFile(sym.filePath());
            int methodCount = 0;
            int fieldCount = 0;
            int linesOfCode = 0;

            for (var chunk : chunks) {
                if (chunk.className() != null && chunk.className().equals(sym.name())) {
                    if (chunk.type().name().equals("METHOD")) methodCount++;
                    if (chunk.type().name().equals("FIELD")) fieldCount++;
                    linesOfCode += chunk.endLine() - chunk.startLine() + 1;
                }
            }

            return Map.of(
                "project", resolveProjectName(args),
                "class", className,
                "found", true,
                "file", sym.filePath(),
                "lines_of_code", linesOfCode,
                "method_count", methodCount,
                "field_count", fieldCount,
                "total", methodCount + fieldCount
            );
        }

        return Map.of(
            "project", resolveProjectName(args),
            "error", "请提供 class_name 或 file_path 参数"
        );
    }

    // ==================== Helpers ====================

    /**
     * 计算文本中匹配关键词的位置，用于高亮显示
     * 返回匹配的起止位置列表
     */
    private List<Map<String, Object>> computeHighlights(String text, String query) {
        if (text == null || query == null || query.isEmpty() || "*".equals(query)) {
            return List.of();
        }

        List<Map<String, Object>> highlights = new ArrayList<>();
        String lowerText = text.toLowerCase();
        String lowerQuery = query.toLowerCase();
        int startPos = 0;

        while (startPos < lowerText.length()) {
            int found = lowerText.indexOf(lowerQuery, startPos);
            if (found == -1) break;

            highlights.add(Map.of(
                "start", found,
                "end", found + query.length()
            ));
            startPos = found + query.length();
        }

        return highlights;
    }

    private Map<String, Object> callHealth(JsonObject args) {
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("status", "ok");
        health.put("version", com.sodlinken.jindexer.util.Version.getVersion());
        health.put("projects", projects.size());
        health.put("uptime_ms", System.currentTimeMillis() - startTime);

        // 收集每个项目的详细统计信息
        List<Map<String, Object>> projectStats = new ArrayList<>();
        int readyCount = 0;
        int emptyCount = 0;
        int staleCount = 0;
        int indexingCount = 0;
        for (var entry : projects.entrySet()) {
            ProjectContext ctx = entry.getValue();
            try {
                Map<String, Object> stat = ctx.storage().getDetailedStats();
                stat.put("name", entry.getKey());
                attachIndexReadiness(entry.getKey(), ctx, stat);
                try {
                    stat.put("storage", ctx.dbManager().storageMetrics().toMap());
                } catch (Exception e) {
                    log.debug("读取项目 '{}' 存储指标失败: {}", entry.getKey(), e.getMessage());
                }
                try {
                    stat.put("maintenance", ctx.indexer().maintenanceSnapshot());
                } catch (Exception e) {
                    log.debug("读取项目 '{}' 维护状态失败: {}", entry.getKey(), e.getMessage());
                }
                String state = String.valueOf(stat.get("state"));
                boolean indexing = Boolean.TRUE.equals(stat.get("indexing"));
                if (indexing) indexingCount++;
                if ("fresh".equals(state) && !indexing) readyCount++;
                else if ("empty".equals(state)) emptyCount++;
                else staleCount++;
                projectStats.add(stat);
            } catch (Exception e) {
                Map<String, Object> stat = new LinkedHashMap<>();
                stat.put("name", entry.getKey());
                stat.put("error", e.getMessage());
                stat.put("state", "unknown");
                projectStats.add(stat);
                staleCount++;
            }
        }
        health.put("project_stats", projectStats);
        health.put("ready_projects", readyCount);
        health.put("empty_projects", emptyCount);
        health.put("stale_projects", staleCount);
        health.put("indexing_projects", indexingCount);
        return health;
    }

    // ==================== 本地索引控制面（供 IDE 插件/控制台调用） ====================

    /**
     * 启动本地控制面 HTTP 服务（只监听 127.0.0.1 随机端口），并写出 {@code <dataDir>/control.json}。
     * 控制面的所有请求都委托给本实例的 callIndexStatus / beginReindex，与 MCP 工具共享项目解析、
     * 任务表和索引器，不启动第二个索引进程。启动失败仅记录告警，不影响 MCP 功能。
     */
    synchronized void startControlServer() {
        if (!running || controlServer != null) {
            return;
        }
        Path dir = config.getDataDir();
        if (dir == null) {
            log.warn("未配置 dataDir，跳过本地索引控制面启动");
            return;
        }
        try {
            IndexControlServer server = new IndexControlServer(new IndexControlApi() {
                @Override
                public String version() {
                    return com.sodlinken.jindexer.util.Version.getVersion();
                }

                @Override
                public Map<String, Object> overview() {
                    return controlOverview();
                }

                @Override
                public Map<String, Object> status(String project, String jobId) throws Exception {
                    return controlStatus(project, jobId);
                }

                @Override
                public Map<String, Object> reindex(String project) {
                    return controlReindex(project);
                }

                @Override
                public Map<String, Object> refresh(String project) {
                    return controlRefresh(project);
                }

                @Override
                public Map<String, Object> maintenance(String project, String action) {
                    return controlMaintenance(project, action);
                }
            }, dir);
            server.start();
            this.controlServer = server;
        } catch (Exception e) {
            log.warn("本地索引控制面启动失败（不影响 MCP 功能）: {}", e.toString());
        }
    }

    /** 本地索引控制面监听的端口；未启动时返回 -1。 */
    int controlPort() {
        IndexControlServer server = controlServer;
        return server == null ? -1 : server.port();
    }

    private static String normalizeProjectArg(String project) {
        return project == null || project.isBlank() ? null : project.trim();
    }

    private String requireProjectName(String project) {
        String name = normalizeProjectArg(project);
        if (name == null) {
            name = defaultProjectName;
        }
        if (!projects.containsKey(name)) {
            throw new IllegalArgumentException("项目不存在: " + name + "，可用项目: " + projects.keySet());
        }
        return name;
    }

    /**
     * 控制面：项目状态。project 省略时用默认项目；job_id 省略时返回该项目最新任务。
     * 与 MCP 工具 index_status 走同一个 callIndexStatus，保证字段语义一致。
     */
    Map<String, Object> controlStatus(String project, String jobId) throws Exception {
        String name = requireProjectName(project);
        JsonObject args = new JsonObject();
        args.addProperty("project", name);
        if (jobId != null && !jobId.isBlank()) {
            args.addProperty("job_id", jobId.trim());
        }
        return callIndexStatus(args);
    }

    /**
     * 控制面：触发重建索引。与 MCP 工具 reindex 走同一个 beginReindex，同一项目复用正在进行的任务。
     */
    Map<String, Object> controlReindex(String project) {
        String name = requireProjectName(project);
        ReindexJob job = beginReindex(name, null, "control");
        Map<String, Object> out = new LinkedHashMap<>(job.toMap());
        out.put("status", "accepted");
        out.put("job", job.toMap());
        out.put("message", "索引已在后台启动（由本地控制面触发，与 MCP 工具 reindex 共享同一任务表）。请轮询 GET /v1/status 或 MCP 工具 index_status，直到 job.status 变为 succeeded 或 failed。");
        out.put("poll_with", "index_status");
        return out;
    }

    /**
     * 控制面：策略感知刷新。由核心根据新鲜度评估结果自行决定行为，供插件/面板在
     * 后台或轮询时调用，不再由调用方直接触发强制全量重建：
     * <ul>
     *   <li>已有进行中的任务 / 索引器忙碌 → {@code already_running}，复用同一任务；</li>
     *   <li>{@code fresh} → 不创建任务；{@code config_error/error/unknown} → 需人工处理；</li>
     *   <li>{@code stale/empty} → 按与查询入口 {@code auto_refresh} 相同的策略选择增量或全量，
     *       受同一 single-flight 与冷却约束，任务 trigger 记为 {@code control_refresh}。</li>
     * </ul>
     */
    Map<String, Object> controlRefresh(String project) {
        String name = requireProjectName(project);
        ProjectContext ctx = resolveProjectContextByName(name);
        IndexHealthAssessor assessor = healthAssessors.get(name);
        boolean indexing = isProjectIndexing(name, ctx);
        Map<String, Object> health = assessor != null ? assessor.assess(indexing) : new LinkedHashMap<>();
        String state = health.get("state") == null ? "unknown" : String.valueOf(health.get("state"));
        String detection = health.get("detection") == null ? "" : String.valueOf(health.get("detection"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", name);
        out.put("trigger", "control_refresh");
        out.put("state", state);
        out.put("detection", detection);

        if (!config.isAutoRefresh()) {
            out.put("status", "disabled");
            out.put("decision", "auto_refresh_disabled");
            out.put("message", "auto_refresh=false，未执行自动刷新；如需强制重建请调用 reindex 或 POST /v1/reindex。");
            return out;
        }

        ReindexJob active = activeJobsByProject.get(name);
        if (active != null && active.isActive()) {
            out.put("status", "already_running");
            out.put("decision", "already_running");
            out.put("mode", active.mode());
            out.put("job_id", active.jobId());
            out.put("job", active.toMap());
            out.put("message", "索引任务正在进行，复用已有任务。");
            return out;
        }
        if (indexing) {
            out.put("status", "already_running");
            out.put("decision", "already_running");
            out.put("message", "索引器正在执行任务（文件监听或其他索引流程），本次不重复提交。");
            return out;
        }
        if ("unknown".equals(state) || "error".equals(state) || "config_error".equals(detection) || "error".equals(detection)) {
            out.put("status", "manual_attention_required");
            out.put("decision", "manual_attention_required");
            out.put("message", "索引健康度无法自动修复（配置错误或评估异常），请检查 index_status 后手动处理。");
            return out;
        }
        if (!"stale".equals(state) && !"empty".equals(state)) {
            out.put("status", "fresh");
            out.put("decision", "noop");
            out.put("message", "索引已是最新，无需刷新。");
            return out;
        }

        long now = autoRefreshClock.getAsLong();
        Long last = autoRefreshLastAttemptAt.get(name);
        if (last != null && now - last < autoRefreshCooldownMs) {
            out.put("status", "cooldown");
            out.put("decision", "cooldown");
            out.put("retry_after_ms", Math.max(0L, autoRefreshCooldownMs - (now - last)));
            out.put("message", "自动刷新冷却中，稍后重试。");
            return out;
        }

        String mode;
        List<Path> changedPaths = List.of();
        if ("stale".equals(state) && INCREMENTAL_REFRESH_DETECTIONS.contains(detection)) {
            changedPaths = changedPathsOf(ctx, health);
            mode = changedPaths.isEmpty() ? "full" : "incremental";
        } else {
            mode = "full";
        }
        autoRefreshLastAttemptAt.put(name, now);
        ReindexJob job = submitReindexJob(name, null, "control_refresh", mode, changedPaths);
        out.put("status", "accepted");
        out.put("decision", "incremental".equals(mode) ? "incremental_refresh" : "full_rebuild");
        out.put("mode", mode);
        out.put("changed_files", changedPaths.size());
        out.put("job_id", job.jobId());
        out.put("job", job.toMap());
        out.put("message", "incremental".equals(mode)
            ? "已提交增量刷新任务，索引已在后台更新。"
            : "已提交全量重建任务，索引已在后台更新。");
        log.info("项目 '{}' 命中 control_refresh：state={} detection={} mode={} job_id={}",
            name, state, detection, mode, job.jobId());
        return out;
    }

    /**
     * 控制面：执行一次手动维护（当前仅 checkpoint_truncate）并返回回执。
     * 与自动重建收尾共用项目维护锁；锁被占用时 {@code Indexer.runMaintenance} 抛出
     * {@link com.sodlinken.jindexer.indexer.ProjectBusyException}，HTTP 层转为 409 project_busy。
     */
    Map<String, Object> controlMaintenance(String project, String action) {
        String name = requireProjectName(project);
        String normalizedAction = action == null || action.isBlank() ? "" : action.trim();
        if (normalizedAction.isEmpty()) {
            throw new IllegalArgumentException("action 不能为空（当前仅支持 checkpoint_truncate）");
        }
        ProjectContext ctx = resolveProjectContextByName(name);
        Map<String, Object> receipt = ctx.indexer().runMaintenance(normalizedAction);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project", name);
        out.putAll(receipt);
        return out;
    }

    private ProjectContext resolveProjectContextByName(String name) {
        ProjectContext ctx = projects.get(name);
        if (ctx == null) {
            throw new IllegalArgumentException("项目不存在: " + name + "，可用项目: " + projects.keySet());
        }
        return ctx;
    }

    /**
     * 控制面：进程级总览。默认项目 + 每个项目的 index_status 结果（含健康度、最新任务）。
     * <p>#43 补丁：逐个项目在总预算内独立有界读取；某个项目读库/评估被写锁或慢 git 拖住时，
     * 只把该项目降级为内存快照（state=stale / fresh=false / negative_claim_safe=false），
     * 其它项目仍实时读取，整个请求在控制面硬超时前返回 200。</p>
     */
    Map<String, Object> controlOverview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", IndexControlServer.SERVICE);
        out.put("version", com.sodlinken.jindexer.util.Version.getVersion());
        out.put("pid", ProcessHandle.current().pid());
        out.put("default_project", defaultProjectName);
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> degradedReasons = new LinkedHashSet<>();
        List<String> names = new ArrayList<>(projects.keySet());
        boolean budgeted = overviewBudgetMs > 0;
        long deadlineNanos = budgeted ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(overviewBudgetMs) : 0L;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            ProjectContext ctx = projects.get(name);
            Map<String, Object> item = new LinkedHashMap<>();
            if (isProjectIndexing(name, ctx)) {
                // #43：项目正在写入索引时，overview 只读内存态（最近一次成功快照 + 活动 job），不访问 SQLite。
                // 否则多个写线程/读线程共用单连接 accessLock，读请求会无界排队，插件 GET /v1/overview 超时。
                item.putAll(degradedOverviewItem(name, ctx, "indexing"));
                degradedReasons.add("indexing");
                list.add(item);
                continue;
            }
            int remainingProjects = names.size() - i;
            long sliceNanos = budgeted ? remainingSliceNanos(deadlineNanos, remainingProjects) : -1L;
            Future<Map<String, Object>> future = null;
            if (sliceNanos != 0L) {
                try {
                    future = executor.submit(() -> {
                        JsonObject args = new JsonObject();
                        args.addProperty("project", name);
                        return callIndexStatus(args);
                    });
                } catch (RejectedExecutionException e) {
                    log.debug("总览提交项目 '{}' 读取任务被拒绝: {}", name, e.getMessage());
                }
            }
            Map<String, Object> full = null;
            boolean timedOut = future == null;
            String errorMessage = null;
            if (future != null) {
                try {
                    full = budgeted ? future.get(sliceNanos, TimeUnit.NANOSECONDS) : future.get();
                } catch (TimeoutException e) {
                    // 不 cancel(true)：中断既不能打断 ReentrantLock.lock()，也不能可靠取消执行中的 JDBC 读；
                    // 放弃本次结果即可。工作线程在锁释放后自行结束，且结果不会再写入 lastOverviewSnapshots。
                    timedOut = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    timedOut = true;
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause() == null ? e : e.getCause();
                    errorMessage = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
                }
            }
            if (timedOut) {
                // 项目可能在读取期间才进入索引：此时按 indexing 标注（与 /v1/status 的 detection 语义对齐）；
                // 否则是实时读取慢于预算（写锁由其它进程持有、健康度评估慢等），按 overview_timeout 标注。
                String reason = isProjectIndexing(name, ctx) ? "indexing" : "overview_timeout";
                item.putAll(degradedOverviewItem(name, ctx, reason));
                degradedReasons.add(reason);
                list.add(item);
                continue;
            }
            if (errorMessage != null) {
                // 读取异常：只返回错误项，不用不完整结果覆盖最近一次成功快照（旧行为会把快照清空）。
                item.put("project", name);
                item.put("error", errorMessage);
                item.put("name", name);
                putProjectRoot(item, name, ctx);
                list.add(item);
                continue;
            }
            if (full != null) {
                item.putAll(full);
            }
            item.put("name", name);
            putProjectRoot(item, name, ctx);
            lastOverviewSnapshots.put(name, new LinkedHashMap<>(item));
            list.add(item);
        }
        boolean anyDegraded = !degradedReasons.isEmpty();
        out.put("degraded", anyDegraded);
        if (anyDegraded) {
            out.put("degraded_reason", degradedReasons.size() == 1 ? degradedReasons.iterator().next() : "mixed");
            out.put("degraded_reasons", new ArrayList<>(degradedReasons));
            List<String> parts = new ArrayList<>();
            if (degradedReasons.contains("indexing")) {
                parts.add("索引写入进行中：/v1/overview 对写入中的项目返回内存降级快照（不读取 SQLite），不会等待写锁；");
            }
            if (degradedReasons.contains("overview_timeout")) {
                parts.add("部分项目的实时读取超过总览时间预算，已隔离并降级为内存快照（不等待读锁，也不影响其它项目）；");
            }
            parts.add("请轮询到 degraded=false 且项目 state=fresh 后再判定索引状态。");
            out.put("degraded_message", String.join("", parts));
        }
        out.put("projects", list);
        out.put("total", list.size());
        return out;
    }

    /**
     * 总览内部预算：默认取控制面只读硬超时减去安全余量，保证在 HTTP 层 3s 超时返回 503 之前先按项目降级返回 200。
     * 可用 {@code -Djcodeindex.control.overviewBudgetMs=...} 显式覆盖；硬超时不可用（<=0）时不设内部预算。
     */
    private static long resolveOverviewBudgetMs() {
        long explicit = Long.getLong("jcodeindex.control.overviewBudgetMs", -1L);
        if (explicit > 0L) {
            return explicit;
        }
        long readTimeoutMs = Long.getLong("jcodeindex.control.readTimeoutMs", IndexControlServer.DEFAULT_READ_TIMEOUT_MS);
        if (readTimeoutMs <= 0L) {
            return 0L;
        }
        long margin = Math.max(1L, Math.min(OVERVIEW_TIMEOUT_MARGIN_MS, readTimeoutMs / 4));
        return Math.max(1L, readTimeoutMs - margin);
    }

    /** 把剩余总预算公平分给尚未读取的项目；预算已耗尽返回 0（该项目直接降级）。 */
    private static long remainingSliceNanos(long deadlineNanos, int remainingProjects) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L || remainingProjects <= 0) {
            return 0L;
        }
        return Math.max(1L, remaining / remainingProjects);
    }

    /**
     * 降级项目项：优先复用最近一次成功快照，但绝不沿用 fresh / negative_claim_safe；
     * 语义与 controlStatus/index_status 对齐：state=stale、fresh=false、degraded=true、detection=原因。
     */
    private Map<String, Object> degradedOverviewItem(String name, ProjectContext ctx, String reason) {
        Map<String, Object> item = new LinkedHashMap<>();
        Map<String, Object> snapshot = lastOverviewSnapshots.get(name);
        if (snapshot != null) {
            item.putAll(snapshot);
        }
        item.remove("job");
        item.remove("job_id");
        item.remove("refresh_status");
        item.remove("refresh_error");
        item.put("project", name);
        item.put("name", name);
        putProjectRoot(item, name, ctx);
        boolean indexing = isProjectIndexing(name, ctx);
        item.put("indexing", indexing);
        item.put("refreshing", indexing);
        item.put("state", "stale");
        item.put("fresh", false);
        item.put("detection", reason);
        item.put("degraded", true);
        item.put("degraded_reason", reason);
        // 降级快照可能源自上一次 fresh 快照，但当前实时状态未知（或正在写入），不能作为负向证据。
        item.put("negative_claim_safe", false);
        ReindexJob active = activeJobsByProject.get(name);
        if (active != null) {
            item.put("job", active.toMap());
        }
        return item;
    }

    private void putProjectRoot(Map<String, Object> item, String name, ProjectContext ctx) {
        try {
            if (ctx.config() != null && ctx.config().getProjectRoot() != null) {
                item.put("root", ctx.config().getProjectRoot().toString());
            }
        } catch (Exception e) {
            log.debug("读取项目 '{}' 根路径失败: {}", name, e.getMessage());
        }
    }

    private Map<String, Object> callSearchAllProjects(JsonObject args) throws Exception {
        List<Map<String, Object>> projectResults = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        long totalHits = 0;
        long returnedHits = 0;
        // 与工具 schema 保持一致：search_all_projects 每个项目每个列表的 limit 默认 10（search_code 默认 20）
        JsonObject effectiveArgs = args.deepCopy();
        if (!effectiveArgs.has("limit") || effectiveArgs.get("limit").isJsonNull()) {
            effectiveArgs.addProperty("limit", 10);
        }

        for (var entry : projects.entrySet()) {
            String projectName = entry.getKey();
            ProjectContext ctx = entry.getValue();
            try {
                Map<String, Object> result = buildSearchResult(projectName, ctx, effectiveArgs);
                IndexHealthAssessor assessor = healthAssessors.get(projectName);
                if (assessor != null) {
                    boolean indexing = isProjectIndexing(projectName, ctx);
                    Map<String, Object> health = assessor.assess(indexing);
                    if (assessor.needsNotice(health)) {
                        result.put("index_notice", buildIndexNotice(health, indexing));
                    }
                }
                totalHits += ((Number) result.get("total")).longValue();
                returnedHits += ((Number) result.get("returned")).longValue();
                projectResults.add(result);
            } catch (Exception e) {
                String message = e.getMessage() != null ? e.getMessage() : e.toString();
                Map<String, Object> errorResult = new LinkedHashMap<>();
                errorResult.put("project", projectName);
                errorResult.put("error", message);
                projectResults.add(errorResult);
                errors.add(projectName + ": " + message);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("results", projectResults);
        out.put("total", totalHits);
        out.put("returned", returnedHits);
        out.put("projects_total", projects.size());
        out.put("projects_searched", projects.size() - errors.size());
        out.put("errors", errors);
        return out;
    }

    private String resolveProjectName(JsonObject args) {
        String explicit = null;
        if (args.has("project") && !args.get("project").isJsonNull()) {
            JsonElement raw = args.get("project");
            if (!raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("project 必须是项目名字符串；可用项目: " + projects.keySet());
            }
            explicit = raw.getAsString().trim();
        }
        if (explicit == null || explicit.isEmpty()) {
            // #13：多项目/多模块模式绝不再静默落到配置里的第一个项目；必须由调用方给出当前工作区对应的项目。
            if (projects.size() > 1) {
                throw new IllegalArgumentException("PROJECT_REQUIRED: 多项目模式必须显式传 project（缺失、null 或空白均不接受）；可用项目: "
                    + String.join(", ", projects.keySet()));
            }
            if (defaultProjectName == null || !projects.containsKey(defaultProjectName)) {
                throw new IllegalArgumentException("PROJECT_REQUIRED: 没有可用项目: " + projects.keySet());
            }
            return defaultProjectName;
        }
        if (projects.containsKey(explicit)) return explicit;
        // 模型常直接传 IDE 工作区路径或目录名；显式配置别名优先，其次做严格的根目录匹配，最后只在唯一时按目录名解析。
        // 任何歧义都拒绝，绝不退回第一个项目，也不做模糊子串匹配。
        List<String> matchedByRoot = new ArrayList<>();
        Path requestedPath = null;
        Path requestedReal = null;
        try {
            requestedPath = Path.of(explicit).toAbsolutePath().normalize();
            if (Files.exists(requestedPath)) requestedReal = requestedPath.toRealPath();
        } catch (java.nio.file.InvalidPathException ignored) {
        } catch (Exception ignored) {
        }
        if (requestedPath != null) {
            for (Map.Entry<String, ProjectContext> entry : projects.entrySet()) {
                try {
                    Path root = entry.getValue().config().getProjectRoot().toAbsolutePath().normalize();
                    Path canonicalRoot = root;
                    try {
                        if (Files.exists(root)) canonicalRoot = root.toRealPath();
                    } catch (Exception ignored) {
                    }
                    if (root.equals(requestedPath) || (requestedReal != null && canonicalRoot.equals(requestedReal))) {
                        matchedByRoot.add(entry.getKey());
                    }
                } catch (Exception ignored) {
                }
            }
        }
        if (matchedByRoot.size() == 1) return matchedByRoot.get(0);
        if (matchedByRoot.size() > 1) {
            throw new IllegalArgumentException("项目路径匹配到多个配置别名: " + explicit + " -> " + matchedByRoot
                + "；请显式传配置中的 project 名称: " + projects.keySet());
        }
        boolean looksLikePath = explicit.contains("/") || explicit.contains("\\");
        if (looksLikePath) {
            // 相对路径只按已配置根目录的唯一后缀解析（如 demo/service 或 service-module），不做模糊子串匹配。
            String requestedSuffix = explicit.replace('\\', '/').trim();
            while (requestedSuffix.startsWith("./")) requestedSuffix = requestedSuffix.substring(2);
            while (requestedSuffix.endsWith("/")) requestedSuffix = requestedSuffix.substring(0, requestedSuffix.length() - 1);
            String suffixLower = requestedSuffix.toLowerCase(Locale.ROOT);
            if (!suffixLower.isEmpty() && !suffixLower.startsWith("/") && !suffixLower.startsWith("../")
                && !suffixLower.contains("/../") && !suffixLower.matches("^[a-z]:.*")) {
                List<String> matchedBySuffix = new ArrayList<>();
                for (Map.Entry<String, ProjectContext> entry : projects.entrySet()) {
                    try {
                        Path root = entry.getValue().config().getProjectRoot().toAbsolutePath().normalize();
                        String rootLower = root.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
                        if (rootLower.endsWith("/" + suffixLower)) matchedBySuffix.add(entry.getKey());
                    } catch (Exception ignored) {
                    }
                }
                if (matchedBySuffix.size() == 1) return matchedBySuffix.get(0);
                if (matchedBySuffix.size() > 1) {
                    throw new IllegalArgumentException("项目路径后缀不唯一: " + explicit + " 同时匹配 " + matchedBySuffix
                        + "；请显式传配置中的 project 名称或绝对路径: " + projects.keySet());
                }
            }
        }
        if (!looksLikePath) {
            List<String> matchedByDir = new ArrayList<>();
            for (Map.Entry<String, ProjectContext> entry : projects.entrySet()) {
                try {
                    Path fileName = entry.getValue().config().getProjectRoot().toAbsolutePath().normalize().getFileName();
                    if (fileName != null && fileName.toString().equalsIgnoreCase(explicit)) matchedByDir.add(entry.getKey());
                } catch (Exception ignored) {
                }
            }
            if (matchedByDir.size() == 1) return matchedByDir.get(0);
            if (matchedByDir.size() > 1) {
                throw new IllegalArgumentException("项目目录名不唯一: " + explicit + " 同时匹配 " + matchedByDir
                    + "；请改用配置中的 project 名称或绝对路径: " + projects.keySet());
            }
        }
        throw new IllegalArgumentException("项目不存在: " + explicit + "，可用项目: " + projects.keySet()
            + "；project 也可传已配置项目根目录的绝对路径、唯一相对路径后缀或唯一目录名");
    }

    // ==================== Response Helpers ====================

    private void sendResult(JsonElement id, Object result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", id);
        response.add("result", gson.toJsonTree(result));
        send(response);
    }

    private void sendToolResult(JsonElement id, Object result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", id);

        JsonObject toolResult = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject textContent = new JsonObject();
        textContent.addProperty("type", "text");
        textContent.addProperty("text", gson.toJson(result));
        content.add(textContent);
        toolResult.add("content", content);

        response.add("result", toolResult);
        send(response);
    }

    private void sendError(JsonElement id, int code, String message) {
        sendError(id, code, message, null);
    }

    private void sendError(JsonElement id, int code, String message, Map<String, Object> data) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", id);

        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        if (data != null && !data.isEmpty()) {
            error.add("data", gson.toJsonTree(data));
        }
        response.add("error", error);

        send(response);
    }

    /**
     * #46：把参数校验类异常（IllegalArgumentException / 缺失必填参数）映射为 JSON-RPC -32602 Invalid params。
     * PROJECT_REQUIRED 额外带结构化 data：{"code":"PROJECT_REQUIRED","available_projects":[...],"hint":"..."}，
     * 让客户端与指标能把调用方参数错误和真正的服务端故障（-32603）区分开；message 保留 PROJECT_REQUIRED 原文便于旧客户端识别。
     */
    private void sendInvalidParamsError(JsonElement id, IllegalArgumentException e) {
        String raw = e.getMessage() == null || e.getMessage().isBlank() ? "参数无效" : e.getMessage();
        Map<String, Object> data = new LinkedHashMap<>();
        if (raw.startsWith("PROJECT_REQUIRED")) {
            data.put("code", "PROJECT_REQUIRED");
            data.put("available_projects", new ArrayList<>(projects.keySet()));
            data.put("hint", "请传 project（多项目模式下必填），可选值见 available_projects");
        } else {
            data.put("code", "INVALID_PARAMS");
        }
        sendError(id, -32602, "Invalid params: " + raw, data);
    }

    private void sendNotification(String method, Object params) {
        JsonObject notification = new JsonObject();
        notification.addProperty("jsonrpc", "2.0");
        notification.addProperty("method", method);
        notification.add("params", gson.toJsonTree(params));
        send(notification);
    }

    private void sendProgressNotification(String progressToken, String projectName, String phase, int current, int total) {
        // 客户端未在 _meta.progressToken 提供令牌时不发送进度通知（MCP 规范要求 progressToken 由请求方给出）
        if (progressToken == null) return;
        try {
            sendNotification("notifications/progress", Map.of(
                "progressToken", progressToken,
                "progress", current,
                "total", total,
                "phase", phase,
                "project", projectName
            ));
        } catch (Exception e) {
            log.debug("发送进度通知失败", e);
        }
    }

    private synchronized void send(JsonObject json) {
        try {
            String message = gson.toJson(json);
            writer.write(message);
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            log.error("发送响应失败", e);
        }
    }

    // ==================== Core Tool Profile (3.0.0): 6 task facades ====================

    private static final List<String> CORE_FACADE_TOOLS = List.of(
        "jcode_impact", "jcode_routes", "jcode_beans", "jcode_config", "jcode_audit", "jcode_index");
    private static final Set<String> CORE_QUERY_EXCLUDED = Set.of(
        "cursor", "offset", "limit", "page_size", "verbose", "detail", "fields", "max_result_bytes", "summary_only");

    private static void fpPut(Map<String, Object> props, String name, String type, String desc, Object... def) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        if (def.length > 0) m.put("default", def[0]);
        props.put(name, m);
    }

    private static void facilityCommonParams(Map<String, Object> props, boolean multiProject, Map<String, Object> projectParam) {
        fpPut(props, "limit", "integer", "每页条数（默认 5，上限 200；先用 summary_only 看数量再决定）", 5);
        fpPut(props, "summary_only", "boolean", "true 时只返回 answer/counts/verify/next/index/truncated/expanded/detail_omitted（不返回 evidence/report/明细列表）；counts.returned=0、has_more/total 说明可展开总量，用 next.cursor 去掉 summary_only 后展开", false);
        fpPut(props, "cursor", "string", "不透明分页游标：把上一次返回的 next.cursor 原样传入，不要修改或自行构造；同一查询下可从 summary_only/brief 切到展开/verbose 继续，改筛选条件会报明确错误");
        fpPut(props, "verbose", "boolean", "true 时附带底层完整整形结果（等价 detail=full）；默认 brief 只返回 answer/evidence/verify/next/index/report 等信封字段", false);
        fpPut(props, "detail", "string", "brief（默认）或 full（完整底层结果）", "brief");
        fpPut(props, "max_result_bytes", "integer", "单次响应 UTF-8 字节预算（1024..524288），默认取服务端 max_result_bytes 配置");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("type", "array");
        fields.put("description", "底层条目字段投影白名单（字符串数组），未知字段会报 invalid_fields");
        props.put("fields", fields);
        if (multiProject) props.put("project", projectParam);
    }

    private JsonArray buildCoreFacadeTools(boolean multiProject, Map<String, Object> projectParam) {
        JsonArray out = new JsonArray();

        Map<String, Object> impact = new LinkedHashMap<>();
        fpPut(impact, "mode", "string", "references（默认，引用）| implementations（实现类）| overrides（重写）| tests（最小测试选择：只认 name/files[]/base/head；按调用图为每个变更符号给出强关联测试 tests[]（direct/transitive、confidence、逐跳 edges）、弱候选 weak_candidates[]、逐符号状态 changes[] 与建议命令 suggested_commands（仅建议，不执行）；无关联测试时明确声明，不能据此跳过测试；@Nested 测试的 test_class 用可运行的 Outer$Inner 全限定名，@BeforeEach 等生命周期方法变更覆盖同类/嵌套/子类的 @Test 方法）| precheck（改动前一次返回 references+implementations+related_tests 摘要、风险、验证命令与下钻建议；其中 related_tests 仅是类名弱映射）| changes（按 git 变更范围自动聚焦变更符号并逐个做 precheck 摘要）| paths（传递影响：多跳调用链，每跳带 kind/confidence/file:line，direction=callers|callees|both，depth 默认 3 上限 5）", "references");
        fpPut(impact, "name", "string", "符号名（按 mode 自动映射；tests 模式：改动的方法/类名或限定名；precheck 需要要改动的符号/接口/类名）");
        fpPut(impact, "direction", "string", "paths 模式：callers（默认，谁调用它）| callees（它调用了谁）| both（两个方向分别展开）；tests 模式不使用（固定沿调用者方向）", "callers");
        fpPut(impact, "depth", "integer", "paths / tests 模式：多跳深度 0–5（默认 3，超过 5 截到 5）", 3);
        fpPut(impact, "base", "string", "changes / tests 模式：比较基准 commit/ref，默认 HEAD；tests 模式包含工作区已跟踪改动与未跟踪的新源文件（传了 head 时只比较两个提交）");
        fpPut(impact, "head", "string", "tests 模式：可选，与 base 比较的提交 ref；省略时比较 base 与当前工作区");
        fpPut(impact, "files", "array", "tests 模式：明确改动的文件路径列表（相对项目根，或以 / 分隔的项目内路径）；与 name / git diff 取并集，按整文件变更处理");
        fpPut(impact, "symbol_name", "string", "references 模式：符号名或限定名（支持 * 通配）");
        fpPut(impact, "symbol_id", "integer", "references 模式：符号 ID（精确）");
        fpPut(impact, "interface_name", "string", "implementations 模式：接口名");
        fpPut(impact, "method_name", "string", "overrides 模式：方法名");
        fpPut(impact, "class_name", "string", "overrides 模式：类名（tests 模式不接受 class_name，请用 name）");
        fpPut(impact, "max_changes", "integer", "tests 模式：最多分析的变更符号数（默认 20，上限 50；这是分析截止范围而非仅显示上限：超出时只分析按文件/行号排序的前 max_changes 个，其余不进入测试选择，标 changes_truncated，counts.changes_analyzed 为实际分析数）", 20);
        facilityCommonParams(impact, multiProject, projectParam);
        fpPut(impact, "limit", "integer", "每页条数（默认 5，上限 200）；changes 模式为最多聚焦的变更符号数（默认 6，上限 20）；tests 模式分页为每页 tests[] 条数；先用 summary_only 看数量再决定是否下钻", 5);
        out.add(createTool("jcode_impact",
            "【影响分析】改签名/改字段前先查：谁引用了它（references）、有哪些实现类（implementations）、被子类重写（overrides）、改动会影响哪些测试（tests：按 name 改动符号 / files[] 明确改动文件 / base(+head) git diff 行级变更；返回按调用图置信度分层的 tests[]（direct/transitive，含 file:line 与逐跳 edges 的 covers）、weak_candidates[] 弱候选（name_only 路径与 name_pattern 类名映射，不计入 tests[]）、changes[] 逐符号状态与 suggested_commands 建议测试命令（仅建议不执行）；没有强关联测试时明确声明“未发现与这些改动关联的测试，不能据此跳过测试”）、传递影响与调用链（paths：direction=callers|callees|both，depth 默认 3 上限 5，每跳带 kind/confidence/file:line，另返回 entry_points/cycles/unresolved/risks）；或 mode=precheck 一次拿三类摘要、risks、verify 与 next_steps（先看数量再决定是否下钻）。默认 brief（每页 5 条）：answer+evidence+verify+next.cursor；只要数量时传 summary_only=true；分页时把 next.cursor 原样传入。",
            impact));

        Map<String, Object> routes = new LinkedHashMap<>();
        fpPut(routes, "query", "string", "路由路径/控制器/方法关键字（子串匹配）");
        fpPut(routes, "path", "string", "要定位的路由路径（query 未提供时作为关键字）");
        fpPut(routes, "http_method", "string", "HTTP 方法过滤：GET/POST/PUT/DELETE...");
        facilityCommonParams(routes, multiProject, projectParam);
        out.add(createTool("jcode_routes",
            "【Spring 路由】列出或定位 HTTP 路由（find_api_routes 的 answer-first 封装）：返回匹配的路由路径、HTTP 方法、控制器与文件行号。默认每页 5 条；只要数量时传 summary_only=true。",
            routes));

        Map<String, Object> beans = new LinkedHashMap<>();
        fpPut(beans, "mode", "string", "dependencies（默认，Bean 依赖）| dependents（被谁依赖）| conditional（条件装配评估）| by_annotation（按注解找 Bean/符号）", "dependencies");
        fpPut(beans, "name", "string", "Bean/类/注解名（按 mode 映射）");
        fpPut(beans, "bean_name", "string", "dependencies / dependents 模式：Bean 名称");
        fpPut(beans, "annotation_name", "string", "by_annotation 模式：注解简单名或全限定名");
        fpPut(beans, "filter", "string", "conditional 模式：按 Bean 名称过滤");
        fpPut(beans, "config_overrides", "string", "conditional 模式：假设配置覆盖，如 security.jwt.enabled=false");
        fpPut(beans, "include_unknown", "boolean", "conditional 模式：是否展开无法求值的条件 Bean（默认折叠）", false);
        facilityCommonParams(beans, multiProject, projectParam);
        out.add(createTool("jcode_beans",
            "【Bean / 条件装配】查 Bean 依赖与反向依赖、按条件注解评估哪些 Bean 会缺席（可给 config_overrides 假设配置）、按注解找 Bean/符号。",
            beans));

        Map<String, Object> cfg = new LinkedHashMap<>();
        fpPut(cfg, "mode", "string", "trace（默认，按配置键追踪 YAML→@ConfigurationProperties→读取点）| bindings（按前缀列绑定）| audit（全量配置审计：未绑定键 + 已绑定但未读字段）| chain（配置到行为链路：配置项→绑定→静态读取点→调用图→注解行为入口，含 gaps 与条件装配关系）", "trace");
        fpPut(cfg, "key", "string", "trace/bindings/chain 模式：配置键或前缀（映射到 config_key/config_prefix）");
        fpPut(cfg, "config_key", "string", "trace/chain 模式：完整配置键（如 security.jwt.enabled）");
        fpPut(cfg, "config_prefix", "string", "bindings 模式：绑定前缀");
        fpPut(cfg, "direction", "string", "chain 模式：callers（默认，读取点→调用方→行为入口）| callees（读取点调用了什么）| both", "callers");
        fpPut(cfg, "depth", "integer", "chain 模式：调用图展开深度 0–5（默认 3，超过 5 截到 5）", 3);
        fpPut(cfg, "summary_only", "boolean", "chain 模式：只返回 answer/counts/verify 等摘要，不展开 chains 明细", false);
        facilityCommonParams(cfg, multiProject, projectParam);
        out.add(createTool("jcode_config",
            "【配置追踪与审计】按配置键追 YAML 值→绑定字段→代码读取点；或按前缀列绑定；或做配置树审计（YAML 存在但无人消费的键、已绑定但 getter/字段没有生产读取的字段）。",
            cfg));

        Map<String, Object> audit = new LinkedHashMap<>();
        fpPut(audit, "mode", "string", "dead_code（默认，零引用候选+uncertain+框架/反射使用+读写不对称摘要）| half_wired（读写不对称半接线组件 + 配置绑定未读字段计数）| all", "dead_code");
        fpPut(audit, "include_uncertain", "boolean", "dead_code/all：是否展开 uncertain 符号（默认 false，仅计数）", false);
        fpPut(audit, "include_fields", "boolean", "dead_code/all：是否包含字段级候选", false);
        fpPut(audit, "min_confidence", "string", "dead_code/all：最低置信度过滤（low 默认；medium/high 用于先看高信号项）。同时作用于 dead_code 与展开的 uncertain", "low");
        fpPut(audit, "reason", "string", "dead_code/all：按稳定原因码精确过滤（如 used_only_by_tests、public_api_no_internal_usage、ambiguous_usage）；可先看 summary 的原因分布");
        fpPut(audit, "export", "boolean", "dead_code/all：是否把完整未截断候选清单导出到 .jindexer/exports/dead-code-<ts>.json", false);
        facilityCommonParams(audit, multiProject, projectParam);
        out.add(createTool("jcode_audit",
            "【死代码与半接线体检】一次拿到零引用候选、证据不足（uncertain）、框架/反射使用归类、读写不对称（读取侧有调用而写入侧为 0）的摘要；每个候选附稳定 reason_code、reason_label、review_priority 与 review_bucket（likely_safe_to_delete/needs_review/probably_still_used），summary 给出原因分布；可按 min_confidence 与 reason 过滤。half_wired 聚焦半接线组件。大结果用 next.cursor 分页。",
            audit));

        Map<String, Object> idx = new LinkedHashMap<>();
        fpPut(idx, "mode", "string", "status（默认，索引状态）| reindex（异步触发重建并返回 job_id）", "status");
        fpPut(idx, "job_id", "string", "status 模式：指定查看的后台重建任务 ID");
        fpPut(idx, "include_fields", "boolean", "reindex：是否同时索引字段（默认 false）", false);
        fpPut(idx, "verbose", "boolean", "true 时返回底层完整结果", false);
        fpPut(idx, "detail", "string", "brief（默认）或 full", "brief");
        if (multiProject) idx.put("project", projectParam);
        out.add(createTool("jcode_index",
            "【索引状态/重建】status 查看索引就绪度、当前 HEAD 与工作区脏摘要；reindex 异步触发重建并返回 job_id（不阻塞）。主要给 UI/自动化，模型通常无需调用。",
            idx));
        return out;
    }

    private void handleCoreFacadeCall(JsonElement id, String toolName, JsonObject args, String progressToken) throws Exception {
        if ("jcode_index".equals(toolName)) {
            sendFacadeToolResult(id, handleCoreIndexFacade(args, progressToken));
            return;
        }
        // 多项目下在进入任何业务查询/刷新逻辑前先校验项目，缺失 project 时不产生任何索引结论。
        resolveProject(args);
        // 工具调用入口：core 档业务 facade 同样触发自动刷新；增量刷新（#45：任意规模，含 single-flight 复用
        // 已在跑的增量任务）在预算内有限等待，全量/空索引仍立即返回旧索引并标记 refreshing。
        AutoRefreshOutcome refreshOutcome = autoRefreshOutcomeOnEntry(toolName, args);
        boolean waitedTerminal = false;
        if (refreshOutcome.job() != null && refreshOutcome.waitableIncremental() && coreIncrementalWaitMs > 0L) {
            long waitStart = System.nanoTime();
            try {
                waitedTerminal = refreshOutcome.job().awaitCompletion(coreIncrementalWaitMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            long waitedMs = Math.max(0L, (System.nanoTime() - waitStart) / 1_000_000L);
            refreshOutcome = refreshOutcome.withWaitedMs(waitedMs);
            if (waitedTerminal) {
                IndexHealthAssessor waitedAssessor = healthAssessors.get(refreshOutcome.job().project());
                if (waitedAssessor != null) waitedAssessor.invalidate();
            }
        }
        // 只有任务此刻仍在运行才标 refreshing。等待成功、等待期间已失败或超时后恰好终结，都不谎称 refreshing；
        // 真实状态由索引健康度/notice 与 attachRefreshInfo 的 refresh_status 表达。
        boolean pendingAutoRefresh = refreshOutcome.triggered() && refreshOutcome.job().isActive();
        boolean verbose = (args.has("verbose") && !args.get("verbose").isJsonNull() && args.get("verbose").getAsBoolean())
            || (args.has("detail") && !args.get("detail").isJsonNull() && "full".equalsIgnoreCase(args.get("detail").getAsString()));
        boolean summaryOnly = args.has("summary_only") && !args.get("summary_only").isJsonNull() && args.get("summary_only").getAsBoolean();
        String queryHash = facadeQueryHash(toolName, args);
        int offset = 0;
        if (args.has("cursor") && !args.get("cursor").isJsonNull() && !args.get("cursor").getAsString().isBlank()) {
            JsonObject c = decodeFacadeCursor(args.get("cursor").getAsString());
            if (!toolName.equals(c.get("t").getAsString()) || !queryHash.equals(c.get("q").getAsString())) {
                throw new IllegalArgumentException("cursor 与当前工具或查询条件不匹配，请去掉 cursor 重新查询");
            }
            offset = c.get("o").getAsInt();
        }
        int pageSize = args.has("limit") && !args.get("limit").isJsonNull() ? args.get("limit").getAsInt() : 5;
        if (pageSize < 1) pageSize = 1;

        JsonObject base = args.deepCopy();
        for (String k : CORE_QUERY_EXCLUDED) base.remove(k);
        base.remove("verbose");
        String mode = args.has("mode") && !args.get("mode").isJsonNull() ? args.get("mode").getAsString().trim().toLowerCase(Locale.ROOT) : "";
        String nameArg = args.has("name") && !args.get("name").isJsonNull() ? args.get("name").getAsString() : null;
        String keyArg = args.has("key") && !args.get("key").isJsonNull() ? args.get("key").getAsString() : null;
        if ("jcode_impact".equals(toolName) && "precheck".equals(mode)) {
            sendFacadeToolResult(id, buildImpactPrecheck(args, refreshOutcome, pendingAutoRefresh, summaryOnly, verbose));
            return;
        }
        if ("jcode_impact".equals(toolName) && "changes".equals(mode)) {
            sendFacadeToolResult(id, buildChangesImpact(args, refreshOutcome, pendingAutoRefresh, summaryOnly, verbose));
            return;
        }
        if ("jcode_impact".equals(toolName) && "paths".equals(mode)) {
            sendFacadeToolResult(id, buildImpactPaths(args, refreshOutcome, pendingAutoRefresh, summaryOnly, verbose, offset, queryHash));
            return;
        }
        if ("jcode_impact".equals(toolName) && "tests".equals(mode)) {
            sendFacadeToolResult(id, buildImpactTests(args, refreshOutcome, pendingAutoRefresh, summaryOnly, verbose, offset, queryHash));
            return;
        }
        if ("jcode_config".equals(toolName) && "chain".equals(mode)) {
            sendFacadeToolResult(id, buildConfigChain(args, refreshOutcome, pendingAutoRefresh, summaryOnly, verbose, offset, queryHash));
            return;
        }
        String underlying;
        String primaryKey;
        switch (toolName) {
            case "jcode_impact" -> {
                if (mode.isEmpty()) mode = "references";
                switch (mode) {
                    case "references" -> {
                        if (!base.has("symbol_name") && !base.has("symbol_id") && nameArg != null) base.addProperty("symbol_name", nameArg);
                        if (!base.has("symbol_name") && !base.has("symbol_id")) throw new IllegalArgumentException("jcode_impact references 需要 symbol_name/symbol_id（或 name）");
                        underlying = "find_references"; primaryKey = "references";
                    }
                    case "implementations" -> {
                        if (!base.has("interface_name") && nameArg != null) base.addProperty("interface_name", nameArg);
                        if (!base.has("interface_name")) throw new IllegalArgumentException("jcode_impact implementations 需要 interface_name（或 name）");
                        underlying = "find_implementations"; primaryKey = "implementations";
                    }
                    case "overrides" -> {
                        if (!base.has("method_name") && nameArg != null) base.addProperty("method_name", nameArg);
                        if (!base.has("method_name")) throw new IllegalArgumentException("jcode_impact overrides 需要 method_name（或 name）");
                        if (!base.has("class_name") || base.get("class_name").isJsonNull()) base.addProperty("class_name", "");
                        underlying = "find_overrides"; primaryKey = "overrides";
                    }
                    default -> throw new IllegalArgumentException("jcode_impact 不支持的 mode: " + mode + "（references|implementations|overrides|tests|precheck|changes|paths）");
                }
            }
            case "jcode_routes" -> {
                if (!base.has("query") && args.has("path") && !args.get("path").isJsonNull()) base.addProperty("query", args.get("path").getAsString());
                underlying = "find_api_routes"; primaryKey = "routes"; mode = "list";
            }
            case "jcode_beans" -> {
                if (mode.isEmpty()) mode = "dependencies";
                switch (mode) {
                    case "dependencies" -> {
                        if (!base.has("bean_name") && nameArg != null) base.addProperty("bean_name", nameArg);
                        if (!base.has("bean_name")) throw new IllegalArgumentException("jcode_beans dependencies 需要 bean_name（或 name）");
                        underlying = "get_bean_dependencies"; primaryKey = "dependencies";
                    }
                    case "dependents" -> {
                        if (!base.has("bean_name") && nameArg != null) base.addProperty("bean_name", nameArg);
                        if (!base.has("bean_name")) throw new IllegalArgumentException("jcode_beans dependents 需要 bean_name（或 name）");
                        underlying = "get_bean_dependents"; primaryKey = "dependents";
                    }
                    case "conditional" -> {
                        base.remove("include_unknown"); if (args.has("include_unknown")) base.add("include_unknown", args.get("include_unknown"));
                        underlying = "find_conditional_beans"; primaryKey = "beans";
                    }
                    case "by_annotation" -> {
                        if (!base.has("annotation_name") && nameArg != null) base.addProperty("annotation_name", nameArg);
                        if (!base.has("annotation_name")) throw new IllegalArgumentException("jcode_beans by_annotation 需要 annotation_name（或 name）");
                        underlying = "find_by_annotation"; primaryKey = "symbols";
                    }
                    default -> throw new IllegalArgumentException("jcode_beans 不支持的 mode: " + mode + "（dependencies|dependents|conditional|by_annotation）");
                }
            }
            case "jcode_config" -> {
                if (mode.isEmpty()) mode = "trace";
                base.remove("key");
                switch (mode) {
                    case "trace" -> {
                        if (!base.has("config_key") && keyArg != null) base.addProperty("config_key", keyArg);
                        if (!base.has("config_key") && nameArg != null) base.addProperty("config_key", nameArg);
                        if (!base.has("config_key")) throw new IllegalArgumentException("jcode_config trace 需要 config_key（或 key/name）");
                        underlying = "trace_config_key"; primaryKey = "config_entries";
                    }
                    case "bindings" -> {
                        if (!base.has("config_prefix") && keyArg != null) base.addProperty("config_prefix", keyArg);
                        if (!base.has("config_prefix") && nameArg != null) base.addProperty("config_prefix", nameArg);
                        if (!base.has("config_prefix")) throw new IllegalArgumentException("jcode_config bindings 需要 config_prefix（或 key/name）");
                        underlying = "find_config_bindings"; primaryKey = "bindings";
                    }
                    case "audit" -> { underlying = "audit_config_tree"; primaryKey = "unbound_config_keys"; }
                    default -> throw new IllegalArgumentException("jcode_config 不支持的 mode: " + mode + "（trace|bindings|audit|chain）");
                }
            }
            case "jcode_audit" -> {
                if (mode.isEmpty()) mode = "dead_code";
                if (!mode.equals("dead_code") && !mode.equals("half_wired") && !mode.equals("all")) {
                    throw new IllegalArgumentException("jcode_audit 不支持的 mode: " + mode + "（dead_code|half_wired|all）");
                }
                underlying = "detect_dead_code";
                primaryKey = "half_wired".equals(mode) ? "read_write_asymmetry" : "dead_code";
            }
            default -> throw new IllegalArgumentException("未知的核心工具: " + toolName);
        }

        JsonObject handlerArgs = OutputShaper.inflatedArgs(underlying, base);
        Map<String, Object> raw = dispatchUnderlyingTool(underlying, handlerArgs, progressToken);

        JsonObject shapeArgs = new JsonObject();
        if (base.has("project")) shapeArgs.add("project", base.get("project"));
        shapeArgs.addProperty("offset", offset);
        shapeArgs.addProperty("limit", pageSize);
        shapeArgs.addProperty("detail", verbose ? "full" : "compact");
        if (args.has("fields") && !args.get("fields").isJsonNull()) shapeArgs.add("fields", args.get("fields"));
        if (args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            shapeArgs.add("max_result_bytes", args.get("max_result_bytes"));
        } else {
            // brief 默认收紧到 12KB；需要更多可显式传 max_result_bytes 或 verbose/full
            shapeArgs.addProperty("max_result_bytes", Math.min(config.getMaxResultBytes(), 12288));
        }
        Map<String, Object> shaped = OutputShaper.shape(underlying, raw, shapeArgs, config.getMaxResultBytes());

        Map<String, Object> reportExtra = new LinkedHashMap<>();
        Map<String, Object> shapedForAnswer = shaped;
        if (toolName.equals("jcode_audit") && mode.equals("half_wired") && !shaped.containsKey("error")) {
            try {
                JsonObject cfgArgs = new JsonObject();
                if (base.has("project")) cfgArgs.add("project", base.get("project"));
                cfgArgs.addProperty("offset", 0);
                cfgArgs.addProperty("limit", 50);
                Map<String, Object> cfgRaw = callAuditConfigTree(OutputShaper.inflatedArgs("audit_config_tree", cfgArgs));
                Map<String, Object> cfgShaped = OutputShaper.shape("audit_config_tree", cfgRaw, cfgArgs, config.getMaxResultBytes());
                Object unreadTotal = cfgShaped.get("total");
                reportExtra.put("config_bound_but_unread_total", unreadTotal);
                if (cfgShaped.get("bound_but_unread_fields") instanceof List<?> unread) {
                    reportExtra.put("config_bound_but_unread_sample", unread.size() <= 10 ? unread : unread.subList(0, 10));
                }
            } catch (Exception e) {
                log.debug("jcode_audit half_wired 配置未读附加失败: {}", e.getMessage());
            }
        }

        Map<String, Object> pag = shaped.get("pagination") instanceof Map<?, ?> m ? castMap(m) : null;
        List<String> matchedLists = facadeMatchedLists(toolName, mode, primaryKey);
        boolean hasMore = facadeHasMore(shaped, pag, matchedLists);
        int nextOffset = facadeNextOffset(shaped, pag, matchedLists);
        if (nextOffset < 0) nextOffset = offset + pageSize;
        String stopReason = facadeStopReason(shaped, pag, matchedLists);
        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        String answer = facadeAnswer(toolName, mode, primaryKey, shapedForAnswer, reportExtra, hasMore, indexStamp);
        List<String> verify = facadeVerify(toolName, mode, primaryKey, args, shapedForAnswer);
        List<Map<String, Object>> evidence = facadeEvidence(shaped, primaryKey);

        Map<String, Object> report = new LinkedHashMap<>();
        if (shaped.get("summary") != null) report.put("summary", shaped.get("summary"));
        if (shaped.get("total") != null) report.put("total", shaped.get("total"));
        if (pag != null) {
            report.put("pagination", pag);
        } else {
            Map<String, Object> single = new LinkedHashMap<>();
            single.put("total", shaped.get("total"));
            single.put("returned", shaped.get("returned"));
            single.put("offset", shaped.get("offset"));
            single.put("limit", shaped.get("limit"));
            single.put("has_more", shaped.get("has_more"));
            single.put("next_offset", shaped.get("next_offset"));
            single.put("stop_reason", shaped.get("stop_reason"));
            report.put("pagination", single);
        }
        report.putAll(reportExtra);

        if (summaryOnly) {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("answer", answer);
            envelope.put("counts", facadeCounts(shapedForAnswer, primaryKey, true, hasMore));
            envelope.put("verify", verify);
            // summary_only 没有消费任何明细页：next.cursor 指向当前 offset，调用方去掉 summary_only 后可从这里展开，
            // 不能把隐藏页的 nextOffset 交出去（否则会跳过第一页）。
            envelope.put("next", hasMore ? Map.of("cursor", encodeFacadeCursor(toolName, offset, queryHash)) : JsonNull.INSTANCE);
            envelope.put("index", indexStamp);
            Map<String, Object> noticeOnly = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);
            if (noticeOnly != null) envelope.put("index_notice", noticeOnly);
            envelope.put("truncated", hasMore || "byte_budget".equals(stopReason));
            envelope.put("expanded", false);
            envelope.put("detail_omitted", true);
            sendFacadeToolResult(id, envelope);
            return;
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        if (verbose) {
            envelope.putAll(shaped);
        }
        envelope.put("answer", answer);
        envelope.put("evidence", evidence);
        int evidenceTotal = facadeEvidenceAvailable(shaped, primaryKey);
        int evidenceOmitted = Math.max(0, evidenceTotal - evidence.size());
        if (evidenceOmitted > 0) {
            // brief 的 evidence 有展示上限，但必须自描述：不能出现 total=6、evidence=5、truncated=false 的静默漏条。
            envelope.put("evidence_truncated", true);
            envelope.put("evidence_total", evidenceTotal);
            envelope.put("evidence_omitted", evidenceOmitted);
            envelope.put("evidence_note", facadeEvidenceOmissionNote(shaped, primaryKey, evidence.size(), evidenceTotal, evidenceOmitted, verbose));
        } else if (evidence.isEmpty()) {
            envelope.put("evidence_note", facadeEvidenceNote(shaped, primaryKey));
        }
        envelope.put("verify", verify);
        envelope.put("next", hasMore ? Map.of("cursor", encodeFacadeCursor(toolName, nextOffset, queryHash)) : JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        Map<String, Object> indexNotice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);
        if (indexNotice != null) envelope.put("index_notice", indexNotice);
        envelope.put("truncated", hasMore || "byte_budget".equals(stopReason));
        envelope.put("report", report);
        sendFacadeToolResult(id, envelope);
    }

    /**
     * jcode_impact changes：按 git 变更范围自动聚焦变更源文件中的公开/受保护方法及类型，
     * 对每个符号复用 precheck 的三类静态影响摘要。它减少模型自己拼 git diff + 多次工具调用，
     * 但仍是静态预检：不做运行时证明，也不代替逐符号下钻与测试验证。
     */
    private Map<String, Object> buildChangesImpact(JsonObject args, AutoRefreshOutcome refreshOutcome,
                                                   boolean pendingAutoRefresh, boolean summaryOnly, boolean verbose) throws Exception {
        String projectName = resolveProjectName(args);
        ProjectContext ctx = resolveProject(args);
        Path root = ctx.config().getProjectRoot().toAbsolutePath().normalize();
        String base = firstNonBlank(args, "base", "since");
        if (base == null) base = "HEAD";
        List<String> diffPaths = GitInfo.changedPathsAgainst(root, base);
        if (diffPaths == null) {
            throw new IllegalArgumentException("jcode_impact changes 无法读取 git 变更：base=" + base
                + " 不是有效提交，或项目不是 git 仓库/未安装 git。不会把“无法读取变更”当作“没有影响”。");
        }
        List<String> untracked = GitInfo.untrackedPaths(root);
        boolean untrackedKnown = untracked != null;
        LinkedHashSet<String> allPaths = new LinkedHashSet<>();
        for (String p : diffPaths) if (p != null && !p.isBlank()) allPaths.add(p.replace('\\', '/'));
        if (untracked != null) for (String p : untracked) if (p != null && !p.isBlank()) allPaths.add(p.replace('\\', '/'));

        int focusLimit = args.has("limit") && !args.get("limit").isJsonNull() ? args.get("limit").getAsInt() : 6;
        if (focusLimit < 1) focusLimit = 1;
        if (focusLimit > 20) focusLimit = 20;
        final int detailFileLimit = summaryOnly ? 15 : 50;
        final int maxSourceScan = 50;
        int sourceFiles = 0, testFiles = 0, configFiles = 0, otherFiles = 0;
        int scannedSourceFiles = 0, indexedSourceFiles = 0, indexedSymbols = 0;
        boolean sourceScanTruncated = false;
        List<String> unindexedSources = new ArrayList<>();
        List<Map<String, Object>> fileRows = new ArrayList<>();
        List<Symbol> candidates = new ArrayList<>();
        Set<String> candidateKeys = new LinkedHashSet<>();
        for (String rawPath : allPaths) {
            String path = rawPath.startsWith("./") ? rawPath.substring(2) : rawPath;
            String lower = path.toLowerCase(Locale.ROOT);
            boolean sourceLanguage = lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".scala");
            boolean isTest = lower.startsWith("src/test/") || lower.contains("/src/test/")
                || lower.startsWith("test/") || lower.contains("/test/") || lower.startsWith("tests/") || lower.contains("/tests/");
            boolean isConfig = !sourceLanguage && (lower.endsWith(".yml") || lower.endsWith(".yaml") || lower.endsWith(".properties")
                || lower.endsWith(".xml") || lower.endsWith(".gradle") || lower.endsWith(".json") || lower.endsWith(".toml"));
            String category = sourceLanguage ? (isTest ? "test" : "source") : (isConfig ? "config" : "other");
            if ("test".equals(category)) testFiles++;
            else if ("source".equals(category)) sourceFiles++;
            else if ("config".equals(category)) configFiles++;
            else otherFiles++;

            Map<String, Object> row = fileRows.size() < detailFileLimit ? new LinkedHashMap<>() : null;
            if (row != null) {
                row.put("path", path);
                row.put("category", category);
            }
            if ("source".equals(category)) {
                if (scannedSourceFiles >= maxSourceScan) {
                    sourceScanTruncated = true;
                } else {
                    scannedSourceFiles++;
                    List<Symbol> syms = ctx.storage().findSymbolsByFile(path);
                    if (syms == null) syms = List.of();
                    if (row != null) row.put("indexed_symbols", syms.size());
                    if (syms.isEmpty()) {
                        unindexedSources.add(path);
                    } else {
                        indexedSourceFiles++;
                        indexedSymbols += syms.size();
                        for (Symbol candidate : focusSymbolsForChangedFile(syms)) {
                            String key = candidate.filePath() + "#" + candidate.startLine() + ":" + candidate.kind() + ":" + candidate.name();
                            if (candidateKeys.add(key)) candidates.add(candidate);
                        }
                    }
                }
            }
            if (row != null) fileRows.add(row);
        }
        int filesReturned = fileRows.size();
        boolean filesTruncated = allPaths.size() > detailFileLimit;
        boolean focusMore = candidates.size() > focusLimit;
        int focusTotal = candidates.size();
        List<Symbol> selected = candidates.size() <= focusLimit ? candidates : new ArrayList<>(candidates.subList(0, focusLimit));
        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        boolean indexFresh = "fresh".equals(indexStamp.get("state")) && !Boolean.TRUE.equals(indexStamp.get("refreshing"));

        List<Map<String, Object>> impacts = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        List<String> risks = new ArrayList<>();
        List<String> verify = new ArrayList<>();
        List<Map<String, Object>> nextSteps = new ArrayList<>();
        risks.add("静态 AST/命名索引无法覆盖反射、动态代理、字符串/SpEL/配置驱动的调用；changes 只聚焦变更源文件中的公开/受保护方法与类型，不是运行时影响证明，也不覆盖私有实现细节。");
        if (!indexFresh) {
            risks.add("索引状态=" + indexStamp.get("state") + "（非 fresh 或正在刷新）：变更文件映射及引用统计可能缺失，不能作为确定性影响结论；请先查看 index/job_id，等待刷新成功后重试。");
        }
        if (allPaths.isEmpty()) {
            risks.add("相对 base=" + base + " 没有已跟踪改动或未跟踪新文件；若基线不对，请显式传 base（例如 origin/main、release tag 或提交 SHA）。");
        }
        if (sourceScanTruncated) {
            risks.add("变更源文件超过扫描上限 " + maxSourceScan + " 个；多余文件未做符号映射，truncated=true，结论只覆盖已扫描部分。");
        }
        if (!unindexedSources.isEmpty()) {
            List<String> sample = unindexedSources.size() <= 5 ? unindexedSources : unindexedSources.subList(0, 5);
            risks.add(unindexedSources.size() + " 个变更源文件未在索引中找到符号（可能新增待刷新、已删除、仅注释改动或索引未覆盖）：" + sample
                + (unindexedSources.size() > 5 ? " 等" : ""));
        }
        if (focusMore) {
            risks.add("变更源文件共映射到 " + focusTotal + " 个候选符号，本次只对前 " + focusLimit
                + " 个做摘要；还有 " + (focusTotal - focusLimit) + " 个未检查，可提高 limit（最多 20）或按文件/符号逐个 precheck。");
        }
        if (sourceFiles + testFiles + configFiles + otherFiles == 0) {
            // 没有文件时不追加无意义的风险，answer 会明确说明没有变更。
        } else if (impacts.isEmpty() && sourceFiles > 0 && !sourceScanTruncated) {
            risks.add("已扫描的变更源文件没有可聚焦的公开/受保护方法或类型（可能只改了私有实现，或索引尚无对应符号）。请检查具体 diff 并对相关符号调用 precheck。");
        }

        int withRefs = 0, withImpls = 0, withTests = 0;
        boolean anyAmbiguous = false;
        for (Symbol sym : selected) {
            JsonObject preArgs = new JsonObject();
            preArgs.addProperty("mode", "precheck");
            preArgs.addProperty("name", sym.name());
            preArgs.addProperty("limit", 3);
            preArgs.addProperty("summary_only", true);
            if (args.has("project")) preArgs.add("project", args.get("project"));
            @SuppressWarnings("unchecked")
            Map<String, Object> pre = buildImpactPrecheck(preArgs, refreshOutcome, pendingAutoRefresh, true, false);
            @SuppressWarnings("unchecked")
            Map<String, Object> pc = pre.get("counts") instanceof Map<?, ?> m ? castMap(m) : Map.of();
            int refs = toIntOr(pc.get("references_total"), 0);
            int exact = toIntOr(pc.get("references_exact"), 0);
            int ambiguous = toIntOr(pc.get("references_ambiguous"), 0);
            int unresolved = toIntOr(pc.get("unresolved_same_name_usages"), 0);
            int impls = toIntOr(pc.get("implementations_total"), 0);
            int tests = toIntOr(pc.get("related_tests_total"), 0);
            if (refs > 0) withRefs++;
            if (impls > 0) withImpls++;
            if (tests > 0) withTests++;
            if (ambiguous > 0) anyAmbiguous = true;
            List<String> flags = new ArrayList<>();
            if (!indexFresh) flags.add("index_not_fresh");
            if (refs > 0) flags.add("has_references");
            if (refs == 0) flags.add("references_zero_needs_verification");
            if (ambiguous > 0) flags.add("ambiguous_references");
            if (unresolved > 0) flags.add("unresolved_same_name_usages");
            if (impls > 0) flags.add("has_implementations");
            if (tests > 0) flags.add("has_related_tests");

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", sym.name());
            item.put("qualified_name", sym.qualifiedName());
            item.put("kind", sym.kind().name());
            item.put("file", sym.filePath());
            item.put("line", sym.startLine());
            item.put("references_total", refs);
            item.put("references_exact", exact);
            item.put("references_ambiguous", ambiguous);
            item.put("unresolved_same_name_usages", unresolved);
            item.put("implementations_total", impls);
            item.put("related_tests_total", tests);
            item.put("risk_flags", flags);
            item.put("summary", pre.get("answer"));
            impacts.add(item);

            if (ambiguous > 0) risks.add(sym.name() + " 有 " + ambiguous + " 条 ambiguous 引用：同名/重载无法唯一解析，实际受影响目标可能更多，请按 references 下钻并人工核实。");
            if (unresolved > 0) risks.add(sym.name() + " 有 " + unresolved + " 条同名未解析用法：可能包含真实调用者，不能当作无影响。");
            if (refs == 0) risks.add(sym.name() + " 的 references 零命中：可能确实无引用、动态调用或索引覆盖不足；请用 git grep/读代码复核，不能据此判定可安全修改。");

            if (!summaryOnly && pre.get("evidence") instanceof List<?> evs) {
                for (Object o : evs) {
                    if (evidence.size() >= 15) break;
                    if (o instanceof Map<?, ?> em) {
                        Map<String, Object> copy = castMap(em);
                        copy.put("focus_symbol", sym.name());
                        evidence.add(copy);
                    }
                }
            }
            if ((refs > 0 || ambiguous > 0 || unresolved > 0) && nextSteps.size() < 5) {
                Map<String, Object> step = new LinkedHashMap<>();
                step.put("tool", "jcode_impact");
                step.put("mode", "references");
                step.put("name", sym.name());
                step.put("project", projectName);
                step.put("reason", ambiguous > 0 || unresolved > 0
                    ? "下钻核对同名/重载歧义与调用上下文，不能只看聚合数量" : "查看引用上下文，确认实际改动范围与回归测试");
                nextSteps.add(step);
            }
        }
        if (focusMore) {
            Map<String, Object> more = new LinkedHashMap<>();
            more.put("tool", "jcode_impact");
            more.put("mode", "changes");
            more.put("base", base);
            more.put("limit", Math.min(20, Math.max(focusLimit * 2, focusLimit + 1)));
            more.put("project", projectName);
            more.put("reason", "本次只返回前 " + focusLimit + " 个变更符号，提高 limit 或按文件逐个 precheck");
            nextSteps.add(more);
        }
        verify.add("git diff --stat " + quoteForAdvisory(base));
        verify.add("git status --short");
        for (Map<String, Object> item : impacts) {
            if (verify.size() >= 4) break;
            String n = String.valueOf(item.get("name"));
            if (n.matches("[A-Za-z_$][A-Za-z0-9_$]*")) verify.add("git grep -n -F '" + n + "'");
        }

        StringBuilder answer = new StringBuilder("变更影响体检（base=").append(base).append("，project=").append(projectName).append("）：共 ")
            .append(allPaths.size()).append(" 个变更文件（生产源码 ").append(sourceFiles).append("，测试源码 ").append(testFiles)
            .append("，配置 ").append(configFiles).append("，其他 ").append(otherFiles).append("）；扫描 ")
            .append(scannedSourceFiles).append(" 个变更源码文件，已索引 ").append(indexedSourceFiles).append(" 个、")
            .append(indexedSymbols).append(" 个符号。");
        if (allPaths.isEmpty()) {
            answer.append(" 没有检测到未提交/未跟踪的变更；若基线不对请显式传 base。");
        } else if (impacts.isEmpty()) {
            answer.append(" 未聚焦到可检查的变更符号，请按 risks/verify 人工复核。");
        } else {
            answer.append(" 聚焦 ").append(impacts.size()).append(" 个变更符号").append(focusMore ? "（还有更多，truncated=true）" : "").append("：");
            for (int i = 0; i < impacts.size(); i++) {
                Map<String, Object> it = impacts.get(i);
                if (i > 0) answer.append("；");
                answer.append(it.get("name")).append("(refs=").append(it.get("references_total"))
                    .append(",impls=").append(it.get("implementations_total")).append(",tests=").append(it.get("related_tests_total")).append(")");
            }
            answer.append("。");
            if (!indexFresh) answer.append(" 索引状态=").append(indexStamp.get("state")).append("（非 fresh 或正在刷新）：当前数量和变更映射不可作为确定性影响结论，请先等待刷新成功并重试。").append(facadeStaleAdvice(indexStamp));
            else if (anyAmbiguous || withRefs < impacts.size() || verify.size() > 2) answer.append(" 零命中、同名歧义与非 fresh 场景须按 risks/verify 复核，静态摘要不等于安全证明。");
        }
        if (sourceScanTruncated || filesTruncated) answer.append(" 结果已截断，详见 truncated 与 counts。");

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("changed_files", allPaths.size());
        counts.put("changed_source_files", sourceFiles);
        counts.put("changed_test_files", testFiles);
        counts.put("changed_config_files", configFiles);
        counts.put("changed_other_files", otherFiles);
        counts.put("source_files_scanned", scannedSourceFiles);
        counts.put("source_files_indexed", indexedSourceFiles);
        counts.put("source_files_without_symbols", unindexedSources.size());
        counts.put("indexed_symbols", indexedSymbols);
        counts.put("focus_symbols_total", focusTotal);
        counts.put("focus_symbols_returned", impacts.size());
        counts.put("impacts_with_references", withRefs);
        counts.put("impacts_with_implementations", withImpls);
        counts.put("impacts_with_related_tests", withTests);
        counts.put("files_returned", filesReturned);
        counts.put("risk_items", risks.size());

        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("base", base);
        changes.put("files", fileRows);
        changes.put("files_returned", filesReturned);
        changes.put("files_truncated", filesTruncated);
        changes.put("source_scan_limit", maxSourceScan);
        changes.put("untracked_included", untrackedKnown);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("answer", answer.toString());
        if (!summaryOnly) envelope.put("evidence", evidence);
        envelope.put("counts", counts);
        envelope.put("changes", changes);
        envelope.put("impacts", impacts);
        envelope.put("risks", risks);
        envelope.put("verify", verify);
        envelope.put("next_steps", nextSteps);
        envelope.put("next", JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        Map<String, Object> notice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);
        if (notice != null) envelope.put("index_notice", notice);
        envelope.put("truncated", filesTruncated || sourceScanTruncated || focusMore);
        return envelope;
    }

    /** changes 模式的候选排序：每个变更文件优先取公开/受保护方法（最多两个），再取类型本身。 */
    private static List<Symbol> focusSymbolsForChangedFile(List<Symbol> syms) {
        List<Symbol> methods = new ArrayList<>();
        List<Symbol> allMethods = new ArrayList<>();
        List<Symbol> classes = new ArrayList<>();
        for (Symbol s : syms) {
            if (s.kind() == Symbol.SymbolKind.CLASS) {
                classes.add(s);
            } else if (s.kind() == Symbol.SymbolKind.METHOD && s.name() != null && !s.name().isBlank() && !s.name().startsWith("<")) {
                allMethods.add(s);
                int mod = s.modifiers();
                if (java.lang.reflect.Modifier.isPublic(mod) || java.lang.reflect.Modifier.isProtected(mod)) methods.add(s);
            }
        }
        methods.sort(Comparator.comparingInt(Symbol::startLine));
        allMethods.sort(Comparator.comparingInt(Symbol::startLine));
        List<Symbol> pickedMethods = methods.isEmpty() ? allMethods : methods;
        if (pickedMethods.size() > 2) pickedMethods = pickedMethods.subList(0, 2);
        Comparator<Symbol> classOrder = Comparator
            .comparing((Symbol s) -> s.parentClass() != null)
            .thenComparingInt(Symbol::startLine);
        classes.sort(classOrder);
        List<Symbol> out = new ArrayList<>(pickedMethods);
        if (!classes.isEmpty()) out.add(classes.get(0));
        return out;
    }

    private static String quoteForAdvisory(String value) {
        String safe = value == null ? "HEAD" : value.replaceAll("[\\r\\n\\t]", " ").trim();
        if (safe.length() > 120) safe = safe.substring(0, 120);
        if (safe.matches("[A-Za-z0-9_./@{}~^:+-]+")) return safe;
        return "'" + safe.replace("'", "'\\''") + "'";
    }

    /**
     * jcode_impact precheck：一次调用同时做 references、implementations、related_tests 的静态预检。
     * 它不是“安全证明”：答案明确区分数量、解析质量、覆盖限制与索引新鲜度，并给出可执行的 verify 与下钻路线。
     */
    private Map<String, Object> buildImpactPrecheck(JsonObject args, AutoRefreshOutcome refreshOutcome,
                                                    boolean pendingAutoRefresh, boolean summaryOnly, boolean verbose) throws Exception {
        String name = firstNonBlank(args, "name", "symbol_name", "interface_name", "class_name");
        if (name == null) throw new IllegalArgumentException("jcode_impact precheck 需要 name（要检查的符号/接口/类名）");
        String refQuery = firstNonBlank(args, "symbol_name", "name");
        String implQuery = firstNonBlank(args, "interface_name", "name");
        String testClass = firstNonBlank(args, "class_name", "name");
        // 仅传模式专属别名（symbol_name / interface_name / class_name）时，入口已用 name 校验通过；
        // 三个子查询各自缺失的寻址值必须回退到该校验过的 name，而不是写成 JsonNull（#36）。
        if (refQuery == null) refQuery = name;
        if (implQuery == null) implQuery = name;
        if (testClass == null) testClass = name;
        int pageSize = args.has("limit") && !args.get("limit").isJsonNull() ? args.get("limit").getAsInt() : 5;
        if (pageSize < 1) pageSize = 1;
        if (pageSize > 200) pageSize = 200;
        int perSectionProbeLimit = 201; // 足以识别“本页之后还有”，并把 total 标为下界而不是假装精确

        JsonObject shared = new JsonObject();
        if (args.has("project")) shared.add("project", args.get("project"));
        JsonObject refArgs = shared.deepCopy();
        refArgs.addProperty("symbol_name", refQuery);
        Map<String, Object> rawRefs = callFindReferences(refArgs);
        if (rawRefs.get("error") != null) throw new IllegalArgumentException(String.valueOf(rawRefs.get("error")));

        JsonObject implArgs = shared.deepCopy();
        implArgs.addProperty("interface_name", implQuery);
        implArgs.addProperty("limit", perSectionProbeLimit);
        Map<String, Object> rawImpls = callFindImplementations(implArgs);

        JsonObject testArgs = shared.deepCopy();
        testArgs.addProperty("class_name", testClass);
        testArgs.addProperty("limit", perSectionProbeLimit);
        Map<String, Object> rawTests = callFindRelatedTests(testArgs);

        JsonObject shapeArgs = shared.deepCopy();
        shapeArgs.addProperty("offset", 0);
        shapeArgs.addProperty("limit", pageSize);
        shapeArgs.addProperty("detail", verbose ? "full" : "compact");
        int defaultBudget = Math.min(config.getMaxResultBytes(), 12288);
        if (args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            shapeArgs.addProperty("max_result_bytes", args.get("max_result_bytes").getAsInt());
        } else {
            shapeArgs.addProperty("max_result_bytes", defaultBudget);
        }
        Map<String, Object> shapedRefs = OutputShaper.shape("find_references", rawRefs, shapeArgs.deepCopy(), config.getMaxResultBytes());
        Map<String, Object> shapedImpls = OutputShaper.shape("find_implementations", rawImpls, shapeArgs.deepCopy(), config.getMaxResultBytes());
        Map<String, Object> shapedTests = OutputShaper.shape("find_related_tests", rawTests, shapeArgs.deepCopy(), config.getMaxResultBytes());

        int refTotal = toIntOr(rawRefs.get("total"), refListSize(shapedRefs));
        int implTotal = toIntOr(rawImpls.get("total"), listSize(shapedImpls, "implementations"));
        int testTotal = toIntOr(rawTests.get("total"), listSize(shapedTests, "related_tests"));
        int refReturned = refListSize(shapedRefs);
        int implReturned = listSize(shapedImpls, "implementations");
        int testReturned = listSize(shapedTests, "related_tests");
        boolean refMore = refTotal > refReturned;
        boolean implMore = implTotal > implReturned;
        boolean testMore = testTotal > testReturned;
        boolean implTotalLowerBound = implTotal >= perSectionProbeLimit;
        boolean testTotalLowerBound = testTotal >= perSectionProbeLimit;
        boolean truncated = refMore || implMore || testMore
            || "byte_budget".equals(String.valueOf(shapedRefs.get("stop_reason")))
            || "byte_budget".equals(String.valueOf(shapedImpls.get("stop_reason")))
            || "byte_budget".equals(String.valueOf(shapedTests.get("stop_reason")));

        Map<String, Object> refSection = new LinkedHashMap<>();
        refSection.put("total", refTotal);
        refSection.put("returned", refReturned);
        refSection.put("has_more", refMore);
        refSection.put("exact_count", toIntOr(rawRefs.get("exact_count"), 0));
        refSection.put("ambiguous_count", toIntOr(rawRefs.get("ambiguous_count"), 0));
        refSection.put("unresolved_same_name_usages", toIntOr(rawRefs.get("unresolved_same_name_usages"), 0));
        refSection.put("evidence_mode", rawRefs.get("evidence_mode") != null ? rawRefs.get("evidence_mode") : "unknown");
        if (rawRefs.get("symbols_matched") instanceof List<?> matched) refSection.put("symbols_matched_count", matched.size());

        Map<String, Object> implSection = new LinkedHashMap<>();
        implSection.put("total", implTotal);
        implSection.put("returned", implReturned);
        implSection.put("has_more", implMore);
        implSection.put("interface", implQuery);
        implSection.put("total_is_lower_bound", implTotalLowerBound);

        Map<String, Object> testSection = new LinkedHashMap<>();
        testSection.put("total", testTotal);
        testSection.put("returned", testReturned);
        testSection.put("has_more", testMore);
        testSection.put("source_class", testClass);
        testSection.put("total_is_lower_bound", testTotalLowerBound);
        testSection.put("mapping_note", "related_tests 来自静态测试命名/实现映射；零命中不代表无需回归测试，也不覆盖动态/参数化/端到端测试。");

        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        boolean indexFresh = "fresh".equals(indexStamp.get("state")) && !Boolean.TRUE.equals(indexStamp.get("refreshing"));

        List<String> risks = new ArrayList<>();
        risks.add("静态 AST/命名索引无法覆盖反射、动态代理、字符串/SpEL/配置驱动的调用；fresh 只代表索引与 HEAD 同步，不是运行时影响证明。");
        if (!indexFresh) {
            risks.add("索引状态=" + indexStamp.get("state") + "（非 fresh 或正在刷新）：当前零结果与引用数量不可作为影响范围的确定性结论；请先查看 index/job_id，等待刷新成功后重试。");
        }
        if (refTotal == 0) {
            risks.add("references 零命中可能来自符号名写法/匹配范围、动态调用或索引覆盖不足；请用 verify 的 git grep 复核，不能据此判断“无引用/可安全修改”。");
        }
        if (toIntOr(rawRefs.get("ambiguous_count"), 0) > 0) {
            risks.add("存在 " + toIntOr(rawRefs.get("ambiguous_count"), 0) + " 条 ambiguous 引用：同名重载/接收者未能唯一解析，实际受影响目标可能多于当前摘要。");
        }
        if (toIntOr(rawRefs.get("unresolved_same_name_usages"), 0) > 0) {
            risks.add("存在 " + toIntOr(rawRefs.get("unresolved_same_name_usages"), 0) + " 条同名未解析用法，其中可能包含真实调用者，需人工复核。");
        }
        if ("code_references".equals(String.valueOf(rawRefs.get("evidence_mode")))) {
            risks.add("当前引用证据是旧格式 code_references（名称级匹配），无法区分重载/同名，建议完整 reindex 升级后再判断。");
        }
        if (implTotal == 0) {
            risks.add("implementations 零命中：可能确实无实现、传入的是方法/具体类而非接口名，或实现由动态代理/反射/框架生成，静态索引覆盖不到。");
        }
        if (testTotal == 0) {
            risks.add("related_tests 零命中：可能没有直接命名测试、测试命名不符合 XxxTest/Tests/Spec 映射，或只存在集成/动态测试；不能省略回归验证。");
        }
        if (implTotalLowerBound || testTotalLowerBound) {
            risks.add("implementations/related_tests 仅探测了前 " + perSectionProbeLimit + " 条，total 是下界；请下钻查看完整分页。");
        }
        if (refMore || implMore || testMore) {
            risks.add("本次为分页/预算后的摘要（truncated=true），不要用 returned 当 total；按 next_steps 下钻后再下结论。");
        }

        List<String> verify = new ArrayList<>();
        String grepSymbol = refQuery.replaceAll("[\\r\\n\\t]", " ").trim();
        if (grepSymbol.length() > 120) grepSymbol = grepSymbol.substring(0, 120);
        if (!grepSymbol.isEmpty() && !grepSymbol.contains(" ")) {
            verify.add("git grep -n -F '" + grepSymbol.replace("'", "'\\''") + "'");
        }
        List<Map<String, Object>> evidence = new ArrayList<>();
        appendPrecheckEvidence(evidence, shapedRefs, "references", "references");
        appendPrecheckEvidence(evidence, shapedImpls, "implementations", "implementations");
        appendPrecheckEvidence(evidence, shapedTests, "related_tests", "related_tests");
        if (!evidence.isEmpty()) {
            Map<String, Object> first = evidence.get(0);
            if (first.get("file") != null && !String.valueOf(first.get("file")).isBlank()) {
                verify.add("read " + first.get("file") + ":" + first.get("line"));
            }
        }
        if (verify.size() > 2) verify = new ArrayList<>(verify.subList(0, 2));

        List<Map<String, Object>> nextSteps = new ArrayList<>();
        Map<String, Object> stepRefs = new LinkedHashMap<>();
        stepRefs.put("tool", "jcode_impact");
        stepRefs.put("mode", "references");
        stepRefs.put("name", refQuery);
        stepRefs.put("reason", refMore ? "分页下钻全部引用，核实 exact/ambiguous 与调用上下文" : "核对引用上下文与同名歧义");
        if (args.has("project")) stepRefs.put("project", args.get("project").getAsString());
        nextSteps.add(stepRefs);
        Map<String, Object> stepImpl = new LinkedHashMap<>();
        stepImpl.put("tool", "jcode_impact");
        stepImpl.put("mode", "implementations");
        stepImpl.put("name", implQuery);
        stepImpl.put("reason", implTotal == 0 ? "用接口全限定名/类名复核实现覆盖（零结果不等于无实现）" : "分页核对其余实现类与子类");
        if (args.has("project")) stepImpl.put("project", args.get("project").getAsString());
        nextSteps.add(stepImpl);
        Map<String, Object> stepTests = new LinkedHashMap<>();
        stepTests.put("tool", "jcode_impact");
        stepTests.put("mode", "tests");
        stepTests.put("name", testClass);
        stepTests.put("reason", testTotal == 0 ? "改用测试类名/模块全限定名或手工查找相关测试" : "查看相关测试并安排回归验证");
        if (args.has("project")) stepTests.put("project", args.get("project").getAsString());
        nextSteps.add(stepTests);

        String answer = "改动前体检 " + name + "：references 共 " + refTotal + " 条（exact=" + refSection.get("exact_count")
            + "，ambiguous=" + refSection.get("ambiguous_count") + "，未解析同名=" + refSection.get("unresolved_same_name_usages")
            + "；本页 " + refReturned + " 条）；implementations " + implTotal + " 个（本页 " + implReturned + "）；related_tests "
            + testTotal + " 个（本页 " + testReturned + "）。";
        if (indexFresh) {
            if (refTotal == 0) answer += " references 零命中须用 verify 的 git grep 复核，不能据此判定无影响。";
            else if (toIntOr(rawRefs.get("ambiguous_count"), 0) > 0 || toIntOr(rawRefs.get("unresolved_same_name_usages"), 0) > 0
                || implTotal == 0 || testTotal == 0 || truncated) {
                answer += " 请先处理 risks 中的歧义/零命中/截断项，再决定改动方案。";
            } else {
                answer += " 引用已唯一解析且测试映射有命中；仍需按 risks/verify 复核静态覆盖边界后再改动。";
            }
        } else {
            answer += " 索引状态=" + indexStamp.get("state") + "（非 fresh 或正在刷新）：零结果与引用数量不可作为确定性影响结论，请先按 index/job_id 等待刷新并重试。" + facadeStaleAdvice(indexStamp);
        }
        if (truncated) answer += " 本次摘要已截断，请按 next_steps 下钻。";
        if (implTotalLowerBound || testTotalLowerBound) answer += " implementations/related_tests 的 total 为下界（最多探测 " + perSectionProbeLimit + " 条）。";

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("references", refSection);
        counts.put("implementations", implSection);
        counts.put("related_tests", testSection);
        counts.put("references_total", refTotal);
        counts.put("references_exact", refSection.get("exact_count"));
        counts.put("references_ambiguous", refSection.get("ambiguous_count"));
        counts.put("unresolved_same_name_usages", refSection.get("unresolved_same_name_usages"));
        counts.put("implementations_total", implTotal);
        counts.put("related_tests_total", testTotal);
        counts.put("has_more", refMore || implMore || testMore);
        counts.put("risks_count", risks.size());

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("answer", answer);
        if (!summaryOnly) envelope.put("evidence", evidence);
        envelope.put("counts", counts);
        envelope.put("references", refSection);
        envelope.put("implementations", implSection);
        envelope.put("related_tests", testSection);
        envelope.put("risks", risks);
        envelope.put("verify", verify);
        envelope.put("next_steps", nextSteps);
        envelope.put("next", JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        Map<String, Object> notice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);
        if (notice != null) envelope.put("index_notice", notice);
        envelope.put("truncated", truncated);
        if (!summaryOnly) {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("references", shapedRefs);
            report.put("implementations", shapedImpls);
            report.put("related_tests", shapedTests);
            envelope.put("report", report);
        }
        return envelope;
    }

    // ==================== 3.7.0 C1: impact paths (multi-hop call graph) ====================

    /**
     * jcode_impact mode=paths：传递影响与调用链。独立 facade 分支（不经过底层旧工具），
     * 复用分页游标 / 索引指纹 / summary_only / 12KB brief 预算约定。
     */
    private Map<String, Object> buildImpactPaths(JsonObject args, AutoRefreshOutcome refreshOutcome,
                                                 boolean pendingAutoRefresh, boolean summaryOnly, boolean verbose,
                                                 int offset, String queryHash) throws Exception {
        String name = firstNonBlank(args, "name", "symbol_name", "method_name");
        Long symbolId = null;
        if (args.has("symbol_id") && !args.get("symbol_id").isJsonNull() && !args.get("symbol_id").getAsString().isBlank()) {
            symbolId = args.get("symbol_id").getAsLong();
        }
        if ((name == null || name.isBlank()) && symbolId == null) {
            throw new IllegalArgumentException("jcode_impact paths 需要 name（方法名/类名/限定名）或 symbol_id");
        }
        String direction = args.has("direction") && !args.get("direction").isJsonNull()
            ? args.get("direction").getAsString().trim().toLowerCase(Locale.ROOT) : "callers";
        if (direction.isEmpty()) direction = "callers";
        if (!direction.equals("callers") && !direction.equals("callees") && !direction.equals("both")) {
            throw new IllegalArgumentException("jcode_impact paths 的 direction 仅支持 callers|callees|both（收到 " + direction + "）");
        }
        int depth = 3;
        if (args.has("depth") && !args.get("depth").isJsonNull()) {
            depth = args.get("depth").getAsInt();
        }
        if (depth < 0) {
            throw new IllegalArgumentException("jcode_impact paths 的 depth 需在 0–5（收到 " + depth + "）");
        }
        if (depth > ImpactPathsAnalyzer.MAX_DEPTH) depth = ImpactPathsAnalyzer.MAX_DEPTH;
        int limit = 5;
        if (args.has("limit") && !args.get("limit").isJsonNull()) {
            limit = args.get("limit").getAsInt();
        }
        if (limit < 1) limit = 1;
        if (limit > 200) limit = 200;
        if (offset < 0) offset = 0;

        ProjectContext ctx = resolveProject(args);
        ImpactPathsAnalyzer.Result res = new ImpactPathsAnalyzer().analyze(ctx.storage(), name, symbolId, direction, depth);
        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        boolean indexFresh = Boolean.TRUE.equals(indexStamp.get("fresh"));
        Map<String, Object> indexNotice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);

        int total = res.paths.size();
        int maxTake = Math.min(limit, Math.max(0, total - offset));
        String requestedLabel = (name != null && !name.isBlank()) ? name : ("symbol_id=" + symbolId);
        int budget = Math.min(config.getMaxResultBytes(), 12288);
        if (args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            int requested = args.get("max_result_bytes").getAsInt();
            if (requested >= 1024) budget = Math.min(requested, config.getMaxResultBytes());
        }
        if (budget < 1024) budget = 1024;
        int take = maxTake;
        Map<String, Object> envelope = null;
        for (;;) {
            envelope = buildImpactPathsEnvelope(res, offset, limit, take, total, summaryOnly, verbose,
                pendingAutoRefresh, refreshOutcome, indexStamp, indexFresh, queryHash, indexNotice, requestedLabel);
            if (take <= 1 || summaryOnly) break;
            String json = FACADE_GSON.toJson(envelope);
            if (json.getBytes(StandardCharsets.UTF_8).length <= budget) break;
            take--;
        }
        return envelope;
    }

    private Map<String, Object> buildImpactPathsEnvelope(ImpactPathsAnalyzer.Result res, int offset, int limit, int take,
                                                         int total, boolean summaryOnly, boolean verbose,
                                                         boolean pendingAutoRefresh, AutoRefreshOutcome refreshOutcome,
                                                         Map<String, Object> indexStamp, boolean indexFresh, String queryHash,
                                                         Map<String, Object> indexNotice, String requestedLabel) {
        String direction = res.direction;
        int maxTake = Math.min(limit, Math.max(0, total - offset));
        int returned = Math.min(take, Math.max(0, total - offset));
        List<ImpactPathsAnalyzer.PathNode> page = returned <= 0 ? List.of() : res.paths.subList(offset, offset + returned);
        boolean byteTrimmed = returned < maxTake;
        boolean hasMore = offset + returned < total;
        boolean truncated = hasMore || res.depthLimited || res.nodeBudgetHit || byteTrimmed;
        String truncatedReason;
        if (byteTrimmed) truncatedReason = "byte_budget";
        else if (hasMore) truncatedReason = "limit";
        else if (res.nodeBudgetHit) truncatedReason = "node_budget";
        else if (res.depthLimited) truncatedReason = "depth_limit";
        else truncatedReason = "";

        LinkedHashSet<ImpactPathsAnalyzer.Edge> allEdges = new LinkedHashSet<>();
        for (ImpactPathsAnalyzer.PathNode p : res.paths) allEdges.addAll(p.edges());
        int exactEdges = 0;
        int inferredEdges = 0;
        int nameOnlyEdges = 0;
        for (ImpactPathsAnalyzer.Edge e : allEdges) {
            switch (e.confidence()) {
                case "exact" -> exactEdges++;
                case "inferred" -> inferredEdges++;
                default -> nameOnlyEdges++;
            }
        }

        // ---- evidence：本页每条路径取最靠近该节点的调用点，最多展示 5 条 ----
        List<Map<String, Object>> evidenceAll = new ArrayList<>();
        LinkedHashSet<String> evKeys = new LinkedHashSet<>();
        for (ImpactPathsAnalyzer.PathNode p : page) {
            if (p.edges().isEmpty()) continue;
            ImpactPathsAnalyzer.Edge first = p.edges().get(0);
            ImpactPathsAnalyzer.Edge last = p.edges().get(p.edges().size() - 1);
            ImpactPathsAnalyzer.Edge chosen = first;
            if (p.symbol().equals(last.to())) chosen = last;
            String key = chosen.file() + ":" + chosen.line() + ":" + p.symbol();
            if (!evKeys.add(key)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file", chosen.file() == null ? JsonNull.INSTANCE : chosen.file());
            item.put("line", chosen.line());
            item.put("symbol", p.symbol());
            item.put("kind", "impact_path");
            item.put("note", "depth " + p.depth() + " · " + chosen.kind() + " · " + chosen.confidence());
            evidenceAll.add(item);
        }
        int evidenceTotal = evidenceAll.size();
        List<Map<String, Object>> evidence = evidenceTotal > 5 ? new ArrayList<>(evidenceAll.subList(0, 5)) : evidenceAll;

        List<String> verify = new ArrayList<>();
        if (!res.roots.isEmpty()) {
            String simple = ImpactPathsAnalyzer.simpleMethodName(res.roots.get(0));
            if (simple != null && !simple.isBlank()) {
                verify.add("git grep -n -F '" + simple.replace("'", "'\\''") + "'");
            }
        }
        if (!evidence.isEmpty()) {
            Map<String, Object> firstEv = evidence.get(0);
            if (firstEv.get("file") != null && !(firstEv.get("file") instanceof JsonNull) && !String.valueOf(firstEv.get("file")).isBlank()) {
                verify.add("read " + firstEv.get("file") + ":" + firstEv.get("line"));
            }
        }
        if (verify.size() > 2) verify = new ArrayList<>(verify.subList(0, 2));

        // ---- risks ----
        List<String> risks = new ArrayList<>();
        risks.add("静态调用图只覆盖索引内 calls 表与可解析的虚派发：反射、动态代理、字符串/SpEL/配置驱动调用、容器事件总线不产生边；零命中不能作为无影响证明。");
        risks.add("节点粒度为方法限定名：重载共用同一节点，无法区分同一方法名的不同重载。");
        if (nameOnlyEdges > 0) {
            risks.add("发现子图含 " + nameOnlyEdges + " 条名称级（name_only）边：callee 仅按简单名唯一匹配到索引内候选，可能误连同名不同类的方法；请用路径里的 file:line 与 verify 复核。");
        }
        if (inferredEdges > 0) {
            risks.add("发现子图含 " + inferredEdges + " 条推断边（inferred）：interface_impl/override 按同名 + 参数类型匹配上下级类型；字段接收者调用按字段声明类型解析（参数/局部变量不解析）。泛型/varargs/桥方法/跨模块/多同名类可能遗漏或误判。");
        }
        if (res.unresolvedTotal > 0) {
            risks.add("存在 " + res.unresolvedTotal + " 条未解析/歧义调用（见 unresolved，列表最多 " + ImpactPathsAnalyzer.MAX_UNRESOLVED + " 条）：可能包含真实影响，不能据此断言没有其他调用方。");
        }
        if (res.depthLimited) {
            risks.add("深度截断（depth=" + res.depth + "）：boundary_nodes 中 " + res.boundaryNodes.size() + " 个节点仍有未展开的相连调用关系；可提高 depth（上限 5）或改用 direction=callers/callees 分别查询。");
        }
        if (res.nodeBudgetHit) {
            risks.add("节点预算（" + ImpactPathsAnalyzer.MAX_NODES + "）已用尽：仅返回已发现的节点，未枚举的路径未计入；请缩小 depth 或分方向查询。");
        }
        if (res.cyclesTotal > ImpactPathsAnalyzer.MAX_CYCLES || res.unresolvedTotal > ImpactPathsAnalyzer.MAX_UNRESOLVED
            || res.entryPointsTotal > ImpactPathsAnalyzer.MAX_ENTRY_POINTS) {
            risks.add("cycles/unresolved/entry_points 列表已按上限截断，counts 中的总数才是完整计数。");
        }
        if (res.roots.size() > 1) {
            risks.add("名称匹配到 " + res.roots.size() + " 个根方法（可能同名/重载/多类）：已按多根分别展开，paths 中的 root 字段标明来源根。");
        }
        if (!indexFresh) {
            risks.add("索引状态=" + indexStamp.get("state") + "（非 fresh 或正在刷新）：当前结果可能过期或缺少最新调用边；请查看 index/job_id，等待刷新成功后重试。");
        }
        if (res.entryPointsTotal > 0) {
            risks.add("entry_points 来自现有 api_routes、方法注解（@Scheduled/@EventListener/@*Listener 等）与 test_mappings（类级、仅表示可能相关测试类）；未命中的入口可能由框架/动态注册产生，不代表没有入口。");
        }
        if (!"callees".equals(direction) && !res.roots.isEmpty() && res.entryPointsTotal == 0) {
            risks.add("未发现已知入口（api_routes 绑定、@Scheduled/@EventListener 等注解、test_mappings 命名映射）：可能该链上游是普通公开方法/框架动态注册的入口，不代表没有入口；可提高 depth 或向更上游继续查。");
        }
        if ("callees".equals(direction)) {
            risks.add("direction=callees 只列被调方，不包含入口归类（entry_points 仅在 callers/both 返回）。");
        }
        if (res.roots.isEmpty()) {
            risks.add("name/symbol_id 未匹配到索引内任何方法/类：不能据此得出无影响，请核对符号写法、是否已索引以及是否只是字段/类级引用（可改用 mode=references/precheck）。");
        }
        risks.addAll(res.notes);

        // ---- answer ----
        StringBuilder ans = new StringBuilder();
        if (res.roots.isEmpty()) {
            ans.append("未解析到名为 ").append(requestedLabel).append(" 的方法/类（索引内无匹配）。这不代表没有影响：请核对符号名或先重建索引，并用 verify 的 git grep 复核。");
        } else {
            List<String> rootList = res.roots;
            String rootsText = rootList.size() <= 3 ? String.join("、", rootList)
                : String.join("、", rootList.subList(0, 3)) + " 等 " + rootList.size() + " 个";
            ans.append("jcode_impact paths（").append(direction).append("，depth=").append(res.depth).append("）：根 ").append(rootsText)
                .append(" 在已发现子图中可达 ").append(total).append(" 条最短路径（含根节点）");
            if (summaryOnly) {
                // #35：summary_only 不展开 paths 明细，counts.returned/paths_returned 为 0；answer 不得再声称“本页返回 N 条”。
                ans.append("；摘要模式（summary_only=true）不返回 paths 明细（counts.returned=0），去掉 summary_only 后用同一参数或 next.cursor 展开");
            } else {
                ans.append("，本页返回 ").append(returned).append(" 条");
            }
            ans.append("；exact 边 ").append(exactEdges).append(" 条、inferred 边 ").append(inferredEdges)
                .append(" 条、name_only 边 ").append(nameOnlyEdges).append(" 条；未解析/歧义 ").append(res.unresolvedTotal)
                .append(" 条、环 ").append(res.cyclesTotal).append(" 处");
            if (!"callees".equals(direction)) ans.append("、入口 ").append(res.entryPointsTotal).append(" 个");
            ans.append("。");
            if (offset >= total && total > 0) {
                ans.append(" 该 offset 已超出 paths 总数（本页为空）；请去掉 cursor 重新查询。");
            }
            int reachableNonRoot = total - res.roots.size();
            boolean uncertain = nameOnlyEdges > 0 || res.unresolvedTotal > 0 || res.nodeBudgetHit || res.depthLimited || truncated;
            if (reachableNonRoot <= 0) {
                ans.append(" 除根节点外未发现可达调用关系；静态零命中不能作为无影响证明，请结合 risks 与 verify 复核。");
            } else if (uncertain) {
                ans.append(" 结果含名称级/未解析边或截断项，不能作为无影响证明；");
                if (summaryOnly) {
                    ans.append("请查看 risks 与 verify；摘要模式不返回 unresolved 明细，去掉 summary_only 后可查看。");
                } else {
                    ans.append("请查看 risks、unresolved 与 verify。");
                }
            } else if (!indexFresh) {
                ans.append(" 索引非 fresh：结果不可作为确定性影响结论，请先等待刷新。").append(facadeStaleAdvice(indexStamp));
            } else {
                ans.append(" 仅为静态调用图推理：反射/动态/未解析边不在图中，请按 risks 与 verify 复核后再下结论。");
            }
            if (res.nodeBudgetHit) {
                ans.append(" 节点预算（").append(ImpactPathsAnalyzer.MAX_NODES).append("）已用尽，请缩小 depth 或分 direction 查询。");
            }
        }
        String answer = ans.toString();

        // ---- 结构化输出 ----
        List<Map<String, Object>> pathsOut = new ArrayList<>();
        for (ImpactPathsAnalyzer.PathNode p : page) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("root", p.root());
            m.put("symbol", p.symbol());
            m.put("depth", p.depth());
            m.put("confidence", p.confidence());
            m.put("edges", edgeMaps(p.edges()));
            pathsOut.add(m);
        }
        List<Map<String, Object>> cyclesOut = new ArrayList<>();
        for (ImpactPathsAnalyzer.Cycle c : res.cycles) {
            Map<String, Object> m = new LinkedHashMap<>();
            List<String> syms = new ArrayList<>();
            if (!c.edges().isEmpty()) {
                syms.add(c.edges().get(0).from());
                for (ImpactPathsAnalyzer.Edge e : c.edges()) syms.add(e.to());
            }
            m.put("symbols", syms);
            m.put("edges", edgeMaps(c.edges()));
            cyclesOut.add(m);
        }
        List<Map<String, Object>> unresolvedOut = new ArrayList<>();
        for (ImpactPathsAnalyzer.Unresolved u : res.unresolved) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", u.from());
            m.put("name", u.name());
            m.put("reason", u.reason());
            m.put("candidates", u.candidates());
            m.put("file", u.file() == null ? JsonNull.INSTANCE : u.file());
            m.put("line", u.line());
            unresolvedOut.add(m);
        }
        List<Map<String, Object>> entryPointsOut = new ArrayList<>();
        for (ImpactPathsAnalyzer.EntryPoint e : res.entryPoints) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", e.kind());
            m.put("node", e.node());
            m.put("symbol", e.symbol());
            m.put("detail", e.detail());
            m.put("file", e.file() == null ? JsonNull.INSTANCE : e.file());
            m.put("line", e.line());
            entryPointsOut.add(m);
        }

        // ---- counts / report ----
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", total);
        counts.put("returned", returned);
        counts.put("has_more", hasMore);
        counts.put("paths_total", total);
        // summary_only 不展开明细：returned 恒为 0（与其它 facade 的约定一致），total/has_more 保留可展开总量。
        counts.put("returned", summaryOnly ? 0 : returned);
        counts.put("paths_returned", summaryOnly ? 0 : returned);
        counts.put("roots_count", res.roots.size());
        counts.put("direction", direction);
        counts.put("depth", res.depth);
        counts.put("edges", allEdges.size());
        counts.put("exact_edges", exactEdges);
        counts.put("inferred_edges", inferredEdges);
        counts.put("name_only_edges", nameOnlyEdges);
        counts.put("unresolved", res.unresolvedTotal);
        counts.put("cycles", res.cyclesTotal);
        counts.put("entry_points", res.entryPointsTotal);
        counts.put("boundary_nodes", res.boundaryNodes.size());
        counts.put("node_budget", ImpactPathsAnalyzer.MAX_NODES);
        counts.put("node_budget_hit", res.nodeBudgetHit);
        counts.put("depth_limited", res.depthLimited);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("offset", offset);
        report.put("limit", limit);
        report.put("returned", returned);
        report.put("total", total);
        report.put("has_more", hasMore);
        report.put("next_offset", hasMore ? Integer.valueOf(offset + returned) : JsonNull.INSTANCE);
        report.put("stop_reason", truncatedReason);
        report.put("truncated_reason", truncatedReason);
        report.put("node_budget_hit", res.nodeBudgetHit);
        report.put("depth_limited", res.depthLimited);
        report.put("boundary_nodes_count", res.boundaryNodes.size());
        report.put("cycles_total", res.cyclesTotal);
        report.put("unresolved_total", res.unresolvedTotal);
        report.put("entry_points_total", res.entryPointsTotal);

        // ---- envelope ----
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("answer", answer);
        if (!summaryOnly) {
            envelope.put("evidence", evidence);
            if (evidence.size() < evidenceTotal) {
                envelope.put("evidence_truncated", true);
                envelope.put("evidence_total", evidenceTotal);
                envelope.put("evidence_omitted", evidenceTotal - evidence.size());
                envelope.put("evidence_note", "仅展示本页前 5 条影响路径证据；完整路径见 paths/report，可用 next.cursor 翻页。");
            } else if (evidence.isEmpty()) {
                envelope.put("evidence_note", "本页没有可引用的调用点证据（根节点本身或可调用路径为空）；这不代表没有影响，请结合 risks/verify。");
            }
        }
        envelope.put("counts", counts);
        if (!summaryOnly) {
            envelope.put("paths", pathsOut);
            envelope.put("entry_points", entryPointsOut);
            envelope.put("cycles", cyclesOut);
            envelope.put("unresolved", unresolvedOut);
            if (res.depthLimited) envelope.put("boundary_nodes", res.boundaryNodes);
        }
        envelope.put("risks", risks);
        envelope.put("verify", verify);
        envelope.put("next", hasMore ? Map.of("cursor", encodeFacadeCursor("jcode_impact", offset + returned, queryHash)) : JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        if (indexNotice != null) envelope.put("index_notice", indexNotice);
        envelope.put("truncated", truncated);
        envelope.put("truncated_reason", truncatedReason);
        if (summaryOnly) {
            envelope.put("expanded", false);
            envelope.put("detail_omitted", true);
        } else {
            envelope.put("report", report);
        }
        return envelope;
    }

    private Map<String, Object> buildImpactTests(JsonObject args, AutoRefreshOutcome refreshOutcome,
                                                 boolean pendingAutoRefresh, boolean summaryOnly, boolean verbose,
                                                 int offset, String queryHash) throws Exception {
        for (String legacy : List.of("class_name", "symbol_name", "interface_name", "method_name", "symbol_id")) {
            if (args.has(legacy) && !args.get(legacy).isJsonNull()) {
                throw new IllegalArgumentException("jcode_impact tests 不再接受参数 " + legacy
                    + "：请改用 name（方法/类/限定名）或 files[]/base/head 指定改动范围");
            }
        }
        if (args.has("direction") && !args.get("direction").isJsonNull()) {
            throw new IllegalArgumentException("jcode_impact tests 固定沿调用者方向（测试→改动），不使用 direction；请去掉该参数");
        }
        String name = firstNonBlank(args, "name");
        List<String> files = new ArrayList<>();
        if (args.has("files") && !args.get("files").isJsonNull()) {
            if (!args.get("files").isJsonArray()) {
                throw new IllegalArgumentException("jcode_impact tests 的 files 需要字符串数组");
            }
            for (JsonElement el : args.getAsJsonArray("files")) {
                if (el == null || el.isJsonNull()) continue;
                if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("jcode_impact tests 的 files 每项需要字符串路径");
                }
                files.add(el.getAsString());
            }
        }
        String base = null;
        if (args.has("base") && !args.get("base").isJsonNull()) {
            base = args.get("base").getAsString().trim();
            if (base.isEmpty()) base = null;
        }
        String head = null;
        if (args.has("head") && !args.get("head").isJsonNull()) {
            head = args.get("head").getAsString().trim();
            if (head.isEmpty()) head = null;
        }
        int depth = 3;
        if (args.has("depth") && !args.get("depth").isJsonNull()) depth = args.get("depth").getAsInt();
        if (depth < 0) {
            throw new IllegalArgumentException("jcode_impact tests 的 depth 需在 0–5（收到 " + depth + "）");
        }
        if (depth > ImpactTestsAnalyzer.MAX_DEPTH) depth = ImpactTestsAnalyzer.MAX_DEPTH;
        int maxChanges = 20;
        if (args.has("max_changes") && !args.get("max_changes").isJsonNull()) maxChanges = args.get("max_changes").getAsInt();
        if (maxChanges < 1) {
            throw new IllegalArgumentException("jcode_impact tests 的 max_changes 需在 1–50（收到 " + maxChanges + "）");
        }
        if (maxChanges > ImpactTestsAnalyzer.MAX_CHANGES) maxChanges = ImpactTestsAnalyzer.MAX_CHANGES;
        int limit = 5;
        if (args.has("limit") && !args.get("limit").isJsonNull()) limit = args.get("limit").getAsInt();
        if (limit < 1) limit = 1;
        if (limit > 200) limit = 200;
        if (offset < 0) offset = 0;

        ProjectContext ctx = resolveProject(args);
        ImpactTestsAnalyzer.Result res = new ImpactTestsAnalyzer().analyze(ctx.storage(),
            ctx.config().getProjectRoot(), name, files, base, head, depth, maxChanges);
        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        boolean indexFresh = Boolean.TRUE.equals(indexStamp.get("fresh"));
        Map<String, Object> indexNotice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);

        int total = res.tests.size();
        int maxTake = Math.min(limit, Math.max(0, total - offset));
        int budget = Math.min(config.getMaxResultBytes(), 12288);
        if (args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            int requested = args.get("max_result_bytes").getAsInt();
            if (requested >= 1024) budget = Math.min(requested, config.getMaxResultBytes());
        }
        if (budget < 1024) budget = 1024;
        int take = maxTake;
        Map<String, Object> envelope = null;
        for (;;) {
            envelope = buildImpactTestsEnvelope(res, offset, limit, take, total, summaryOnly, verbose,
                pendingAutoRefresh, refreshOutcome, indexStamp, indexFresh, queryHash, indexNotice);
            if (take <= 1 || summaryOnly) break;
            String json = FACADE_GSON.toJson(envelope);
            if (json.getBytes(StandardCharsets.UTF_8).length <= budget) break;
            take--;
        }
        return envelope;
    }

    private Map<String, Object> buildImpactTestsEnvelope(ImpactTestsAnalyzer.Result res, int offset, int limit, int take,
                                                         int total, boolean summaryOnly, boolean verbose,
                                                         boolean pendingAutoRefresh, AutoRefreshOutcome refreshOutcome,
                                                         Map<String, Object> indexStamp, boolean indexFresh, String queryHash,
                                                         Map<String, Object> indexNotice) {
        int maxTake = Math.min(limit, Math.max(0, total - offset));
        int returned = Math.min(take, Math.max(0, total - offset));
        List<ImpactTestsAnalyzer.TestPath> page = returned <= 0 ? List.of() : res.tests.subList(offset, offset + returned);
        boolean byteTrimmed = returned < maxTake;
        boolean hasMore = offset + returned < total;
        boolean weakTrimmed = res.weakCandidatesTotal > res.weakCandidates.size();
        boolean truncated = byteTrimmed || hasMore || res.changesTruncated || res.nodeBudgetHit || res.depthLimited || weakTrimmed;
        String truncatedReason;
        if (byteTrimmed) truncatedReason = "byte_budget";
        else if (hasMore) truncatedReason = "limit";
        else if (res.changesTruncated) truncatedReason = "changes_truncated";
        else if (res.nodeBudgetHit) truncatedReason = "node_budget";
        else if (res.depthLimited) truncatedReason = "depth_limit";
        else if (weakTrimmed) truncatedReason = "weak_candidates_truncated";
        else truncatedReason = "";

        // ---- evidence：本页每个强关联测试一条最靠近改动符号的调用点 ----
        List<Map<String, Object>> evidenceAll = new ArrayList<>();
        LinkedHashSet<String> evKeys = new LinkedHashSet<>();
        for (ImpactTestsAnalyzer.TestPath t : page) {
            if (t.covers().isEmpty()) continue;
            ImpactTestsAnalyzer.Cover primary = t.covers().get(0);
            if (primary.edges().isEmpty()) {
                String key = t.file() + ":" + t.line() + ":" + t.test();
                if (!evKeys.add(key)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("file", t.file() == null ? JsonNull.INSTANCE : t.file());
                item.put("line", t.line());
                item.put("symbol", t.test());
                item.put("kind", "impact_test_path");
                item.put("note", "变更的测试方法本身 · " + primary.bucket() + " · " + primary.confidence());
                evidenceAll.add(item);
                continue;
            }
            ImpactPathsAnalyzer.Edge last = primary.edges().get(primary.edges().size() - 1);
            String key = last.file() + ":" + last.line() + ":" + t.test();
            if (!evKeys.add(key)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file", last.file() == null ? JsonNull.INSTANCE : last.file());
            item.put("line", last.line());
            item.put("symbol", t.test());
            item.put("kind", "impact_test_path");
            item.put("note", "depth " + primary.depth() + " · " + last.kind() + " · " + primary.confidence()
                + " · changed " + primary.changedSymbol());
            evidenceAll.add(item);
        }
        int evidenceTotal = evidenceAll.size();
        List<Map<String, Object>> evidence = evidenceTotal > 5 ? new ArrayList<>(evidenceAll.subList(0, 5)) : evidenceAll;

        // ---- verify：最多 2 条，能复现的证据优先于结论 ----
        List<String> verify = new ArrayList<>();
        String firstChangedSimple = null;
        for (ImpactTestsAnalyzer.Change c : res.changes) {
            if ("method".equals(c.kind)) {
                firstChangedSimple = ImpactPathsAnalyzer.simpleMethodName(c.symbol);
                break;
            }
        }
        if (firstChangedSimple != null && !firstChangedSimple.isBlank()) {
            verify.add("git grep -n -F '" + firstChangedSimple.replace("'", "'\\''") + "'");
        }
        Object readFile = null;
        Object readLine = null;
        if (!evidence.isEmpty()) {
            readFile = evidence.get(0).get("file");
            readLine = evidence.get(0).get("line");
        } else if (!res.tests.isEmpty()) {
            readFile = res.tests.get(0).file();
            readLine = res.tests.get(0).line();
        } else if (!res.changes.isEmpty()) {
            readFile = res.changes.get(0).file;
            readLine = res.changes.get(0).line;
        }
        if (readFile instanceof String rf && !rf.isBlank() && readLine instanceof Number n && n.intValue() > 0) {
            verify.add("read " + rf + ":" + n.intValue());
        }
        if (verify.size() > 2) verify = new ArrayList<>(verify.subList(0, 2));

        int nameOnlyWeak = 0;
        int namePatternWeak = 0;
        for (Map<String, Object> w : res.weakCandidates) {
            Object b = w.get("bucket");
            if ("name_only_path".equals(b)) nameOnlyWeak++;
            else if ("name_pattern".equals(b)) namePatternWeak++;
        }
        int inferredCovers = 0;
        for (ImpactTestsAnalyzer.TestPath t : res.tests) {
            for (ImpactTestsAnalyzer.Cover cv : t.covers()) {
                if ("inferred".equals(cv.confidence())) inferredCovers++;
            }
        }

        // ---- risks：固定边界 + 本次结果的条件风险 ----
        List<String> risks = new ArrayList<>();
        risks.add("静态调用图只覆盖索引内 calls 表与可解析虚派发：反射、动态代理、字符串/SpEL/配置驱动调用与容器事件总线不产生边；零命中不能作为“不会影响测试”的证明。");
        risks.add("测试识别仅覆盖 Java 方法上的 @Test/@ParameterizedTest/@RepeatedTest/@TestFactory/@TestTemplate（JUnit 4/5，含 @Nested 嵌套类上的方法；test_class 使用可运行的 Outer$Inner 全限定名）；@BeforeEach/@AfterEach/@BeforeAll/@AfterAll/@Before/@After/@BeforeClass/@AfterClass 生命周期方法变更会映射到所属类（含 @Nested 嵌套类与子类）的 @Test 方法；其他框架、动态生成测试或未被索引的测试不识别。");
        risks.add("jcode_impact tests 不推断 MockMvc 路由字符串、配置键、Bean 名称到测试的语义关联；类级/字段级改动不进入调用图，只在 changes[] 中列出并标 no_test_found/weak_only。");
        if (nameOnlyWeak > 0) {
            risks.add("weak_candidates[] 中有 " + nameOnlyWeak + " 条 name_only_path（名称级调用边）：仅按简单名唯一匹配到候选，可能误连同名不同类的方法；未计入 tests[]，请按 file:line 自行复核。");
        }
        if (namePatternWeak > 0) {
            risks.add("weak_candidates[] 中有 " + namePatternWeak + " 条 name_pattern：仅来自测试类名推断（NAME_PATTERN），未验证任何调用关系，不能当作关联证据。");
        }
        if (inferredCovers > 0) {
            risks.add("tests[].covers 中有 " + inferredCovers + " 条覆盖路径的置信度为 inferred（interface_impl/override 按同名+参数类型推断，或按字段声明类型解析接收者）；泛型/varargs/桥方法/跨模块可能误判或遗漏。");
        }
        if (res.changesTruncated) {
            risks.add("变更符号共 " + res.changesTotal + " 个，超过 max_changes=" + res.changes.size()
                + "，仅分析了前 " + res.changes.size() + " 个；其余变更未分析，不能据此跳过测试。");
        }
        if (res.nodeBudgetHit) {
            risks.add("调用图节点预算（" + ImpactPathsAnalyzer.MAX_NODES + "）已用尽：只返回已发现的测试，未枚举路径可能遗漏测试；请缩小变更范围或减少 depth 后重试。");
        }
        if (res.depthLimited) {
            risks.add("深度截断（depth=" + res.depth + "）：boundary_nodes 中 " + res.boundaryNodes.size()
                + " 个节点仍有更上游调用未展开，测试可能位于更外层调用方；可提高 depth（上限 5）。");
        }
        if (weakTrimmed) {
            risks.add("weak_candidates 共 " + res.weakCandidatesTotal + " 条，超过上限 " + ImpactTestsAnalyzer.MAX_WEAK_CANDIDATES
                + " 只返回前 " + res.weakCandidates.size() + " 条；弱候选不计入 tests[]。");
        }
        if (!indexFresh) {
            risks.add("索引状态=" + indexStamp.get("state") + "（非 fresh 或正在刷新）：当前判断可能过期或缺少最新调用边/测试注解；请查看 index/job_id，等待刷新成功后重试。");
        }
        if (res.changesTotal == 0) {
            risks.add("没有可分析的变更符号（或 name/files 未匹配索引内符号）：请确认改动范围、索引状态，以及是否提供 name/files[]/base/head。");
        }
        risks.addAll(res.notes);

        // ---- answer：先结论，summary_only 不得声称“本页返回 N 条”（#35 的教训） ----
        int methodCount = 0;
        int fieldCount = 0;
        int classCount = 0;
        for (ImpactTestsAnalyzer.Change c : res.changes) {
            if ("method".equals(c.kind)) methodCount++;
            else if ("field".equals(c.kind)) fieldCount++;
            else classCount++;
        }
        StringBuilder ans = new StringBuilder();
        ans.append("jcode_impact tests：");
        if (res.changesTotal == 0) {
            ans.append("没有可分析的变更符号（未解析到改动方法，或未识别到索引内源码变更）。未发现与这些改动关联的测试，不能据此跳过测试。请核对 name/files[]/base/head 与索引状态，并按 risks/verify 复核。");
        } else {
            int analyzed = res.changes.size();
            if (res.changesTruncated) {
                ans.append("命中 ").append(res.changesTotal).append(" 个变更符号；受 max_changes=").append(analyzed)
                    .append(" 上限仅分析前 ").append(analyzed).append(" 个（方法 ").append(methodCount)
                    .append("、字段 ").append(fieldCount).append("、类 ").append(classCount).append("），其余 ")
                    .append(res.changesTotal - analyzed).append(" 个未纳入本次测试选择（提高 max_changes，上限 ")
                    .append(ImpactTestsAnalyzer.MAX_CHANGES).append("，可纳入剩余变更）；本次调用图最多展开 ")
                    .append(res.depth).append(" 跳。");
            } else {
                ans.append("分析 ").append(analyzed).append(" 个变更符号（方法 ").append(methodCount)
                    .append("、字段 ").append(fieldCount).append("、类 ").append(classCount)
                    .append("）；本次调用图最多展开 ").append(res.depth).append(" 跳。");
            }
            if (total == 0) {
                ans.append("未发现与这些改动关联的测试，不能据此跳过测试。");
                if (res.weakCandidatesTotal > 0) {
                    ans.append(" 存在 ").append(res.weakCandidatesTotal).append(" 个弱候选（未计入 tests[]")
                        .append(summaryOnly ? "；摘要模式不返回明细" : "，见 weak_candidates").append("）。");
                }
            } else {
                ans.append("强关联测试 ").append(total).append(" 个（direct ").append(res.directTests).append("、transitive ")
                    .append(res.transitiveTests).append("）");
                if (summaryOnly) {
                    ans.append("；摘要模式（summary_only=true）不返回 tests 明细（counts.returned=0），去掉 summary_only 后用同一参数或 next.cursor 展开");
                } else {
                    ans.append("，本页返回 ").append(returned).append(" 条");
                }
                ans.append("。");
                if (offset >= total) {
                    ans.append(" 该 offset 已超出 tests 总数（本页为空）；请去掉 cursor 重新查询。");
                }
            }
            ans.append(res.changesTruncated ? " 已分析集合的变更状态：covered " : " 变更状态：covered ")
                .append(res.coveredChanges).append("、weak_only ").append(res.weakOnlyChanges)
                .append("、no_test_found ").append(res.uncoveredChanges).append("。");
            ans.append(" 弱候选 ").append(res.weakCandidatesTotal).append(" 个（不计入 tests[]，不能当作关联证据）；");
            if (summaryOnly) {
                ans.append("预计建议命令 ").append(res.suggestedCommands.size())
                    .append(" 条（摘要模式不返回，去掉 summary_only 后查看 suggested_commands；仅建议，未执行）。");
            } else {
                ans.append("建议命令 ").append(res.suggestedCommands.size()).append(" 条（仅建议，未执行）。");
            }
            if (!indexFresh) {
                ans.append(" 索引非 fresh：结果不可作为确定性结论，请先等待刷新。").append(facadeStaleAdvice(indexStamp));
            } else if (truncated) {
                ans.append(" 结果有截断（").append(truncatedReason).append("），不代表全部受影响测试；");
                if (summaryOnly) {
                    ans.append("请查看 risks；去掉 summary_only 后可查看 report 与 tests 明细。");
                } else {
                    ans.append("请查看 risks 与 report。");
                }
            } else {
                ans.append(" 仅为静态调用图推理，请按 risks 与 verify 复核后再决定运行范围。");
            }
        }
        String answer = ans.toString();

        // ---- structured lists ----
        List<Map<String, Object>> testsOut = new ArrayList<>();
        for (ImpactTestsAnalyzer.TestPath t : page) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("test", t.test());
            m.put("test_class", t.testClass());
            m.put("method", t.method());
            m.put("file", t.file() == null ? JsonNull.INSTANCE : t.file());
            m.put("line", t.line());
            m.put("selector", t.selector());
            m.put("bucket", t.bucket());
            m.put("confidence", t.confidence());
            m.put("depth", t.depth());
            List<Map<String, Object>> coversOut = new ArrayList<>();
            for (ImpactTestsAnalyzer.Cover cv : t.covers()) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("changed_symbol", cv.changedSymbol());
                cm.put("bucket", cv.bucket());
                cm.put("confidence", cv.confidence());
                cm.put("depth", cv.depth());
                cm.put("reason", cv.reason());
                cm.put("edges", edgeMaps(cv.edges()));
                coversOut.add(cm);
            }
            m.put("covers", coversOut);
            testsOut.add(m);
        }
        List<Map<String, Object>> changesOut = new ArrayList<>();
        for (ImpactTestsAnalyzer.Change c : res.changes) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", c.symbol);
            m.put("kind", c.kind);
            m.put("file", c.file == null ? JsonNull.INSTANCE : c.file);
            m.put("line", c.line);
            m.put("status", c.status);
            if ("method".equals(c.kind)) m.put("covered_by_tests", c.coveredByTests);
            changesOut.add(m);
        }
        List<Map<String, Object>> weakOut = new ArrayList<>();
        for (Map<String, Object> w : res.weakCandidates) {
            Map<String, Object> m = new LinkedHashMap<>(w);
            Object edges = m.get("edges");
            if (edges instanceof List<?> l) {
                List<ImpactPathsAnalyzer.Edge> es = new ArrayList<>();
                boolean isEdges = true;
                for (Object o : l) {
                    if (o instanceof ImpactPathsAnalyzer.Edge e) es.add(e);
                    else {
                        isEdges = false;
                        break;
                    }
                }
                if (isEdges) m.put("edges", edgeMaps(es));
            }
            weakOut.add(m);
        }
        List<Map<String, Object>> commandsOut = new ArrayList<>(res.suggestedCommands);

        // ---- counts ----
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", total);
        counts.put("returned", summaryOnly ? 0 : returned);
        counts.put("has_more", hasMore);
        counts.put("tests_total", total);
        counts.put("tests_returned", summaryOnly ? 0 : returned);
        counts.put("direct", res.directTests);
        counts.put("transitive", res.transitiveTests);
        counts.put("weak_candidates_total", res.weakCandidatesTotal);
        counts.put("weak_candidates_returned", summaryOnly ? 0 : res.weakCandidates.size());
        counts.put("changes_total", res.changesTotal);
        counts.put("changes_analyzed", res.changes.size());
        counts.put("changes_listed", res.changes.size());
        counts.put("changes_truncated", res.changesTruncated);
        counts.put("covered_changes", res.coveredChanges);
        counts.put("weak_only_changes", res.weakOnlyChanges);
        counts.put("uncovered_changes", res.uncoveredChanges);
        counts.put("depth_limited", res.depthLimited);
        counts.put("node_budget", ImpactPathsAnalyzer.MAX_NODES);
        counts.put("node_budget_hit", res.nodeBudgetHit);
        counts.put("boundary_nodes", res.boundaryNodes.size());

        // ---- report ----
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("offset", offset);
        report.put("limit", limit);
        report.put("returned", returned);
        report.put("total", total);
        report.put("has_more", hasMore);
        report.put("next_offset", hasMore ? offset + returned : -1);
        report.put("stop_reason", hasMore ? "limit" : (byteTrimmed ? "byte_budget" : "last_page"));
        report.put("truncated_reason", truncatedReason);
        report.put("node_budget_hit", res.nodeBudgetHit);
        report.put("depth_limited", res.depthLimited);
        report.put("changes_total", res.changesTotal);
        report.put("changes_analyzed", res.changes.size());
        report.put("changes_listed", res.changes.size());
        report.put("changes_truncated", res.changesTruncated);
        report.put("weak_candidates_total", res.weakCandidatesTotal);
        report.put("suggested_commands_count", res.suggestedCommands.size());

        // ---- envelope ----
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("answer", answer);
        if (!summaryOnly) {
            envelope.put("evidence", evidence);
            if (evidence.size() < evidenceTotal) {
                envelope.put("evidence_truncated", true);
                envelope.put("evidence_total", evidenceTotal);
                envelope.put("evidence_omitted", evidenceTotal - evidence.size());
                envelope.put("evidence_note", "仅展示本页前 5 条测试关联证据；完整路径见 tests[].covers/reason，可用 next.cursor 翻页。");
            } else if (evidence.isEmpty()) {
                envelope.put("evidence_note", "本页没有可引用的测试调用点证据；这不代表没有关联测试，请结合 tests/weak_candidates/risks/verify。");
            }
        }
        envelope.put("counts", counts);
        if (!summaryOnly) {
            envelope.put("tests", testsOut);
            envelope.put("changes", changesOut);
            envelope.put("weak_candidates", weakOut);
            envelope.put("suggested_commands", commandsOut);
            if (res.depthLimited) envelope.put("boundary_nodes", res.boundaryNodes);
        }
        envelope.put("risks", risks);
        envelope.put("verify", verify);
        envelope.put("next", hasMore ? Map.of("cursor", encodeFacadeCursor("jcode_impact", offset + returned, queryHash)) : JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        if (indexNotice != null) envelope.put("index_notice", indexNotice);
        envelope.put("truncated", truncated);
        envelope.put("truncated_reason", truncatedReason);
        if (summaryOnly) {
            envelope.put("expanded", false);
            envelope.put("detail_omitted", true);
        } else {
            envelope.put("report", report);
        }
        return envelope;
    }

    // ============================================================= C3：trace_config_chain / jcode_config chain

    /**
     * 底层工具 trace_config_chain：配置项 → 绑定字段 → 静态读取点 → 调用图 → 注解行为入口。
     * chains 的分页与字节预算由 OutputShaper 按原始 limit 负责（此处返回全量 raw）。
     */
    private Map<String, Object> callTraceConfigChain(JsonObject args) throws Exception {
        String rawKey = firstNonBlank(args, "config_key", "key", "name");
        if (rawKey == null) throw new IllegalArgumentException("trace_config_chain 需要 config_key（或 key/name）");
        String direction = "callers";
        if (args.has("direction") && !args.get("direction").isJsonNull() && args.get("direction").isJsonPrimitive()) {
            String d = args.get("direction").getAsString().trim().toLowerCase(Locale.ROOT);
            if (!d.isEmpty()) direction = d;
        }
        if (!direction.equals("callers") && !direction.equals("callees") && !direction.equals("both")) {
            throw new IllegalArgumentException("trace_config_chain 的 direction 仅支持 callers|callees|both（收到 " + direction + "）");
        }
        int depth = ConfigBehaviorAnalyzer.DEFAULT_DEPTH;
        if (args.has("depth") && !args.get("depth").isJsonNull()) depth = args.get("depth").getAsInt();
        if (depth < 0) throw new IllegalArgumentException("trace_config_chain 的 depth 需在 0–5（收到 " + depth + "）");
        if (depth > ConfigBehaviorAnalyzer.MAX_DEPTH) depth = ConfigBehaviorAnalyzer.MAX_DEPTH;
        ProjectContext ctx = resolveProject(args);
        ConfigBehaviorAnalyzer.Result res = ConfigBehaviorAnalyzer.analyze(ctx.storage(), rawKey, direction, depth);
        return ConfigBehaviorAnalyzer.toRawMap(res);
    }

    /**
     * core 档 jcode_config(mode:"chain")：answer-first 信封（answer/evidence/verify/next/index/counts/report + 明细），
     * summary_only 时不展开 chains/evidence/report；分页与字节预算沿用 OutputShaper 对 trace_config_chain 的底层整形。
     */
    private Map<String, Object> buildConfigChain(JsonObject args, AutoRefreshOutcome refreshOutcome, boolean pendingAutoRefresh,
                                                 boolean summaryOnly, boolean verbose, int offset, String queryHash) throws Exception {
        String rawKey = firstNonBlank(args, "config_key", "key", "name");
        if (rawKey == null) throw new IllegalArgumentException("jcode_config chain 需要 config_key（或 key/name）");
        String direction = "callers";
        if (args.has("direction") && !args.get("direction").isJsonNull() && args.get("direction").isJsonPrimitive()) {
            String d = args.get("direction").getAsString().trim().toLowerCase(Locale.ROOT);
            if (!d.isEmpty()) direction = d;
        }
        if (!direction.equals("callers") && !direction.equals("callees") && !direction.equals("both")) {
            throw new IllegalArgumentException("jcode_config chain 的 direction 仅支持 callers|callees|both（收到 " + direction + "）");
        }
        int depth = ConfigBehaviorAnalyzer.DEFAULT_DEPTH;
        if (args.has("depth") && !args.get("depth").isJsonNull()) depth = args.get("depth").getAsInt();
        if (depth < 0) throw new IllegalArgumentException("jcode_config chain 的 depth 需在 0–5（收到 " + depth + "）");
        if (depth > ConfigBehaviorAnalyzer.MAX_DEPTH) depth = ConfigBehaviorAnalyzer.MAX_DEPTH;
        int limit = ConfigBehaviorAnalyzer.DEFAULT_LIMIT;
        if (args.has("limit") && !args.get("limit").isJsonNull()) limit = args.get("limit").getAsInt();
        if (limit < 1) throw new IllegalArgumentException("参数无效: limit 必须是正整数");
        if (limit > ConfigBehaviorAnalyzer.MAX_LIMIT) limit = ConfigBehaviorAnalyzer.MAX_LIMIT;
        if (offset < 0) offset = 0;

        Map<String, Object> indexStamp = facadeIndexStamp(args, pendingAutoRefresh, refreshOutcome);
        boolean indexFresh = Boolean.TRUE.equals(indexStamp.get("fresh"));
        Map<String, Object> indexNotice = facadeIndexNotice(args, pendingAutoRefresh, refreshOutcome);

        ProjectContext ctx = resolveProject(args);
        ConfigBehaviorAnalyzer.Result res = ConfigBehaviorAnalyzer.analyze(ctx.storage(), rawKey, direction, depth);

        JsonObject shapeArgs = new JsonObject();
        shapeArgs.addProperty("offset", offset);
        shapeArgs.addProperty("limit", limit);
        shapeArgs.addProperty("detail", verbose ? "full" : "compact");
        if (args.has("fields") && !args.get("fields").isJsonNull()) shapeArgs.add("fields", args.get("fields"));
        int budget = Math.min(config.getMaxResultBytes(), verbose ? config.getMaxResultBytes() : 12288);
        if (args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            int requested = args.get("max_result_bytes").getAsInt();
            if (requested >= 1024) budget = Math.min(requested, config.getMaxResultBytes());
        }
        if (budget < 1024) budget = 1024;
        shapeArgs.addProperty("max_result_bytes", budget);

        Map<String, Object> shaped = OutputShaper.shape("trace_config_chain", ConfigBehaviorAnalyzer.toRawMap(res), shapeArgs, config.getMaxResultBytes());

        int total = res.chains.size();
        int returned = shaped.get("returned") instanceof Number n ? n.intValue() : 0;
        boolean hasMore = Boolean.TRUE.equals(shaped.get("has_more"));
        int nextOffset = shaped.get("next_offset") instanceof Number n ? n.intValue() : -1;
        String stopReason = shaped.get("stop_reason") instanceof String s ? s : null;
        int maxTake = Math.min(limit, Math.max(0, total - offset));
        boolean byteTrimmed = returned < maxTake;
        boolean truncated = byteTrimmed || hasMore || res.chainsTruncated || res.depthLimited || res.nodeBudgetHit;
        String truncatedReason;
        if (byteTrimmed) truncatedReason = "byte_budget";
        else if (hasMore) truncatedReason = "limit";
        else if (res.chainsTruncated) truncatedReason = "chains_truncated";
        else if (res.nodeBudgetHit) truncatedReason = "node_budget";
        else if (res.depthLimited) truncatedReason = "depth_limit";
        else truncatedReason = "";

        List<?> page = shaped.get("chains") instanceof List<?> l ? l : List.of();
        boolean hasMorePages = offset + returned < total;

        // ---- evidence：本页 chains 的读取点证据（最多 5 条）----
        List<Map<String, Object>> evidenceAll = new ArrayList<>();
        Set<String> evKeys = new LinkedHashSet<>();
        for (Object o : page) {
            if (!(o instanceof Map<?, ?> cm)) continue;
            Object stepsObj = cm.get("steps");
            if (!(stepsObj instanceof List<?> steps) || steps.isEmpty() || !(steps.get(0) instanceof Map<?, ?> step)) continue;
            Object f = step.get("file");
            Object ln = step.get("line");
            Object rd = cm.get("reader");
            String method = rd instanceof Map<?, ?> rm && rm.get("method") instanceof String ms ? ms : "";
            String evKey = (f == null ? "" : String.valueOf(f)) + ":" + (ln == null ? "" : String.valueOf(ln)) + ":" + method;
            if (!evKeys.add(evKey)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("file", f == null ? JsonNull.INSTANCE : f);
            item.put("line", ln instanceof Number n ? n.intValue() : 0);
            item.put("symbol", method);
            item.put("kind", "config_chain");
            StringBuilder note = new StringBuilder();
            if (cm.get("binding_ref") != null) note.append("binding_ref=").append(cm.get("binding_ref")).append(" · ");
            note.append("direction ").append(res.direction).append(" · depth ").append(cm.get("depth") == null ? res.depth : cm.get("depth"));
            if (cm.get("confidence") != null) note.append(" · ").append(cm.get("confidence"));
            if (cm.get("entry_point") instanceof Map<?, ?> ep) {
                note.append(" · entry ").append(String.valueOf(ep.get("kind")));
                Object det = ep.get("detail");
                if (det != null && !String.valueOf(det).isBlank()) note.append(" ").append(det);
            }
            item.put("note", note.toString());
            evidenceAll.add(item);
        }
        int evidenceTotal = evidenceAll.size();
        List<Map<String, Object>> evidence = evidenceTotal > 5 ? new ArrayList<>(evidenceAll.subList(0, 5)) : evidenceAll;

        // ---- verify：最多 2 条，能复现的证据优先于结论 ----
        List<String> verify = new ArrayList<>();
        String grepKey = null;
        if (!res.entries.isEmpty() && res.entries.get(0).get("key") instanceof String k1 && !k1.isBlank()) grepKey = k1;
        else if (!res.bindings.isEmpty() && res.bindings.get(0).get("config_key") instanceof String k2 && !k2.isBlank()) grepKey = k2;
        else grepKey = res.rawKey;
        if (grepKey != null && !grepKey.isBlank()) {
            verify.add("git grep -n -F '" + grepKey.replace("'", "'\\''") + "'");
        }
        Object readFile = null;
        Object readLine = null;
        if (!evidence.isEmpty()) {
            readFile = evidence.get(0).get("file");
            readLine = evidence.get(0).get("line");
        } else {
            for (Object o : res.bindings) {
                if (o instanceof Map<?, ?> bm && bm.get("file") instanceof String bf && !bf.isBlank()
                    && bm.get("line") instanceof Number bl && bl.intValue() > 0) {
                    readFile = bf;
                    readLine = bl;
                    break;
                }
            }
        }
        if (readFile instanceof String rf && !rf.isBlank() && readLine instanceof Number rn && rn.intValue() > 0) {
            verify.add("read " + rf + ":" + rn.intValue());
        }
        if (verify.size() > 2) verify = new ArrayList<>(verify.subList(0, 2));

        // ---- counts / report ----
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", total);
        counts.put("returned", summaryOnly ? 0 : returned);
        counts.put("has_more", hasMore);
        counts.put("chains_total", total);
        counts.put("chains_listed", res.chains.size());
        counts.put("chains_discovered", res.chainsDiscovered);
        counts.put("chains_truncated", res.chainsTruncated);
        counts.put("chains_returned", summaryOnly ? 0 : returned);
        counts.put("direction", res.direction);
        counts.put("depth", res.depth);
        counts.put("config_entries_total", res.entries.size());
        counts.put("bindings_total", res.bindingsTotal);
        counts.put("bindings_listed", res.bindings.size());
        counts.put("bindings_with_readers", res.bindingsWithReaders);
        counts.put("bindings_without_readers", res.bindingsWithoutReaders);
        counts.put("value_reads", res.valueReads);
        counts.put("getter_refs", res.getterRefs);
        counts.put("field_reads", res.fieldReads);
        counts.put("environment_reads", res.environmentReads);
        counts.put("gaps_total", res.gaps.size());
        counts.put("conditional_usages_total", res.conditionalUsages.size());
        counts.put("depth_limited", res.depthLimited);
        counts.put("node_budget", ImpactPathsAnalyzer.MAX_NODES);
        counts.put("node_budget_hit", res.nodeBudgetHit);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("offset", offset);
        report.put("limit", limit);
        report.put("returned", returned);
        report.put("total", total);
        report.put("has_more", hasMore);
        report.put("next_offset", hasMore ? nextOffset : JsonNull.INSTANCE);
        report.put("stop_reason", stopReason == null ? JsonNull.INSTANCE : stopReason);
        report.put("truncated_reason", truncatedReason);
        report.putAll(counts);
        report.put("coverage", ConfigBehaviorAnalyzer.COVERAGE);

        // ---- answer ----
        StringBuilder answer = new StringBuilder();
        answer.append("jcode_config chain（").append(res.direction).append("，depth=").append(res.depth).append("）：配置键 ")
            .append(res.rawKey).append("（规范化 ").append(res.normalizedKey).append("）命中配置项 ")
            .append(res.entries.size()).append(" 条、绑定 ").append(res.bindingsTotal).append(" 条（静态读取点 ")
            .append(res.valueReads).append(" 个：getter 调用 ").append(res.getterRefs).append("、字段直读 ")
            .append(res.fieldReads).append("、Environment 读取 ").append(res.environmentReads).append("）");
        if (res.bindingsTotal == 0 && res.entries.isEmpty()) {
            answer.append("。配置项与绑定均未命中。空结果不是「未使用」的证明：请核对键名/前缀与大小写、索引是否 fresh（旧索引可能尚未绑定），以及是否由 @ConfigurationPropertiesScan、第三方自动配置或自定义 Binder 消费；可按 gaps 与 verify 复核。");
        } else if (res.bindingsTotal == 0) {
            answer.append("。未匹配到任何 @ConfigurationProperties / @Value / Environment 静态绑定字段（仅有配置项条目，实际消费方不在 jcode_api 覆盖内）。该键可能未被静态消费、被共享前缀处理、或经自定义 Binder / 自动配置 / 占位符转发消费；不能据此判定为未使用，可查 audit_config_tree 或人工复核。");
        } else {
            if (res.valueReads == 0) {
                answer.append("。未找到静态读取点（value_reads=0）；0 不等于运行时未使用，见 gaps.no_static_reader 与各 binding 的 note。");
            } else {
                answer.append("。去重后强关联链路 ").append(res.chainsDiscovered).append(" 条");
                if (res.chainsTruncated) {
                    answer.append("（超过上限 ").append(ConfigBehaviorAnalyzer.MAX_CHAINS).append("，仅保留前 ").append(res.chains.size()).append(" 条参与分页；counts.chains_truncated=true）");
                }
                if (summaryOnly) {
                    answer.append("；摘要模式不返回 chains 明细（counts.returned=0），去掉 summary_only 后用同一参数或 next.cursor 展开。");
                } else {
                    answer.append("；本页返回 ").append(returned).append(" 条");
                    if (total > 0 && offset >= total) {
                        answer.append("（offset 已超出 chains 总数，本页为空；请去掉 cursor 重新查询）");
                    }
                    answer.append("。");
                }
            }
            answer.append(" gaps ").append(res.gaps.size()).append(" 条；conditional_usages ").append(res.conditionalUsages.size())
                .append(" 条（@ConditionalOnProperty 字面量关系，inferred，静态不能确认是否生效）。");
        }
        if (!indexFresh) {
            answer.append(" 索引非 fresh：结果可能过期，请先等待刷新。").append(facadeStaleAdvice(indexStamp));
        }
        if (truncated && !summaryOnly) {
            answer.append(" 结果有截断（").append(truncatedReason).append("）：chains 只是部分链路，请缩小 config_key 范围、降低 depth、去掉 fields 或增大 max_result_bytes/limit，并用 next.cursor 续取。");
        } else if (res.bindingsTotal > 0 && res.valueReads > 0 && !truncated) {
            answer.append(" 静态链路只到注解行为入口：配置项存在、绑定存在、字段被静态读取、运行时生效是不同层次，请按 gaps/verify 复核。");
        }
        if (!"callers".equals(res.direction)) {
            answer.append(" callees 方向的 entry_point.kind=config_reader 表示链路起点是配置读取方法本身（非注解行为入口）。");
        }

        // ---- envelope ----
        Map<String, Object> envelope = new LinkedHashMap<>();
        if (verbose && !summaryOnly) envelope.putAll(shaped);
        envelope.put("answer", answer.toString());
        if (!summaryOnly) {
            envelope.put("evidence", evidence);
            if (evidenceTotal > evidence.size()) {
                envelope.put("evidence_truncated", true);
                envelope.put("evidence_total", evidenceTotal);
                envelope.put("evidence_omitted", evidenceTotal - evidence.size());
                envelope.put("evidence_note", "仅展示本页前 5 条配置读取点证据；完整链路见 chains[].steps，可用 next.cursor 翻页。");
            } else if (evidence.isEmpty()) {
                envelope.put("evidence_note", "本页没有可引用的配置读取点证据（可能没有静态读取点或本页为空）；这不代表配置未被使用，请结合 bindings/gaps/verify。");
            }
        }
        envelope.put("counts", counts);
        if (!summaryOnly) {
            envelope.put("chains", shaped.get("chains"));
            envelope.put("config_entries", shaped.get("config_entries"));
            envelope.put("bindings", shaped.get("bindings"));
            envelope.put("conditional_usages", shaped.get("conditional_usages"));
            envelope.put("gaps", shaped.get("gaps"));
            envelope.put("coverage", shaped.get("coverage"));
            if (shaped.containsKey("notes")) envelope.put("notes", shaped.get("notes"));
        }
        envelope.put("verify", verify);
        // 摘要调用不消耗游标：next 指向当前 offset；明细调用才推进到 nextOffset
        int cursorOffset = summaryOnly ? offset : nextOffset;
        envelope.put("next", hasMore ? Map.of("cursor", encodeFacadeCursor("jcode_config", cursorOffset, queryHash)) : JsonNull.INSTANCE);
        envelope.put("index", indexStamp);
        if (indexNotice != null) envelope.put("index_notice", indexNotice);
        envelope.put("truncated", truncated);
        envelope.put("truncated_reason", truncatedReason);
        if (summaryOnly) {
            envelope.put("expanded", false);
            envelope.put("detail_omitted", true);
        } else {
            envelope.put("report", report);
        }
        return envelope;
    }

    private static List<Map<String, Object>> edgeMaps(List<ImpactPathsAnalyzer.Edge> edges) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ImpactPathsAnalyzer.Edge e : edges) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", e.from());
            m.put("to", e.to());
            m.put("kind", e.kind());
            m.put("confidence", e.confidence());
            m.put("file", e.file() == null ? JsonNull.INSTANCE : e.file());
            m.put("line", e.line());
            out.add(m);
        }
        return out;
    }

    private static String firstNonBlank(JsonObject args, String... keys) {
        for (String k : keys) {
            if (!args.has(k) || args.get(k).isJsonNull() || !args.get(k).isJsonPrimitive()) continue;
            String s = args.get(k).getAsString().trim();
            if (!s.isEmpty()) return s;
        }
        return null;
    }

    private static int toIntOr(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static int listSize(Map<String, Object> shaped, String key) {
        return shaped.get(key) instanceof List<?> l ? l.size() : 0;
    }

    private static int refListSize(Map<String, Object> shapedRefs) {
        return listSize(shapedRefs, "references");
    }

    private void appendPrecheckEvidence(List<Map<String, Object>> out, Map<String, Object> shaped, String key, String section) {
        for (Map<String, Object> ev : facadeEvidence(shaped, key)) {
            Map<String, Object> copy = new LinkedHashMap<>(ev);
            copy.put("section", section);
            out.add(copy);
        }
    }

    private void sendFacadeToolResult(JsonElement id, Object result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", id);
        JsonObject toolResult = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject textContent = new JsonObject();
        textContent.addProperty("type", "text");
        textContent.addProperty("text", FACADE_GSON.toJson(result));
        content.add(textContent);
        toolResult.add("content", content);
        response.add("result", toolResult);
        send(response);
    }

    private Map<String, Object> handleCoreIndexFacade(JsonObject args, String progressToken) throws Exception {
        String mode = args.has("mode") && !args.get("mode").isJsonNull() ? args.get("mode").getAsString().trim().toLowerCase(Locale.ROOT) : "status";
        boolean verbose = (args.has("verbose") && !args.get("verbose").isJsonNull() && args.get("verbose").getAsBoolean())
            || (args.has("detail") && !args.get("detail").isJsonNull() && "full".equalsIgnoreCase(args.get("detail").getAsString()));
        Map<String, Object> raw;
        String answer;
        if ("reindex".equals(mode)) {
            JsonObject callArgs = new JsonObject();
            if (args.has("project")) callArgs.add("project", args.get("project"));
            if (args.has("include_fields")) callArgs.add("include_fields", args.get("include_fields"));
            raw = callReindex(callArgs, progressToken);
            answer = raw.get("job_id") != null ? "已提交后台重建任务 " + raw.get("job_id") + "，用 jcode_index status（或 job_id）轮询进度。" : "重建请求未受理：" + raw.get("error");
        } else if ("status".equals(mode)) {
            raw = callIndexStatus(args);
            answer = "索引状态：" + raw.get("state") + "；" + String.valueOf(raw.get("index_commit_line") == null ? "" : raw.get("index_commit_line"));
        } else {
            throw new IllegalArgumentException("jcode_index 不支持的 mode: " + mode + "（status|reindex）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (verbose) out.putAll(raw);
        out.put("answer", answer);
        out.put("evidence", List.of());
        out.put("evidence_note", "索引状态/管理类响应不包含代码 evidence；请查看 report、index 与 answer 中的新鲜度和 AST 完整性标记。");
        out.put("next", JsonNull.INSTANCE);
        out.put("index", facadeIndexStamp(args));
        out.put("truncated", false);
        out.put("report", raw);
        return out;
    }

    private Map<String, Object> dispatchUnderlyingTool(String name, JsonObject a, String progressToken) throws Exception {
        return switch (name) {
            case "find_references" -> callFindReferences(a);
            case "find_implementations" -> callFindImplementations(a);
            case "find_overrides" -> callFindOverrides(a);
            case "find_related_tests" -> callFindRelatedTests(a);
            case "find_api_routes" -> callFindApiRoutes(a);
            case "get_bean_dependencies" -> callGetBeanDependencies(a);
            case "get_bean_dependents" -> callGetBeanDependents(a);
            case "find_conditional_beans" -> callFindConditionalBeans(a);
            case "find_by_annotation" -> callFindByAnnotation(a);
            case "trace_config_key" -> callTraceConfigKey(a);
            case "find_config_bindings" -> callFindConfigBindings(a);
            case "audit_config_tree" -> callAuditConfigTree(a);
            case "trace_config_chain" -> callTraceConfigChain(a);
            case "detect_dead_code" -> callDetectDeadCode(a);
            default -> throw new IllegalArgumentException("core facade 未支持的底层工具: " + name);
        };
    }

    private Map<String, Object> facadeIndexStamp(JsonObject args) {
        return facadeIndexStamp(args, false, null);
    }

    private Map<String, Object> facadeIndexStamp(JsonObject args, boolean extraRefreshing, AutoRefreshOutcome refresh) {
        Map<String, Object> stamp = new LinkedHashMap<>();
        try {
            String projectName = resolveProjectName(args);
            ProjectContext ctx = resolveProject(args);
            stamp.put("project", projectName);
            stamp.put("project_root", ctx.config().getProjectRoot().toAbsolutePath().normalize().toString().replace('\\', '/'));
            boolean indexing = isProjectIndexing(projectName, ctx) || extraRefreshing;
            IndexHealthAssessor assessor = healthAssessors.get(projectName);
            Map<String, Object> health = assessor != null ? assessor.assess(indexing) : new LinkedHashMap<>();
            stamp.put("state", health.get("state") != null ? health.get("state") : "unknown");
            stamp.put("refreshing", indexing);
            stamp.put("fresh", "fresh".equals(stamp.get("state")) && !indexing);
            boolean astComplete = Boolean.TRUE.equals(health.get("ast_usage_complete"));
            stamp.put("ast_usage_complete", astComplete);
            stamp.put("ast_usage_pending_files", health.get("ast_usage_pending_files"));
            // #44：除索引 fresh 且 AST 用法证据完整外，还要求索引来源可核对（git 项目 commit==HEAD；非 git 项目有快照来源记录），
            // 才允许把零结果当否定证据——fresh 但 last_indexed_commit=null 时不得宣称 negative_claim_safe。
            boolean commitVerified = provenanceKnown(health);
            stamp.put("snapshot_kind", health.get("snapshot_kind") != null ? health.get("snapshot_kind") : JsonNull.INSTANCE);
            stamp.put("commit_verified", commitVerified);
            stamp.put("negative_claim_safe", Boolean.TRUE.equals(stamp.get("fresh")) && astComplete && commitVerified);
            stamp.put("commit", health.get("last_indexed_commit") != null ? health.get("last_indexed_commit") : JsonNull.INSTANCE);
            stamp.put("head", health.get("head_commit") != null ? health.get("head_commit") : JsonNull.INSTANCE);
            stamp.put("committed_line", indexCommitLine(health));
            attachStaleInfo(stamp, projectName, health, indexing);
            attachRefreshInfo(stamp, refresh);
        } catch (Exception e) {
            stamp.put("state", "unknown");
            stamp.put("refreshing", false);
            stamp.put("fresh", false);
            stamp.put("ast_usage_complete", false);
            stamp.put("snapshot_kind", JsonNull.INSTANCE);
            stamp.put("commit_verified", false);
            stamp.put("negative_claim_safe", false);
            stamp.put("error", e.getMessage());
            attachRefreshInfo(stamp, refresh);
        }
        return stamp;
    }

    /**
     * #44：索引来源是否可核对。git 项目必须有 last_indexed_commit 且等于 head_commit；
     * 非 git 项目没有 commit 可核，只要有快照来源（snapshot_kind）记录即认为可核对。
     */
    private static boolean provenanceKnown(Map<String, Object> health) {
        Object head = health.get("head_commit");
        if (head instanceof String hs && !hs.isBlank()) {
            Object commit = health.get("last_indexed_commit");
            return commit instanceof String cs && cs.equalsIgnoreCase(hs);
        }
        Object kind = health.get("snapshot_kind");
        return kind instanceof String ks && !ks.isBlank();
    }

    /** #44：negative_claim_safe = fresh 且未在刷新 + AST 用法完整 + 索引来源可核对。 */
    private static boolean computeNegativeClaimSafe(Map<String, Object> health, boolean indexing) {
        return "fresh".equals(health.get("state")) && !indexing
            && Boolean.TRUE.equals(health.get("ast_usage_complete"))
            && provenanceKnown(health);
    }

    /** 把本次入口刷新任务的 job_id/终态写入 index 戳与一次性 notice，供超时/失败后继续追踪。 */
    private static void attachRefreshInfo(Map<String, Object> target, AutoRefreshOutcome refresh) {
        if (refresh == null || refresh.job() == null || target == null) return;
        ReindexJob job = refresh.job();
        target.put("job_id", job.jobId());
        target.put("refresh_status", job.status());
        if (refresh.waitableIncremental() || refresh.waitedMs() > 0L) {
            target.put("waited_ms", refresh.waitedMs());
        }
        if (job.error() != null) target.put("refresh_error", job.error());
    }

    /**
     * #45：index 戳里给出 stale 的可读原因与下一次重试提示，调用方不必只看到 state=stale 而不知道在等什么。
     * <ul>
     *   <li>stale_reason：refreshing / behind_head / worktree_changed / mtime_changed / empty / legacy / scope_changed ...</li>
     *   <li>refresh_blocked_reason：refreshing（后台任务进行中）/ cooldown（冷却期内不会重新调度）/ auto_refresh_disabled</li>
     *   <li>next_retry_after_ms：冷却阻塞时为剩余冷却毫秒；后台刷新仍在进行时为建议轮询间隔；fresh 时为 null。</li>
     * </ul>
     */
    private void attachStaleInfo(Map<String, Object> stamp, String projectName, Map<String, Object> health, boolean indexing) {
        boolean fresh = Boolean.TRUE.equals(stamp.get("fresh"));
        if (fresh) {
            stamp.put("next_retry_after_ms", JsonNull.INSTANCE);
            return;
        }
        String reason = staleReasonOf(health, indexing);
        if (reason != null) stamp.put("stale_reason", reason);
        String blocked;
        long retryAfterMs = -1L;
        if (indexing) {
            blocked = "refreshing";
            retryAfterMs = REFRESH_RUNNING_RETRY_HINT_MS;
        } else if (!config.isAutoRefresh()) {
            blocked = "auto_refresh_disabled";
        } else {
            Long last = autoRefreshLastAttemptAt.get(projectName);
            if (last != null) {
                long remaining = autoRefreshCooldownMs - (autoRefreshClock.getAsLong() - last);
                if (remaining > 0L) {
                    blocked = "cooldown";
                    retryAfterMs = remaining;
                } else {
                    blocked = null;
                }
            } else {
                blocked = null;
            }
        }
        if (blocked != null) stamp.put("refresh_blocked_reason", blocked);
        stamp.put("next_retry_after_ms", retryAfterMs > 0L ? retryAfterMs : JsonNull.INSTANCE);
    }

    /** 把 IndexHealthAssessor 的 state/detection 细化成调用方一眼能懂、且不依赖文案解析的 stale 原因 token。 */
    private static String staleReasonOf(Map<String, Object> health, boolean indexing) {
        if (indexing) return "refreshing";
        String state = health.get("state") == null ? "unknown" : String.valueOf(health.get("state"));
        if ("fresh".equals(state)) return null;
        if ("empty".equals(state)) return "empty";
        String detection = health.get("detection") == null ? "" : String.valueOf(health.get("detection"));
        return switch (detection) {
            case "git_commit_and_mtime" -> {
                Object indexedCommit = health.get("last_indexed_commit");
                Object head = health.get("head_commit");
                boolean behindHead = indexedCommit instanceof String ic && head instanceof String hc
                    && !hc.isBlank() && !ic.equalsIgnoreCase(hc);
                if (behindHead) yield "behind_head";
                Object indexedDigest = health.get("index_worktree_digest");
                Object currentDigest = health.get("current_worktree_digest");
                boolean worktreeChanged = indexedDigest instanceof String id && currentDigest instanceof String cd
                    && !cd.equals(id);
                yield worktreeChanged ? "worktree_changed" : "mtime_changed";
            }
            case "mtime" -> "mtime_changed";
            case "" -> "unknown";
            default -> detection;
        };
    }

    /**
     * #45：在 stale 场景的 answer 末尾追加可读的重试建议（stale_reason / waited_ms / next_retry_after_ms）。
     * fresh 时返回空串，保持既有 fresh 响应文案完全不变。
     */
    private static String facadeStaleAdvice(Map<String, Object> indexStamp) {
        if (indexStamp == null || Boolean.TRUE.equals(indexStamp.get("fresh"))) return "";
        StringBuilder sb = new StringBuilder();
        Object reason = indexStamp.get("stale_reason");
        if (reason != null && reason != JsonNull.INSTANCE) sb.append("stale_reason=").append(reason).append("；");
        Object waited = indexStamp.get("waited_ms");
        if (waited instanceof Number n && n.longValue() > 0L) sb.append("已等待刷新 ").append(n.longValue()).append(" ms；");
        Object retry = indexStamp.get("next_retry_after_ms");
        if (retry instanceof Number n && n.longValue() > 0L) {
            sb.append("建议约 ").append(n.longValue()).append(" ms 后重试（next_retry_after_ms=").append(n.longValue()).append("）");
        } else if (Boolean.TRUE.equals(indexStamp.get("refreshing"))) {
            sb.append("后台刷新仍在进行，请稍后重试并查看 jcode_index status");
        } else if (indexStamp.get("refresh_blocked_reason") != null) {
            sb.append("刷新未调度（").append(indexStamp.get("refresh_blocked_reason")).append("）");
        }
        return sb.length() == 0 ? "" : "（" + sb + "）。";
    }

    /**
     * core 档 facade 的 index_notice：复用 full 档 buildIndexNotice，空/过期/刷新中时与 full 档同义。
     * 索引新鲜且无刷新时不返回（不改变既有响应字段）。
     */
    private Map<String, Object> facadeIndexNotice(JsonObject args, boolean autoRefreshTriggered, AutoRefreshOutcome refresh) {
        try {
            String projectName = resolveProjectName(args);
            ProjectContext ctx = resolveProject(args);
            IndexHealthAssessor assessor = healthAssessors.get(projectName);
            if (assessor == null) return null;
            boolean indexing = isProjectIndexing(projectName, ctx) || autoRefreshTriggered;
            Map<String, Object> health = assessor.assess(indexing);
            if (!assessor.needsNotice(health)) return null;
            Map<String, Object> notice = buildIndexNotice(health, indexing);
            attachRefreshInfo(notice, refresh);
            return notice;
        } catch (Exception e) {
            log.debug("core facade 附加索引提示失败: {}", e.getMessage());
            return null;
        }
    }

    private static Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }

    /**
     * facade 的 matched_results 对应的分页列表。trace 的绑定与配置项共同组成匹配结果；
     * 其余 facade 只看主结果列表，不能把辅助诊断列表（如 audit 的 framework_usage）的 has_more
     * 当成候选还能继续展开。audit 在筛到 0 条时 next 必须为 null，而不是指向辅助列表的分页。
     */
    private static List<String> facadeMatchedLists(String toolName, String mode, String primaryKey) {
        if ("jcode_config".equals(toolName) && "trace".equals(mode)) return List.of("bindings", primaryKey);
        return List.of(primaryKey);
    }

    private static boolean facadeHasMore(Map<String, Object> shaped, Map<String, Object> pag, List<String> matchedLists) {
        if (pag != null) {
            boolean selectedNested = false;
            for (String key : matchedLists) {
                if (pag.get(key) instanceof Map<?, ?> m) {
                    selectedNested = true;
                    if (Boolean.TRUE.equals(m.get("has_more"))) return true;
                }
            }
            if (selectedNested) return false;
            if (Boolean.TRUE.equals(pag.get("has_more"))) return true;
        }
        return Boolean.TRUE.equals(shaped.get("has_more"));
    }

    private static int facadeNextOffset(Map<String, Object> shaped, Map<String, Object> pag, List<String> matchedLists) {
        if (pag != null) {
            boolean selectedNested = false;
            Integer minNext = null;
            for (String key : matchedLists) {
                if (pag.get(key) instanceof Map<?, ?> m) {
                    selectedNested = true;
                    if (Boolean.TRUE.equals(m.get("has_more")) && m.get("next_offset") instanceof Number n) {
                        minNext = minNext == null ? n.intValue() : Math.min(minNext, n.intValue());
                    }
                }
            }
            if (selectedNested) return minNext == null ? -1 : minNext;
            if (pag.get("next_offset") instanceof Number n) return n.intValue();
        }
        return shaped.get("next_offset") instanceof Number n ? n.intValue() : -1;
    }

    /** 只读取 matched_results 对应列表的停止原因，忽略审计等工具辅助诊断列表的 limit/byte_budget。 */
    private static String facadeStopReason(Map<String, Object> shaped, Map<String, Object> pag, List<String> matchedLists) {
        if (pag != null) {
            boolean selectedNested = false;
            String first = null;
            for (String key : matchedLists) {
                if (pag.get(key) instanceof Map<?, ?> m) {
                    selectedNested = true;
                    Object reason = m.get("stop_reason");
                    if ("byte_budget".equals(reason)) return "byte_budget";
                    if (first == null && reason != null) first = String.valueOf(reason);
                }
            }
            if (selectedNested) return first;
            if (pag.get("stop_reason") != null) return String.valueOf(pag.get("stop_reason"));
        }
        return shaped.get("stop_reason") != null ? String.valueOf(shaped.get("stop_reason")) : null;
    }

    private static List<Map<String, Object>> facadeEvidence(Map<String, Object> shaped, String primaryKey) {
        List<Map<String, Object>> out = new ArrayList<>();
        String fallbackSymbol = null;
        if (shaped.get("query") != null) {
            String q = String.valueOf(shaped.get("query"));
            int eq = q.indexOf('=');
            fallbackSymbol = eq >= 0 ? q.substring(eq + 1) : q;
        }
        // jcode_config(trace) 的主列表是配置项，但命中的绑定同样关键：brief 必须同时给出绑定所在字段，
        // 否则会出现 answer 说命中、evidence 为空，调用方只能加 verbose 才能知道绑到哪里。
        if ("config_entries".equals(primaryKey) && shaped.get("bindings") instanceof List<?> bindings) {
            for (Object o : bindings) {
                if (out.size() >= 5) break;
                if (!(o instanceof Map<?, ?> im)) continue;
                addFacadeEvidenceItem(out, castMap(im), primaryKey, fallbackSymbol, true, true);
            }
        }
        if (shaped.get(primaryKey) instanceof List<?> list) {
            for (Object o : list) {
                if (out.size() >= 5) break;
                if (!(o instanceof Map<?, ?> im)) continue;
                addFacadeEvidenceItem(out, castMap(im), primaryKey, fallbackSymbol, false, "config_entries".equals(primaryKey));
            }
        }
        return out;
    }

    /** 可供 brief evidence 列出的条目总数（不是 evidence 实际返回数）。 */
    private static int facadeEvidenceAvailable(Map<String, Object> shaped, String primaryKey) {
        int total = 0;
        if ("config_entries".equals(primaryKey) && shaped.get("bindings") instanceof List<?> bindings) {
            for (Object o : bindings) if (o instanceof Map<?, ?>) total++;
        }
        if (shaped.get(primaryKey) instanceof List<?> list) {
            for (Object o : list) if (o instanceof Map<?, ?>) total++;
        }
        return total;
    }

    private static String facadeEvidenceOmissionNote(Map<String, Object> shaped, String primaryKey,
                                                     int listed, int total, int omitted, boolean verbose) {
        List<String> lists = new ArrayList<>();
        if ("config_entries".equals(primaryKey) && shaped.get("bindings") instanceof List<?>) lists.add("bindings");
        if (shaped.get(primaryKey) instanceof List<?>) lists.add(primaryKey);
        String available = lists.isEmpty() ? primaryKey : String.join("、", lists);
        if (verbose) {
            return "brief evidence 省略 " + omitted + " 条（共 " + total + " 条可列；顶层 evidence 只列前 "
                + listed + " 条摘要）。当前已传 verbose:true，完整列表见 " + available + "。";
        }
        return "brief evidence 省略 " + omitted + " 条（共 " + total + " 条可列，本页仅列前 " + listed
            + " 条摘要）；这是 evidence 展示上限，不表示这些结果不存在。用 verbose:true（或 detail:\"full\"）查看完整列表："
            + available + "。";
    }

    private static void addFacadeEvidenceItem(List<Map<String, Object>> out, Map<String, Object> item, String primaryKey,
                                               String fallbackSymbol, boolean bindingItem, boolean configItem) {
        String file = firstStr(item, "file", "from_file", "test_file", "file_path", "yaml_file", "source_file");
        Object line = firstVal(item, "line", "from_line", "start_line", "yaml_line");
        String symbol = firstStr(item, "symbol", "qualified_name", "name", "method", "interface", "bean",
            "source_class", "test_class", "controller", "class_name", "field_path", "owner_qualified_name",
            "field_name", "config_key", "normalized_key", "key");
        if ((symbol == null || symbol.isBlank()) && fallbackSymbol != null) symbol = fallbackSymbol;
        String kind = firstStr(item, "kind", "ref_kind", "mapping_type", "category", "component");
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("file", file == null ? "" : file);
        ev.put("line", line instanceof Number n ? n.intValue() : 0);
        ev.put("symbol", symbol == null ? "" : symbol);
        if (bindingItem) kind = "config_binding";
        ev.put("kind", kind == null ? primaryKey : kind);
        String note = firstStr(item, "note", "match_label", "signature", "reason", "confidence_reason", "mapping_type", "confidence");
        if (note != null && !note.isBlank()) ev.put("note", note);
        // 同控制器多条路由必须能仅凭 evidence 区分 HTTP 方法、完整路径与 handler 方法。
        for (String key : List.of("http_method", "full_path", "path", "base_path", "method_path",
            "java_method", "handler", "controller", "controller_qualified_name",
            "handler_symbol_id", "handler_resolved", "signature", "parameters", "return_type")) {
            Object v = item.get(key);
            if (v != null) ev.put(key, v);
        }
        // 审计 brief 证据直接携带分层、原因码和排序依据，不能只给“中置信”标签。
        for (String key : List.of("reason_code", "reason_label", "review_bucket", "review_label", "review_priority",
            "confidence", "confidence_reason", "category")) {
            Object v = item.get(key);
            if (v != null) ev.put(key, v);
        }
        if (configItem) {
            for (String key : List.of("match_type", "match_label", "config_key", "normalized_key", "matched_key",
                "key", "field_name", "field_path", "owner_qualified_name", "binding_type", "value", "value_reads",
                "value_reads_note")) {
                Object v = item.get(key);
                if (v != null) ev.put(key, v);
            }
        }
        // B2（3.9.1）：每条证据自带一条可复核命令，AI 不必再二次 grep/read 才能确认位置；顶层 verify 仍保留。
        String verifyCommand = null;
        if (file != null && !file.isBlank()) {
            verifyCommand = "read " + file + ":" + ev.get("line");
        } else if (symbol != null && !symbol.isBlank()) {
            String s = symbol.replaceAll("[\\r\\n\\t]", " ").trim();
            if (s.length() > 120) s = s.substring(0, 120);
            if (!s.isEmpty() && !s.contains(" ")) verifyCommand = "git grep -n -F '" + s.replace("'", "'\\''") + "'";
        }
        if (verifyCommand != null) ev.put("verify", verifyCommand);
        out.add(ev);
    }

    private static String facadeEvidenceNote(Map<String, Object> shaped, String primaryKey) {
        if (shaped.get("error") != null) return "查询失败，未产生可列出的代码证据；请查看 answer 与 report.error。";
        if (facadeIsZeroResult(shaped, primaryKey)) {
            return "本次查询零命中，没有代码 evidence；能否作为否定证据取决于 answer 中的 negative_claim_safe（索引 fresh 且 AST 用法证据完整）。";
        }
        if (shaped.get(primaryKey) instanceof List<?> l && l.isEmpty()) {
            return "当前页未返回明细条目（可能 offset 已超过返回范围）；请查看 report.total 或按说明重新从首条查询。";
        }
        return "本次结果没有 file:line 级 evidence；请用 answer、verify 与 report 复核，不能仅凭 evidence 为空认定无命中。";
    }

    private static boolean facadeIsZeroResult(Map<String, Object> shaped, String primaryKey) {
        if (shaped.get("error") != null) return false;
        if (shaped.get("total") instanceof Number n) return n.intValue() == 0;
        return shaped.get(primaryKey) instanceof List<?> l && l.isEmpty() && shaped.get("total") == null;
    }

    private static Object firstVal(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null) return v;
        }
        return null;
    }

    private static String firstStr(Map<String, Object> m, String... keys) {
        Object v = firstVal(m, keys);
        return v == null ? null : String.valueOf(v);
    }

    private static Map<String, Object> facadeCounts(Map<String, Object> shaped, String primaryKey, boolean summaryOnly, boolean hasMore) {
        Map<String, Object> counts = new LinkedHashMap<>();
        if (shaped.get("error") != null) counts.put("error", shaped.get("error"));
        if (shaped.get("summary") instanceof Map<?, ?> sm) {
            for (Map.Entry<?, ?> e : sm.entrySet()) {
                Object v = e.getValue();
                String key = String.valueOf(e.getKey());
                if (v instanceof Number || v instanceof Boolean || v instanceof String) counts.put(key, v);
                // 小型聚合分布是摘要的一部分（不是明细页）：summary_only 也要让调用方看到过滤条件与“为什么中置信/uncertain”。
                else if (v instanceof Map<?, ?> && "filters".equals(key)) {
                    counts.put(key, v);
                }
                else if (v instanceof List<?> && ("dead_code_reason_distribution".equals(key) || "uncertain_top_reasons".equals(key))) {
                    counts.put(key, v);
                }
            }
        }
        if (shaped.get("total") != null) counts.put("total", shaped.get("total"));
        int page = shaped.get(primaryKey) instanceof List<?> l ? l.size() : 0;
        if (summaryOnly) {
            // counts 是“可展开总账”，不是内部已截断的明细页：summary_only 永远不返回明细行。
            counts.remove("returned");
            counts.remove("truncated");
            counts.remove("has_more");
            counts.remove("pagination");
            counts.put("returned", 0);
            counts.put("expanded", false);
            counts.put("has_more", hasMore);
            counts.put("total_scope", "matched_results");
            counts.put("note", hasMore
                ? "summary_only=true：未返回明细列表；has_more=true 表示在当前过滤条件下仍有匹配明细可展开，用 next.cursor 去掉 summary_only 后从当前 offset 查看。"
                : "summary_only=true：未返回明细列表；当前过滤条件下没有更多匹配明细可经 next.cursor 继续展开（next=null）。has_more 只描述 matched_results 的分页：total=0 时可对照 filtered_out_candidates / uncertain_filtered_out 判断是否被过滤，辅助诊断列表的分页不计入 matched_results。");
        } else {
            if (shaped.get("returned") != null) counts.put("returned", shaped.get("returned"));
            counts.putIfAbsent("returned", page);
            counts.put("has_more", Boolean.TRUE.equals(shaped.get("has_more")) || hasMore);
            if (shaped.get("pagination") instanceof Map<?, ?> pag) counts.put("pagination", pag);
        }
        return counts;
    }

    private static List<String> facadeVerify(String toolName, String mode, String primaryKey, JsonObject args, Map<String, Object> shaped) {
        List<String> out = new ArrayList<>();
        String symbol = null;
        Object shapedSymbol = firstVal(shaped, "symbol", "interface", "method", "source_class", "bean", "annotation", "config_key");
        if (shapedSymbol != null) symbol = String.valueOf(shapedSymbol);
        if ((symbol == null || symbol.isBlank()) && args.has("name") && !args.get("name").isJsonNull()) symbol = args.get("name").getAsString();
        if ((symbol == null || symbol.isBlank()) && args.has("symbol_name") && !args.get("symbol_name").isJsonNull()) symbol = args.get("symbol_name").getAsString();
        if ((symbol == null || symbol.isBlank()) && args.has("key") && !args.get("key").isJsonNull()) symbol = args.get("key").getAsString();
        if ((symbol == null || symbol.isBlank()) && args.has("config_key") && !args.get("config_key").isJsonNull()) symbol = args.get("config_key").getAsString();
        if ((symbol == null || symbol.isBlank()) && args.has("path") && !args.get("path").isJsonNull()) symbol = args.get("path").getAsString();
        if ((symbol == null || symbol.isBlank()) && args.has("query") && !args.get("query").isJsonNull()) symbol = args.get("query").getAsString();
        if (symbol != null) {
            symbol = symbol.replaceAll("[\\r\\n\\t]", " ").trim();
            if (symbol.length() > 120) symbol = symbol.substring(0, 120);
            if (!symbol.isEmpty() && !symbol.contains(" ")) {
                out.add("git grep -n -F '" + symbol.replace("'", "'\\''") + "'");
            }
        }
        List<Map<String, Object>> evidence = facadeEvidence(shaped, primaryKey);
        if (!evidence.isEmpty()) {
            Map<String, Object> first = evidence.get(0);
            if (first.get("file") != null && !String.valueOf(first.get("file")).isBlank()) {
                out.add("read " + first.get("file") + ":" + first.get("line"));
            }
        }
        return out.size() <= 2 ? out : new ArrayList<>(out.subList(0, 2));
    }

    private static String facadeAnswer(String toolName, String mode, String primaryKey, Map<String, Object> shaped,
                                        Map<String, Object> extra, boolean hasMore, Map<String, Object> indexStamp) {
        String base = facadeAnswerCore(toolName, mode, primaryKey, shaped, extra, hasMore);
        if (shaped.get("error") != null) return base;
        boolean fresh = Boolean.TRUE.equals(indexStamp.get("fresh"));
        boolean refreshing = Boolean.TRUE.equals(indexStamp.get("refreshing"));
        boolean astComplete = Boolean.TRUE.equals(indexStamp.get("ast_usage_complete"));
        boolean negativeSafe = Boolean.TRUE.equals(indexStamp.get("negative_claim_safe"));
        String state = String.valueOf(indexStamp.get("state"));
        boolean zero = facadeIsZeroResult(shaped, primaryKey);
        if (!fresh) {
            return base + " 索引状态=" + state + (refreshing ? "（后台刷新中）" : "")
                + "（非 fresh 或 AST 用法不完整：negative_claim_safe=false；零结果与「未使用」类结论不可靠，请先 jcode_index status，待索引 fresh 且 AST 用法完整后再判断）"
                + facadeStaleAdvice(indexStamp);
        }
        if (!negativeSafe || !astComplete) {
            boolean commitVerified = Boolean.TRUE.equals(indexStamp.get("commit_verified"));
            StringBuilder why = new StringBuilder();
            if (!astComplete) why.append("AST 用法证据不完整（ast_usage_complete=false）");
            if (!negativeSafe) {
                if (why.length() > 0) why.append("，且");
                why.append(commitVerified
                    ? "索引来源不可核对（negative_claim_safe=false）"
                    : "索引来源不可核对（commit_verified=false：last_indexed_commit 缺失或与 head_commit 不一致，negative_claim_safe=false）");
            }
            return base + " 索引状态=fresh，但" + why + "：零结果只能视为未命中，不能作为否定证据，请先重建索引或等待 AST 用法回填完成后再复核。";
        }
        if ("references".equals(primaryKey)) {
            int total = shaped.get("total") instanceof Number n ? n.intValue() : -1;
            if (total == 0) {
                Object em = shaped.get("evidence_mode");
                return base + " 索引 fresh 且 AST 用法信息完整（negative_claim_safe=true）：零结果可作为否定证据。证据模式="
                    + (em == null ? "未知" : em) + "；请用 verify 的 git grep 复核，ambiguous/unresolved 不能当未使用。";
            }
        }
        if (zero) {
            return base + " 索引 fresh 且 AST 用法信息完整（negative_claim_safe=true）：本次静态查询零命中，可作为否定证据；动态/反射/运行态仍需用 verify 命令复核。";
        }
        return base;
    }

    private static String facadeAnswerCore(String toolName, String mode, String primaryKey, Map<String, Object> shaped, Map<String, Object> extra, boolean hasMore) {
        if (shaped.get("error") != null) return "查询失败：" + shaped.get("error");
        Map<String, Object> summary = shaped.get("summary") instanceof Map<?, ?> m ? castMap(m) : Map.of();
        int total = shaped.get("total") instanceof Number n ? n.intValue() : -1;
        int page = shaped.get(primaryKey) instanceof List<?> l ? l.size() : 0;
        String tail = hasMore ? "（本页 " + page + " 条，用 next.cursor 继续）" : "";
        switch (toolName) {
            case "jcode_impact" -> {
                return switch (mode) {
                    case "references" -> "找到 " + (total >= 0 ? total : page) + " 条引用" + tail + "。"
                        + (summary.get("exact_count") != null ? " exact=" + summary.get("exact_count") + "，ambiguous=" + summary.get("ambiguous_count") + "。" : "");
                    case "implementations" -> "找到 " + (total >= 0 ? total : page) + " 个实现类（接口 " + shaped.get("interface") + "）" + tail + "。";
                    case "overrides" -> "方法 " + shaped.get("method") + " 在子类中找到 " + (total >= 0 ? total : page) + " 个重写" + tail + "。";
                    case "tests" -> "源类 " + shaped.get("source_class") + " 找到 " + (total >= 0 ? total : page) + " 个相关测试" + tail + "。";
                    default -> "完成影响分析（" + mode + "）" + tail + "。";
                };
            }
            case "jcode_routes" -> { return "找到 " + (total >= 0 ? total : page) + " 条路由" + tail + "。"; }
            case "jcode_beans" -> {
                return switch (mode) {
                    case "conditional" -> "条件装配评估候选 " + (total >= 0 ? total : page) + " 个" + tail + (summary.isEmpty() ? "。" : "；summary 见 report。");
                    case "by_annotation" -> "标注 " + shaped.get("annotation") + " 的符号 " + (total >= 0 ? total : page) + " 个" + tail + "。";
                    default -> "Bean " + shaped.get("bean") + " 的 " + ("dependents".equals(mode) ? "反向依赖" : "依赖") + " " + (total >= 0 ? total : page) + " 个" + tail + "。";
                };
            }
            case "jcode_config" -> {
                if ("audit".equals(mode)) {
                    int unbound = shaped.get("unbound_config_keys") instanceof List<?> l ? l.size() : 0;
                    int unread = shaped.get("bound_but_unread_fields") instanceof List<?> l ? l.size() : 0;
                    return "配置审计本页返回未绑定键 " + unbound + " 个、已绑定但无生产读取的字段 " + unread + " 个；完整计数与分页见 report。";
                }
                if ("trace".equals(mode)) {
                    Object bindings = summary.get("bindings");
                    Object entries = summary.get("config_entries");
                    boolean parentPrefixOnly = Boolean.TRUE.equals(summary.get("parent_prefix_only"));
                    StringBuilder text = parentPrefixOnly
                        ? new StringBuilder("配置查询（trace）仅父键前缀承接：未精确命中该子键，未证明该叶子键存在。")
                            .append(tail).append("配置项 ").append(entries == null ? "?" : entries)
                            .append("，绑定 ").append(bindings == null ? "?" : bindings).append("（均为父级关联）。")
                        : new StringBuilder("配置查询（trace）找到 " + (total >= 0 ? total : page) + " 条结果")
                            .append(tail).append("：配置项 ").append(entries == null ? "?" : entries)
                            .append("，绑定 ").append(bindings == null ? "?" : bindings).append("。");
                    if (summary.get("bindings_by_match") instanceof Map<?, ?> m && !m.isEmpty()) {
                        text.append("绑定命中类型：");
                        boolean first = true;
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            if (!first) text.append("，");
                            first = false;
                            text.append(e.getKey()).append("=").append(e.getValue());
                        }
                        text.append("（exact=精确叶子键绑定，parent_prefix=父键前缀承接，child_binding=父键下的子键绑定）。");
                        if (shaped.get("bindings") instanceof List<?> matches) {
                            for (Object match : matches) {
                                if (!(match instanceof Map<?, ?> mm)) continue;
                                String fieldPath = firstStr(castMap(mm), "field_path");
                                if (fieldPath != null && !fieldPath.isBlank()) {
                                    text.append("字段路径示例：").append(fieldPath).append("。");
                                    break;
                                }
                            }
                        }
                        if (parentPrefixOnly) {
                            text.append("该结果仅说明查询键位于已命中的父配置对象/父键路径下，不表示该子键已配置、已绑定或已读取。");
                        } else if (m.get("parent_prefix") instanceof Number parentCount && parentCount.intValue() > 0) {
                            text.append("注意：其中 parent_prefix 命中只承接父键路径，未精确命中这些查询子键，未证明对应叶子键存在；只有 exact 命中才证明查询键本身存在。");
                        }
                    } else {
                        text.append("未命中配置绑定。");
                    }
                    Object note = summary.get("value_reads_note");
                    if (note != null) text.append(String.valueOf(note));
                    return text.toString();
                }
                return "配置查询（" + mode + "）找到 " + (total >= 0 ? total : page) + " 条结果" + tail + "。";
            }
            case "jcode_audit" -> {
                if ("half_wired".equals(mode)) {
                    return "发现读写不对称组件 " + (total >= 0 ? total : page) + " 个" + tail + "；配置绑定未读字段计数=" + extra.get("config_bound_but_unread_total") + "。";
                }
                Object candidateCount = summary.containsKey("total_candidates")
                    ? summary.get("total_candidates") : summary.getOrDefault("dead_code", page);
                StringBuilder text = new StringBuilder("死代码候选 ").append(candidateCount).append(" 个")
                    .append("（高置信 ").append(summary.getOrDefault("high_confidence", "?")).append("，中置信 ")
                    .append(summary.getOrDefault("medium_confidence", "?")).append("）")
                    .append("；证据不足 uncertain ").append(summary.getOrDefault("uncertain_total", "见 report"))
                    .append("（本次过滤后 ").append(summary.getOrDefault("uncertain_filtered_total", "?"))
                    .append("；").append(Boolean.TRUE.equals(summary.get("uncertain_expanded")) ? "已展开" : "默认折叠，include_uncertain=true 可展开").append("）")
                    .append("；框架/反射使用 ").append(summary.getOrDefault("framework_usage_total", "见 report"))
                    .append("；读写不对称 ").append(summary.getOrDefault("read_write_asymmetry_total", "见 report"));
                if (summary.get("dead_code_reason_distribution") instanceof List<?> dist && !dist.isEmpty()) {
                    text.append("。候选原因分布：");
                    boolean firstReason = true;
                    for (Object item : dist) {
                        if (!(item instanceof Map<?, ?> rm)) continue;
                        if (!firstReason) text.append("，");
                        firstReason = false;
                        text.append(rm.get("reason")).append("=").append(rm.get("count"));
                    }
                }
                text.append("；原因码、可操作分档、过滤参数与未展开说明见 report.summary 与 evidence。");
                return text.toString();
            }
            default -> { return "完成 " + toolName + " 查询。"; }
        }
    }

    private static String facadeQueryHash(String toolName, JsonObject args) throws Exception {
        TreeMap<String, JsonElement> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonElement> e : args.entrySet()) {
            if (CORE_QUERY_EXCLUDED.contains(e.getKey())) continue;
            sorted.put(e.getKey(), e.getValue());
        }
        // exclude pagination detail/verbose? keep fields as part of query identity to avoid mixing projections
        JsonObject canonical = new JsonObject();
        canonical.addProperty("t", toolName);
        for (var e : sorted.entrySet()) canonical.add(e.getKey(), e.getValue());
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(gson.toJson(canonical).getBytes(StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(digest, 0, 8);
    }

    private static String encodeFacadeCursor(String tool, int offset, String queryHash) {
        JsonObject o = new JsonObject();
        o.addProperty("t", tool);
        o.addProperty("o", offset);
        o.addProperty("q", queryHash);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(gson.toJson(o).getBytes(StandardCharsets.UTF_8));
    }

    private static JsonObject decodeFacadeCursor(String cursor) {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(cursor);
            JsonObject o = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!o.has("t") || !o.has("o") || !o.has("q")) throw new IllegalArgumentException("缺少字段");
            return o;
        } catch (Exception e) {
            throw new IllegalArgumentException("无效的 cursor（必须原样回传上一次响应的 next.cursor）");
        }
    }

    private JsonObject createTool(String name, String description, Map<String, Object> inputSchema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", description);

        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");

        JsonObject properties = new JsonObject();
        List<String> requiredFields = new ArrayList<>();

        for (var entry : inputSchema.entrySet()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> propDef = (Map<String, Object>) entry.getValue();
            JsonObject prop = new JsonObject();
            prop.addProperty("type", (String) propDef.get("type"));
            prop.addProperty("description", (String) propDef.get("description"));
            if (propDef.containsKey("default")) {
                prop.add("default", gson.toJsonTree(propDef.get("default")));
            }
            if (Boolean.TRUE.equals(propDef.get("required"))) {
                requiredFields.add(entry.getKey());
            }
            properties.add(entry.getKey(), prop);
        }

        schema.add("properties", properties);
        if (!requiredFields.isEmpty()) {
            JsonArray reqArray = new JsonArray();
            requiredFields.forEach(reqArray::add);
            schema.add("required", reqArray);
        }
        tool.add("inputSchema", schema);

        return tool;
    }

    public void shutdown() {
        running = false;

        // 先关闭本地控制面并移除发现文件，避免继续接受新请求
        IndexControlServer control = controlServer;
        controlServer = null;
        if (control != null) {
            try {
                control.close();
            } catch (Exception e) {
                log.warn("关闭本地索引控制面失败: {}", e.getMessage());
            }
        }

        // 停止文件监听器
        stopFileWatchers();

        executor.shutdown();
        try {
            if (!executor.awaitTermination(120, java.util.concurrent.TimeUnit.SECONDS)) {
                log.warn("等待异步任务超时，强制关闭");
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            log.warn("等待异步任务被中断，强制关闭");
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // 关闭所有项目上下文
        for (var entry : projects.entrySet()) {
            try {
                entry.getValue().close();
                log.info("项目 '{}' 已关闭", entry.getKey());
            } catch (Exception e) {
                log.warn("关闭项目 '{}' 失败: {}", entry.getKey(), e.getMessage());
            }
        }
        log.info("MCP Server 已关闭");
    }
}
