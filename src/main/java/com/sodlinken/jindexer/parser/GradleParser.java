package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.Dependency;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gradle 构建文件依赖解析器
 * 支持 Groovy DSL (build.gradle) 和 Kotlin DSL (build.gradle.kts)：
 * <ul>
 *   <li>短格式 {@code implementation 'group:artifact:version[:classifier]'} 与 {@code implementation("...")}</li>
 *   <li>Map / 命名参数格式（有无花括号均可）：{@code implementation group: 'g', name: 'a', version: 'v'}</li>
 *   <li>版本变量：同一构建脚本的 ext 块、{@code ext.xxx = ...}、{@code val}/{@code def} 常量，
 *       以及同目录 gradle.properties；支持 {@code $var} 与 {@code ${var}}</li>
 *   <li>注释（// 与 /* ... *\/）内的依赖和字符串不参与解析；行号指向依赖声明所在行</li>
 * </ul>
 */
public class GradleParser {

    private static final String SCOPES = "implementation|api|compileOnly|runtimeOnly|compile|testImplementation|testRuntimeOnly|"
        + "testCompileOnly|testAnnotationProcessor|testCompile|annotationProcessor|kapt|providedCompile";

    private static final Pattern SHORT_PATTERN = Pattern.compile(
        "(?<![\\w.])(" + SCOPES + ")\\s*(?:\\(\\s*)?(['\"])([^'\"\\r\\n]+)\\2"
    );

    private static final Pattern MAP_PATTERN = Pattern.compile(
        "(?<![\\w.])(" + SCOPES + ")\\s*(?:\\(\\s*)?(?:\\{\\s*)?group\\s*[:=]\\s*(['\"])([^'\"]+)\\2[,;]?\\s+"
            + "name\\s*[:=]\\s*(['\"])([^'\"]+)\\4(?:[,;]?\\s+version\\s*[:=]\\s*(['\"])([^'\"]*)\\6)?"
    );

    private static final Pattern SIMPLE_ASSIGN = Pattern.compile(
        "(?m)^\\s*([A-Za-z_][\\w.]*)\\s*=\\s*(['\"])([^'\"\\r\\n]+)\\2"
    );

    private static final Pattern VAL_DEF = Pattern.compile(
        "(?m)^\\s*(?:val|def|var)\\s+([A-Za-z_]\\w*)(?:\\s*:\\s*String)?\\s*=\\s*(['\"])([^'\"\\r\\n]+)\\2"
    );

    private static final Pattern EXT_ASSIGN = Pattern.compile(
        "(?m)^\\s*ext\\.([A-Za-z_]\\w*)\\s*=\\s*(['\"])([^'\"\\r\\n]+)\\2"
    );

    private static final Pattern EXTRA_SET = Pattern.compile(
        "(?m)^\\s*extra\\s*\\[\\s*(['\"])([A-Za-z_]\\w*)\\1\\s*\\]\\s*=\\s*(['\"])([^'\"\\r\\n]+)\\3"
    );

    private static final Pattern EXTRA_BY = Pattern.compile(
        "(?m)^\\s*(?:val|var)\\s+([A-Za-z_]\\w*)\\s+by\\s+extra\\s*\\(\\s*(['\"])([^'\"\\r\\n]+)\\2\\s*\\)"
    );

    private static final Pattern SET_CALL = Pattern.compile(
        "(?m)^\\s*set\\s*\\(\\s*(['\"])([A-Za-z_]\\w*)\\1\\s*,\\s*(['\"])([^'\"\\r\\n]+)\\3\\s*\\)"
    );

    private static final Pattern VAR_REF = Pattern.compile("\\$\\{([A-Za-z_][\\w.]*)\\}|\\$([A-Za-z_]\\w*)");

    /**
     * 解析 build.gradle / build.gradle.kts 文件
     */
    public List<Dependency> parse(String relativePath, Path filePath) throws IOException {
        String content = Files.readString(filePath, StandardCharsets.UTF_8);
        List<Dependency> deps = new ArrayList<>();

        String code = stripComments(content);
        Map<String, String> versionVars = extractVersionVars(code);
        Path parent = filePath.toAbsolutePath().getParent();
        if (parent != null) {
            versionVars.putAll(loadGradleProperties(parent.resolve("gradle.properties")));
        }

        List<int[]> blocks = findDependenciesBlocks(code);
        for (int[] block : blocks) {
            int from = block[0];
            String segment = code.substring(from, block[1]);

            // 先解析 Map / 命名参数格式（可能跨行），再解析短坐标格式；两者不会重叠
            Matcher mapMatcher = MAP_PATTERN.matcher(segment);
            while (mapMatcher.find()) {
                String scope = mapScope(mapMatcher.group(1));
                String groupId = mapMatcher.group(3);
                String artifactId = mapMatcher.group(5);
                String version = mapMatcher.group(7);
                if (version != null) version = resolveVar(version, versionVars);
                int line = lineAt(content, from + mapMatcher.start());
                deps.add(new Dependency(0, relativePath, line, groupId, artifactId, version, scope, Dependency.DepType.GRADLE, null));
            }

            Matcher shortMatcher = SHORT_PATTERN.matcher(segment);
            while (shortMatcher.find()) {
                String scope = mapScope(shortMatcher.group(1));
                String coordinate = shortMatcher.group(3);
                int line = lineAt(content, from + shortMatcher.start(1));
                parseCoordinate(relativePath, coordinate, scope, versionVars, line, deps);
            }
        }
        return deps;
    }

    /**
     * 判断是否为 Gradle 构建文件
     */
    public static boolean isGradleFile(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        return "build.gradle".equals(lower) || "build.gradle.kts".equals(lower);
    }

    private void parseCoordinate(String relativePath, String coordinate, String scope,
                                  Map<String, String> versionVars, int line, List<Dependency> deps) {
        String resolved = resolveVar(coordinate, versionVars);
        String[] parts = resolved.split(":", -1);
        if (parts.length < 2 || parts[0].isBlank() || parts[1].isBlank()) return;

        String groupId = parts[0];
        String artifactId = parts[1];
        String version = parts.length >= 3 && !parts[2].isBlank() ? parts[2] : null;
        if (version != null) version = resolveVar(version, versionVars);
        String classifier = parts.length >= 4 && !parts[3].isBlank() ? parts[3] : null;
        deps.add(new Dependency(
            0, relativePath, line, groupId, artifactId, version, scope,
            Dependency.DepType.GRADLE, classifier
        ));
    }

    /** 只提取 ext / val / def / extra / set(...) 等显式版本变量定义，不再把 rootProject.name 等任意赋值当版本。 */
    private Map<String, String> extractVersionVars(String code) {
        Map<String, String> vars = new LinkedHashMap<>();
        Matcher ext = EXT_ASSIGN.matcher(code);
        while (ext.find()) vars.put(ext.group(1), ext.group(3));
        Matcher val = VAL_DEF.matcher(code);
        while (val.find()) vars.put(val.group(1), val.group(3));
        Matcher extra = EXTRA_SET.matcher(code);
        while (extra.find()) vars.put(extra.group(2), extra.group(4));
        Matcher by = EXTRA_BY.matcher(code);
        while (by.find()) vars.put(by.group(1), by.group(3));

        for (int[] block : findBlocks(code, "ext")) {
            String body = code.substring(block[0], block[1]);
            Matcher assign = SIMPLE_ASSIGN.matcher(body);
            while (assign.find()) {
                String key = assign.group(1);
                if (key.startsWith("ext.")) key = key.substring(4);
                if (!key.contains(".")) vars.put(key, assign.group(3));
            }
            Matcher set = SET_CALL.matcher(body);
            while (set.find()) vars.put(set.group(2), set.group(4));
        }
        return vars;
    }

    private Map<String, String> loadGradleProperties(Path propertiesFile) {
        Map<String, String> vars = new LinkedHashMap<>();
        if (!Files.isRegularFile(propertiesFile)) return vars;
        try {
            for (String line : Files.readAllLines(propertiesFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) continue;
                int sep = indexOfSeparator(trimmed);
                if (sep <= 0) continue;
                String key = trimmed.substring(0, sep).trim();
                String value = trimmed.substring(sep + 1).trim();
                if (!key.isEmpty()) vars.put(key, value);
            }
        } catch (IOException ignored) {
            // gradle.properties 不可读时忽略，不影响构建脚本本身解析
        }
        return vars;
    }

    private int indexOfSeparator(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '=' || c == ':') return i;
        }
        return -1;
    }

    /**
     * 替换结果中的版本变量：先按完整值匹配（旧行为），再替换 {@code ${var}} 与 {@code $var}。
     * 未定义的变量保持原样（不猜测）。
     */
    private String resolveVar(String value, Map<String, String> vars) {
        if (value == null) return null;
        String current = value.trim();
        if (vars.containsKey(current)) return vars.get(current);
        for (int pass = 0; pass < 3; pass++) {
            Matcher m = VAR_REF.matcher(current);
            StringBuffer sb = new StringBuffer();
            boolean[] changed = {false};
            while (m.find()) {
                String name = m.group(1) != null ? m.group(1) : m.group(2);
                String replacement = vars.get(name);
                if (replacement != null) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                    changed[0] = true;
                } else {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                }
            }
            m.appendTail(sb);
            current = sb.toString();
            if (!changed[0]) break;
        }
        return current;
    }

    private String mapScope(String gradleScope) {
        return switch (gradleScope.toLowerCase(Locale.ROOT)) {
            case "api" -> "compile";
            case "compileonly", "kapt", "annotationprocessor", "providedcompile" -> "provided";
            case "runtimeonly" -> "runtime";
            case "testimplementation", "testruntimeonly", "testcompileonly", "testannotationprocessor", "testcompile" -> "test";
            default -> "compile";
        };
    }

    /** 去掉 // 与 /* *\/ 注释（替换为空格并保留换行），字符串字面量原样保留。 */
    private static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\'' || c == '"') {
                int end = skipString(src, i);
                out.append(src, i, end);
                i = end;
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n' && src.charAt(i) != '\r') {
                    out.append(' ');
                    i++;
                }
            } else if (c == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                out.append("  ");
                i += 2;
                while (i < n) {
                    if (src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                        out.append("  ");
                        i += 2;
                        break;
                    }
                    char ch = src.charAt(i++);
                    out.append(ch == '\n' || ch == '\r' ? ch : ' ');
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static List<int[]> findDependenciesBlocks(String code) {
        return findBlocks(code, "dependencies");
    }

    /** 查找 {@code name { ... }} 块的内容区间（去掉花括号），支持嵌套花括号并跳过字符串。 */
    private static List<int[]> findBlocks(String code, String name) {
        List<int[]> blocks = new ArrayList<>();
        int n = code.length();
        int i = 0;
        while (i < n) {
            char c = code.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipString(code, i);
                continue;
            }
            if (isIdentStart(c)) {
                int start = i;
                while (i < n && isIdentChar(code.charAt(i))) i++;
                if (!code.substring(start, i).equals(name)) continue;
                int j = i;
                while (j < n && Character.isWhitespace(code.charAt(j))) j++;
                if (j >= n || code.charAt(j) != '{') continue;
                int bodyStart = j + 1;
                int depth = 1;
                int k = bodyStart;
                while (k < n && depth > 0) {
                    char ch = code.charAt(k);
                    if (ch == '\'' || ch == '"') {
                        k = skipString(code, k);
                        continue;
                    }
                    if (ch == '{') depth++;
                    else if (ch == '}') depth--;
                    k++;
                }
                int bodyEnd = depth == 0 ? k - 1 : n;
                blocks.add(new int[]{bodyStart, bodyEnd});
                i = k;
                continue;
            }
            i++;
        }
        return blocks;
    }

    private static int skipString(String s, int quotePos) {
        char quote = s.charAt(quotePos);
        if (quotePos + 2 < s.length() && s.charAt(quotePos + 1) == quote && s.charAt(quotePos + 2) == quote) {
            // Kotlin 三引号原始字符串
            int end = s.indexOf(String.valueOf(quote).repeat(3), quotePos + 3);
            return end < 0 ? s.length() : end + 3;
        }
        int i = quotePos + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) return i + 1;
            if (c == '\n' || c == '\r') return i;
            i++;
        }
        return n;
    }

    private static int lineAt(String content, int index) {
        int line = 1;
        int end = Math.min(index, content.length());
        for (int i = 0; i < end; i++) {
            if (content.charAt(i) == '\n') line++;
        }
        return line;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
