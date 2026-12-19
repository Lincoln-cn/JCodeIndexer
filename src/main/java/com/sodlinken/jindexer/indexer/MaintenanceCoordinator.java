package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 项目级维护协调：与 {@link Indexer} 共享同一把可重入锁，串行化索引、增量索引与显式维护操作。
 *
 * <p>当前唯一支持的显式维护动作是 {@value #ACTION_CHECKPOINT_TRUNCATE}：把 WAL 合并回主库并截断
 * -wal 文件。SQLite 在存在其他连接（文件监听触发的写入、同一 MCP 进程内的查询等）时不会抛错，
 * 而是返回 busy=1；本类会做有限次重试并在回执中如实标注 {@code partial}，绝不谎报 done。</p>
 */
public final class MaintenanceCoordinator {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceCoordinator.class);

    /** 显式维护动作：PRAGMA wal_checkpoint(TRUNCATE)。 */
    public static final String ACTION_CHECKPOINT_TRUNCATE = "checkpoint_truncate";

    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long DEFAULT_RETRY_DELAY_MS = 100L;

    private final DatabaseManager dbManager;
    private final int maxAttempts;
    private final long retryDelayMs;
    private volatile String state = "idle";
    private volatile Map<String, Object> lastReceipt;

    public MaintenanceCoordinator(DatabaseManager dbManager) {
        this(dbManager, DEFAULT_MAX_ATTEMPTS, DEFAULT_RETRY_DELAY_MS);
    }

    MaintenanceCoordinator(DatabaseManager dbManager, int maxAttempts, long retryDelayMs) {
        this.dbManager = dbManager;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.retryDelayMs = Math.max(0L, retryDelayMs);
    }

    /**
     * 执行一次显式维护；与缓存索引、维护任务共用同一把项目维护锁。
     *
     * @throws ProjectBusyException 项目正在执行索引/维护任务
     * @throws IllegalArgumentException 不支持的 action
     */
    public Map<String, Object> run(String action, ReentrantLock lock, String trigger) {
        if (!ACTION_CHECKPOINT_TRUNCATE.equals(action)) {
            throw new IllegalArgumentException("不支持的维护操作: " + action + "（当前仅支持 " + ACTION_CHECKPOINT_TRUNCATE + "）");
        }
        if (!lock.tryLock()) {
            throw new ProjectBusyException("项目正在执行索引或维护任务，无法执行 " + action + "，请稍后重试");
        }
        try {
            return checkpointTruncateInternal(trigger);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 执行 TRUNCATE checkpoint 并记录回执。只允许在已持有项目维护锁时调用：
     * 显式维护经由 {@link #run(String, ReentrantLock, String)}，索引完成由 {@link Indexer} 在同包内调用。
     */
    Map<String, Object> checkpointTruncateInternal(String trigger) {
        trigger = trigger == null || trigger.isBlank() ? "internal" : trigger;
        long startedAt = System.currentTimeMillis();
        StorageMetrics before = dbManager.storageMetrics();
        state = "checkpointing";
        String status = "failed";
        boolean busy = false;
        int logFrames = 0;
        int checkpointedFrames = 0;
        int attempts = 0;
        String message = "";
        try {
            for (attempts = 1; attempts <= maxAttempts; attempts++) {
                try {
                    DatabaseManager.WalCheckpointResult result = dbManager.checkpointWalTruncate();
                    busy = result.busy();
                    logFrames = result.logFrames();
                    checkpointedFrames = result.checkpointedFrames();
                    if (!busy) {
                        status = "done";
                        message = "";
                        break;
                    }
                    status = "partial";
                    message = "checkpoint 被其他数据库连接占用（busy=1），已尝试 " + attempts + " 次；"
                        + "索引仍在，稍后可重试 " + ACTION_CHECKPOINT_TRUNCATE;
                } catch (Exception e) {
                    status = "failed";
                    busy = false;
                    message = "checkpoint 失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                    log.warn("WAL checkpoint 失败: {}", message);
                    break;
                }
                if (attempts < maxAttempts) {
                    try {
                        Thread.sleep(retryDelayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        message = "checkpoint 等待重试被中断（busy=1），当前仅部分完成";
                        break;
                    }
                }
            }
        } finally {
            state = "idle";
        }
        StorageMetrics after = dbManager.storageMetrics();
        long finishedAt = System.currentTimeMillis();
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("action", ACTION_CHECKPOINT_TRUNCATE);
        receipt.put("trigger", trigger);
        receipt.put("status", status);
        receipt.put("busy", busy);
        receipt.put("logFrames", logFrames);
        receipt.put("checkpointedFrames", checkpointedFrames);
        receipt.put("durationMs", finishedAt - startedAt);
        receipt.put("before", snapshot(before));
        receipt.put("after", snapshot(after));
        // 实际物理回收量 = 前后物理总占用差值，不直接假定等于之前的 WAL 大小
        receipt.put("reclaimedBytes", before.totalBytes() - after.totalBytes());
        receipt.put("finishedAt", finishedAt);
        receipt.put("message", message == null ? "" : message);
        Map<String, Object> immutable = Collections.unmodifiableMap(receipt);
        this.lastReceipt = immutable;
        log.debug("维护任务完成: action={} trigger={} status={} busy={} attempts={} reclaimedBytes={}",
            ACTION_CHECKPOINT_TRUNCATE, trigger, status, busy, attempts, receipt.get("reclaimedBytes"));
        return immutable;
    }

    /** 当前维护状态与最近一次回执（{@code last} 可能为 null）。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state);
        out.put("last", lastReceipt);
        return out;
    }

    static Map<String, Object> snapshot(StorageMetrics metrics) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbBytes", metrics.dbBytes());
        out.put("walBytes", metrics.walBytes());
        out.put("totalBytes", metrics.totalBytes());
        return out;
    }
}
