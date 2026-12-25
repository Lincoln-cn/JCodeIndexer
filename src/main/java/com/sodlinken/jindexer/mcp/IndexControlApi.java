package com.sodlinken.jindexer.mcp;

import java.util.Map;

/**
 * 本地索引控制面的业务入口。
 * <p>
 * 由 {@link IndexControlServer} 暴露为仅监听回环地址的 HTTP 接口，供本地控制台
 * （IDE 插件 / 桌面面板）查询状态与触发重建索引。所有变更与查询都走
 * {@link McpServer} 内部同一套项目解析、任务表与索引器，避免出现第二个索引进程。
 * </p>
 */
public interface IndexControlApi {

    /** 运行中的核心版本号（来自 version.properties）。 */
    String version();

    /** 进程级总览：版本、默认项目、所有项目的最新状态与任务。 */
    Map<String, Object> overview() throws Exception;

    /**
     * 查询项目状态。
     *
     * @param project 项目名；为 {@code null} 时使用默认项目
     * @param jobId   指定任务 id；为 {@code null} 时返回该项目最新任务
     */
    Map<String, Object> status(String project, String jobId) throws Exception;

    /**
     * 触发重建索引（异步任务，立即返回 accepted 与 job）。
     *
     * @param project 项目名；为 {@code null} 时使用默认项目
     */
    Map<String, Object> reindex(String project) throws Exception;

    /**
     * 策略感知刷新（异步，立即返回决策结果）。由核心根据索引健康度自行决定
     * 增量刷新、全量重建、跳过（fresh）或复用进行中的任务；与手动强制重建的
     * {@link #reindex(String)} 区分，客户端（插件/面板）不需要自己判断索引模式。
     *
     * @param project 项目名；为 {@code null} 时使用默认项目
     */
    default Map<String, Object> refresh(String project) throws Exception {
        throw new UnsupportedOperationException("该控制面实现不支持 refresh");
    }

    /**
     * 执行一次项目维护动作并同步返回回执（当前仅支持 {@code checkpoint_truncate}）。
     * <p>与重建/增量索引共用项目维护锁；项目忙时实现应抛出
     * {@link com.sodlinken.jindexer.indexer.ProjectBusyException}，由 HTTP 层转为 409 project_busy。</p>
     *
     * @param project 项目名；为 {@code null} 时使用默认项目
     * @param action  维护动作名
     */
    default Map<String, Object> maintenance(String project, String action) throws Exception {
        throw new UnsupportedOperationException("该控制面实现不支持 maintenance");
    }
}
