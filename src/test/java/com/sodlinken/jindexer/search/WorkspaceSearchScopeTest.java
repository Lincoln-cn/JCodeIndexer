package com.sodlinken.jindexer.search;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工作区文本检索（search_code source=all/files）范围测试：.gitignore 与 config.exclude_patterns 生效，
 * include_patterns 只限制索引构建、不限制文本检索。
 */
class WorkspaceSearchScopeTest {

    @TempDir
    Path root;

    private DatabaseManager db;
    private StorageService storage;

    @BeforeEach
    void setUp() throws Exception {
        db = new DatabaseManager(root.resolve(".jindexer/index.db"));
        db.initialize();
        storage = new StorageService(db);
        write(".gitignore", "innerdoc/\nsecret.md\n");
        write("src/main/java/com/acme/App.java", "class App { String x = \"NEEDLE_TOKEN\"; }\n");
        write("src/main/resources/mapper.xml", "<mapper>NEEDLE_TOKEN</mapper>\n");
        write("innerdoc/tmp/src_backup.java", "class Backup { String x = \"NEEDLE_TOKEN\"; }\n");
        write("secret.md", "NEEDLE_TOKEN\n");
        write("custom-skip/notes.sql", "-- NEEDLE_TOKEN\n");
        write("target/classes/Gen.java", "class Gen { String x = \"NEEDLE_TOKEN\"; }\n");
        write("docs/guide.txt", "NEEDLE_TOKEN\n");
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

    private static CodeSearchEngine.Request request(String query) {
        return new CodeSearchEngine.Request(query, false, null, null, 0, 20, CodeSearchEngine.SOURCE_FILES);
    }

    @Test
    void workspaceTextSearchSkipsGitignoredFilesAndConfigExcludesButKeepsNonIndexedTypes() throws Exception {
        Config config = new Config();
        config.setProjectRoot(root);
        config.setDataDir(root.resolve(".jindexer"));
        config.setIncludePatterns(new String[]{"**/*.java"});
        config.setExcludePatterns(new String[]{"**/custom-skip/**"});

        CodeSearchEngine.Page page = CodeSearchEngine.search(root, storage, request("NEEDLE_TOKEN"), config);

        String joined = page.matches().stream().map(CodeSearchEngine.LineMatch::filePath).toList().toString();
        assertTrue(joined.contains("src/main/java/com/acme/App.java"), joined);
        assertTrue(joined.contains("src/main/resources/mapper.xml"), "include_patterns 不限制检索：未索引的 XML 也应被扫描");
        assertTrue(joined.contains("docs/guide.txt"), "docs 不属于硬排除，除非被 .gitignore/exclude 配置排除");
        assertFalse(joined.contains("innerdoc"), ".gitignore 忽略目录不应被文本检索: " + joined);
        assertFalse(joined.contains("secret.md"), ".gitignore 忽略文件不应被文本检索: " + joined);
        assertFalse(joined.contains("custom-skip"), "config exclude_patterns 应作用于文本检索: " + joined);
        assertFalse(joined.contains("target/"), "内置硬排除目录不应被文本检索: " + joined);
        assertEquals(3, page.totalMatches(), joined);
    }

    @Test
    void respectGitignoreFalseReEnablesIgnoredWorkspaceFiles() throws Exception {
        Config config = new Config();
        config.setProjectRoot(root);
        config.setDataDir(root.resolve(".jindexer"));
        config.setIncludePatterns(new String[]{"**/*.java"});
        config.setRespectGitignore(false);
        config.setExcludePatterns(new String[0]);

        CodeSearchEngine.Page page = CodeSearchEngine.search(root, storage, request("NEEDLE_TOKEN"), config);
        String joined = page.matches().stream().map(CodeSearchEngine.LineMatch::filePath).toList().toString();
        assertTrue(joined.contains("innerdoc/tmp/src_backup.java"), "respect_gitignore=false 时 .gitignore 不再生效: " + joined);
        assertTrue(joined.contains("secret.md"), joined);
        assertFalse(joined.contains("target/"), "内置硬排除仍应保留: " + joined);
    }
}
