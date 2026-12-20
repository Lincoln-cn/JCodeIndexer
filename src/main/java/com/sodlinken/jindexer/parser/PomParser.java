package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.Dependency;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * POM XML 依赖解析器
 * 使用 javax.xml 解析 Maven pom.xml 中的 dependency 声明
 */
public class PomParser {

    /**
     * 解析 pom.xml，返回依赖列表
     * 同时解析 properties 中的版本变量引用（如 ${xxx.version}）
     */
    public List<Dependency> parse(String relativePath, Path filePath) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(filePath.toFile());

        Element project = doc.getDocumentElement();
        Map<String, String> properties = extractProperties(project);
        Element parent = directChild(project, "parent");
        String parentVersion = parent == null ? null : directChildText(parent, "version");
        String parentGroupId = parent == null ? null : directChildText(parent, "groupId");
        String parentArtifactId = parent == null ? null : directChildText(parent, "artifactId");
        String projectVersion = directChildText(project, "version");
        String projectGroupId = directChildText(project, "groupId");
        if (projectGroupId == null) projectGroupId = parentGroupId;
        String projectArtifactId = directChildText(project, "artifactId");

        Map<String, String> vars = new LinkedHashMap<>(properties);
        if (projectVersion != null) {
            vars.put("project.version", projectVersion);
            vars.put("pom.version", projectVersion);
        }
        if (parentVersion != null) {
            vars.putIfAbsent("project.version", parentVersion);
            vars.putIfAbsent("pom.version", parentVersion);
            vars.put("parent.version", parentVersion);
            vars.put("project.parent.version", parentVersion);
        }
        if (projectGroupId != null) vars.put("project.groupId", projectGroupId);
        if (projectArtifactId != null) vars.put("project.artifactId", projectArtifactId);
        if (parentGroupId != null) {
            vars.put("parent.groupId", parentGroupId);
            vars.put("project.parent.groupId", parentGroupId);
        }
        if (parentArtifactId != null) {
            vars.put("parent.artifactId", parentArtifactId);
            vars.put("project.parent.artifactId", parentArtifactId);
        }

        NodeList allDepNodes = doc.getElementsByTagName("dependency");
        List<Integer> depStartLines = dependencyStartLines(filePath);
        List<String> depBlocks = dependencyBlocks(filePath);
        int dependencyOrdinal = 0;

        List<Dependency> deps = new ArrayList<>();

        // 只解析 <project> 直接子元素 <dependencies> 的直接 <dependency>：
        // dependencyManagement、profiles、plugins/pluginManagement 中的依赖都不属于本项目实际依赖。
        Element dependencies = directChild(project, "dependencies");
        if (dependencies != null) {
            NodeList children = dependencies.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (!(children.item(i) instanceof Element dep) || !"dependency".equals(dep.getTagName())) continue;

                String groupId = directChildText(dep, "groupId");
                String artifactId = directChildText(dep, "artifactId");
                String version = directChildText(dep, "version");
                String scope = directChildText(dep, "scope");
                String classifier = directChildText(dep, "classifier");
                if (artifactId == null) continue;

                version = resolveVariable(version, vars, new LinkedHashSet<>());
                if (groupId != null) groupId = resolveVariable(groupId, vars, new LinkedHashSet<>());
                if (scope != null) scope = resolveVariable(scope, vars, new LinkedHashSet<>());
                if (classifier != null) classifier = resolveVariable(classifier, vars, new LinkedHashSet<>());
            if (scope == null || scope.isEmpty()) scope = "compile";

                int ordinal = indexOfIdentity(allDepNodes, dep);
                int line = lineForDependency(ordinal, filePath, artifactId, depStartLines, depBlocks);
                deps.add(new Dependency(
                    0, relativePath, line,
                    groupId, artifactId, version, scope,
                    Dependency.DepType.POM, classifier
                ));
            }
        }

        return deps;
    }

    /**
     * 判断是否为 pom.xml
     */
    public static boolean isPomFile(String fileName) {
        return "pom.xml".equals(fileName.toLowerCase(Locale.ROOT));
    }

    /**
     * 解析 pom.xml 的 <modules> 标签，返回子模块名称列表
     */
    public List<String> parseModules(Path pomPath) throws Exception {
        List<String> modules = new ArrayList<>();
        if (!Files.exists(pomPath)) return modules;

        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(pomPath.toFile());

        Element modulesElem = directChild(doc.getDocumentElement(), "modules");
        if (modulesElem != null) {
            NodeList children = modulesElem.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (children.item(i) instanceof Element child && "module".equals(child.getTagName())) {
                    String moduleName = child.getTextContent().trim();
                    if (!moduleName.isEmpty()) modules.add(moduleName);
                }
            }
        }
        return modules;
    }

    private Map<String, String> extractProperties(Element project) {
        Map<String, String> props = new LinkedHashMap<>();
        Element propsElem = directChild(project, "properties");
        if (propsElem != null) {
            NodeList children = propsElem.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (children.item(i) instanceof Element child) {
                    String key = child.getTagName();
                    String value = child.getTextContent().trim();
                    props.put(key, value);
                }
            }
        }
        return props;
    }

    /** 返回 parent 的直接子元素中第一个指定标签的元素；只匹配直接子元素，不进入后代。 */
    private Element directChild(Element parent, String tag) {
        if (parent == null) return null;
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element element && tag.equals(element.getTagName())) {
                return element;
            }
        }
        return null;
    }

    /** 返回 parent 的直接子元素 tag 的文本（trim 后非空才返回，否则 null）。 */
    private String directChildText(Element parent, String tag) {
        Element child = directChild(parent, tag);
        if (child == null) return null;
        String val = child.getTextContent().trim();
        return val.isEmpty() ? null : val;
    }

    /**
     * 递归替换字符串中任意位置的 ${...} 占位符（支持复合版本如 {@code 1.0-${revision}}）。
     * 未定义的占位符保持原样；循环引用在 set 命中时停止展开，不会无限递归。
     */
    private String resolveVariable(String value, Map<String, String> vars, Set<String> resolving) {
        if (value == null) return null;
        String current = value;
        Pattern placeholder = Pattern.compile("\\$\\{([^}]+)}");
        for (int pass = 0; pass < 8; pass++) {
            Matcher m = placeholder.matcher(current);
            StringBuffer sb = new StringBuffer();
            boolean[] replaced = {false};
            while (m.find()) {
                String key = m.group(1).trim();
                String replacement = null;
                if (key.startsWith("env.")) {
                    replacement = System.getenv(key.substring(4));
                } else if (vars.containsKey(key)) {
                    replacement = vars.get(key);
                }
                if (replacement == null || !resolving.add(key)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group()));
                    continue;
                }
                String expanded = resolveVariable(replacement, vars, new LinkedHashSet<>(resolving));
                resolving.remove(key);
                m.appendReplacement(sb, Matcher.quoteReplacement(expanded));
                replaced[0] = true;
            }
            m.appendTail(sb);
            current = sb.toString();
            if (!replaced[0]) break;
        }
        return current;
    }

    private int indexOfIdentity(NodeList nodes, Node target) {
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) == target) return i;
        }
        return -1;
    }

    private static final Pattern DEPENDENCY_BLOCK = Pattern.compile("<dependency(?=[\\s>])[^>]*>.*?</dependency>", Pattern.DOTALL);
    private static final Pattern XML_COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern CDATA_BLOCK = Pattern.compile("<!\\[CDATA\\[.*?]]>", Pattern.DOTALL);

    private List<String> dependencyBlocks(Path filePath) {
        List<String> blocks = new ArrayList<>();
        if (filePath == null) return blocks;
        try {
            String xml = maskXmlNoise(Files.readString(filePath));
            Matcher m = DEPENDENCY_BLOCK.matcher(xml);
            while (m.find()) blocks.add(m.group());
        } catch (IOException | RuntimeException e) {
            // 读不到或编码异常时退化为按 artifactId 首次出现的行号
        }
        return blocks;
    }

    private List<Integer> dependencyStartLines(Path filePath) {
        List<Integer> lines = new ArrayList<>();
        if (filePath == null) return lines;
        try {
            String xml = maskXmlNoise(Files.readString(filePath));
            Matcher m = DEPENDENCY_BLOCK.matcher(xml);
            while (m.find()) lines.add(lineAt(xml, m.start()));
        } catch (IOException | RuntimeException e) {
            // ignore
        }
        return lines;
    }

    private static String maskXmlNoise(String xml) {
        String masked = XML_COMMENT.matcher(xml).replaceAll(m -> " ".repeat(m.group().length()));
        return CDATA_BLOCK.matcher(masked).replaceAll(m -> m.group().replaceAll("[^\\r\\n]", " "));
    }

    private int lineForDependency(int ordinal, Path filePath, String artifactId,
                                  List<Integer> startLines, List<String> blocks) {
        if (ordinal >= 0 && ordinal < blocks.size() && ordinal < startLines.size()) {
            String block = blocks.get(ordinal);
            Matcher m = Pattern.compile("<artifactId>\\s*" + Pattern.quote(artifactId) + "\\s*</artifactId>").matcher(block);
            if (m.find()) {
                return startLines.get(ordinal) + newlines(block, m.start());
            }
        }
        return findLineNumber(filePath, artifactId);
    }

    private static int newlines(String s, int upToExclusive) {
        int count = 0;
        for (int i = 0; i < upToExclusive && i < s.length(); i++) {
            if (s.charAt(i) == '\n') count++;
        }
        return count;
    }

    private static int lineAt(String s, int index) {
        return 1 + newlines(s, index);
    }

    private int findLineNumber(Path filePath, String artifactId) {
        if (filePath == null) return 1;
        try {
            List<String> lines = Files.readAllLines(filePath);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.matches(".*<artifactId>\\s*" + Pattern.quote(artifactId) + "\\s*</artifactId>.*")) {
                    return i + 1;
                }
            }
        } catch (IOException e) {
            // 忽略读取错误
        }
        return 1;
    }
}
