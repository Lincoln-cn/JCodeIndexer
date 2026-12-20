package com.sodlinken.jindexer.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工作区脏文件摘要：真实 git 仓库下的行为（提交后干净 → 修改/新增未跟踪 → 摘要变化）。 */
class GitInfoWorktreeTest {
    @TempDir
    Path dir;

    @Test
    void worktreeDigestTracksDirtyAndUntrackedFiles() throws Exception {
        if (!gitAvailable()) return;
        run("init", "-q");
        run("config", "user.email", "test@example.com");
        run("config", "user.name", "Test");
        Files.writeString(dir.resolve("App.java"), "class App {}\n");
        run("add", "App.java");
        run("commit", "-q", "-m", "init");
        String head = GitInfo.headCommit(dir).orElse(null);
        assertNotNull(head, "初始化提交后应读取到 HEAD");

        List<String> clean = GitInfo.worktreeDirtyEntries(dir);
        assertNotNull(clean);
        assertTrue(clean.isEmpty(), "干净仓库不应有脏条目: " + clean);
        String cleanDigest = GitInfo.worktreeDigest(clean);
        assertNotNull(cleanDigest);
        assertEquals(16, cleanDigest.length());

        Files.writeString(dir.resolve("App.java"), "class App { int x; }\n");
        List<String> modified = GitInfo.worktreeDirtyEntries(dir);
        assertNotNull(modified);
        assertEquals(1, modified.size(), modified.toString());
        assertTrue(modified.get(0).endsWith("App.java"), modified.toString());
        String modifiedDigest = GitInfo.worktreeDigest(modified);
        assertNotEquals(cleanDigest, modifiedDigest);

        Files.writeString(dir.resolve("New.java"), "class New {}\n");
        List<String> withUntracked = GitInfo.worktreeDirtyEntries(dir);
        assertNotNull(withUntracked);
        assertEquals(2, withUntracked.size(), withUntracked.toString());
        String untrackedDigest = GitInfo.worktreeDigest(withUntracked);
        assertNotEquals(modifiedDigest, untrackedDigest);
        assertEquals(untrackedDigest, GitInfo.worktreeDigest(withUntracked), "同一脏状态摘要应稳定");
    }

    @Test
    void nonGitDirectoryReportsUnknownDigest() {
        assertNull(GitInfo.worktreeDirtyEntries(dir.resolve("missing")));
        assertNull(GitInfo.worktreeDigest(null));
    }

    private boolean gitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void run(String... args) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "git 超时: " + output);
        assertEquals(0, p.exitValue(), "git 失败: " + output);
    }
}
