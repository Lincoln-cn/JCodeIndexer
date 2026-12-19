package com.sodlinken.jindexer.model;

import java.util.List;
import java.util.Map;

/**
 * 索引结果。{@code maintenance} 为索引结束时 WAL TRUNCATE checkpoint 的回执（见 MaintenanceCoordinator），
 * 旧调用方可用 11/12 个参数的构造器（warnings / astUsagePendingFiles 默认为空列表，maintenance 默认为空 Map）。
 *
 * <p>2.6.3 起区分：{@code errors} 仅包含会阻断/影响索引正确性的解析错误（Java AST 用法提取失败等），
 * {@code warnings} 包含非 Java 文件（Kotlin/Scala/Shell 等）的解析降级告警，{@code astUsagePendingFiles}
 * 是 AST 用法提取失败、下次增量索引将定向重试的 Java 文件清单。</p>
 */
public record IndexResult(
    int totalFiles,         // 扫描文件总数
    int updatedFiles,       // 新增/修改文件数
    int deletedFiles,       // 已删除文件数
    int symbolCount,        // 提取的符号总数
    int referenceCount,     // 提取的引用总数
    int callCount,          // 提取的调用关系总数
    int chunkCount,         // 生成的代码块总数
    int configCount,        // 提取的配置项总数
    int dependencyCount,    // 提取的依赖总数
    long durationMs,        // 耗时
    List<String> errors,    // 阻断性解析错误（Java 文件解析/用法提取失败）
    List<String> warnings,  // 非阻断的解析告警（非 Java 文件解析失败等）
    List<String> astUsagePendingFiles, // AST 用法待定向重试的 Java 文件
    Map<String, Object> maintenance // WAL checkpoint 回执（可能为 null / 空）
) {
    public IndexResult(int totalFiles, int updatedFiles, int deletedFiles, int symbolCount,
                       int referenceCount, int callCount, int chunkCount, int configCount,
                       int dependencyCount, long durationMs, List<String> errors,
                       Map<String, Object> maintenance) {
        this(totalFiles, updatedFiles, deletedFiles, symbolCount, referenceCount, callCount,
            chunkCount, configCount, dependencyCount, durationMs, errors, List.of(), List.of(), maintenance);
    }

    public IndexResult(int totalFiles, int updatedFiles, int deletedFiles, int symbolCount,
                       int referenceCount, int callCount, int chunkCount, int configCount,
                       int dependencyCount, long durationMs, List<String> errors) {
        this(totalFiles, updatedFiles, deletedFiles, symbolCount, referenceCount, callCount,
            chunkCount, configCount, dependencyCount, durationMs, errors, List.of(), List.of(), Map.of());
    }
}
