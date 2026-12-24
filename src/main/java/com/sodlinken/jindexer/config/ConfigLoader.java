package com.sodlinken.jindexer.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 配置加载器，优先级：环境变量 > CLI 参数 > config.yaml > 默认值
 *
 * <p>配置文件定位：优先 {@code <projectRoot>/.jindexer/config.yaml}，只有它不存在时才读取
 * {@code <projectRoot>/config.yaml}。解析失败或扫描范围配置取值非法时抛出 {@link ConfigException}，
 * 不会静默退回默认值/全量扫描。</p>
 */
public class ConfigLoader {

    private static final Logger log = LoggerFactory.getLogger(ConfigLoader.class);

    /** 环境变量：覆盖 auto_index_on_start（优先级最高：环境变量 > CLI > config.yaml > 默认 true）。 */
    public static final String ENV_AUTO_INDEX_ON_START = "INDEXER_AUTO_INDEX_ON_START";
    /** 环境变量：覆盖 auto_refresh（严格布尔，非法值报 ConfigException）。 */
    public static final String ENV_AUTO_REFRESH = "INDEXER_AUTO_REFRESH";

    /**
     * 解析布尔开关（用于环境变量与 CLI 参数）。
     *
     * @return 无法识别时返回 {@code null}（调用方应告警并忽略，而不是当作 false）
     */
    public static Boolean parseBooleanSwitch(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "true", "1", "yes", "on" -> Boolean.TRUE;
            case "false", "0", "no", "off" -> Boolean.FALSE;
            default -> null;
        };
    }

    /**
     * 加载配置：先读 config.yaml，再用环境变量覆盖。
     *
     * @throws ConfigException 配置文件存在但无法读取、YAML 非法或扫描范围配置取值非法
     */
    public static Config load(Path projectRoot, Path dataDir) {
        Config config = new Config();
        config.setProjectRoot(projectRoot);
        config.setDataDir(dataDir);

        // 尝试读取 config.yaml
        loadFromFile(config, projectRoot);

        // 环境变量覆盖（优先级最高）
        applyEnvironmentOverrides(config);

        log.info("配置加载完成: projectRoot={}, dataDir={}",
            config.getProjectRoot(), config.getDataDir());
        return config;
    }

    private static Path resolveConfigPath(Path projectRoot) {
        if (projectRoot == null) return null;
        Path configPath = projectRoot.resolve(".jindexer/config.yaml");
        if (!Files.exists(configPath)) {
            // 只有 .jindexer/config.yaml 不存在时才回退到项目根目录下的 config.yaml
            configPath = projectRoot.resolve("config.yaml");
        }
        return Files.exists(configPath) ? configPath : null;
    }

    private static void loadFromFile(Config config, Path projectRoot) {
        Path configPath = resolveConfigPath(projectRoot);
        if (configPath == null) {
            log.info("未找到配置文件，使用默认配置");
            return;
        }

        log.info("读取配置文件: {}", configPath);
        Map<String, Object> map = readConfigMap(configPath);
        if (map != null) {
            try {
                applyMapValues(config, map, configPath);
            } catch (ConfigException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new ConfigException(configPath.toString(), "配置项类型错误（请检查各小节是否为键值映射、取值是否为预期类型）"
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            }
        }
        config.setConfigSourcePath(configPath.toString());
    }

    /**
     * 读取 YAML 顶层映射。文件为空返回 null；顶层不是映射、读取失败或 YAML 语法错误时抛出 ConfigException。
     */
    private static Map<String, Object> readConfigMap(Path configPath) {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        try (InputStream is = Files.newInputStream(configPath)) {
            Object loaded = yaml.load(is);
            if (loaded == null) return null;
            if (!(loaded instanceof Map<?, ?> raw)) {
                throw new ConfigException(configPath.toString(), "配置文件顶层必须是键值映射（YAML mapping）");
            }
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                map.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return map;
        } catch (ConfigException e) {
            throw e;
        } catch (IOException e) {
            throw new ConfigException(configPath.toString(), "读取配置文件失败: " + e.getMessage());
        } catch (RuntimeException e) {
            throw new ConfigException(configPath.toString(), "解析配置文件失败: " + e.getMessage());
        }
    }

    /**
     * 重新读取当前配置文件中的扫描范围（include_patterns / exclude_patterns / respect_gitignore），
     * 校验通过后原地替换 target 的这三个字段。其他运行时设置（dataDir、dbName、watch* 等）保持不变。
     *
     * <p>语义：
     * <ul>
     *   <li>配置文件存在且合法：以文件当前内容为准（未写的键回到 Config 默认值）；</li>
     *   <li>配置文件非法/不可读：抛出 {@link ConfigException}，target 保持上一次有效配置不变；</li>
     *   <li>没有配置文件：若 target 之前来自文件（文件已被删除），恢复为默认范围；若是编程构造的 Config
     *       （从未从文件加载），保留其当前值。</li>
     * </ul>
     */
    public static synchronized void reloadScope(Config target) {
        if (target == null || target.getProjectRoot() == null) return;
        Path configPath = resolveConfigPath(target.getProjectRoot());
        if (configPath == null) {
            if (target.getConfigSourcePath() != null) {
                Config defaults = new Config();
                target.replaceScope(defaults.getIncludePatterns(), defaults.getExcludePatterns(), defaults.isRespectGitignore());
                target.setConfigSourcePath(null);
                log.warn("配置文件已不存在，扫描范围恢复为默认值（projectRoot={}）", target.getProjectRoot());
            }
            return;
        }
        Map<String, Object> map = readConfigMap(configPath);
        Config fresh = new Config();
        fresh.setProjectRoot(target.getProjectRoot());
        fresh.setDataDir(target.getDataDir());
        if (map != null) {
            applyScopeValues(fresh, map, configPath);
        }
        boolean changed = !sameScope(target, fresh);
        target.replaceScope(fresh.getIncludePatterns(), fresh.getExcludePatterns(), fresh.isRespectGitignore());
        target.setConfigSourcePath(configPath.toString());
        if (changed) {
            log.info("扫描范围配置已重新加载: {}", configPath);
        }
    }

    private static boolean sameScope(Config a, Config b) {
        return Arrays.equals(a.getIncludePatterns(), b.getIncludePatterns())
            && Arrays.equals(a.getExcludePatterns(), b.getExcludePatterns())
            && a.isRespectGitignore() == b.isRespectGitignore();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> nestedMap(Map<String, Object> map, String key, Path configPath) {
        Object value = map.get(key);
        if (value instanceof Map<?, ?> raw) {
            return (Map<String, Object>) raw;
        }
        throw new ConfigException(configPath.toString(), key + " 必须是键值映射（YAML mapping），实际为: " + describe(value));
    }

    private static String describe(Object value) {
        if (value == null) return "null";
        String s = String.valueOf(value);
        return s.length() > 80 ? s.substring(0, 77) + "..." : s;
    }

    private static void applyScopeValues(Config config, Map<String, Object> map, Path configPath) {
        // 扫描范围（根级配置，README 推荐写在 .jindexer/config.yaml）：
        // include_patterns / exclude_patterns 既可以是用逗号/换行分隔的字符串，也可以是 YAML 字符串列表。
        if (map.containsKey("include_patterns")) {
            config.setIncludePatterns(requirePatternList(configPath, "include_patterns", map.get("include_patterns")));
        }
        if (map.containsKey("exclude_patterns")) {
            config.setExcludePatterns(requirePatternList(configPath, "exclude_patterns", map.get("exclude_patterns")));
        }
        if (map.containsKey("respect_gitignore")) {
            config.setRespectGitignore(requireBoolean(configPath, "respect_gitignore", map.get("respect_gitignore"), true));
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyMapValues(Config config, Map<String, Object> map, Path configPath) {
        map = normalizeFlatKeys(map, configPath);
        warnUnknownKeys(map, configPath);

        if (map.containsKey("indexing")) {
            Map<String, Object> indexing = nestedMap(map, "indexing", configPath);
            if (indexing.containsKey("threads")) {
                config.setIndexingThreads(requireInt(configPath, "indexing.threads", indexing.get("threads"), 4, 1, Integer.MAX_VALUE));
            }
            if (indexing.containsKey("extract_javadoc")) {
                config.setExtractJavadoc(requireBoolean(configPath, "indexing.extract_javadoc", indexing.get("extract_javadoc"), false));
            }
            if (indexing.containsKey("follow_symlinks")) {
                config.setFollowSymlinks(requireBoolean(configPath, "indexing.follow_symlinks", indexing.get("follow_symlinks"), false));
            }
            if (indexing.containsKey("max_file_size_kb")) {
                config.setMaxFileSizeKB(requireInt(configPath, "indexing.max_file_size_kb", indexing.get("max_file_size_kb"), 512, 1, Integer.MAX_VALUE));
            }
        }

        applyScopeValues(config, map, configPath);

        if (map.containsKey("data_dir")) {
            String dataDirStr = (String) map.get("data_dir");
            try {
                Path dataDirPath = Path.of(dataDirStr);
                if (!dataDirPath.isAbsolute()) {
                    dataDirPath = config.getProjectRoot().resolve(dataDirPath);
                }
                config.setDataDir(dataDirPath);
            } catch (Exception e) {
                log.warn("无效的数据目录路径: {}", dataDirStr);
            }
        }

        if (map.containsKey("storage")) {
            Map<String, Object> storage = nestedMap(map, "storage", configPath);
            if (storage.containsKey("db_name")) {
                config.setDbName(requireString(configPath, "storage.db_name", storage.get("db_name")));
            }
        }

        if (map.containsKey("log")) {
            Map<String, Object> logMap = nestedMap(map, "log", configPath);
            if (logMap.containsKey("level")) {
                config.setLogLevel(requireString(configPath, "log.level", logMap.get("level")));
            }
            if (logMap.containsKey("verbose")) {
                config.setVerbose(requireBoolean(configPath, "log.verbose", logMap.get("verbose"), false));
            }
        }

        // 文件监听配置
        if (map.containsKey("watch")) {
            Map<String, Object> watchMap = nestedMap(map, "watch", configPath);
            if (watchMap.containsKey("enabled")) {
                config.setWatchEnabled(requireBoolean(configPath, "watch.enabled", watchMap.get("enabled"), true));
            }
            if (watchMap.containsKey("mode")) {
                config.setWatchMode(requireString(configPath, "watch.mode", watchMap.get("mode")));
            }
            if (watchMap.containsKey("interval")) {
                config.setWatchIntervalSeconds(requireInt(configPath, "watch.interval", watchMap.get("interval"), 5, 1, Integer.MAX_VALUE));
            }
            if (watchMap.containsKey("debounce_ms")) {
                config.setWatchDebounceMs(requireInt(configPath, "watch.debounce_ms", watchMap.get("debounce_ms"), 500, 0, Integer.MAX_VALUE));
            }
            if (watchMap.containsKey("exclude")) {
                Object exclude = watchMap.get("exclude");
                if (!(exclude instanceof List<?> excludeList)) {
                    throw new ConfigException(configPath.toString(), "watch.exclude 必须是字符串列表");
                }
                List<String> list = new ArrayList<>();
                for (Object item : excludeList) {
                    if (!(item instanceof String s)) {
                        throw new ConfigException(configPath.toString(), "watch.exclude 必须是字符串列表（发现非字符串元素: " + describe(item) + "）");
                    }
                    list.add(s);
                }
                config.setWatchExclude(list.toArray(new String[0]));
            }
        }

        // 多项目配置
        if (map.containsKey("projects")) {
            List<Config.Project> projects = new ArrayList<>();
            Object rawProjects = map.get("projects");
            if (!(rawProjects instanceof List<?> projectList)) {
                throw new ConfigException(configPath.toString(), "projects 必须是 {name, root} 列表");
            }
            for (Object item : projectList) {
                if (!(item instanceof Map<?, ?> proj)) {
                    throw new ConfigException(configPath.toString(), "projects 的每一项都必须是 {name, root} 映射");
                }
                Object name = proj.get("name");
                Object root = proj.get("root");
                if (name instanceof String nameStr && root instanceof String rootStr) {
                    projects.add(new Config.Project(nameStr, Path.of(rootStr)));
                }
            }
            config.setProjects(projects);
        }

        // 自动发现多模块
        if (map.containsKey("auto_discover")) {
            config.setAutoDiscover(requireBoolean(configPath, "auto_discover", map.get("auto_discover"), false));
        }

        // 启动时对空索引自动触发后台索引
        if (map.containsKey("auto_index_on_start")) {
            config.setAutoIndexOnStart(requireBoolean(configPath, "auto_index_on_start", map.get("auto_index_on_start"), true));
        }
        // 工具调用入口的自动刷新（默认开启）；YAML 严格布尔：只接受不加引号的 true/false，字符串/数字一律报 ConfigException
        if (map.containsKey("auto_refresh")) {
            config.setAutoRefresh(requireYamlBoolean(configPath.toString(), "auto_refresh", map.get("auto_refresh")));
        }
        if (map.containsKey("index_non_java_sources")) {
            config.setIndexNonJavaSources(requireBoolean(configPath, "index_non_java_sources", map.get("index_non_java_sources"), false));
        }
        // MCP 工具档位：full（默认）| core（只暴露 6 个任务型 facade）
        if (map.containsKey("tool_profile")) {
            config.setToolProfile(requireToolProfile(configPath, map.get("tool_profile")));
        }

        // 列表型工具响应的默认字节预算（调用参数 max_result_bytes 可单次覆盖）
        if (map.containsKey("max_result_bytes")) {
            Object raw = map.get("max_result_bytes");
            int value;
            if (raw instanceof Number n) {
                value = n.intValue();
            } else if (raw instanceof String s) {
                try {
                    value = Integer.parseInt(s.trim());
                } catch (NumberFormatException e) {
                    throw new ConfigException(configPath.toString(), "max_result_bytes 必须是整数，实际为: " + describe(raw));
                }
            } else {
                throw new ConfigException(configPath.toString(), "max_result_bytes 必须是整数，实际为: " + describe(raw));
            }
            config.setMaxResultBytes(Math.max(1024, Math.min(524288, value)));
        }
    }

    /**
     * 旧版平铺键 → 嵌套规范键。嵌套写法优先；平铺键仍被接受并打印弃用告警，避免按旧文档配置静默失效。
     */
    private static final Map<String, String[]> LEGACY_FLAT_KEYS = Map.ofEntries(
        Map.entry("indexing_threads", new String[]{"indexing", "threads"}),
        Map.entry("extract_javadoc", new String[]{"indexing", "extract_javadoc"}),
        Map.entry("follow_symlinks", new String[]{"indexing", "follow_symlinks"}),
        Map.entry("max_file_size_kb", new String[]{"indexing", "max_file_size_kb"}),
        Map.entry("db_name", new String[]{"storage", "db_name"}),
        Map.entry("log_level", new String[]{"log", "level"}),
        Map.entry("verbose", new String[]{"log", "verbose"}),
        Map.entry("watch_enabled", new String[]{"watch", "enabled"}),
        Map.entry("watch_mode", new String[]{"watch", "mode"}),
        Map.entry("watch_interval_seconds", new String[]{"watch", "interval"}),
        Map.entry("watch_debounce_ms", new String[]{"watch", "debounce_ms"}),
        Map.entry("watch_exclude", new String[]{"watch", "exclude"})
    );

    private static final Map<String, List<String>> KNOWN_NESTED_KEYS = Map.of(
        "indexing", List.of("threads", "extract_javadoc", "follow_symlinks", "max_file_size_kb"),
        "storage", List.of("db_name"),
        "log", List.of("level", "verbose"),
        "watch", List.of("enabled", "mode", "interval", "debounce_ms", "exclude")
    );

    private static final List<String> KNOWN_TOP_KEYS = List.of(
        "indexing", "storage", "log", "watch", "include_patterns", "exclude_patterns", "respect_gitignore",
        "data_dir", "projects", "auto_discover", "auto_index_on_start", "auto_refresh", "index_non_java_sources", "max_result_bytes", "tool_profile"
    );

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeFlatKeys(Map<String, Object> raw, Path configPath) {
        Map<String, Object> map = new LinkedHashMap<>(raw);
        for (Map.Entry<String, String[]> legacy : LEGACY_FLAT_KEYS.entrySet()) {
            String flat = legacy.getKey();
            if (!raw.containsKey(flat)) continue;
            String section = legacy.getValue()[0];
            String nested = legacy.getValue()[1];
            String canonical = section + "." + nested;
            // 注意必须从已累积的 map 取 section：同一小节可能有多个平铺别名
            // （如 indexing_threads 与 max_file_size_kb），若每次都从 raw 重建会互相覆盖丢键。
            Object sectionRaw = map.get(section);
            if (sectionRaw != null && !(sectionRaw instanceof Map<?, ?>)) {
                // 让后续 nestedMap 统一报“必须是键值映射”，避免用平铺值掩盖结构性错误
                continue;
            }
            Map<String, Object> sectionMap = sectionRaw == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>((Map<String, Object>) sectionRaw);
            if (sectionMap.containsKey(nested)) {
                log.warn("配置项 '{}' 是旧版平铺写法，且 '{}' 已存在；以嵌套写法为准（{}）", flat, canonical, configPath);
                continue;
            }
            sectionMap.put(nested, raw.get(flat));
            map.put(section, sectionMap);
            log.warn("配置项 '{}' 是旧版平铺写法，已映射为 '{}'；请改用嵌套写法（{}）", flat, canonical, configPath);
        }
        return map;
    }

    private static void warnUnknownKeys(Map<String, Object> map, Path configPath) {
        for (String key : map.keySet()) {
            // 旧版平铺别名已映射到嵌套规范键并单独告警，不再重复报“未知配置项”
            if (LEGACY_FLAT_KEYS.containsKey(key)) continue;
            if (!KNOWN_TOP_KEYS.contains(key)) {
                log.warn("未知配置项 '{}'（位于 {}），已忽略；请检查拼写或缩进", key, configPath);
            }
        }
        for (Map.Entry<String, List<String>> section : KNOWN_NESTED_KEYS.entrySet()) {
            Object raw = map.get(section.getKey());
            if (!(raw instanceof Map<?, ?> nested)) continue;
            for (Object key : nested.keySet()) {
                String name = String.valueOf(key);
                if (!section.getValue().contains(name)) {
                    log.warn("未知配置项 '{}.{}'（位于 {}），已忽略；请检查拼写或缩进", section.getKey(), name, configPath);
                }
            }
        }
    }

    private static void applyEnvironmentOverrides(Config config) {
        applyEnvironmentOverrides(config, System.getenv());
    }

    /**
     * 应用环境变量覆盖（包级可见的重载便于测试）。优先级：环境变量 > CLI 参数 > config.yaml > 默认值。
     */
    static void applyEnvironmentOverrides(Config config, Map<String, String> env) {
        // INDEXER_THREADS
        String threads = env.get("INDEXER_THREADS");
        if (threads != null) {
            try {
                config.setIndexingThreads(Integer.parseInt(threads));
            } catch (NumberFormatException e) {
                log.warn("无效的 INDEXER_THREADS 值: {}", threads);
            }
        }

        // INDEXER_LOG_LEVEL
        String logLevel = env.get("INDEXER_LOG_LEVEL");
        if (logLevel != null && !logLevel.isBlank()) {
            config.setLogLevel(logLevel);
        }

        // INDEXER_AUTO_INDEX_ON_START：MCP 启动时是否自动为空索引建索引
        String autoIndex = env.get(ENV_AUTO_INDEX_ON_START);
        if (autoIndex != null && !autoIndex.isBlank()) {
            Boolean parsed = parseBooleanSwitch(autoIndex);
            if (parsed != null) {
                config.setAutoIndexOnStart(parsed);
            } else {
                log.warn("无效的 {} 值: {}（应为 true/false/1/0/yes/no/on/off），已忽略",
                    ENV_AUTO_INDEX_ON_START, autoIndex);
            }
        }
        // JINDEX_TOOL_PROFILE：MCP 工具档位（full|core），优先级最高
        String profile = env.get("JINDEX_TOOL_PROFILE");
        if (profile != null && !profile.isBlank()) {
            // 显式配置了环境变量就必须合法：非法值不能静默回落 full，否则工具面与配置预期悄悄不一致。
            config.setToolProfile(requireToolProfile(null, profile));
        }
        // INDEXER_AUTO_REFRESH：覆盖 auto_refresh；非法值必须显式失败，不能静默回落默认值
        String autoRefresh = env.get(ENV_AUTO_REFRESH);
        if (autoRefresh != null && !autoRefresh.isBlank()) {
            config.setAutoRefresh(requireStrictBoolean(ENV_AUTO_REFRESH, "auto_refresh", autoRefresh));
        }
    }

    private static String requireToolProfile(Path configPath, Object value) {
        String s = value == null ? "" : String.valueOf(value).trim().toLowerCase();
        if (!s.equals("full") && !s.equals("core")) {
            throw new ConfigException(configPath == null ? "JINDEX_TOOL_PROFILE" : configPath.toString(),
                "tool_profile 只能是 full 或 core，实际为: " + describe(value));
        }
        return s;
    }

    private static int requireInt(Path configPath, String key, Object value, int defaultValue, int min, int max) {
        if (value == null) {
            throw new ConfigException(configPath.toString(), key + " 必须是整数，实际为: null");
        }
        long parsed;
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            parsed = ((Number) value).longValue();
        } else if (value instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                throw new ConfigException(configPath.toString(), key + " 必须是整数，实际为: " + describe(value));
            }
            parsed = (long) d;
        } else if (value instanceof String s) {
            try {
                parsed = Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                throw new ConfigException(configPath.toString(), key + " 必须是整数，实际为: " + describe(value));
            }
        } else {
            throw new ConfigException(configPath.toString(), key + " 必须是整数，实际为: " + describe(value));
        }
        if (parsed < min || parsed > max) {
            throw new ConfigException(configPath.toString(),
                key + " 超出允许范围 [" + min + ", " + max + "]，实际为: " + parsed);
        }
        return (int) parsed;
    }

    private static String requireString(Path configPath, String key, Object value) {
        if (value instanceof String s) return s;
        throw new ConfigException(configPath.toString(), key + " 必须是字符串，实际为: " + describe(value));
    }

    /**
     * 扫描范围配置的严格列表解析：只接受字符串列表，或逗号/换行分隔的字符串；其他类型一律报错。
     */
    private static String[] requirePatternList(Path configPath, String key, Object value) {
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String s)) {
                    throw new ConfigException(configPath.toString(),
                        key + " 必须是字符串列表（发现非字符串元素: " + describe(item) + "）");
                }
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
            return out.toArray(new String[0]);
        }
        if (value instanceof String s) {
            List<String> out = new ArrayList<>();
            for (String part : s.split("[,\\r\\n]+")) {
                String t = part.trim();
                if (!t.isEmpty()) out.add(t);
            }
            return out.toArray(new String[0]);
        }
        throw new ConfigException(configPath.toString(),
            key + " 必须是字符串列表或逗号/换行分隔的字符串，实际为: " + describe(value));
    }

    private static boolean requireBoolean(Path configPath, String key, Object value, boolean defaultValue) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            Boolean parsed = parseBooleanSwitch(s);
            if (parsed != null) return parsed;
        }
        throw new ConfigException(configPath.toString(),
            key + " 应为 true 或 false，实际为: " + describe(value));
    }

    /**
     * YAML 配置中的严格布尔校验：只接受真正的布尔值（YAML 不加引号的 true/false）。
     * 带引号的字符串（即使内容是 "true"）、数字、yes/no/on/off 等一律报 ConfigException。
     */
    private static boolean requireYamlBoolean(String source, String key, Object value) {
        if (value instanceof Boolean b) return b;
        throw new ConfigException(source,
            key + " 必须是布尔值 true 或 false（YAML 中不要加引号），实际为: " + describe(value));
    }

    /**
     * 环境变量严格布尔校验：只接受忽略大小写（并去除首尾空白）的字符串 "true"/"false"。
     * 数字、yes/no/on/off 等宽松写法一律报 ConfigException，避免开关语义被静默误判。
     */
    private static boolean requireStrictBoolean(String source, String key, Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            String trimmed = s.trim();
            if ("true".equalsIgnoreCase(trimmed)) return true;
            if ("false".equalsIgnoreCase(trimmed)) return false;
        }
        throw new ConfigException(source,
            key + " 必须是布尔值 true 或 false，实际为: " + describe(value));
    }

    // 保留宽松解析供其他内部调用（当前未用于扫描范围）
    @SuppressWarnings("unused")
    private static String[] toStringArray(Object value) {
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null) out.add(String.valueOf(item));
            }
            return out.toArray(new String[0]);
        }
        if (value instanceof String s) {
            String[] parts = s.split(",");
            List<String> out = new ArrayList<>();
            for (String part : parts) {
                String t = part.trim();
                if (!t.isEmpty()) out.add(t);
            }
            return out.toArray(new String[0]);
        }
        return null;
    }
}
