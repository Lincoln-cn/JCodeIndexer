package com.sodlinken.jindexer.parser;

import com.sodlinken.jindexer.model.Dependency;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PomParserTest {

    private final PomParser parser = new PomParser();

    @Test
    void parseSimplePom(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>my-app</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>org.junit.jupiter</groupId>
                        <artifactId>junit-jupiter</artifactId>
                        <version>5.10.3</version>
                    </dependency>
                    <dependency>
                        <groupId>com.google.code.gson</groupId>
                        <artifactId>gson</artifactId>
                        <version>2.11.0</version>
                        <scope>compile</scope>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(2, deps.size());

        Dependency junit = deps.get(0);
        assertEquals("org.junit.jupiter", junit.groupId());
        assertEquals("junit-jupiter", junit.artifactId());
        assertEquals("5.10.3", junit.version());
        assertEquals("compile", junit.scope());
        assertEquals(Dependency.DepType.POM, junit.depType());
        assertEquals(10, junit.line()); // line number should be found (1-based index)

        Dependency gson = deps.get(1);
        assertEquals("com.google.code.gson", gson.groupId());
        assertEquals("gson", gson.artifactId());
    }

    @Test
    void skipDependencyManagement(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>my-app</artifactId>
                <version>1.0.0</version>
                <dependencyManagement>
                    <dependencies>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-dependencies</artifactId>
                            <version>3.2.0</version>
                        </dependency>
                    </dependencies>
                </dependencyManagement>
                <dependencies>
                    <dependency>
                        <groupId>org.junit.jupiter</groupId>
                        <artifactId>junit-jupiter</artifactId>
                        <version>5.10.3</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size());
        assertEquals("junit-jupiter", deps.get(0).artifactId());
    }

    @Test
    void resolvePropertyVariables(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>my-app</artifactId>
                <version>1.0.0</version>
                <properties>
                    <gson.version>2.11.0</gson.version>
                </properties>
                <dependencies>
                    <dependency>
                        <groupId>com.google.code.gson</groupId>
                        <artifactId>gson</artifactId>
                        <version>${gson.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size());
        assertEquals("2.11.0", deps.get(0).version());
    }

    @Test
    void resolveProjectVersion(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>my-app</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>my-lib</artifactId>
                        <version>${project.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size());
        assertEquals("1.0.0", deps.get(0).version());
    }

    @Test
    void resolveProjectVersionWhenPomHasParent(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>child</artifactId>
                <version>2.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>shared</artifactId>
                        <version>${project.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size());
        assertEquals("2.0.0", deps.get(0).version());
    }

    @Test
    void resolveProjectCoordinatesWhenPomHasParent(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.parent</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <groupId>com.child</groupId>
                <artifactId>child-app</artifactId>
                <version>2.0.0</version>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>child-group</artifactId>
                        <version>${project.groupId}</version>
                    </dependency>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>child-bom</artifactId>
                        <version>${project.artifactId}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(2, deps.size());
        assertEquals("com.child", deps.get(0).version(),
            "${project.groupId} 应解析为项目自身声明的 groupId，而不是 <parent> 中的 groupId");
        assertEquals("child-app", deps.get(1).version(),
            "${project.artifactId} 应解析为项目自身的 artifactId，而不是 <parent> 的 artifactId");
    }

    @Test
    void resolveProjectGroupIdInheritedFromParent(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.parent</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.0.0</version>
                </parent>
                <artifactId>child-app</artifactId>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>child-group</artifactId>
                        <version>${project.groupId}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size());
        assertEquals("com.parent", deps.get(0).version(),
            "项目省略 groupId 时应按 Maven 继承语义取 <parent> 的 groupId");
    }

    @Test
    void isPomFile() {
        assertTrue(PomParser.isPomFile("pom.xml"));
        assertTrue(PomParser.isPomFile("POM.XML"));
        assertFalse(PomParser.isPomFile("build.gradle"));
        assertFalse(PomParser.isPomFile("pom.xml.bak"));
    }

    // ==================== parseModules Tests ====================

    @Test
    void parseModules(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <modules>
                    <module>module-a</module>
                    <module>module-b</module>
                    <module>module-c</module>
                </modules>
            </project>
            """);

        List<String> modules = parser.parseModules(pom);
        assertEquals(3, modules.size());
        assertEquals("module-a", modules.get(0));
        assertEquals("module-b", modules.get(1));
        assertEquals("module-c", modules.get(2));
    }

    @Test
    void parseModulesEmpty(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
            </project>
            """);

        List<String> modules = parser.parseModules(pom);
        assertTrue(modules.isEmpty());
    }

    @Test
    void parseModulesFileNotExist(@TempDir Path tempDir) throws Exception {
        List<String> modules = parser.parseModules(tempDir.resolve("nonexistent.xml"));
        assertTrue(modules.isEmpty());
    }

    @Test
    void directDependenciesOnlyIgnoreExclusionsProfilesAndPlugins(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>app</artifactId>
                <version>1.0.0</version>
                <profiles>
                    <profile>
                        <id>dev</id>
                        <dependencies>
                            <dependency>
                                <groupId>com.example</groupId>
                                <artifactId>profile-only</artifactId>
                                <version>9.9.9</version>
                            </dependency>
                        </dependencies>
                    </profile>
                </profiles>
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.example</groupId>
                            <artifactId>my-plugin</artifactId>
                            <version>1.0.0</version>
                            <dependencies>
                                <dependency>
                                    <groupId>org.example</groupId>
                                    <artifactId>plugin-dep</artifactId>
                                    <version>2.0.0</version>
                                </dependency>
                            </dependencies>
                        </plugin>
                    </plugins>
                </build>
                <dependencies>
                    <dependency>
                        <groupId>org.junit.jupiter</groupId>
                        <artifactId>junit-jupiter</artifactId>
                        <version>5.10.3</version>
                        <exclusions>
                            <exclusion>
                                <groupId>excluded.group</groupId>
                                <artifactId>excluded-artifact</artifactId>
                            </exclusion>
                        </exclusions>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(1, deps.size(), deps.toString());
        Dependency d = deps.get(0);
        assertEquals("org.junit.jupiter", d.groupId());
        assertEquals("junit-jupiter", d.artifactId());
        assertEquals(38, d.line());
    }

    @Test
    void resolveCompositeVersionAndInheritedParentVersion(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <parent>
                    <groupId>com.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1.5.0</version>
                </parent>
                <artifactId>app</artifactId>
                <properties>
                    <revision>2.3.0</revision>
                </properties>
                <dependencies>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>suffix-version</artifactId>
                        <version>1.0-${revision}</version>
                    </dependency>
                    <dependency>
                        <groupId>com.example</groupId>
                        <artifactId>inherited</artifactId>
                        <version>${project.version}</version>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(2, deps.size(), deps.toString());
        assertEquals("1.0-2.3.0", deps.get(0).version());
        assertEquals("1.5.0", deps.get(1).version(), "子 POM 未声明 version 时应回退 parent.version");
    }

    @Test
    void lineNumbersMatchRepeatedArtifactIdsInOrder(@TempDir Path tempDir) throws Exception {
        Path pom = tempDir.resolve("pom.xml");
        Files.writeString(pom, """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <dependencies>
                    <!-- <dependency><artifactId>ghost</artifactId></dependency> -->
                    <dependency>
                        <artifactId>shared</artifactId>
                        <version>1.0</version>
                        <scope>test</scope>
                    </dependency>
                    <dependency>
                        <artifactId>shared</artifactId>
                        <classifier>sources</classifier>
                    </dependency>
                </dependencies>
            </project>
            """);

        List<Dependency> deps = parser.parse("pom.xml", pom);
        assertEquals(2, deps.size(), deps.toString());
        assertEquals("shared", deps.get(0).artifactId());
        assertEquals("1.0", deps.get(0).version());
        assertEquals("test", deps.get(0).scope());
        assertEquals(6, deps.get(0).line());
        assertEquals("sources", deps.get(1).classifier());
        assertEquals(11, deps.get(1).line());
        assertNull(deps.get(1).groupId(), "缺少 groupId 的依赖不应继承上一条或 exclusions 的值");
    }
}
