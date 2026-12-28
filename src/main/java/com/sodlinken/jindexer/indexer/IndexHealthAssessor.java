package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.config.ConfigException;
import com.sodlinken.jindexer.config.ConfigLoader;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.GitInfo;
import com.sodlinken.jindexer.util.ProjectScope;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 索引健康度评估：为空 / 落后于 git HEAD / 工作区有更新，还是新鲜。
 *
 * <p>评估结果为 Map，可直接并入 MCP 工具响应。文件系统与 git 相关的结果会做短暂缓存（默认 3 秒），
 * 索引完成后可调用 {@link #invalidate()} 立即失效。</p>
 */
public final class IndexHealthAssessor {

    private static final long DEFAULT_TTL_MS = 3000L;
    private static final int MAX_CHANGED_SAMPLE = 10;

    private final Config config;
    private final StorageService storage;
    private final long ttlMs;
    private volatile Map<String, Object> cached;
    private volatile long cachedAt;

    public IndexHealthAssessor(Config config, StorageService storage) {
        this(config, storage, DEFAULT_TTL_MS);
    }

    public IndexHealthAssessor(Config config, StorageService storage, long ttlMs) {
        this.config = config;
        this.storage = storage;
        this.ttlMs = ttlMs;
    }

    public void invalidate() {
        cached = null;
        cachedAt = 0L;
    }

    /**
     * 评估当前索引状态。永不抛出异常（出错时返回 state=unknown 与说明）。
     */
    public Map<String, Object> assess(boolean indexing) {
        Map<String, Object> base;
        long now = System.currentTimeMillis();
        Map<String, Object> snapshot = cached;
        if (snapshot == null || ttlMs <= 0 || now - cachedAt > ttlMs) {
            snapshot = computeSafely();
            cached = snapshot;
            cachedAt = now;
        }
        base = new LinkedHashMap<>(snapshot);
        base.put("indexing", indexing);
        // 正在索引时不能宣称 fresh：索引收尾阶段（元数据已写入、但 Indexer 尚未清 indexing / 任务尚未终态）
        // 无法在单次无锁读里与 writer 原子对齐，因此读路径统一降级为 stale + detection=indexing。
        // 注意只修改本次返回的副本，不污染缓存的底层快照（评估器内部与后续 assess(false) 仍可复用它）。
        if (indexing && "fresh".equals(base.get("state"))) {
            base.put("state", "stale");
            base.put("detection", "indexing");
            base.put("message", "后台索引任务正在运行，当前索引快照可能随重建或收尾而变化；请等待任务结束后重新评估。");
        }
        return base;
    }

    /**
     * 是否需要向工具结果附加索引提示：索引为空、过期/落后或后台索引进行中。
     */
    public boolean needsNotice(Map<String, Object> health) {
        String state = String.valueOf(health.get("state"));
        boolean indexing = Boolean.TRUE.equals(health.get("indexing"));
        return indexing || !"fresh".equals(state);
    }

    private Map<String, Object> computeSafely() {
        try {
            return compute();
        } catch (Exception e) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("state", "unknown");
            error.put("symbols", 0);
            error.put("files", 0);
            error.put("last_indexed_at", null);
            error.put("last_indexed_at_ms", null);
            error.put("last_indexed_commit", null);
            error.put("last_indexed_commit_short", null);
            error.put("index_format_version", null);
            error.put("head_commit", null);
            error.put("head_commit_short", null);
            error.put("changed_files", null);
            error.put("changed_paths_sample", List.of());
            error.put("scope_fingerprint", null);
            error.put("current_scope_fingerprint", null);
            error.put("ast_usage_version", null);
            error.put("ast_usage_expected_version", Indexer.AST_USAGE_VERSION);
            error.put("ast_usage_complete", false);
            error.put("ast_usage_pending_files", null);
            error.put("ast_usage_pending_sample", List.of());
            error.put("index_worktree_digest", null);
            error.put("current_worktree_digest", null);
            error.put("indexed_worktree_dirty_files", null);
            error.put("current_worktree_dirty_files", null);
            error.put("snapshot_kind", null);
            error.put("commit_verified", false);
            error.put("detection", "error");
            error.put("message", "无法评估索引新鲜度: " + e.getMessage());
            return error;
        }
    }

    private Map<String, Object> compute() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        Path root = config.getProjectRoot();

        // 每次评估（受 TTL 缓存节流）都重新读取扫描范围配置：长驻进程无需重启即可感知配置变更。
        // 配置非法时 ConfigLoader 保留上一次有效配置，这里把状态明确标为 unknown + config_error。
        try {
            ConfigLoader.reloadScope(config);
        } catch (ConfigException e) {
            out.put("state", "unknown");
            out.put("symbols", null);
            out.put("files", null);
            out.put("last_indexed_at", null);
            out.put("last_indexed_at_ms", null);
            out.put("last_indexed_commit", null);
            out.put("last_indexed_commit_short", null);
            out.put("index_format_version", null);
            out.put("head_commit", null);
            out.put("head_commit_short", null);
            out.put("changed_files", null);
            out.put("changed_paths_sample", List.of());
            out.put("scope_fingerprint", null);
            out.put("current_scope_fingerprint", null);
            out.put("ast_usage_version", null);
            out.put("ast_usage_expected_version", Indexer.AST_USAGE_VERSION);
            out.put("ast_usage_complete", false);
            out.put("ast_usage_pending_files", null);
            out.put("ast_usage_pending_sample", List.of());
            out.put("index_worktree_digest", null);
            out.put("current_worktree_digest", null);
            out.put("indexed_worktree_dirty_files", null);
            out.put("current_worktree_dirty_files", null);
            out.put("snapshot_kind", null);
            out.put("commit_verified", false);
            out.put("detection", "config_error");
            out.put("message", "扫描范围配置非法：" + e.getMessage()
                + "。当前沿用上一次有效配置；修正配置后再重建索引，此期间索引结果可能不可信。");
            return out;
        }

        int[] stats = storage.getProjectStats();
        long symbols = stats[0];
        long files = stats[4];

        Long lastAtIndexedMs = parseLong(storage.getIndexMetadata("last_indexed_at").orElse(null));
        String lastCommit = storage.getIndexMetadata("last_indexed_commit").orElse(null);
        if (lastCommit != null && lastCommit.isBlank()) lastCommit = null;
        String formatVersion = storage.getIndexMetadata(Indexer.META_FORMAT_VERSION).orElse(null);
        if (formatVersion != null && formatVersion.isBlank()) formatVersion = null;
        String storedScopeFingerprint = storage.getIndexMetadata(Indexer.META_SCOPE_FINGERPRINT).orElse(null);
        if (storedScopeFingerprint != null && storedScopeFingerprint.isBlank()) storedScopeFingerprint = null;
        String astUsageVersion = storage.getIndexMetadata(Indexer.META_AST_USAGE_VERSION).orElse(null);
        if (astUsageVersion != null && astUsageVersion.isBlank()) astUsageVersion = null;
        String snapshotKind = storage.getIndexMetadata(Indexer.META_SNAPSHOT_KIND).orElse(null);
        if (snapshotKind != null && snapshotKind.isBlank()) snapshotKind = null;
        List<String> astUsagePending = new ArrayList<>();
        String storedPending = storage.getIndexMetadata(Indexer.META_AST_USAGE_FAILED_FILES).orElse("");
        if (storedPending != null) {
            for (String part : storedPending.split("\n")) {
                String p = part.trim();
                if (!p.isEmpty()) astUsagePending.add(p);
            }
        }
        boolean astUsageComplete = Indexer.AST_USAGE_VERSION.equals(astUsageVersion) && astUsagePending.isEmpty();
        String storedDirtyDigest = storage.getIndexMetadata(Indexer.META_WORKTREE_DIGEST).orElse(null);
        if (storedDirtyDigest != null && storedDirtyDigest.isBlank()) storedDirtyDigest = null;
        Long storedDirtyCount = parseLong(storage.getIndexMetadata(Indexer.META_WORKTREE_DIRTY_FILES).orElse(null));

        ProjectScope scope = ProjectScope.forIndex(root, config);
        String currentScopeFingerprint = scope.fingerprint();

        String head = GitInfo.headCommit(root).orElse(null);
        // 非 git 项目或空索引不做 git status 全量扫描：控制面 /status 轮询有 5s 超时，
        // 首轮索引进行中数据库连接被写线程占用，额外启动一次 git status 会把状态请求推到超时边缘；
        // 空索引本就没有可用的脏摘要，等索引完成后（缓存失效重算）再记录即可。
        List<String> currentDirtyEntries = (head == null || (symbols == 0 && files == 0))
            ? null : GitInfo.worktreeDirtyEntries(root);
        String currentDirtyDigest = GitInfo.worktreeDigest(currentDirtyEntries);
        Integer currentDirtyCount = currentDirtyEntries == null ? null : currentDirtyEntries.size();

        out.put("state", "fresh");
        out.put("symbols", symbols);
        out.put("files", files);
        out.put("last_indexed_at", lastAtIndexedMs != null ? Instant.ofEpochMilli(lastAtIndexedMs).toString() : null);
        out.put("last_indexed_at_ms", lastAtIndexedMs);
        out.put("last_indexed_commit", lastCommit);
        out.put("last_indexed_commit_short", shortSha(lastCommit));
        out.put("index_format_version", formatVersion);
        out.put("head_commit", head);
        out.put("head_commit_short", shortSha(head));
        out.put("changed_files", 0);
        out.put("changed_paths_sample", List.of());
        out.put("scope_fingerprint", storedScopeFingerprint);
        out.put("current_scope_fingerprint", currentScopeFingerprint);
        out.put("ast_usage_version", astUsageVersion);
        out.put("ast_usage_expected_version", Indexer.AST_USAGE_VERSION);
        out.put("ast_usage_complete", astUsageComplete);
        out.put("ast_usage_pending_files", astUsagePending.size());
        out.put("ast_usage_pending_sample", astUsagePending.size() > MAX_CHANGED_SAMPLE
            ? new ArrayList<>(astUsagePending.subList(0, MAX_CHANGED_SAMPLE)) : astUsagePending);
        out.put("index_worktree_digest", storedDirtyDigest);
        out.put("current_worktree_digest", currentDirtyDigest);
        out.put("indexed_worktree_dirty_files", storedDirtyCount);
        out.put("current_worktree_dirty_files", currentDirtyCount);
        // #44：索引快照来源与提交可核对性——只读观测字段，供 callIndexStatus 与 negative_claim_safe 使用。
        out.put("snapshot_kind", snapshotKind);
        out.put("commit_verified", lastCommit != null && head != null && lastCommit.equals(head));
        out.put("detection", "mtime");
        out.put("message", "");

        // 1. 空索引
        if (symbols == 0 && files == 0) {
            out.put("state", "empty");
            out.put("changed_files", null);
            out.put("detection", "none");
            out.put("message", "索引为空（0 符号 / 0 文件）：空结果不代表没有调用或引用。请调用 reindex 建立索引；"
                + "后台索引进行中时可用 index_status 轮询进度。");
            return out;
        }

        // 2. 旧版本建立的索引：有数据但缺少格式版本（或版本低于当前），新能力所需的数据尚未写入
        if (lastAtIndexedMs != null && isLegacyFormat(formatVersion)) {
            out.put("state", "stale");
            out.put("detection", "legacy");
            out.put("changed_files", null);
            out.put("message", "索引由旧版本创建（index_format_version=" + (formatVersion == null ? "缺失" : formatVersion)
                + "，当前为 " + Indexer.INDEX_FORMAT_VERSION
                + "），缺少条件装配、配置绑定、方法引用调用边与 AST 用法（symbol_usages）等数据；相关查询为空不代表不存在。"
                + "请调用 reindex 完整重建一次（增量索引不会补齐这些数据）。");
            return out;
        }

        // 2.5 AST 用法证据回填状态：格式已是当前版本，但用法版本缺失/不匹配，或上次索引有 Java 文件提取失败。
        // 这两种情况下 detect_dead_code 的证据不完整，会降级为 uncertain；健康度也必须如实报告 stale。
        if (!Indexer.AST_USAGE_VERSION.equals(astUsageVersion)) {
            out.put("state", "stale");
            out.put("detection", "ast_usage_missing");
            out.put("changed_files", null);
            out.put("changed_paths_sample", List.of());
            out.put("message", "索引缺少 AST 用法证据版本（ast_usage_version="
                + (astUsageVersion == null ? "缺失" : astUsageVersion) + "，期望 " + Indexer.AST_USAGE_VERSION
                + "）：find_references / detect_dead_code 的 AST 用法证据未回填或不完整，"
                + "detect_dead_code 不会给出确定性的未使用结论。请调用 reindex 完成一次 AST 用法回填。");
            return out;
        }
        if (!astUsagePending.isEmpty()) {
            out.put("state", "stale");
            out.put("detection", "ast_usage_incomplete");
            out.put("changed_files", null);
            out.put("changed_paths_sample", List.of());
            String sample = String.join("、", astUsagePending.subList(0, Math.min(3, astUsagePending.size())));
            out.put("message", "上次索引有 " + astUsagePending.size() + " 个 Java 文件的 AST 用法提取失败（如 " + sample
                + "）：这些文件的引用证据不完整，detect_dead_code 的结论已降级为不确定。"
                + "请查看索引 errors 并修复解析问题后调用 reindex；增量索引会定向重试这些文件。");
            return out;
        }

        // 3. 时间戳缺失的旧索引
        if (lastAtIndexedMs == null) {
            out.put("state", "stale");
            out.put("detection", "unknown");
            out.put("changed_files", null);
            out.put("message", "索引缺少 last_indexed_at 元数据，无法确认是否仍与源码一致，建议调用 reindex 重建。");
            return out;
        }

        // 3.5 扫描范围配置（include/exclude/respect_gitignore 与生效的忽略文件）与建索引时不同 → 需要全量重建
        if (!currentScopeFingerprint.equals(storedScopeFingerprint)) {
            out.put("state", "stale");
            out.put("detection", "scope_changed");
            out.put("changed_files", null);
            out.put("changed_paths_sample", List.of());
            out.put("message", (storedScopeFingerprint == null
                ? "索引没有记录扫描范围指纹（可能由旧版本创建）。"
                : "扫描范围配置已变更（include_patterns / exclude_patterns / respect_gitignore 或生效的 .gitignore 与建索引时不同）。")
                + "当前索引按旧范围构建，新增/移出范围的文件尚未反映，请调用 reindex 全量重建。");
            return out;
        }

        // 4. git HEAD 与记录的提交不同 → 落后于 HEAD
        boolean behindHead = lastCommit != null && head != null && !lastCommit.equals(head);
        boolean dirtyDigestChanged = storedDirtyDigest != null && currentDirtyDigest != null
            && !storedDirtyDigest.equals(currentDirtyDigest);
        boolean gitDiffUnavailable = false;
        LinkedHashSet<String> changed = new LinkedHashSet<>();
        if (behindHead) {
            List<String> diff = GitInfo.changedPathsBetween(root, lastCommit, head);
            if (diff == null) {
                gitDiffUnavailable = true;
            } else {
                for (String p : diff) {
                    String normalized = p.replace('\\', '/');
                    if (scope.isIndexable(normalized)) changed.add(normalized);
                }
            }
        }
        out.put("detection", behindHead || dirtyDigestChanged ? "git_commit_and_mtime" : (lastCommit != null ? "git_commit_and_mtime" : "mtime"));

        // 5. 工作区：上次索引完成之后修改过的、被索引支持的文件（mtime 比较）
        List<String> newer = recentlyModified(root, lastAtIndexedMs, scope);
        changed.addAll(newer);

        if (gitDiffUnavailable) {
            out.put("state", "stale");
            out.put("changed_files", null);
            out.put("changed_paths_sample", List.of());
            out.put("message", "索引记录的提交 " + shortSha(lastCommit) + " 与当前 HEAD " + shortSha(head)
                + " 不同，但无法执行 git diff 统计变更数；建议调用 reindex 更新索引。");
            return out;
        }

        List<String> allChanged = new ArrayList<>(changed);
        out.put("changed_files", allChanged.size());
        out.put("changed_paths_sample", allChanged.size() > MAX_CHANGED_SAMPLE
            ? new ArrayList<>(allChanged.subList(0, MAX_CHANGED_SAMPLE)) : allChanged);
        // 完整变更路径（相对路径、/ 分隔）：供 auto_refresh 做增量刷新；index_status 输出时会剔除以避免响应膨胀。
        out.put("changed_paths", allChanged);

        if (behindHead) {
            out.put("state", "stale");
            out.put("message", "索引落后于 git HEAD：已记录的提交 " + shortSha(lastCommit) + " 与当前 HEAD "
                + shortSha(head) + " 不同，共有 " + allChanged.size()
                + " 个索引相关文件发生变化（切分支/合并后常见）。结果可能不完整或已过期，请调用 reindex 重建索引。");
        } else if (dirtyDigestChanged) {
            out.put("state", "stale");
            out.put("detection", "worktree_changed");
            out.put("message", "索引记录的工作区脏文件摘要（" + storedDirtyDigest + "，建索引时 " + storedDirtyCount
                + " 个脏文件）与当前（" + currentDirtyDigest + "，" + currentDirtyCount
                + " 个脏文件）不同：未提交、暂存或切换分支产生的工作区改动可能尚未进入索引。结果可能不完整，请调用 reindex 重建。");
        } else if (!allChanged.isEmpty()) {
            out.put("state", "stale");
            out.put("message", "上次索引完成（" + Instant.ofEpochMilli(lastAtIndexedMs) + "）之后，有 "
                + allChanged.size() + " 个被索引支持的文件发生修改。结果可能已过期，请调用 reindex 更新。");
        }
        return out;
    }

    /**
     * 扫描项目内 mtime 晚于 lastIndexedAt 且落在当前扫描范围（include/exclude/.gitignore）内的文件
     * （相对路径、/ 分隔）。与 Indexer 的扫描范围保持一致，范围外的文件变化不会误报为落后。
     */
    private List<String> recentlyModified(Path root, long lastIndexedAt, ProjectScope scope) throws IOException {
        List<String> result = new ArrayList<>();
        if (root == null || !Files.isDirectory(root)) return result;
        long maxBytes = config.getMaxFileSizeKB() * 1024L;
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    String relDir = root.relativize(dir).toString().replace('\\', '/');
                    if (scope.isExcludedDirectory(relDir)) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    if (attrs.size() > maxBytes) return FileVisitResult.CONTINUE;
                    if (attrs.lastModifiedTime().toMillis() <= lastIndexedAt) return FileVisitResult.CONTINUE;
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (scope.isIndexable(rel)) result.add(rel);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // 部分目录不可读时尽量保留已扫描结果
        }
        return result;
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 缺少版本、非数字或低于当前 INDEX_FORMAT_VERSION 的索引都视为旧格式。
     */
    private static boolean isLegacyFormat(String formatVersion) {
        if (formatVersion == null || formatVersion.isBlank()) return true;
        try {
            return Integer.parseInt(formatVersion.trim()) < Integer.parseInt(Indexer.INDEX_FORMAT_VERSION);
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private static String shortSha(String sha) {
        if (sha == null) return null;
        return sha.length() > 8 ? sha.substring(0, 8) : sha;
    }
}
