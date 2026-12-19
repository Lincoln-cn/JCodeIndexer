package com.sodlinken.jindexer.indexer;

/**
 * 项目正在执行索引或维护任务，无法获取项目的维护锁。
 *
 * <p>索引、增量索引与显式维护（如 WAL checkpoint）共享同一把锁：同一项目同一时间只能
 * 执行其中一个。上层可据此返回 409 / 提示“稍后重试”，而不是排队阻塞。</p>
 */
public class ProjectBusyException extends RuntimeException {

    public ProjectBusyException(String message) {
        super(message);
    }
}
