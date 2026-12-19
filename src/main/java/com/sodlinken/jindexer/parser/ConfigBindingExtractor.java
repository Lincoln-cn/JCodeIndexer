package com.sodlinken.jindexer.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.sodlinken.jindexer.model.ConfigBinding;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 从 Java AST 提取配置键相关的绑定与读取点（静态解析，不做类型推导）：
 * <ul>
 *   <li>{@code @ConfigurationProperties} 类/record 的实例字段 → {@code prefix + "." + kebab(字段名)}</li>
 *   <li>字段上的 {@code @Value("${key:default}")} → 占位符 key</li>
 *   <li>{@code environment.getProperty("key")} 等 Environment 字面量读取点</li>
 * </ul>
 * 常量引用、SpEL 拼接等无法静态求值的写法不会生成绑定，由查询结果的 coverage 字段标注。
 */
public final class ConfigBindingExtractor {

    public static final String TYPE_CONFIGURATION_PROPERTIES = "ConfigurationProperties";
    public static final String TYPE_VALUE = "Value";
    public static final String TYPE_ENVIRONMENT = "Environment";

    private ConfigBindingExtractor() {}

    /**
     * 提取一个编译单元内的全部配置绑定（symbolId 留 0，由写入阶段解析）。
     */
    public static List<ConfigBinding> extract(CompilationUnit cu, String relativePath) {
        List<ConfigBinding> out = new ArrayList<>();
        if (cu == null) return out;

        for (var clazz : cu.findAll(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class)) {
            String prefix = configurationPropertiesPrefix(clazz.getAnnotations());
            if (prefix != null) {
                for (FieldDeclaration field : clazz.getFields()) {
                    if (field.isStatic()) continue;
                    int line = line(field);
                    for (VariableDeclarator var : field.getVariables()) {
                        out.add(new ConfigBinding(0, 0,
                            prefix + "." + toKebabCase(var.getNameAsString()),
                            var.getNameAsString(), TYPE_CONFIGURATION_PROPERTIES, relativePath, line));
                    }
                }
            }
            for (FieldDeclaration field : clazz.getFields()) {
                addValueBindings(field, relativePath, out);
            }
        }

        for (RecordDeclaration record : cu.findAll(RecordDeclaration.class)) {
            String prefix = configurationPropertiesPrefix(record.getAnnotations());
            if (prefix != null) {
                for (Parameter param : record.getParameters()) {
                    out.add(new ConfigBinding(0, 0,
                        prefix + "." + toKebabCase(param.getNameAsString()),
                        param.getNameAsString(), TYPE_CONFIGURATION_PROPERTIES, relativePath, line(param)));
                }
            }
            for (FieldDeclaration field : record.getFields()) {
                addValueBindings(field, relativePath, out);
            }
        }

        addEnvironmentReads(cu, relativePath, out);
        return out;
    }

    private static void addValueBindings(FieldDeclaration field, String relativePath, List<ConfigBinding> out) {
        if (field.isStatic()) return;
        for (AnnotationExpr ann : field.getAnnotations()) {
            if (!"Value".equals(ann.getNameAsString())) continue;
            String raw = null;
            if (ann instanceof SingleMemberAnnotationExpr single) {
                raw = single.getMemberValue().toString();
            } else if (ann instanceof NormalAnnotationExpr normal) {
                for (var pair : normal.getPairs()) {
                    if ("value".equals(pair.getNameAsString())) raw = pair.getValue().toString();
                }
            }
            if (raw == null) continue;
            Set<String> keys = placeholderKeys(raw);
            int line = line(field);
            for (VariableDeclarator var : field.getVariables()) {
                for (String key : keys) {
                    out.add(new ConfigBinding(0, 0, key, var.getNameAsString(), TYPE_VALUE, relativePath, line));
                }
            }
        }
    }

    /**
     * 提取 @Value 表达式里的 ${key:default} 占位符 key（去掉默认值）。
     * 支持一个表达式包含多个占位符；嵌套占位符等无法静态解析的情况跳过。
     */
    static Set<String> placeholderKeys(String expression) {
        Set<String> keys = new LinkedHashSet<>();
        if (expression == null) return keys;
        String s = unquote(expression.trim());
        int from = 0;
        while (from < s.length()) {
            int start = s.indexOf("${", from);
            if (start < 0) break;
            int depth = 0;
            int end = -1;
            for (int i = start + 2; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '{') depth++;
                else if (c == '}') {
                    if (depth == 0) { end = i; break; }
                    depth--;
                }
            }
            if (end < 0) break;
            String inner = s.substring(start + 2, end);
            from = end + 1;
            if (inner.contains("${")) continue; // 嵌套占位符无法静态解析
            // 键名不允许跨冒号；遇到第一个冒号即为默认值分隔符
            int colon = inner.indexOf(':');
            String key = (colon >= 0 ? inner.substring(0, colon) : inner).trim();
            if (!key.isEmpty() && !key.contains("#{") && key.matches("[A-Za-z0-9_.\\-]+")) {
                keys.add(key);
            }
        }
        return keys;
    }

    private static void addEnvironmentReads(CompilationUnit cu, String relativePath, List<ConfigBinding> out) {
        for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (!"getProperty".equals(name) && !"getRequiredProperty".equals(name) && !"containsProperty".equals(name)) {
                continue;
            }
            if (call.getScope().isEmpty() || call.getArguments().isEmpty()) continue;
            String scope = call.getScope().get().toString().toLowerCase(Locale.ROOT);
            // 只收 Environment 风格的接收者（environment / env / getEnvironment() 等），排除 System.getProperty 与 Properties.getProperty
            if (!scope.contains("env")) continue;
            if (scope.contains("system")) continue;
            String key = stringLiteral(call.getArgument(0));
            if (key == null || key.isBlank()) continue;
            key = key.trim();
            if (!key.matches("[A-Za-z0-9_.\\-]+")) continue;
            out.add(new ConfigBinding(0, 0, key, name, TYPE_ENVIRONMENT, relativePath, line(call)));
        }
    }

    /**
     * 读取 @ConfigurationProperties 的前缀（value 或 prefix 属性），非字面量或缺失时返回 null。
     */
    public static String configurationPropertiesPrefix(NodeList<AnnotationExpr> annotationExprs) {
        for (AnnotationExpr ann : annotationExprs) {
            if (!"ConfigurationProperties".equals(ann.getNameAsString())) continue;
            // 只接受字符串字面量；常量引用（如 @ConfigurationProperties(PREFIX_CONST)）无法静态求值，不算字面量前缀
            Expression literal = null;
            if (ann instanceof SingleMemberAnnotationExpr single) {
                literal = single.getMemberValue();
            } else if (ann instanceof NormalAnnotationExpr normal) {
                for (var pair : normal.getPairs()) {
                    String pn = pair.getNameAsString();
                    if ("prefix".equals(pn)) literal = pair.getValue();
                    else if ("value".equals(pn) && literal == null) literal = pair.getValue();
                }
            }
            if (literal == null) return null;
            String prefix = stringLiteral(literal);
            if (prefix == null) return null;
            prefix = prefix.trim();
            if (prefix.isEmpty() || prefix.contains("+") || !prefix.matches("[A-Za-z0-9_.\\-]+")) return null;
            while (prefix.endsWith(".")) prefix = prefix.substring(0, prefix.length() - 1);
            return prefix.isEmpty() ? null : prefix;
        }
        return null;
    }

    /**
     * Spring 配置键规范化：点分段、每段转 kebab-case，用于 relaxed binding 比较。
     */
    public static String canonicalPropertyName(String key) {
        if (key == null) return "";
        String[] parts = key.trim().split("\\.");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append('.');
            sb.append(toKebabCase(part));
        }
        return sb.toString();
    }

    /**
     * camelCase / snake_case / 混合写法 → kebab-case（如 accessToken → access-token，ACCESS_TOKEN → access-token）。
     */
    public static String toKebabCase(String name) {
        if (name == null || name.isEmpty()) return name == null ? "" : name;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_') {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') sb.append('-');
            } else if (Character.isUpperCase(c)) {
                boolean prevLowerOrDigit = i > 0 && (Character.isLowerCase(name.charAt(i - 1)) || Character.isDigit(name.charAt(i - 1)));
                boolean prevUpper = i > 0 && Character.isUpperCase(name.charAt(i - 1));
                boolean nextLower = i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1));
                if (i > 0 && sb.charAt(sb.length() - 1) != '-' && (prevLowerOrDigit || (prevUpper && nextLower))) {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String stringLiteral(Expression expr) {
        if (expr instanceof StringLiteralExpr s) return s.asString();
        if (expr instanceof TextBlockLiteralExpr t) return t.asString();
        return null;
    }

    private static String unquote(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    private static int line(com.github.javaparser.ast.Node node) {
        return node.getBegin().map(p -> p.line).orElse(0);
    }
}
