package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.Dependency;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ant/Ivy 构建依赖的静态解析。
 *
 * <p>支持两类来源：
 * <ul>
 *   <li>{@code ivy.xml}（以及 {@code build.xml} 中内联的 Ivy {@code <dependency org=".." name=".." rev=".."/>} 声明）；</li>
 *   <li>{@code build.xml} 中带 {@code org}/{@code rev}/{@code conf} 属性的依赖声明。</li>
 * </ul>
 *
 * <p>这是启发式静态解析：不会执行 Ant 任务、不会解析 Maven 仓库或属性文件；仅识别 Ivy 依赖标签，
 * 其它 {@code <dependency>} 标签会被忽略。{@code conf} 到 Maven 风格的 {@code scope} 映射为启发式。
 */
public class AntParser {

    // 属性值（如 conf="compile->default(compile)"）允许包含 '>'，因此不能简单用 [^>]* 匹配属性区。
    private static final Pattern DEPENDENCY_TAG = Pattern.compile(
        "<((?:[A-Za-z_][\\w.-]*:)?dependency)\\b((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)/?>", Pattern.DOTALL);
    private static final Pattern INFO_TAG = Pattern.compile(
        "<((?:[A-Za-z_][\\w.-]*:)?info)\\b((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)/?>", Pattern.DOTALL);
    private static final Pattern ATTRIBUTE = Pattern.compile(
        "([A-Za-z_:][\\w:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

    /** ivy.xml（大小写不敏感）。 */
    public static boolean isIvyFile(String fileName) {
        return fileName != null && "ivy.xml".equalsIgnoreCase(fileName);
    }

    /** Ant 主构建脚本 build.xml（大小写不敏感）。 */
    public static boolean isAntBuildFile(String fileName) {
        return fileName != null && "build.xml".equalsIgnoreCase(fileName);
    }

    /** 合并判断：Ivy 描述文件或 Ant 构建脚本。 */
    public static boolean isAntFile(String fileName) {
        return isIvyFile(fileName) || isAntBuildFile(fileName);
    }

    /**
     * 解析 Ant/Ivy 依赖声明。
     *
     * @param relativePath 相对项目根目录的路径（写入 Dependency.filePath）
     * @param filePath     磁盘文件
     * @return 按出现顺序返回的依赖
     */
    public List<Dependency> parse(String relativePath, Path filePath) throws Exception {
        String content = Files.readString(filePath, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        String fileName = filePath.getFileName() == null ? "" : filePath.getFileName().toString();
        boolean ivy = isIvyFile(fileName);
        boolean buildXml = isAntBuildFile(fileName);
        Map<String, String> defaults = new HashMap<>();
        if (ivy) {
            Matcher info = INFO_TAG.matcher(content);
            if (info.find()) {
                defaults = attributes(info.group(2));
            }
        }

        List<Dependency> deps = new ArrayList<>();
        Matcher m = DEPENDENCY_TAG.matcher(content);
        while (m.find()) {
            Map<String, String> attrs = attributes(m.group(2));
            String name = trimToNull(attrs.get("name"));
            if (name == null) {
                continue;
            }
            String org = trimToNull(attrs.get("org"));
            String rev = firstNonBlank(attrs.get("rev"), attrs.get("revConstraint"), attrs.get("version"));
            String conf = trimToNull(attrs.get("conf"));
            if (buildXml) {
                // build.xml 中可能出现与 Ivy 无关的 <dependency> 标签，只在携带 Ivy 特征属性时纳入。
                boolean looksLikeIvy = org != null || rev != null || conf != null
                    || attrs.containsKey("transitive") || attrs.containsKey("changing")
                    || attrs.containsKey("force") || attrs.containsKey("revConstraint");
                if (!looksLikeIvy) {
                    continue;
                }
                if (org == null) {
                    org = defaults.get("organisation");
                }
            } else if (org == null) {
                org = defaults.get("organisation");
            }
            String classifier = trimToNull(attrs.get("classifier"));
            String scope = mapIvyConf(conf);
            deps.add(new Dependency(
                0, relativePath, lineAt(content, m.start()),
                org, name, rev, scope, Dependency.DepType.IVY, classifier
            ));
        }
        return deps;
    }

    /**
     * 将 Ivy {@code conf} 映射为 Maven 风格 scope（启发式）。
     * 例如 {@code compile->default(compile)} → compile，{@code test->default(*)} → test。
     */
    public static String mapIvyConf(String conf) {
        if (conf == null || conf.isBlank()) {
            return "compile";
        }
        String lower = conf.toLowerCase(Locale.ROOT);
        if (lower.contains("test")) {
            return "test";
        }
        if (lower.contains("provided") || lower.contains("system")) {
            return "provided";
        }
        if (lower.contains("runtime")) {
            return "runtime";
        }
        if (lower.contains("compile") || lower.contains("default") || lower.contains("master")
            || lower.contains("api") || lower.contains("optional") || lower.contains("*")) {
            return "compile";
        }
        return "compile";
    }

    private static Map<String, String> attributes(String attrText) {
        Map<String, String> attrs = new LinkedHashMap<>();
        Matcher m = ATTRIBUTE.matcher(attrText);
        while (m.find()) {
            String name = m.group(1);
            String value = m.group(2) != null ? m.group(2) : m.group(3);
            attrs.put(name, value);
        }
        return attrs;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            String t = trimToNull(v);
            if (t != null) {
                return t;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static int lineAt(String content, int index) {
        int line = 1;
        for (int i = 0; i < index && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
