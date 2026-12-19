package com.sodlinken.jindexer.storage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 索引存储的物理占用指标（只读观测，不改变数据库状态）。
 *
 * <p>字节数来自文件系统，页数来自 SQLite PRAGMA；两者组合可以估算可回收空间
 * （{@link #reclaimableBytes()} = WAL 文件体积 + freelist 页空闲空间）。</p>
 */
public record StorageMetrics(
    long dbBytes,
    long walBytes,
    long shmBytes,
    int pageSize,
    int pageCount,
    int freelistPages
) {

    /** 主库 + WAL + SHM 的物理总占用。 */
    public long totalBytes() {
        return dbBytes + walBytes + shmBytes;
    }

    /** 空闲页对应的字节数（freelist），即页内碎片的空间估算。 */
    public long freeBytes() {
        return (long) freelistPages * (long) pageSize;
    }

    /** 可回收空间估算：WAL 体积 + freelist 空闲页空间。 */
    public long reclaimableBytes() {
        return walBytes + freeBytes();
    }

    /**
     * 物理文件视角的 MCP 输出字段（camelCase 契约，与插件展示侧对齐）。
     *
     * <p>语义：totalBytes 为主库 + WAL + SHM 的物理总占用；freeBytesEstimate 为 freelist 页估算
     * （需要 VACUUM 才能释放）；SHM 不计入可回收空间；walBytes 只是 WAL 待合并量的上界。</p>
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbBytes", dbBytes);
        out.put("walBytes", walBytes);
        out.put("shmBytes", shmBytes);
        out.put("totalBytes", totalBytes());
        out.put("pageSize", pageSize);
        out.put("pageCount", pageCount);
        out.put("freelistPages", freelistPages);
        out.put("freeBytesEstimate", freeBytes());
        return out;
    }
}
