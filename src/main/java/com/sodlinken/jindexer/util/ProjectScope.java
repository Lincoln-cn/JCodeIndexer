package com.sodlinken.jindexer.util;

import com.sodlinken.jindexer.config.Config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 项目扫描范围：统一解释（1）.gitignore 规则（含嵌套 .gitignore 与 .git/info/exclude，支持 ! 反选、
 * 目录尾斜杠、前导/中间斜杠锚定、* ? [] ** 通配）与（2）config.yaml 的 include_patterns /
 * exclude_patterns，供索引扫描（Indexer）、增量索引与工作区文本检索（search_code）共用。
 *
 * <p>索引侧：服从 config.excludePatterns + .gitignore（respect_gitignore，默认 true），并且只接受
 * include_patterns 命中的文件。检索侧：服从 config.excludePatterns + .gitignore 与内置噪声目录，
 * 但不受 include_patterns 约束（搜索仍可覆盖未索引的文本类型，例如 .xml、.md、.sql）。</p>
 *
 * <p>注意：被忽略的目录在遍历时整棵剪枝（与 git 一致：父目录被忽略时，其中的 ! 反选不生效）。</p>
 */
public final class ProjectScope {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectScope.class);
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    /** 遍历查找 .gitignore 时始终跳过的目录，避免扫描构建产物与 VCS 内部。 */
    private static final Set<String> IGNORE_FILE_WALK_SKIP = Set.of(
            ".git", ".jindexer", ".idea", "target", "build", "out", "node_modules", ".gradle");

    private static final List<String> SEARCH_HARD_EXCLUDES = List.of(
            "**/target/**", "**/build/**", "**/out/**", "**/.git/**", "**/node_modules/**",
            "**/.jindexer/**", "**/.idea/**", "**/.gradle/**");

    private record Rule(Pattern pattern, boolean negated, boolean dirOnly) {}

    private record Layer(Path baseDir, List<Rule> rules) {}

    private final Path root;
    private final List<Layer> layers;
    private final List<Pattern> excludeGlobs;
    private final List<Pattern> includeGlobs;
    private final String fingerprint;

    private ProjectScope(Path root, boolean respectGitignore, List<String> configExcludes, List<String> configIncludes) {
        this.root = root;
        this.layers = respectGitignore && root != null ? loadGitignoreLayers(root) : List.of();
        this.excludeGlobs = compileGlobs(configExcludes);
        this.includeGlobs = compileGlobs(configIncludes);
        this.fingerprint = computeFingerprint(root, respectGitignore, configIncludes, configExcludes);
    }

    /** 索引扫描使用的范围：.gitignore + exclude_patterns + include_patterns。 */
    public static ProjectScope forIndex(Path root, Config config) {
        List<String> excludes = new ArrayList<>();
        List<String> includes = new ArrayList<>();
        if (config != null) {
            if (config.getExcludePatterns() != null) excludes.addAll(List.of(config.getExcludePatterns()));
            if (config.getIncludePatterns() != null) includes.addAll(List.of(config.getIncludePatterns()));
        }
        boolean respectGitignore = config == null || config.isRespectGitignore();
        // VCS 元数据与索引自身的数据目录永不进入索引
        excludes.add("**/.git/**");
        excludes.add("**/.jindexer/**");
        if (respectGitignore) {
            // 默认排除文档/临时目录中的源码副本与脚本，避免噪声污染符号与 AST 证据；
            // 关闭 respect_gitignore 时不再附加这些噪声默认值（便于显式索引 innerdoc 等目录）。
            excludes.add("**/innerdoc/**");
            excludes.add("**/tmp/**");
            excludes.add("**/temp/**");
            excludes.add("**/.tmp/**");
        }
        return new ProjectScope(root, respectGitignore, excludes, includes);
    }

    /** 工作区文本检索使用的范围：.gitignore + 内置硬排除目录 + config.exclude_patterns；不应用 include_patterns。 */
    public static ProjectScope forSearch(Path root, Config config) {
        List<String> excludes = new ArrayList<>(SEARCH_HARD_EXCLUDES);
        if (config != null && config.getExcludePatterns() != null) {
            excludes.addAll(List.of(config.getExcludePatterns()));
        }
        boolean respectGitignore = config == null || config.isRespectGitignore();
        return new ProjectScope(root, respectGitignore, excludes, List.of());
    }

    /** 适用于任意路径（文件或目录均返回 false 以外的判断）：该目录是否应被整棵剪枝。 */
    public boolean isExcludedDirectory(String relativeDir) {
        if (relativeDir == null) return false;
        String rel = normalize(relativeDir);
        if (rel.isEmpty()) return false;
        if (matchesAnyGlob(excludeGlobs, rel + "/") || matchesAnyGlob(excludeGlobs, rel)) return true;
        return isGitignored(rel, true);
    }

    /** 文件（相对项目根的路径）是否被排除（含其祖先目录被排除的情况）。 */
    public boolean isExcludedFile(String relativeFile) {
        if (relativeFile == null) return true;
        String rel = normalize(relativeFile);
        if (rel.isEmpty()) return true;
        String[] parts = rel.split("/");
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) prefix.append('/');
            prefix.append(parts[i]);
            String dir = prefix.toString();
            if (matchesAnyGlob(excludeGlobs, dir + "/") || matchesAnyGlob(excludeGlobs, dir)
                    || isGitignored(dir, true)) {
                return true;
            }
        }
        if (matchesAnyGlob(excludeGlobs, rel)) return true;
        return isGitignored(rel, false);
    }

    /** 是否允许进入索引：未被排除且（未配置 include_patterns 或命中任一 include）。 */
    public boolean isIndexable(String relativeFile) {
        if (relativeFile == null) return false;
        if (isExcludedFile(relativeFile)) return false;
        if (includeGlobs.isEmpty()) return true;
        return matchesAnyGlob(includeGlobs, normalize(relativeFile));
    }

    /** 是否命中 include_patterns（未配置时恒为 true）。 */
    public boolean matchesIncludePatterns(String relativeFile) {
        if (includeGlobs.isEmpty()) return true;
        return matchesAnyGlob(includeGlobs, normalize(relativeFile));
    }

    public int gitignoreLayerCount() {
        return layers.size();
    }

    /**
     * 扫描范围指纹：include_patterns / exclude_patterns（去重、排序、规范化）与 respect_gitignore 的哈希；
     * respect_gitignore=true 时还纳入实际生效的 .gitignore 与 .git/info/exclude 内容，
     * 因此改动 .gitignore 同样会被识别为扫描范围变化。
     */
    public String fingerprint() {
        return fingerprint;
    }

    private static String computeFingerprint(Path root, boolean respectGitignore,
                                             List<String> configIncludes, List<String> configExcludes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("jcodeindex-scope-v1\n".getBytes(StandardCharsets.UTF_8));
            md.update(("include=" + canonicalList(configIncludes) + "\n").getBytes(StandardCharsets.UTF_8));
            md.update(("exclude=" + canonicalList(configExcludes) + "\n").getBytes(StandardCharsets.UTF_8));
            md.update(("respect_gitignore=" + respectGitignore + "\n").getBytes(StandardCharsets.UTF_8));
            if (respectGitignore && root != null) {
                for (Map.Entry<String, String> e : readIgnoreSources(root).entrySet()) {
                    md.update(("ignore-file=" + e.getKey() + "\n").getBytes(StandardCharsets.UTF_8));
                    md.update(e.getValue().replace("\r\n", "\n").replace('\r', '\n').getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                }
            }
            return "scope-v1:" + HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 规范化并排序的规则集合表示：去首尾空白、统一 /、去掉前导 ./ 与 /，去重后按字典序用换行连接。 */
    private static String canonicalList(List<String> patterns) {
        TreeSet<String> set = new TreeSet<>();
        if (patterns != null) {
            for (String raw : patterns) {
                if (raw == null) continue;
                String p = raw.trim();
                if (p.isEmpty()) continue;
                p = p.replace('\\', '/');
                while (p.startsWith("./")) p = p.substring(2);
                while (p.startsWith("/")) p = p.substring(1);
                while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
                if (!p.isEmpty()) set.add(p);
            }
        }
        return String.join("\n", set);
    }

    /** 读取生效的忽略规则文件（相对路径 -> 内容），顺序固定：.git/info/exclude 在前，.gitignore 按路径排序。 */
    private static Map<String, String> readIgnoreSources(Path root) {
        Map<String, String> sources = new LinkedHashMap<>();
        Path infoExclude = root.resolve(".git").resolve("info").resolve("exclude");
        if (Files.isRegularFile(infoExclude)) {
            try {
                sources.put(".git/info/exclude", Files.readString(infoExclude, StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.debug("读取 {} 失败: {}", infoExclude, e.getMessage());
            }
        }
        List<Path> ignoreFiles = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        Path name = dir.getFileName();
                        if (name != null && IGNORE_FILE_WALK_SKIP.contains(name.toString().toLowerCase(Locale.ROOT))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && ".gitignore".equals(file.getFileName().toString())) {
                        ignoreFiles.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("遍历 .gitignore 失败: {}", e.getMessage());
        }
        List<String> keys = new ArrayList<>();
        for (Path f : ignoreFiles) {
            keys.add(normalize(root.relativize(f).toString()));
        }
        keys.sort(Comparator.naturalOrder());
        for (String rel : keys) {
            try {
                sources.put(rel, Files.readString(root.resolve(rel), StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.debug("读取 {} 失败: {}", rel, e.getMessage());
            }
        }
        return sources;
    }

    // ==================== .gitignore ====================

    private boolean isGitignored(String rel, boolean isDirectory) {
        if (layers.isEmpty()) return false;
        boolean ignored = false;
        for (Layer layer : layers) {
            String prefix = layerPrefix(layer.baseDir());
            String sub;
            if (prefix.isEmpty()) {
                sub = rel;
            } else if (rel.startsWith(prefix + "/")) {
                sub = rel.substring(prefix.length() + 1);
            } else {
                continue;
            }
            for (Rule rule : layer.rules()) {
                if (rule.dirOnly() && !isDirectory) continue;
                if (rule.pattern().matcher(sub).matches()) {
                    ignored = !rule.negated();
                }
            }
        }
        return ignored;
    }

    private String layerPrefix(Path baseDir) {
        if (baseDir == null || root == null) return "";
        try {
            if (baseDir.equals(root)) return "";
            String p = normalize(root.relativize(baseDir).toString());
            return ".".equals(p) ? "" : p;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static List<Layer> loadGitignoreLayers(Path root) {
        List<Layer> layers = new ArrayList<>();
        // .git/info/exclude 优先级低于任意 .gitignore，先加载
        Path infoExclude = root.resolve(".git").resolve("info").resolve("exclude");
        if (Files.isRegularFile(infoExclude)) {
            Layer layer = parseLayer(root, infoExclude, root);
            if (!layer.rules().isEmpty()) layers.add(layer);
        }
        List<Path> ignoreFiles = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        Path name = dir.getFileName();
                        if (name != null && IGNORE_FILE_WALK_SKIP.contains(name.toString().toLowerCase(Locale.ROOT))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && ".gitignore".equals(file.getFileName().toString())) {
                        ignoreFiles.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("遍历 .gitignore 失败: {}", e.getMessage());
        }
        // 父目录的 .gitignore 先于子目录（子目录规则后匹配、覆盖父目录）
        ignoreFiles.sort(Comparator.comparingInt(p -> root.relativize(p).getNameCount()));
        for (Path f : ignoreFiles) {
            Layer layer = parseLayer(root, f, f.getParent());
            if (!layer.rules().isEmpty()) layers.add(layer);
        }
        return layers;
    }

    private static Layer parseLayer(Path root, Path file, Path baseDir) {
        List<Rule> rules = new ArrayList<>();
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String raw : lines) {
                String line = raw;
                if (!line.isEmpty() && line.charAt(0) == '\uFEFF') line = line.substring(1);
                line = stripTrailingUnescapedSpaces(line);
                if (line.isEmpty() || line.startsWith("#")) continue;
                boolean negated = false;
                if (line.startsWith("!")) {
                    negated = true;
                    line = line.substring(1);
                } else if (line.startsWith("\\#") || line.startsWith("\\!")) {
                    line = line.substring(1);
                }
                if (line.isEmpty()) continue;
                boolean dirOnly = false;
                if (line.endsWith("/") && !line.endsWith("\\/")) {
                    dirOnly = true;
                    line = line.substring(0, line.length() - 1);
                }
                if (line.isEmpty()) continue;
                boolean anchored;
                if (line.startsWith("/")) {
                    anchored = true;
                    line = line.substring(1);
                } else {
                    anchored = line.contains("/");
                }
                if (line.isEmpty()) continue;
                Pattern pattern = compileGitignorePattern(line, anchored);
                rules.add(new Rule(pattern, negated, dirOnly));
            }
        } catch (IOException e) {
            log.debug("读取 {} 失败: {}", file, e.getMessage());
        }
        return new Layer(baseDir, List.copyOf(rules));
    }

    private static String stripTrailingUnescapedSpaces(String line) {
        int end = line.length();
        while (end > 0 && line.charAt(end - 1) == ' ') {
            int backslashes = 0;
            for (int i = end - 2; i >= 0 && line.charAt(i) == '\\'; i--) backslashes++;
            if (backslashes % 2 == 1) break;
            end--;
        }
        return line.substring(0, end);
    }

    static Pattern compileGitignorePattern(String pattern, boolean anchored) {
        StringBuilder sb = new StringBuilder();
        if (!anchored) sb.append("(?:.*/)?");
        int i = 0;
        int n = pattern.length();
        while (i < n) {
            char ch = pattern.charAt(i);
            if (ch == '*') {
                int j = i;
                while (j < n && pattern.charAt(j) == '*') j++;
                int count = j - i;
                boolean prevSlash = i == 0 || pattern.charAt(i - 1) == '/';
                boolean nextSlash = j < n && pattern.charAt(j) == '/';
                if (count >= 2) {
                    if (prevSlash && nextSlash) {
                        sb.append("(?:.*/)?");
                        j++; // 吞掉紧随其后的 '/'
                    } else {
                        sb.append(".*");
                    }
                } else {
                    sb.append("[^/]*");
                }
                i = j;
            } else if (ch == '?') {
                sb.append("[^/]");
                i++;
            } else if (ch == '[') {
                int j = pattern.indexOf(']', i + 1);
                if (j < 0) {
                    sb.append("\\[");
                    i++;
                } else {
                    String cls = pattern.substring(i + 1, j);
                    if (cls.startsWith("!")) cls = "^" + cls.substring(1);
                    sb.append('[').append(cls).append(']');
                    i = j + 1;
                }
            } else if (ch == '\\' && i + 1 < n) {
                sb.append(Pattern.quote(String.valueOf(pattern.charAt(i + 1))));
                i += 2;
            } else {
                sb.append(Pattern.quote(String.valueOf(ch)));
                i++;
            }
        }
        // 目录规则：忽略目录本身以及其所有后代（当调用方以相对路径直接询问文件时也能命中）
        return Pattern.compile(sb.toString(), FLAGS);
    }

    // ==================== config glob ====================

    private static List<Pattern> compileGlobs(List<String> globs) {
        List<Pattern> result = new ArrayList<>();
        if (globs == null) return result;
        for (String raw : globs) {
            if (raw == null) continue;
            String g = raw.trim();
            if (g.isEmpty()) continue;
            result.add(Pattern.compile(globToRegex(g), FLAGS));
        }
        return result;
    }

    private static boolean matchesAnyGlob(List<Pattern> patterns, String rel) {
        for (Pattern p : patterns) {
            if (p.matcher(rel).matches()) return true;
        }
        return false;
    }

    /** config 路径 glob（相对项目根）：无 / 时匹配任意深度的文件名；** 跨目录；* 与 ? 不跨 /。 */
    static String globToRegex(String glob) {
        String g = glob.replace('\\', '/').trim();
        while (g.startsWith("./")) g = g.substring(2);
        if (g.startsWith("/")) g = g.substring(1);
        if (g.isEmpty()) return "(?!)";
        if (!g.contains("/")) g = "**/" + g;
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int n = g.length();
        while (i < n) {
            char ch = g.charAt(i);
            if (ch == '*') {
                int j = i;
                while (j < n && g.charAt(j) == '*') j++;
                int count = j - i;
                if (count >= 2) {
                    boolean nextSlash = j < n && g.charAt(j) == '/';
                    if (nextSlash) {
                        sb.append("(?:.*/)?");
                        j++;
                    } else {
                        sb.append(".*");
                    }
                } else {
                    sb.append("[^/]*");
                }
                i = j;
            } else if (ch == '?') {
                sb.append("[^/]");
                i++;
            } else {
                sb.append(Pattern.quote(String.valueOf(ch)));
                i++;
            }
        }
        return sb.toString();
    }

    private static String normalize(String path) {
        String p = path.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }
}
