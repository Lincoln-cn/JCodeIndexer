package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.Dependency;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AntParserTest {

    private final AntParser parser = new AntParser();

    @Test
    void parsesIvyXmlDependenciesWithConfMappingAndLineNumbers() throws Exception {
        Path dir = Files.createTempDirectory("ivy-test");
        try {
            Path ivy = dir.resolve("ivy.xml");
            Files.writeString(ivy, """
                <?xml version="1.0" encoding="UTF-8"?>
                <ivy-module version="2.0">
                  <info organisation="com.example" module="demo" revision="1.0"/>
                  <dependencies>
                    <dependency org="org.springframework" name="spring-core" rev="6.1.0" conf="compile->default(compile)"/>
                    <dependency org="org.junit.jupiter" name="junit-jupiter"
                                rev="5.10.0" conf="test->default(*)"/>
                    <dependency org="com.mysql" name="mysql-connector-j" rev="8.3.0" conf="runtime->default(runtime)"/>
                    <dependency org="org.projectlombok" name="lombok" rev="1.18.30" conf="provided->default"/>
                    <dependency name="default-org-lib" rev="2.0.0"/>
                  </dependencies>
                </ivy-module>
                """);

            List<Dependency> deps = parser.parse("ivy.xml", ivy);
            assertEquals(5, deps.size());
            Dependency core = deps.get(0);
            assertEquals("org.springframework", core.groupId());
            assertEquals("spring-core", core.artifactId());
            assertEquals("6.1.0", core.version());
            assertEquals("compile", core.scope());
            assertEquals(Dependency.DepType.IVY, core.depType());
            assertEquals("ivy.xml", core.filePath());
            assertEquals(5, core.line());

            assertEquals("test", deps.get(1).scope());
            assertEquals(6, deps.get(1).line(), "跨行属性声明的依赖行号应取 <dependency 开始标签所在行");
            assertEquals("runtime", deps.get(2).scope());
            assertEquals("provided", deps.get(3).scope());
            assertEquals("com.example", deps.get(4).groupId(), "缺少 org 时应回退到 <info organisation>");
            assertEquals("2.0.0", deps.get(4).version());
            assertEquals("compile", deps.get(4).scope());
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void parsesInlineIvyDependenciesInBuildXmlAndIgnoresUnrelatedDependencyTags() throws Exception {
        Path dir = Files.createTempDirectory("ant-build-test");
        try {
            Path build = dir.resolve("build.xml");
            Files.writeString(build, """
                <project name="demo" default="jar">
                  <target name="resolve">
                    <ivy:resolve/>
                    <ivy:retrieve/>
                  </target>
                  <target name="custom">
                    <dependency file="libs/local.jar"/>
                    <dependency org="org.apache.commons" name="commons-lang3" rev="3.14.0" conf="compile"/>
                    <dependency file="libs/other.jar"/>
                  </target>
                </project>
                """);

            List<Dependency> deps = parser.parse("build.xml", build);
            assertEquals(1, deps.size(), "不带 Ivy 特征属性的 <dependency> 不应计入依赖");
            Dependency d = deps.get(0);
            assertEquals("org.apache.commons", d.groupId());
            assertEquals("commons-lang3", d.artifactId());
            assertEquals("3.14.0", d.version());
            assertEquals("compile", d.scope());
            assertEquals(Dependency.DepType.IVY, d.depType());
            assertEquals(8, d.line());
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void handlesUtf8BomSingleQuotedAttributesAndScopeMapping() throws Exception {
        Path dir = Files.createTempDirectory("ivy-bom-test");
        try {
            Path ivy = dir.resolve("ivy.xml");
            Files.writeString(ivy, "\uFEFF<ivy-module version='2.0'>\n<dependencies>\n"
                + "<dependency org='com.acme' name='thing' rev='1.2.3' conf='test->default(*)'/>\n"
                + "</dependencies></ivy-module>");
            List<Dependency> deps = parser.parse("ivy.xml", ivy);
            assertEquals(1, deps.size());
            assertEquals("com.acme", deps.get(0).groupId());
            assertEquals("test", deps.get(0).scope());
            assertEquals(3, deps.get(0).line());
            assertEquals("test", AntParser.mapIvyConf("test->default(*)"));
            assertEquals("runtime", AntParser.mapIvyConf("runtime->default(runtime)"));
            assertEquals("provided", AntParser.mapIvyConf("provided"));
            assertEquals("test", AntParser.mapIvyConf("compile,test"), "含 test 的 conf 启发式优先归为 test");
            assertEquals("compile", AntParser.mapIvyConf(null));
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    void identifiesAntFiles() {
        assertTrue(AntParser.isAntFile("ivy.xml"));
        assertTrue(AntParser.isAntFile("build.xml"));
        assertTrue(AntParser.isAntFile("BUILD.XML"));
        assertTrue(AntParser.isIvyFile("Ivy.xml"));
        assertFalse(AntParser.isAntFile("pom.xml"));
        assertFalse(AntParser.isAntFile("build.gradle"));
        assertFalse(AntParser.isAntFile(null));
    }

    private static void deleteRecursively(Path dir) throws Exception {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
    }
}
