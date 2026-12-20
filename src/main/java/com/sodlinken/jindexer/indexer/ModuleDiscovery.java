package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.parser.PomParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 多模块项目自动发现
 * 支持 Maven (pom.xml {@code <modules>}) 和 Gradle (settings.gradle(.kts) {@code include})。
 * Ant/Ivy 项目（build.xml/ivy.xml）不自动发现多模块：仅索引根目录（子目录中的 ivy.xml/build.xml
 * 仍在全仓扫描范围内，会被解析为依赖）。
 *
 * <p>模块发现始终限制在项目根目录内：规范化后越界的模块（如 {@code ..}）会被跳过，
 * 已访问目录（如 {@code .} 或相互引用的 POM 环路）不会重复展开，并设置最大递归深度。</p>
 */
public class ModuleDiscovery {

    private static final Logger log = LoggerFactory.getLogger(ModuleDiscovery.class);
    private static final int MAX_DEPTH = 32;

    private ModuleDiscovery() {}

    /**
     * 自动发现所有子模块
     * @return 子模块路径列表（包含根目录本身）
     */
    public static List<Path> discover(Config config) {
        List<Path> modules = new ArrayList<>();
        Path root = config.getProjectRoot();
        modules.add(root); // 根目录本身也是一个模块

        if (Files.exists(root.resolve("pom.xml"))) {
            modules.addAll(discoverMavenModules(root));
        } else if (Files.exists(root.resolve("settings.gradle"))
                || Files.exists(root.resolve("settings.gradle.kts"))) {
            modules.addAll(discoverGradleModules(root));
        } else if (Files.exists(root.resolve("build.xml"))
                || Files.exists(root.resolve("ivy.xml"))) {
            log.info("检测到 Ant/Ivy 构建（build.xml/ivy.xml）：当前不自动发现 Ant 多模块，仅索引根目录；"
                + "子目录中的 ivy.xml/build.xml 仍会按扫描范围解析依赖");
        } else {
            log.info("未检测到 Maven/Gradle 多模块配置，仅索引根目录");
        }

        log.info("发现 {} 个模块", modules.size());
        return modules;
    }

    /**
     * 递归发现 Maven 子模块（只接受位于 root 内的目录；每个目录最多展开一次）。
     */
    public static List<Path> discoverMavenModules(Path root) {
        List<Path> modules = new ArrayList<>();
        Path rootAbs = root.toAbsolutePath().normalize();
        Set<Path> visited = new LinkedHashSet<>();
        visited.add(rootAbs);
        collectMavenModules(rootAbs, rootAbs, visited, 1, modules);
        return modules;
    }

    private static void collectMavenModules(Path rootAbs, Path dirAbs, Set<Path> visited, int depth, List<Path> out) {
        if (depth > MAX_DEPTH) {
            log.warn("Maven 模块嵌套超过 {} 层，停止展开: {}", MAX_DEPTH, dirAbs);
            return;
        }
        Path pomPath = dirAbs.resolve("pom.xml");
        if (!Files.isRegularFile(pomPath)) return;
        List<String> moduleNames;
        try {
            moduleNames = new PomParser().parseModules(pomPath);
        } catch (Exception e) {
            log.warn("解析 Maven 模块失败: {}", pomPath, e);
            return;
        }
        for (String rawName : moduleNames) {
            if (rawName == null || rawName.isBlank()) continue;
            String moduleName = rawName.trim();
            Path modulePath;
            try {
                modulePath = dirAbs.resolve(moduleName).normalize();
            } catch (Exception e) {
                log.warn("忽略非法的 Maven 模块名 '{}'（位于 {}）", moduleName, pomPath);
                continue;
            }
            if (!modulePath.startsWith(rootAbs) || modulePath.equals(rootAbs)) {
                log.warn("忽略越出项目根目录或指向根自身的 Maven 模块 '{}'（位于 {}，根目录 {}）", moduleName, pomPath, rootAbs);
                continue;
            }
            if (!Files.isDirectory(modulePath)) {
                log.warn("Maven 模块目录不存在: {}", modulePath);
                continue;
            }
            if (!visited.add(modulePath)) {
                log.debug("跳过已发现的 Maven 模块（环路或重复声明）: {}", modulePath);
                continue;
            }
            out.add(modulePath);
            collectMavenModules(rootAbs, modulePath, visited, depth + 1, out);
        }
    }

    /**
     * 发现 Gradle 子模块
     * 解析 settings.gradle / settings.gradle.kts 的 include 语句
     */
    public static List<Path> discoverGradleModules(Path root) {
        List<Path> modules = new ArrayList<>();
        Path rootAbs = root.toAbsolutePath().normalize();

        Path settingsGradle = rootAbs.resolve("settings.gradle");
        Path settingsGradleKts = rootAbs.resolve("settings.gradle.kts");
        Path settingsFile = Files.exists(settingsGradle) ? settingsGradle : settingsGradleKts;
        if (!Files.exists(settingsFile)) {
            return modules;
        }

        try {
            String content = Files.readString(settingsFile);
            List<String> moduleNames = parseGradleIncludes(content);
            Set<Path> seen = new LinkedHashSet<>();
            for (String moduleName : moduleNames) {
                // Gradle include 使用冒号格式: ":parent:child" -> "parent/child"
                String trimmed = moduleName.trim();
                String dirName = trimmed.startsWith(":") ? trimmed.substring(1) : trimmed;
                dirName = dirName.replace(":", "/");
                Path modulePath = rootAbs.resolve(dirName).normalize();
                if (modulePath.equals(rootAbs) || !modulePath.startsWith(rootAbs)) {
                    log.warn("忽略越出项目根目录或指向根自身的 Gradle 模块 '{}'（位于 {}）", moduleName, settingsFile);
                    continue;
                }
                if (!Files.isDirectory(modulePath)) {
                    log.warn("Gradle 模块目录不存在: {}", modulePath);
                    continue;
                }
                if (seen.add(modulePath)) {
                    modules.add(modulePath);
                }
            }
        } catch (IOException e) {
            log.warn("读取 settings.gradle 失败: {}", settingsFile, e);
        }

        return modules;
    }

    /**
     * 从 settings.gradle(.kts) 内容中解析 include 语句。
     * 只分析真正的 include 语句（忽略行注释、块注释以及其它位置的字符串字面量），并按出现顺序去重。
     */
    static List<String> parseGradleIncludes(String content) {
        String code = stripComments(content);
        LinkedHashSet<String> modules = new LinkedHashSet<>();
        int n = code.length();
        int i = 0;
        while (i < n) {
            char c = code.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipString(code, i);
                continue;
            }
            if (isIdentChar(c)) {
                int start = i;
                while (i < n && isIdentChar(code.charAt(i))) i++;
                String word = code.substring(start, i);
                if (!word.equals("include")) continue;
                int j = i;
                while (j < n && Character.isWhitespace(code.charAt(j))) j++;
                boolean call = j < n && code.charAt(j) == '(';
                if (call) {
                    j++;
                    while (j < n && Character.isWhitespace(code.charAt(j))) j++;
                } else if (j >= n || !(code.charAt(j) == '\'' || code.charAt(j) == '"')) {
                    continue;
                }
                while (j < n) {
                    while (j < n && Character.isWhitespace(code.charAt(j))) j++;
                    char q = code.charAt(j);
                    if (q != '\'' && q != '"') break;
                    int strEnd = skipString(code, j);
                    if (strEnd <= j + 1 || code.charAt(strEnd - 1) != q) break;
                    String literal = code.substring(j + 1, strEnd - 1);
                    if (literal.startsWith(":") && literal.length() > 1) {
                        modules.add(literal);
                    }
                    j = strEnd;
                    while (j < n && Character.isWhitespace(code.charAt(j))) j++;
                    if (j < n && code.charAt(j) == ',') {
                        j++;
                        continue;
                    }
                    break;
                }
                i = Math.max(i, j);
                continue;
            }
            i++;
        }
        return new ArrayList<>(modules);
    }

    /** 把 // 与 /* *\/ 注释替换为空格，保留换行以维持词边界；字符串字面量原样保留。 */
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

    /** 返回字符串字面量结束后的位置；不处理三引号 Kotlin 原始串（include 参数不使用）。 */
    private static int skipString(String s, int quotePos) {
        char quote = s.charAt(quotePos);
        int i = quotePos + 1;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) return i + 1;
            if (c == '\n' || c == '\r') return i; // 未闭合的字符串，停在行尾
            i++;
        }
        return n;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }
}
