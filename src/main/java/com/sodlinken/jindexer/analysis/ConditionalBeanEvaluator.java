package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import com.sodlinken.jindexer.parser.ConfigBindingExtractor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 条件装配的静态评估器。
 * <p>只对 {@code @ConditionalOnProperty} 做可判定评估（需要调用方传入假设配置 config_overrides）；
 * 其余条件注解（@ConditionalOnMissingBean、@ConditionalOnBean、@Profile 等）依赖运行时 Bean 定义、
 * 类路径或激活的 profile，静态索引无法确定，统一返回 {@code unknown} 并附原因，避免把“无法判断”当成“会缺席/会出现”。</p>
 */
public final class ConditionalBeanEvaluator {

    public static final String MATCH = "match";
    public static final String MISMATCH = "mismatch";
    public static final String UNKNOWN = "unknown";

    /** 参与 find_conditional_beans 的条件类注解名（简单名，与 JavaParserAdapter 的注解名口径一致）。 */
    public static final List<String> CONDITIONAL_ANNOTATIONS = List.of(
        "Conditional",
        "ConditionalOnProperty",
        "ConditionalOnMissingBean",
        "ConditionalOnBean",
        "ConditionalOnSingleCandidate",
        "ConditionalOnClass",
        "ConditionalOnMissingClass",
        "ConditionalOnExpression",
        "ConditionalOnResource",
        "ConditionalOnWebApplication",
        "ConditionalOnNotWebApplication",
        "ConditionalOnJava",
        "ConditionalOnCloudPlatform",
        "ConditionalOnWarDeployment",
        "Profile"
    );

    private ConditionalBeanEvaluator() {}

    public record ConditionEvaluation(String evaluation, String reason) {}

    public static boolean isConditionalAnnotation(String name) {
        return name != null && CONDITIONAL_ANNOTATIONS.contains(name);
    }

    /**
     * 评估单条条件注解。
     *
     * @param annotation  来自索引的注解记录
     * @param assumptions 假设配置（key 为规范化后的配置键，value 为字符串值）
     */
    public static ConditionEvaluation evaluate(Annotation annotation, Map<String, String> assumptions) {
        String name = annotation.name();
        if (!"ConditionalOnProperty".equals(name)) {
            return new ConditionEvaluation(UNKNOWN,
                "@" + name + " 需要运行时 Bean 定义/类路径/profile 分析，静态索引无法判定");
        }
        Map<String, String> attrs = annotation.attributes() != null ? annotation.attributes() : Map.of();
        Map<String, String> a = assumptions != null ? assumptions : Map.of();

        // prefix（可选，必须是字面量）
        String prefix = "";
        if (attrs.containsKey("prefix")) {
            prefix = parseLiteralStringOrArray(attrs.get("prefix")) != null
                ? parseLiteralStringOrArray(attrs.get("prefix")).get(0) : null;
            if (prefix == null) {
                return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 的 prefix 不是字面量，无法静态解析");
            }
        }

        // name / value（二者都是别名，Spring 会合并；必须是字面量或字面量数组）
        List<String> names;
        try {
            names = new ArrayList<>();
            for (String attrName : new String[]{"name", "value"}) {
                if (!attrs.containsKey(attrName)) continue;
                List<String> parsed = parseLiteralStringOrArray(attrs.get(attrName));
                if (parsed == null) {
                    return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 的 " + attrName + " 不是字面量，无法静态解析（可能是常量或表达式）");
                }
                names.addAll(parsed);
            }
        } catch (RuntimeException e) {
            return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 属性无法解析: " + e.getMessage());
        }
        if (names.isEmpty()) {
            return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 缺少 name/value，无法确定属性名");
        }

        // havingValue（默认空串，表示“存在且不等于 false”）
        String havingValue = "";
        if (attrs.containsKey("havingValue")) {
            List<String> parsed = parseLiteralStringOrArray(attrs.get("havingValue"));
            if (parsed == null) {
                return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 的 havingValue 不是字面量，无法静态解析");
            }
            havingValue = parsed.get(0);
        }

        // matchIfMissing（默认 false）
        boolean matchIfMissing = false;
        if (attrs.containsKey("matchIfMissing")) {
            String raw = unquote(attrs.get("matchIfMissing"));
            if ("true".equalsIgnoreCase(raw)) matchIfMissing = true;
            else if ("false".equalsIgnoreCase(raw)) matchIfMissing = false;
            else {
                return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 的 matchIfMissing 不是布尔字面量，无法静态解析");
            }
        }

        // 组装完整属性键
        Set<String> keys = new LinkedHashSet<>();
        for (String n : names) {
            String key = n.trim();
            if (!prefix.isEmpty()) {
                if (key.isEmpty()) key = prefix;
                else if (!key.startsWith(prefix + ".")) key = prefix + "." + key;
            }
            if (key.isEmpty()) continue;
            keys.add(key);
        }
        if (keys.isEmpty()) {
            return new ConditionEvaluation(UNKNOWN, "@ConditionalOnProperty 缺少有效属性名");
        }

        List<String> missing = new ArrayList<>();
        List<String> matched = new ArrayList<>();
        for (String rawKey : keys) {
            String key = ConfigBindingExtractor.canonicalPropertyName(rawKey);
            if (!a.containsKey(key)) {
                missing.add(rawKey);
                continue;
            }
            String actual = a.get(key);
            boolean ok = havingValue.isEmpty()
                ? !"false".equalsIgnoreCase(actual.trim())
                : havingValue.equalsIgnoreCase(actual.trim());
            if (!ok) {
                return new ConditionEvaluation(MISMATCH,
                    "假设配置 " + rawKey + "=" + actual + "，与 havingValue=\"" + havingValue + "\" 不匹配（@ConditionalOnProperty）");
            }
            matched.add(rawKey + "=" + actual);
        }

        if (!missing.isEmpty()) {
            String hint = matchIfMissing
                ? "；matchIfMissing=true 只在属性缺失时生效，未提供假设值时无法确认属性是否存在或取值"
                : "";
            return new ConditionEvaluation(UNKNOWN,
                "未提供配置项 " + String.join(", ", missing) + " 的假设值，无法判断是否满足条件（可在 config_overrides 中传入，如 "
                    + missing.get(0) + "=true）" + hint);
        }
        return new ConditionEvaluation(MATCH,
            "假设配置 " + String.join(", ", matched) + " 满足 havingValue=\"" + havingValue + "\"（@ConditionalOnProperty）");
    }

    /**
     * 解析 "key=value,key2=value2" 形式的假设配置，返回规范化键映射。
     */
    public static Map<String, String> parseConfigOverrides(String text) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (text == null || text.isBlank()) return out;
        String[] tokens = text.split("[,;\\n\\r]+");
        for (String raw : tokens) {
            String token = raw.trim();
            if (token.isEmpty()) continue;
            int eq = token.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("config_overrides 格式应为 key=value（多个用逗号分隔），无法解析: " + token);
            }
            String key = token.substring(0, eq).trim();
            String value = token.substring(eq + 1).trim();
            value = unquote(value);
            out.put(ConfigBindingExtractor.canonicalPropertyName(key), value);
        }
        return out;
    }

    /**
     * 解析字面量字符串或字面量字符串数组（如 {@code "app.jwt"}、{@code {"a", "b"}}）。
     * 任何元素不是带引号的字符串字面量时返回 null（表示无法静态解析）。
     * {@code {}} 返回空列表。
     */
    static List<String> parseLiteralStringOrArray(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        if (s.startsWith("{") && s.endsWith("}")) {
            String inner = s.substring(1, s.length() - 1).trim();
            if (inner.isEmpty()) return parts;
            List<String> tokens = splitTopLevelCommas(inner);
            for (String token : tokens) {
                String literal = singleLiteral(token.trim());
                if (literal == null) return null;
                parts.add(literal);
            }
            return parts;
        }
        String literal = singleLiteral(s);
        if (literal == null) return null;
        parts.add(literal);
        return parts;
    }

    /** 仅接受带引号的字符串字面量，返回去引号后的内容；否则返回 null。 */
    private static String singleLiteral(String token) {
        if (token.length() >= 2) {
            char first = token.charAt(0);
            char last = token.charAt(token.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return unescape(token.substring(1, token.length() - 1));
            }
            // 兼容旧版本 StorageService 手写 JSON 转义留下的 `\true\` 形式（引号被破坏成反斜杠）；
            // 重新索引后属性会以正常字面量保存。无法按字面量还原的值（如旧库中的数组）仍返回 null。
            if (first == '\\' && last == '\\') {
                return unescape(token.substring(1, token.length() - 1));
            }
        }
        return null;
    }

    private static List<String> splitTopLevelCommas(String inner) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (quote != 0) {
                cur.append(c);
                if (c == quote && (i == 0 || inner.charAt(i - 1) != '\\')) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
                cur.append(c);
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private static String unquote(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return unescape(t.substring(1, t.length() - 1));
            }
            if (first == '\\' && last == '\\') {
                return unescape(t.substring(1, t.length() - 1));
            }
        }
        return t;
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                if (next == '"' || next == '\'' || next == '\\') {
                    sb.append(next);
                    i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 汇总一个 Bean 候选的所有条件：
     * 任一 mismatch → absent；至少一个条件且全部 match → present；否则 unknown。
     *
     * @param conditions 每个条件的评估结果（已包含类级继承的条件）
     * @return present | absent | unknown
     */
    public static String aggregate(List<ConditionEvaluation> conditions) {
        if (conditions == null || conditions.isEmpty()) return UNKNOWN;
        boolean anyUnknown = false;
        for (ConditionEvaluation c : conditions) {
            if (MISMATCH.equals(c.evaluation())) return MISMATCH;
            if (UNKNOWN.equals(c.evaluation())) anyUnknown = true;
        }
        return anyUnknown ? UNKNOWN : MATCH;
    }

    public static String normalizeValue(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
