package com.sodlinken.jindexer.mcp;

import com.sodlinken.jindexer.model.IndexResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次后台索引任务的运行状态。reindex 工具异步提交后立即返回 job_id，
 * 调用方通过 index_status 轮询该任务的进度与终态。
 */
public class ReindexJob {

    private final String jobId;
    private final String project;
    private final String trigger;
    /** full（全量重建，含跳过未变文件的哈希比对）或 incremental（只重解析检测出的变更文件，自动刷新用） */
    private final String mode;
    private final long startedAt;

    private volatile String status = "queued"; // queued | running | succeeded | failed
    private volatile String phase = "queued";
    private volatile int current;
    private volatile int total;
    private volatile long finishedAt;
    private volatile String error;
    private volatile Integer filesProcessed;
    private volatile Integer filesUpdated;
    private volatile Integer symbolsCount;
    private volatile Long durationMs;
    private volatile Map<String, Object> maintenance;
    private volatile List<String> errors = List.of();
    private volatile List<String> warnings = List.of();
    private volatile List<String> astUsagePendingFiles = List.of();

    ReindexJob(String jobId, String project, String trigger) {
        this(jobId, project, trigger, "full");
    }

    ReindexJob(String jobId, String project, String trigger, String mode) {
        this.jobId = jobId;
        this.project = project;
        this.trigger = trigger;
        this.mode = mode == null ? "full" : mode;
        this.startedAt = System.currentTimeMillis();
    }

    public String jobId() { return jobId; }
    public String project() { return project; }
    public String trigger() { return trigger; }
    public String mode() { return mode; }
    public String status() { return status; }
    public long startedAt() { return startedAt; }
    public String error() { return error; }
    public List<String> errors() { return errors; }
    public List<String> warnings() { return warnings; }
    public List<String> astUsagePendingFiles() { return astUsagePendingFiles; }

    /** queued 或 running 视为进行中 */
    public boolean isActive() {
        String s = status;
        return "queued".equals(s) || "running".equals(s);
    }

    void markRunning(String phase) {
        this.status = "running";
        this.phase = phase;
        this.current = 0;
        this.total = 0;
    }

    void update(String phase, int current, int total) {
        this.phase = phase;
        this.current = current;
        this.total = total;
    }

    synchronized void succeed(IndexResult result) {
        this.filesProcessed = result.totalFiles();
        this.filesUpdated = result.updatedFiles();
        this.symbolsCount = result.symbolCount();
        this.maintenance = result.maintenance();
        this.errors = result.errors() == null ? List.of() : List.copyOf(result.errors());
        this.warnings = result.warnings() == null ? List.of() : List.copyOf(result.warnings());
        this.astUsagePendingFiles = result.astUsagePendingFiles() == null
            ? List.of() : List.copyOf(result.astUsagePendingFiles());
        this.durationMs = System.currentTimeMillis() - startedAt;
        this.phase = "done";
        this.finishedAt = System.currentTimeMillis();
        this.status = "succeeded";
        notifyAll();
    }

    synchronized void markFailed(String message) {
        this.error = message;
        this.durationMs = System.currentTimeMillis() - startedAt;
        this.phase = "failed";
        this.finishedAt = System.currentTimeMillis();
        this.status = "failed";
        notifyAll();
    }

    /** 增量刷新任务成功收尾：只处理了检测出的变更文件，符号总数为刷新后索引内符号总数。 */
    synchronized void succeedIncremental(int filesProcessed, int symbolsCount) {
        this.filesProcessed = filesProcessed;
        this.filesUpdated = filesProcessed;
        this.symbolsCount = symbolsCount;
        this.maintenance = null;
        this.errors = List.of();
        this.warnings = List.of();
        this.astUsagePendingFiles = List.of();
        this.durationMs = System.currentTimeMillis() - startedAt;
        this.phase = "done";
        this.finishedAt = System.currentTimeMillis();
        this.status = "succeeded";
        notifyAll();
    }

    /**
     * 等待任务进入终态（succeeded/failed）或超时。返回 true 表示任务已终止；false 表示预算耗尽且任务仍在运行。
     * 只等待不取消：超时后后台任务继续运行，调用方不得在此重复提交同一项目的任务。
     */
    public synchronized boolean awaitCompletion(long timeoutMs) throws InterruptedException {
        long nanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        long deadline = System.nanoTime() + nanos;
        while (isActive()) {
            if (nanos <= 0L) return false;
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, nanos);
            nanos = deadline - System.nanoTime();
        }
        return true;
    }

    /** 可序列化为 JSON 的快照 */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("job_id", jobId);
        out.put("project", project);
        out.put("trigger", trigger);
        out.put("mode", mode);
        out.put("status", status);
        out.put("phase", phase);
        out.put("current", current);
        out.put("total", total);
        out.put("started_at", startedAt);
        out.put("finished_at", finishedAt > 0 ? finishedAt : null);
        out.put("duration_ms", durationMs);
        out.put("files_processed", filesProcessed);
        out.put("files_updated", filesUpdated);
        out.put("symbols_count", symbolsCount);
        out.put("maintenance", maintenance);
        out.put("errors", errors);
        out.put("warnings", warnings);
        out.put("ast_usage_pending_files", astUsagePendingFiles);
        out.put("error", error);
        return out;
    }
}
