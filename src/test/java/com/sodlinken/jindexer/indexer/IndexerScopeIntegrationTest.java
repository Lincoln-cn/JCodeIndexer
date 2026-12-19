package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.model.IndexResult;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 索引范围与 .gitignore / include_patterns / exclude_patterns 对齐的端到端测试：
 * 全量索引、增量索引与 .gitignore 变化后的清理。
 */
class IndexerScopeIntegrationTest {

    @TempDir
    Path root;

    private DatabaseManager db;
    private StorageService storage;
    private Config config;
    private Indexer indexer;

    @BeforeEach
    void setUp() throws Exception {
        config = new Config();
        config.setProjectRoot(root);
        config.setDataDir(root.resolve(".jindexer"));
        config.setIncludePatterns(new String[]{"**/*.java", "**/*.yml"});
        config.setExcludePatterns(new String[]{"**/target/**", "**/generated/**", "**/.git/**"});
        db = new DatabaseManager(config.getDbPath());
        db.initialize();
        storage = new StorageService(db);
        indexer = new Indexer(config, storage, db);
    }

    @AfterEach
    void tearDown() {
        storage.close();
        db.close();
    }

    private void write(String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private static String javaClass(String pkg, String name) {
        return "package " + pkg + ";\npublic class " + name + " { public void work() {} }\n";
    }

    @Test
    void fullIndexObeysGitignoreAndConfigPatterns() throws Exception {
        Files.writeString(root.resolve(".gitignore"), """
            # 噪声目录
            innerdoc/
            modules/*/generated/
            """);
        write(".git/info/exclude", "locally-excluded.txt\n");
        write("src/main/java/com/acme/App.java", javaClass("com.acme", "App"));
        write("src/main/resources/application.yml", "app:\n  name: demo\n");
        // 以下都不应进入索引
        write("innerdoc/tmp/src_backup/App.java", javaClass("com.acme", "App"));
        write("modules/a/generated/Ghost.java", javaClass("com.acme", "Ghost"));
        write("generated/Other.java", javaClass("com.acme", "Other"));
        write("locally-excluded.txt", "TODO\n");
        write("scripts/tool.sh", "#!/bin/bash\necho tool\n");
        write("README.md", "# readme\n");
        write("target/classes/Target.java", javaClass("com.acme", "Target"));

        IndexResult result = indexer.index();

        assertEquals(2, result.totalFiles(), "只有 App.java 与 application.yml 应进入索引");
        assertFalse(storage.findSymbolsByFile("src/main/java/com/acme/App.java").isEmpty());
        assertTrue(storage.findSymbolsByFile("innerdoc/tmp/src_backup/App.java").isEmpty(), ".gitignore 忽略的目录不得索引");
        assertTrue(storage.findSymbolsByFile("modules/a/generated/Ghost.java").isEmpty(), ".gitignore 通配目录不得索引");
        assertTrue(storage.findSymbolsByFile("generated/Other.java").isEmpty(), "exclude_patterns 必须生效");
        assertTrue(storage.findSymbolsByFile("scripts/tool.sh").isEmpty(), "include_patterns 未包含 .sh 时不得索引");
        assertTrue(storage.findSymbolsByFile("README.md").isEmpty());
        assertFalse(storage.findConfigEntriesByFile("src/main/resources/application.yml").isEmpty());

        long appCount = storage.searchSymbolsByName("App", 10).stream().filter(s -> "App".equals(s.name())).count();
        assertEquals(1, appCount, "innerdoc 中的同名副本不应污染符号结果");
    }

    @Test
    void incrementalReindexSkipsOutOfScopeFilesAndIndexesAllowedOnes() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "innerdoc/\n");
        write("src/main/java/com/acme/App.java", javaClass("com.acme", "App"));
        indexer.index();

        Path allowed = root.resolve("src/main/java/com/acme/Added.java");
        Files.writeString(allowed, javaClass("com.acme", "Added"), StandardCharsets.UTF_8);
        Path ghost = root.resolve("generated/Ghost2.java");
        Files.createDirectories(ghost.getParent());
        Files.writeString(ghost, javaClass("com.acme", "Ghost2"), StandardCharsets.UTF_8);
        Path ignored = root.resolve("innerdoc/tmp/Ignored2.java");
        Files.createDirectories(ignored.getParent());
        Files.writeString(ignored, javaClass("com.acme", "Ignored2"), StandardCharsets.UTF_8);
        Path shell = root.resolve("scripts/new.sh");
        Files.createDirectories(shell.getParent());
        Files.writeString(shell, "echo hi\n", StandardCharsets.UTF_8);

        indexer.incrementalReindex(List.of(allowed, ghost, ignored, shell));

        assertFalse(storage.findSymbolsByFile("src/main/java/com/acme/Added.java").isEmpty(), "范围内新增文件应被增量索引");
        assertTrue(storage.findSymbolsByFile("generated/Ghost2.java").isEmpty(), "exclude_patterns 内的增量文件应被跳过");
        assertTrue(storage.findSymbolsByFile("innerdoc/tmp/Ignored2.java").isEmpty(), ".gitignore 内的增量文件应被跳过");
        assertTrue(storage.findSymbolsByFile("scripts/new.sh").isEmpty(), "include_patterns 之外的增量文件应被跳过");
    }

    @Test
    void newlyGitignoredPathsAreRemovedFromIndex() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "innerdoc/\n");
        write("src/main/java/com/acme/App.java", javaClass("com.acme", "App"));
        write("src/main/java/com/acme/Keep.java", javaClass("com.acme", "Keep"));
        indexer.index();
        assertFalse(storage.findSymbolsByFile("src/main/java/com/acme/App.java").isEmpty());
        assertFalse(storage.findSymbolsByFile("src/main/java/com/acme/Keep.java").isEmpty());

        // .gitignore 新增忽略 App.java；重新全量索引应删除遗留条目
        Files.writeString(root.resolve(".gitignore"), "innerdoc/\nsrc/main/java/com/acme/App.java\n", StandardCharsets.UTF_8);
        indexer.index();

        assertTrue(storage.findSymbolsByFile("src/main/java/com/acme/App.java").isEmpty(), "范围变化后旧条目应被清理");
        assertFalse(storage.findSymbolsByFile("src/main/java/com/acme/Keep.java").isEmpty());
        assertTrue(storage.searchSymbolsByName("App", 10).stream().noneMatch(s -> "App".equals(s.name())));
    }
}
