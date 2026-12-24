package com.sodlinken.jindexer.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ConfigLoaderTest {

    @Test
    void loadWithDefaults(@TempDir Path tempDir) {
        Config config = ConfigLoader.load(tempDir, tempDir.resolve(".jindexer"));
        assertEquals(tempDir, config.getProjectRoot());
        assertEquals(tempDir.resolve(".jindexer"), config.getDataDir());
        assertEquals("index.db", config.getDbName());
        assertFalse(config.isMultiProject());
    }

    @Test
    void loadFromFile(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            indexing:
              threads: 8
              extract_javadoc: true
            storage:
              db_name: custom.db
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals(8, config.getIndexingThreads());
        assertTrue(config.isExtractJavadoc());
        assertEquals("custom.db", config.getDbName());
    }

    @Test
    void loadMultiProjectConfig(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            projects:
              - name: project-a
                root: /tmp/project-a
              - name: project-b
                root: /tmp/project-b
            data_dir: .jindexer
            db_name: index.db
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertTrue(config.isMultiProject());
        assertEquals(2, config.getProjects().size());
        assertEquals("project-a", config.getProjects().get(0).name());
        assertEquals(Path.of("/tmp/project-a"), config.getProjects().get(0).root());
        assertEquals("project-b", config.getProjects().get(1).name());
    }

    @Test
    void dataDirFromYamlIsResolved(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            data_dir: custom-data
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals(tempDir.resolve("custom-data"), config.getDataDir());
    }

    @Test
    void noConfigFileUsesDefaults(@TempDir Path tempDir) {
        Config config = ConfigLoader.load(tempDir, tempDir.resolve(".jindexer"));
        assertEquals("index.db", config.getDbName());
        assertTrue(config.getProjects().isEmpty());
    }

    @Test
    void rootFallbackConfig(@TempDir Path tempDir) throws IOException {
        // config.yaml at project root instead of .jindexer/
        Files.writeString(tempDir.resolve("config.yaml"),
            """
            storage:
              db_name: root-config.db
            """);

        Config config = ConfigLoader.load(tempDir, tempDir.resolve(".jindexer"));
        assertEquals("root-config.db", config.getDbName());
    }

    @Test
    void loadWatchModeConfig(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            watch:
              mode: polling
              debounce_ms: 300
              interval: 10
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals("polling", config.getWatchMode());
        assertEquals(300, config.getWatchDebounceMs());
        assertEquals(10, config.getWatchIntervalSeconds());
    }

    @Test
    void watchDefaults(@TempDir Path tempDir) {
        Config config = ConfigLoader.load(tempDir, tempDir.resolve(".jindexer"));
        assertEquals("event", config.getWatchMode());
        assertEquals(500, config.getWatchDebounceMs());
        assertEquals(5, config.getWatchIntervalSeconds());
        assertTrue(config.isWatchEnabled());
    }

    @Test
    void loadAutoDiscoverConfig(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            auto_discover: true
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertTrue(config.isAutoDiscover());
    }

    @Test
    void autoDiscoverDefault(@TempDir Path tempDir) {
        Config config = ConfigLoader.load(tempDir, tempDir.resolve(".jindexer"));
        assertFalse(config.isAutoDiscover());
    }

    @Test
    void legacyFlatKeysAreAcceptedAsNestedAliases(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            indexing_threads: 6
            verbose: false
            watch_enabled: false
            watch_interval_seconds: 12
            watch_debounce_ms: 250
            max_file_size_kb: 1024
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals(6, config.getIndexingThreads());
        assertFalse(config.isVerbose());
        assertFalse(config.isWatchEnabled());
        assertEquals(12, config.getWatchIntervalSeconds());
        assertEquals(250, config.getWatchDebounceMs());
        assertEquals(1024, config.getMaxFileSizeKB());
    }

    @Test
    void nestedKeyTakesPrecedenceOverLegacyFlatAlias(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            indexing_threads: 6
            indexing:
              threads: 3
            db_name: legacy.db
            storage:
              db_name: nested.db
            """);

        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals(3, config.getIndexingThreads());
        assertEquals("nested.db", config.getDbName());
    }

    @Test
    void unknownKeysAreWarnedButNotFatal(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        Files.writeString(jindexer.resolve("config.yaml"),
            """
            typo_top_key: 1
            indexing:
              threads: 2
              unknown_child: true
            """);

        Config config = assertDoesNotThrow(() -> ConfigLoader.load(tempDir, jindexer));
        assertEquals(2, config.getIndexingThreads());
    }

    @Test
    void invalidBooleanValuesAreRejected(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        for (String snippet : new String[]{
            "indexing:\n  extract_javadoc: maybe\n",
            "indexing:\n  follow_symlinks: \"2\"\n",
            "watch:\n  enabled: 2\n",
            "auto_discover: truthy\n",
            "index_non_java_sources: enabled\n"
        }) {
            Files.writeString(jindexer.resolve("config.yaml"), snippet);
            assertThrows(ConfigException.class, () -> ConfigLoader.load(tempDir, jindexer),
                "非法布尔值必须报配置错误: " + snippet);
        }
        Files.writeString(jindexer.resolve("config.yaml"), "indexing:\n  extract_javadoc: yes\nindex_non_java_sources: true\n");
        Config config = ConfigLoader.load(tempDir, jindexer);
        assertTrue(config.isExtractJavadoc());
        assertTrue(config.isIndexNonJavaSources());
    }

    @Test
    void invalidIntegersAndRangesAreRejected(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        for (String snippet : new String[]{
            "indexing:\n  threads: 0\n",
            "indexing:\n  threads: -1\n",
            "indexing:\n  threads: abc\n",
            "indexing:\n  max_file_size_kb: 0\n",
            "watch:\n  interval: -5\n",
            "watch:\n  interval: 1.5\n",
            "watch:\n  debounce_ms: -1\n"
        }) {
            Files.writeString(jindexer.resolve("config.yaml"), snippet);
            assertThrows(ConfigException.class, () -> ConfigLoader.load(tempDir, jindexer),
                "非法整数或越界值必须报配置错误: " + snippet);
        }
        Files.writeString(jindexer.resolve("config.yaml"), "indexing:\n  threads: 1\n  max_file_size_kb: 4096\nwatch:\n  debounce_ms: 0\n  interval: 1\n");
        Config config = ConfigLoader.load(tempDir, jindexer);
        assertEquals(1, config.getIndexingThreads());
        assertEquals(4096, config.getMaxFileSizeKB());
        assertEquals(0, config.getWatchDebounceMs());
        assertEquals(1, config.getWatchIntervalSeconds());
    }

    @Test
    void nonStringValuesForStringKeysAreRejected(@TempDir Path tempDir) throws IOException {
        Path jindexer = tempDir.resolve(".jindexer");
        Files.createDirectories(jindexer);
        for (String snippet : new String[]{
            "watch:\n  mode: 123\n",
            "log:\n  level: false\n",
            "storage:\n  db_name: true\n"
        }) {
            Files.writeString(jindexer.resolve("config.yaml"), snippet);
            assertThrows(ConfigException.class, () -> ConfigLoader.load(tempDir, jindexer),
                "非字符串值必须报配置错误: " + snippet);
        }
    }

    @Test
    void toolProfileEnvironmentVariableIsStrictlyValidated() {
        Config invalid = new Config();
        ConfigException e = assertThrows(ConfigException.class,
            () -> ConfigLoader.applyEnvironmentOverrides(invalid, java.util.Map.of("JINDEX_TOOL_PROFILE", "bogus")));
        assertTrue(e.getMessage().contains("tool_profile"), e.getMessage());

        Config valid = new Config();
        ConfigLoader.applyEnvironmentOverrides(valid, java.util.Map.of("JINDEX_TOOL_PROFILE", "core"));
        assertEquals("core", valid.getToolProfile());
    }
}
