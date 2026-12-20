package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.ConfigEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * YAML / Properties / .env 配置文件解析器。
 *
 * <ul>
 *   <li>YAML：SnakeYAML 加载并扁平化为点分键；行号来自 SnakeYAML 组合节点（{@code compose}）的 Mark，
 *       嵌套路径中同名叶子键各自对应各自的源码行（修复旧版只按叶子键名搜索导致的错误行号）。</li>
 *   <li>Properties：按 Java {@link java.util.Properties} 规范解析：支持 {@code =}、{@code :}、空白分隔，
 *       支持反斜杠续行与基本转义（Unicode 转义写作反斜杠加 u 与 4 位十六进制，另有 t/n/r/f/反斜杠转义），忽略注释与空行。</li>
 *   <li>.env：支持可选的 {@code export } 前缀；未加引号的值中仅“前面有空白的 #”开始行内注释；
 *       成对单双引号包裹的值会去除引号（双引号内支持常见转义）。</li>
 * </ul>
 */
public class ConfigFileParser {

    private static final Logger log = LoggerFactory.getLogger(ConfigFileParser.class);
    private static final Set<String> YAML_EXTENSIONS = Set.of(".yml", ".yaml");

    /**
     * 解析配置文件，返回 ConfigEntry 列表
     */
    public List<ConfigEntry> parse(String relativePath, Path filePath) throws IOException {
        String fileName = filePath.getFileName().toString().toLowerCase();
        String content = Files.readString(filePath, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }

        if (YAML_EXTENSIONS.stream().anyMatch(fileName::endsWith)) {
            return parseYaml(relativePath, content);
        } else if (fileName.endsWith(".properties")) {
            return parseProperties(relativePath, content);
        } else if (fileName.endsWith(".env")) {
            return parseEnv(relativePath, content);
        }

        return List.of();
    }

    /**
     * 判断是否为可识别的配置文件
     */
    public static boolean isConfigFile(String fileName) {
        String lower = fileName.toLowerCase();
        return YAML_EXTENSIONS.stream().anyMatch(lower::endsWith)
            || lower.endsWith(".properties")
            || lower.endsWith(".env");
    }

    // ------------------------------------------------------------------ YAML

    private List<ConfigEntry> parseYaml(String relativePath, String content) {
        List<ConfigEntry> entries = new ArrayList<>();

        try {
            LoaderOptions options = new LoaderOptions();
            Yaml yaml = new Yaml(new SafeConstructor(options));
            Object data = yaml.load(content);
            if (!(data instanceof Map<?, ?> map)) {
                return entries;
            }
            Map<String, Integer> lines = new LinkedHashMap<>();
            try {
                Node root = new Yaml().compose(new StringReader(content));
                if (root != null) {
                    collectYamlLines(root, "", lines);
                }
            } catch (Exception e) {
                log.debug("YAML 组合节点解析失败，回退到按文本搜索行号: {}", e.getMessage());
            }
            flattenYamlMap(map, "", relativePath, content, lines, entries);
        } catch (Exception e) {
            log.warn("YAML 解析失败: {}", e.getMessage());
        }

        return entries;
    }

    /**
     * 从组合节点树收集“完整点分路径 → 值节点起始行号（1 基）”。
     */
    private void collectYamlLines(Node node, String prefix, Map<String, Integer> lines) {
        if (node instanceof MappingNode mapping) {
            for (NodeTuple tuple : mapping.getValue()) {
                Node keyNode = tuple.getKeyNode();
                String key;
                if (keyNode instanceof ScalarNode scalar) {
                    key = scalar.getValue();
                } else {
                    key = String.valueOf(keyNode);
                }
                String fullKey = prefix.isEmpty() ? key : prefix + "." + key;
                Node valueNode = tuple.getValueNode();
                if (valueNode instanceof MappingNode nested) {
                    collectYamlLines(nested, fullKey, lines);
                } else {
                    lines.put(fullKey, valueNode.getStartMark().getLine() + 1);
                }
            }
        } else if (node instanceof SequenceNode sequence) {
            // 列表整体作为一个叶子值：取序列首元素（或列表起始）所在行。
            if (!sequence.getValue().isEmpty()) {
                lines.put(prefix, sequence.getValue().get(0).getStartMark().getLine() + 1);
            }
        }
    }

    private void flattenYamlMap(Map<?, ?> map, String prefix, String relativePath, String content,
                                Map<String, Integer> lines, List<ConfigEntry> entries) {
        for (var entry : map.entrySet()) {
            String key = entry.getKey().toString();
            String fullKey = prefix.isEmpty() ? key : prefix + "." + key;
            int line = lines.getOrDefault(fullKey, 1);

            if (entry.getValue() instanceof Map<?, ?> nested) {
                flattenYamlMap(nested, fullKey, relativePath, content, lines, entries);
            } else if (entry.getValue() instanceof List<?> list) {
                String value = listToString(list);
                entries.add(new ConfigEntry(0, relativePath, line, fullKey, value, ConfigEntry.ConfigType.YAML, content));
            } else {
                String value = entry.getValue() != null ? entry.getValue().toString() : null;
                entries.add(new ConfigEntry(0, relativePath, line, fullKey, value, ConfigEntry.ConfigType.YAML, content));
            }
        }
    }

    // ------------------------------------------------------------ Properties

    private List<ConfigEntry> parseProperties(String relativePath, String content) {
        List<ConfigEntry> entries = new ArrayList<>();
        String[] lines = content.split("\\r\\n|\\r|\\n", -1);

        StringBuilder logical = new StringBuilder();
        int logicalStart = 1;
        boolean continuing = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!continuing) {
                String trimmed = line.stripLeading();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                    continue;
                }
                logicalStart = i + 1;
            } else {
                line = line.stripLeading();
            }

            boolean hasContinuation = endsWithOddBackslashes(line);
            String piece = hasContinuation ? line.substring(0, line.length() - 1) : line;
            logical.append(piece);
            continuing = hasContinuation;
            if (continuing && i + 1 < lines.length) {
                continue;
            }
            if (continuing) {
                // 文件以续行反斜杠结尾：末尾孤立反斜杠按字面量处理。
                logical.append('\\');
            }

            String current = logical.toString();
            logical.setLength(0);
            continuing = false;

            String parsed = current.stripLeading();
            if (parsed.isEmpty()) {
                continue;
            }
            // 拆分 key / value：key 止于第一个未转义的 =、: 或空白。
            int idx = 0;
            int len = parsed.length();
            boolean escaped = false;
            int sep = -1;
            while (idx < len) {
                char c = parsed.charAt(idx);
                if (escaped) {
                    escaped = false;
                    idx++;
                    continue;
                }
                if (c == '\\') {
                    escaped = true;
                    idx++;
                    continue;
                }
                if (c == '=' || c == ':' || Character.isWhitespace(c)) {
                    sep = idx;
                    break;
                }
                idx++;
            }
            String rawKey;
            String rawValue;
            if (sep < 0) {
                rawKey = parsed;
                rawValue = "";
            } else {
                rawKey = parsed.substring(0, sep);
                int v = sep;
                char sepChar = parsed.charAt(v);
                if (Character.isWhitespace(sepChar)) {
                    while (v < len && Character.isWhitespace(parsed.charAt(v))) {
                        v++;
                    }
                    if (v < len && (parsed.charAt(v) == '=' || parsed.charAt(v) == ':')) {
                        v++;
                        while (v < len && Character.isWhitespace(parsed.charAt(v))) {
                            v++;
                        }
                    }
                } else {
                    v++;
                    while (v < len && Character.isWhitespace(parsed.charAt(v))) {
                        v++;
                    }
                }
                rawValue = v < len ? parsed.substring(v) : "";
            }
            String key = unescapeProperties(rawKey);
            String value = unescapeProperties(rawValue.stripTrailing());
            if (key.isEmpty()) {
                continue;
            }
            entries.add(new ConfigEntry(0, relativePath, logicalStart, key, value,
                ConfigEntry.ConfigType.PROPERTIES, content));
        }

        return entries;
    }

    private static boolean endsWithOddBackslashes(String line) {
        int count = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) {
            count++;
        }
        return count % 2 == 1;
    }

    private static String unescapeProperties(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i + 1 >= s.length()) {
                sb.append('\\');
                break;
            }
            char next = s.charAt(++i);
            switch (next) {
                case 't' -> sb.append('\t');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 'f' -> sb.append('\f');
                case 'u' -> {
                    if (i + 4 < s.length()) {
                        String hex = s.substring(i + 1, i + 5);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (NumberFormatException e) {
                            sb.append('u');
                        }
                    } else {
                        sb.append('u');
                    }
                }
                default -> sb.append(next);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ .env

    private List<ConfigEntry> parseEnv(String relativePath, String content) {
        List<ConfigEntry> entries = new ArrayList<>();
        String[] lines = content.split("\\r\\n|\\r|\\n", -1);

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export") && line.length() > 6 && Character.isWhitespace(line.charAt(6))) {
                line = line.substring(7).trim();
                if (line.isEmpty()) {
                    continue;
                }
            }
            int eqIdx = line.indexOf('=');
            if (eqIdx < 0) {
                continue;
            }
            String key = line.substring(0, eqIdx).trim();
            if (key.isEmpty()) {
                continue;
            }
            String rawValue = line.substring(eqIdx + 1).trim();
            String value = parseEnvValue(rawValue);
            entries.add(new ConfigEntry(0, relativePath, i + 1, key, value, ConfigEntry.ConfigType.ENV, content));
        }

        return entries;
    }

    private static String parseEnvValue(String raw) {
        if (raw.isEmpty()) {
            return "";
        }
        char first = raw.charAt(0);
        if (first == '"' || first == '\'') {
            // 查找匹配的闭合引号（双引号内允许转义引号；单引号内按字面量）。
            int end = -1;
            for (int i = 1; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (first == '"' && c == '\\') {
                    i++;
                    continue;
                }
                if (c == first) {
                    end = i;
                    break;
                }
            }
            if (end > 0) {
                String inner = raw.substring(1, end);
                if (first == '"') {
                    return unescapeProperties(inner);
                }
                return inner;
            }
            // 未闭合引号：按字面量处理（仅去掉前置引号不符合直觉，保留原文）。
            return raw;
        }
        // 未加引号：只有前面是空白字符的 # 才开启行内注释。
        for (int i = 1; i < raw.length(); i++) {
            if (raw.charAt(i) == '#'
                && Character.isWhitespace(raw.charAt(i - 1))) {
                return raw.substring(0, i).stripTrailing();
            }
        }
        return raw.stripTrailing();
    }

    private String listToString(List<?> list) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        sb.append("]");
        return sb.toString();
    }
}
