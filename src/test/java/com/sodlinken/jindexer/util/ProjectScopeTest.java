package com.sodlinken.jindexer.util;

import com.sodlinken.jindexer.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一项目范围（.gitignore + include_patterns/exclude_patterns）单元测试。
 */
class ProjectScopeTest {

    @TempDir
    Path root;

    private Config config() {
        Config c = new Config();
        c.setProjectRoot(root);
        c.setDataDir(root.resolve(".jindexer"));
        return c;
    }

    @Test
    void gitignoreBasicDirectoryAnchoredAndNestedRules() throws Exception {
        Files.writeString(root.resolve(".gitignore"), """
            # comment
            innerdoc/
            *.log
            /root-only.txt
            docs/*.md
            !docs/keep.md
            """);
        Path module = Files.createDirectories(root.resolve("module"));
        Files.writeString(module.resolve(".gitignore"), "secret.txt\n");
        Files.createDirectories(root.resolve(".git/info"));
        Files.writeString(root.resolve(".git/info/exclude"), "infoonly.txt\n");

        ProjectScope scope = ProjectScope.forIndex(root, config());
        assertTrue(scope.gitignoreLayerCount() >= 3, "应包含根、嵌套 .gitignore 与 info/exclude 三层");

        assertTrue(scope.isExcludedDirectory("innerdoc"));
        assertTrue(scope.isExcludedFile("innerdoc/tmp/src_backup/Foo.java"), "被忽略目录下的文件应排除");
        assertTrue(scope.isExcludedFile("deep/nested/innerdoc/tmp/X.java"), "目录规则无前导斜杠时匹配任意层");
        assertTrue(scope.isExcludedFile("a/b/run.log"));
        assertTrue(scope.isExcludedFile("root-only.txt"));
        assertFalse(scope.isExcludedFile("module/root-only.txt"), "前导斜杠应只锚定项目根");
        assertTrue(scope.isExcludedFile("docs/guide.md"));
        assertFalse(scope.isExcludedFile("docs/keep.md"), "! 反选应恢复被忽略文件");
        assertTrue(scope.isExcludedFile("module/secret.txt"), "嵌套 .gitignore 在所属目录生效");
        assertFalse(scope.isExcludedFile("src/main/java/App.java"));
        assertTrue(scope.isExcludedFile("infoonly.txt"), ".git/info/exclude 规则生效");
        assertTrue(scope.isExcludedFile(".git/config"), ".git 内部永不索引");
        assertTrue(scope.isExcludedFile(".jindexer/index.db"), ".jindexer 永不索引");
    }

    @Test
    void gitignoreNegationCannotReincludeFileInsideIgnoredDirectory() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "generated/\n!generated/Keep.java\n");
        ProjectScope scope = ProjectScope.forIndex(root, config());
        assertTrue(scope.isExcludedFile("generated/Keep.java"), "父目录被忽略时子项 ! 不能重新包含（与 git 一致）");
    }

    @Test
    void configIncludeAndExcludePatternsAreHonoured() throws Exception {
        Config c = config();
        c.setIncludePatterns(new String[]{"**/*.java", "**/*.yml"});
        c.setExcludePatterns(new String[]{"**/generated/**", "**/innerdoc/**", "scripts/*"});
        ProjectScope scope = ProjectScope.forIndex(root, c);

        assertTrue(scope.isIndexable("src/main/java/App.java"));
        assertTrue(scope.isIndexable("App.java"), "** 前缀应匹配根级文件");
        assertTrue(scope.isIndexable("src/main/resources/app.yml"));
        assertFalse(scope.isIndexable("scripts/run.sh"), "未命中 include_patterns");
        assertFalse(scope.isIndexable("README.md"));
        assertFalse(scope.isIndexable("generated/com/acme/Ghost.java"), "exclude_patterns 优先于 include");
        assertFalse(scope.isIndexable("x/generated/com/acme/Ghost.java"), "**/generated/** 匹配任意层");
        assertFalse(scope.isIndexable("scripts/tool.java"), "scripts/* 命中同名路径的任意层文件");
        assertTrue(scope.matchesIncludePatterns("src/A.java"));
    }

    @Test
    void gitignoreCanBeDisabledInConfig() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "innerdoc/\n");
        Config c = config();
        c.setRespectGitignore(false);
        c.setIncludePatterns(new String[]{"**/*.java"});
        ProjectScope scope = ProjectScope.forIndex(root, c);
        assertFalse(scope.isExcludedFile("innerdoc/tmp/Foo.java"));
        assertTrue(scope.isIndexable("innerdoc/tmp/Foo.java"));
    }

    @Test
    void searchScopeObeysGitignoreButIgnoresIncludePatterns() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "ignored/\n*.md\n");
        Config c = config();
        c.setIncludePatterns(new String[]{"**/*.java"});
        c.setExcludePatterns(new String[]{"**/custom-skip/**"});
        ProjectScope scope = ProjectScope.forSearch(root, c);

        assertFalse(scope.isExcludedFile("src/main/java/App.java"));
        assertTrue(scope.isExcludedFile("ignored/Secret.java"));
        assertTrue(scope.isExcludedFile("docs/guide.md"));
        assertTrue(scope.isExcludedFile("target/classes/App.class"), "内置硬排除目录");
        assertTrue(scope.isExcludedFile("custom-skip/note.sql"), "config exclude_patterns 生效于检索");
        assertFalse(scope.isExcludedFile("notes.sql"), "include_patterns 只限制索引，不应限制文本检索");
        assertFalse(scope.isExcludedFile("src/main/resources/application.xml"));
    }
}
