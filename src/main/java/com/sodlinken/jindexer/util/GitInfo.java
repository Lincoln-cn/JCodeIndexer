package com.sodlinken.jindexer.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 轻量级 Git 信息读取工具。
 *
 * <p>读取 HEAD 提交哈希不依赖 git 可执行文件（直接解析 .git/HEAD 与 ref 文件），
 * 计算两次提交之间的变更文件需要调用 git 命令，失败时返回 null 由调用方决定降级策略。</p>
 */
public final class GitInfo {

    private GitInfo() {
    }

    /**
     * 读取工作区 HEAD 提交哈希。非 git 仓库或读取失败返回 empty。
     */
    public static Optional<String> headCommit(Path projectRoot) {
        try {
            if (projectRoot == null) return Optional.empty();
            Path gitDir = resolveGitDir(projectRoot);
            if (gitDir == null) return Optional.empty();
            Path commonDir = gitDir;
            Path commondirFile = gitDir.resolve("commondir");
            if (Files.isRegularFile(commondirFile)) {
                String rel = Files.readString(commondirFile, StandardCharsets.UTF_8).trim();
                if (!rel.isEmpty()) commonDir = gitDir.resolve(rel).normalize();
            }
            Path headFile = gitDir.resolve("HEAD");
            if (!Files.isRegularFile(headFile)) return Optional.empty();
            String head = Files.readString(headFile, StandardCharsets.UTF_8).trim();
            if (!head.startsWith("ref:")) {
                return isSha(head) ? Optional.of(head) : Optional.empty();
            }
            String ref = head.substring(4).trim();
            for (Path dir : List.of(gitDir, commonDir)) {
                Path refFile = dir.resolve(ref);
                if (Files.isRegularFile(refFile)) {
                    String sha = Files.readString(refFile, StandardCharsets.UTF_8).trim();
                    if (isSha(sha)) return Optional.of(sha);
                }
            }
            Path packed = commonDir.resolve("packed-refs");
            if (Files.isRegularFile(packed)) {
                for (String line : Files.readAllLines(packed, StandardCharsets.UTF_8)) {
                    if (line.isBlank() || line.startsWith("#") || line.startsWith("^")) continue;
                    int sp = line.indexOf(' ');
                    if (sp > 0 && line.substring(sp + 1).trim().equals(ref)) {
                        String sha = line.substring(0, sp).trim();
                        if (isSha(sha)) return Optional.of(sha);
                    }
                }
            }
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private static Path resolveGitDir(Path projectRoot) throws Exception {
        Path dotGit = projectRoot.resolve(".git");
        if (Files.isDirectory(dotGit)) return dotGit;
        if (Files.isRegularFile(dotGit)) {
            String content = Files.readString(dotGit, StandardCharsets.UTF_8).trim();
            if (content.startsWith("gitdir:")) {
                Path p = projectRoot.resolve(content.substring(7).trim()).normalize();
                if (Files.isDirectory(p)) return p;
            }
        }
        return null;
    }

    private static boolean isSha(String s) {
        if (s == null || (s.length() != 40 && s.length() != 64)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    /**
     * 列出 fromCommit 到 toCommit 之间（不含工作区）发生变更的文件路径，相对 projectRoot、以 / 分隔。
     * git 不可用、失败或参数为空时返回 null。
     */
    public static List<String> changedPathsBetween(Path projectRoot, String fromCommit, String toCommit) {
        if (fromCommit == null || fromCommit.isBlank() || toCommit == null || toCommit.isBlank()) return null;
        String out = runGit(projectRoot, 5, "diff", "--name-only", "--no-renames", "--relative",
            fromCommit + ".." + toCommit);
        if (out == null) return null;
        List<String> paths = new ArrayList<>();
        for (String line : out.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) paths.add(trimmed.replace('\\', '/'));
        }
        return paths;
    }

    /**
     * 列出工作区相对 baseCommit 的变更文件（已提交差异 + 暂存/未暂存改动，不含未跟踪文件），
     * 返回相对 projectRoot、以 / 分隔的路径。base 会先解析为真实 commit，避免把选项当成 ref；
     * 非 git 仓库、base 无效或 git 不可用时返回 null（调用方不得把 null 当作“没有变更”）。
     */
    public static List<String> changedPathsAgainst(Path projectRoot, String baseCommit) {
        if (projectRoot == null || baseCommit == null || baseCommit.isBlank()) return null;
        String base = baseCommit.trim();
        if (base.startsWith("-") || base.chars().anyMatch(Character::isISOControl)) return null;
        String resolved = runGit(projectRoot, 5, "rev-parse", "--verify", "--quiet", base + "^{commit}");
        if (resolved == null) return null;
        String commit = resolved.trim();
        if (!isSha(commit)) return null;
        String out = runGit(projectRoot, 5, "diff", "--name-only", "--no-renames", "--relative", commit);
        if (out == null) return null;
        return normalizePaths(out);
    }

    /** 列出工作区未跟踪且未被 .gitignore 忽略的文件；git 不可用返回 null。 */
    public static List<String> untrackedPaths(Path projectRoot) {
        if (projectRoot == null) return null;
        String out = runGit(projectRoot, 5, "ls-files", "--others", "--exclude-standard");
        if (out == null) return null;
        return normalizePaths(out);
    }

    /**
     * 返回统一 diff（-U0、相对 projectRoot 路径）文本，供 jcode_impact tests 的行级变更定位使用。
     *
     * <p>headCommit 为空时比较 baseCommit 与当前工作区（已跟踪文件的已提交差异 + 暂存/未暂存改动）；
     * 否则比较 baseCommit..headCommit 两个提交。base/head 都会先解析为真实 commit，避免把选项当成 ref。
     * 非 git 仓库、ref 无效或 git 不可用时返回 null（调用方不得把 null 当作“没有变更”）。</p>
     */
    public static String diffHunksAgainst(Path projectRoot, String baseCommit, String headCommit) {
        if (projectRoot == null || baseCommit == null || baseCommit.isBlank()) return null;
        String base = baseCommit.trim();
        if (base.startsWith("-") || base.chars().anyMatch(Character::isISOControl)) return null;
        String baseSha = resolveCommit(projectRoot, base);
        if (baseSha == null) return null;
        boolean compareCommits = headCommit != null && !headCommit.isBlank();
        List<String> args = new ArrayList<>();
        args.add("-c");
        args.add("core.quotePath=false");
        args.add("diff");
        args.add("--no-color");
        args.add("--no-ext-diff");
        args.add("--no-renames");
        args.add("--unified=0");
        args.add("--relative");
        args.add(baseSha);
        if (compareCommits) {
            String head = headCommit.trim();
            if (head.startsWith("-") || head.chars().anyMatch(Character::isISOControl)) return null;
            String headSha = resolveCommit(projectRoot, head);
            if (headSha == null) return null;
            args.add(headSha);
        }
        return runGit(projectRoot, 10, args.toArray(new String[0]));
    }

    /** 把 ref 解析成真实 commit SHA；无效（如不存在、不是 commit）时返回 null。 */
    public static String resolveCommit(Path projectRoot, String ref) {
        if (projectRoot == null || ref == null || ref.isBlank()) return null;
        String r = ref.trim();
        if (r.startsWith("-") || r.chars().anyMatch(Character::isISOControl)) return null;
        String resolved = runGit(projectRoot, 5, "rev-parse", "--verify", "--quiet", r + "^{commit}");
        if (resolved == null) return null;
        String sha = resolved.trim();
        return isSha(sha) ? sha : null;
    }

    private static List<String> normalizePaths(String output) {
        List<String> paths = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) paths.add(trimmed.replace('\\', '/'));
        }
        return paths;
    }

    /**
     * 工作区脏文件条目（git status --porcelain=v1，含未跟踪文件），已排序；git 不可用返回 null。
     * 用于记录建索引时的工作区状态并在后续查询中判断未提交改动是否已进入索引。
     */
    public static List<String> worktreeDirtyEntries(Path projectRoot) {
        if (projectRoot == null) return null;
        String out = runGit(projectRoot, 5, "status", "--porcelain=v1", "--untracked-files=all");
        if (out == null) return null;
        List<String> entries = new ArrayList<>();
        for (String line : out.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) entries.add(trimmed.replace('\\', '/'));
        }
        Collections.sort(entries);
        return entries;
    }

    /** 脏文件清单摘要：对排序后的条目做 SHA-256 并取前 16 个十六进制字符。 */
    public static String worktreeDigest(List<String> entries) {
        if (entries == null) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            List<String> sorted = new ArrayList<>(entries);
            Collections.sort(sorted);
            for (String e : sorted) {
                md.update(e.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest()).substring(0, 16);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 执行 git 命令并返回 stdout；超时、非零退出或不可用返回 null。
     */
    private static String runGit(Path projectRoot, int timeoutSeconds, String... args) {
        Process process = null;
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("git");
            cmd.add("-C");
            cmd.add(projectRoot.toString());
            cmd.addAll(Arrays.asList(args));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = pb.start();
            process.getOutputStream().close();
            final Process p = process;
            final AtomicReference<byte[]> bytesRef = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                try (var in = p.getInputStream()) {
                    bytesRef.set(in.readAllBytes());
                } catch (Exception ignored) {
                }
            }, "git-info-reader");
            reader.setDaemon(true);
            reader.start();
            boolean done = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                process.destroyForcibly();
                return null;
            }
            reader.join(2000);
            if (process.exitValue() != 0) return null;
            byte[] bytes = bytesRef.get();
            return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            return null;
        }
    }
}
