package com.sodlinken.jindexer.config;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 应用配置，支持 config.yaml + 环境变量覆盖
 * 支持多项目模式：通过 projects 列表配置多个项目
 */
public class Config {

    /**
     * 多项目配置项
     */
    public record Project(String name, Path root) {}

    // === 项目路径 ===
    private Path projectRoot;
    private Path dataDir;

    // === 多项目 ===
    private List<Project> projects = new ArrayList<>();
    private boolean autoDiscover = false;

    // === 索引 ===
    private int indexingThreads = 4;
    private boolean extractJavadoc = false;
    private boolean followSymlinks = false;
    private int maxFileSizeKB = 512;
    private volatile String[] includePatterns = new String[]{
        "**/*.java", "**/*.kt", "**/*.kts", "**/*.scala", "**/*.sc",
        "**/*.sh", "**/*.bash", "**/*.zsh", "**/*.ksh", "**/*.fish",
        "**/*.yml", "**/*.yaml", "**/*.properties", "**/*.env",
        "**/pom.xml", "**/build.gradle", "**/build.gradle.kts",
        "**/build.xml", "**/ivy.xml"
    };
    private volatile String[] excludePatterns = new String[]{
        "**/target/**", "**/build/**", "**/.git/**", "**/node_modules/**", "**/.jindexer/**"
    };

    // === 扫描范围 ===
    // 索引与工作区文本检索是否服从项目内的 .gitignore（含嵌套 .gitignore 与 .git/info/exclude）
    private volatile boolean respectGitignore = true;

    /**
     * 当前配置对象的扫描范围来源文件（由 ConfigLoader 记录）。
     * 为 null 表示配置从未从文件加载（例如测试里编程构造的 Config），热加载时不会覆盖其范围。
     */
    private volatile String configSourcePath;

    // === 存储 ===
    private String dbName = "index.db";

    // === 服务 ===
    private String logLevel = "INFO";
    private boolean verbose = false;

    // === 文件监听 ===
    private boolean watchEnabled = true;
    private String watchMode = "event"; // "event" | "polling"
    private int watchIntervalSeconds = 5;
    private int watchDebounceMs = 500;
    private String[] watchExclude = new String[]{
        "**/target/**", "**/build/**", "**/.git/**", "**/node_modules/**", "**/.jindexer/**"
    };

    // === MCP 服务 ===
    // 启动 MCP 服务时，若某项目索引为空则在后台自动触发一次全量索引（不阻塞请求）
    private boolean autoIndexOnStart = true;
    // 工具调用入口检测到索引 empty/stale 时，是否在后台自动调度刷新（不阻塞当次工具调用）
    private boolean autoRefresh = true;
    // 单次列表型工具响应的默认字节预算（可用调用参数 max_result_bytes 覆盖；范围 1024..524288）
    private int maxResultBytes = 32768;
    // 是否索引 Java 之外的源码语言（Kotlin/Scala/Shell）。默认 false：只索引 Java 与配置/构建文件，
    // 避免脚本解析噪声干扰 AST 证据与索引就绪度；显式设为 true 可恢复多语言源码索引。
    private boolean indexNonJavaSources = false;

    // === Getters / Setters ===

    public Path getProjectRoot() { return projectRoot; }
    public void setProjectRoot(Path projectRoot) { this.projectRoot = projectRoot; }

    public Path getDataDir() { return dataDir; }
    public void setDataDir(Path dataDir) { this.dataDir = dataDir; }

    public List<Project> getProjects() { return projects; }
    public void setProjects(List<Project> projects) { this.projects = projects; }

    public boolean isMultiProject() { return !projects.isEmpty(); }

    public boolean isAutoDiscover() { return autoDiscover; }
    public void setAutoDiscover(boolean autoDiscover) { this.autoDiscover = autoDiscover; }

    /**
     * 为指定项目生成数据目录路径
     */
    public Path getProjectDataDir(String projectName) {
        return dataDir.resolve(projectName);
    }

    /**
     * 为指定项目生成数据库路径
     */
    public Path getProjectDbPath(String projectName) {
        return getProjectDataDir(projectName).resolve(dbName);
    }

    public int getIndexingThreads() { return indexingThreads; }
    public void setIndexingThreads(int indexingThreads) { this.indexingThreads = indexingThreads; }

    public boolean isExtractJavadoc() { return extractJavadoc; }
    public void setExtractJavadoc(boolean extractJavadoc) { this.extractJavadoc = extractJavadoc; }

    public boolean isFollowSymlinks() { return followSymlinks; }
    public void setFollowSymlinks(boolean followSymlinks) { this.followSymlinks = followSymlinks; }

    public int getMaxFileSizeKB() { return maxFileSizeKB; }
    public void setMaxFileSizeKB(int maxFileSizeKB) { this.maxFileSizeKB = maxFileSizeKB; }

    public String[] getIncludePatterns() { return includePatterns; }
    public void setIncludePatterns(String[] includePatterns) { this.includePatterns = includePatterns; }

    public String[] getExcludePatterns() { return excludePatterns; }
    public void setExcludePatterns(String[] excludePatterns) { this.excludePatterns = excludePatterns; }

    public boolean isRespectGitignore() { return respectGitignore; }
    public void setRespectGitignore(boolean respectGitignore) { this.respectGitignore = respectGitignore; }

    /**
     * 原子替换扫描范围（长驻 MCP 进程在重建前/健康度评估时热加载配置使用）。
     */
    public synchronized void replaceScope(String[] includePatterns, String[] excludePatterns, boolean respectGitignore) {
        this.includePatterns = includePatterns;
        this.excludePatterns = excludePatterns;
        this.respectGitignore = respectGitignore;
    }

    /** 扫描范围来源配置文件路径；null 表示编程构造或尚未从文件加载。 */
    public String getConfigSourcePath() { return configSourcePath; }
    public void setConfigSourcePath(String configSourcePath) { this.configSourcePath = configSourcePath; }

    public String getDbName() { return dbName; }
    public void setDbName(String dbName) { this.dbName = dbName; }

    public String getLogLevel() { return logLevel; }
    public void setLogLevel(String logLevel) { this.logLevel = logLevel; }

    public boolean isVerbose() { return verbose; }
    public void setVerbose(boolean verbose) { this.verbose = verbose; }

    public boolean isWatchEnabled() { return watchEnabled; }
    public void setWatchEnabled(boolean watchEnabled) { this.watchEnabled = watchEnabled; }

    public String getWatchMode() { return watchMode; }
    public void setWatchMode(String watchMode) { this.watchMode = watchMode; }

    public int getWatchIntervalSeconds() { return watchIntervalSeconds; }
    public void setWatchIntervalSeconds(int watchIntervalSeconds) { this.watchIntervalSeconds = watchIntervalSeconds; }

    public int getWatchDebounceMs() { return watchDebounceMs; }
    public void setWatchDebounceMs(int watchDebounceMs) { this.watchDebounceMs = watchDebounceMs; }

    public String[] getWatchExclude() { return watchExclude; }
    public void setWatchExclude(String[] watchExclude) { this.watchExclude = watchExclude; }

    public boolean isAutoIndexOnStart() { return autoIndexOnStart; }
    public void setAutoIndexOnStart(boolean autoIndexOnStart) { this.autoIndexOnStart = autoIndexOnStart; }

    public boolean isAutoRefresh() { return autoRefresh; }
    public void setAutoRefresh(boolean autoRefresh) { this.autoRefresh = autoRefresh; }

    public int getMaxResultBytes() { return maxResultBytes; }
    public void setMaxResultBytes(int maxResultBytes) { this.maxResultBytes = maxResultBytes; }
    public boolean isIndexNonJavaSources() { return indexNonJavaSources; }
    public void setIndexNonJavaSources(boolean indexNonJavaSources) { this.indexNonJavaSources = indexNonJavaSources; }
    /** MCP 工具档位：full（默认，暴露全部 34 个工具）或 core（只暴露 6 个任务型 facade）。 */
    private String toolProfile = "full";
    public String getToolProfile() { return toolProfile; }
    public void setToolProfile(String toolProfile) { this.toolProfile = toolProfile == null ? "full" : toolProfile; }

    /**
     * 获取数据库文件的完整路径
     */
    public Path getDbPath() {
        return dataDir.resolve(dbName);
    }
}
