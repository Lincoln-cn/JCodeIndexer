package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.model.IndexResult;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageMetrics;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 2.5.0：索引/重建完成后的 WAL 自动收尾、显式维护回执，以及项目维护锁的互斥语义。
 */
class IndexerMaintenanceTest {

    @TempDir
    Path projectDir;

    private Config config;
    private DatabaseManager db;
    private StorageService storage;
    private Indexer indexer;
    private Path app;

    @BeforeEach
    void setUp() throws Exception {
        config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        db = new DatabaseManager(config.getDbPath());
        db.initialize();
        storage = new StorageService(db);
        indexer = new Indexer(config, storage, db);
        app = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package demo;\npublic class App {\n    public String greet() { return \"hi\"; }\n}\n",
            StandardCharsets.UTF_8);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void fullIndexAutoCheckpointsWalAndExposesReceiptThroughSnapshot() throws Exception {
        IndexResult result = indexer.index();

        assertNotNull(result.maintenance(), "全量索引结果应带维护回执");
        assertEquals("checkpoint_truncate", result.maintenance().get("action"));
        assertEquals("auto_reindex", result.maintenance().get("trigger"));
        assertEquals("done", result.maintenance().get("status"), result.maintenance().toString());
        assertEquals(false, result.maintenance().get("busy"));
        assertTrue(result.maintenance().containsKey("before"));
        assertTrue(result.maintenance().containsKey("after"));
        assertTrue(((Number) result.maintenance().get("reclaimedBytes")).longValue() >= 0);

        Map<String, Object> snapshot = indexer.maintenanceSnapshot();
        assertEquals("idle", snapshot.get("state"), snapshot.toString());
        assertNotNull(snapshot.get("last"), snapshot.toString());
        assertEquals(result.maintenance(), snapshot.get("last"));

        StorageMetrics metrics = db.storageMetrics();
        assertEquals("done", result.maintenance().get("status"));
        assertEquals(0L, metrics.walBytes(), "TRUNCATE checkpoint 后 WAL 文件应被截断为 0 字节");
        assertTrue(metrics.dbBytes() > 0);
        assertEquals(metrics.dbBytes() + metrics.walBytes() + metrics.shmBytes(), metrics.totalBytes());
        Map<String, Object> after = storage == null ? Map.of() : db.storageMetrics().toMap();
        assertEquals(metrics.dbBytes(), after.get("dbBytes"));
        assertEquals(metrics.walBytes(), after.get("walBytes"));
        assertEquals(metrics.shmBytes(), after.get("shmBytes"));
        assertEquals(metrics.totalBytes(), after.get("totalBytes"));
        assertTrue(((Number) after.get("pageSize")).intValue() > 0);
        assertTrue(((Number) after.get("pageCount")).intValue() > 0);
        assertTrue(after.containsKey("freelistPages"));
        assertTrue(after.containsKey("freeBytesEstimate"));
    }

    @Test
    void manualMaintenanceReturnsReceiptAndRejectsUnsupportedAction() throws Exception {
        indexer.index();

        Map<String, Object> receipt = indexer.runMaintenance("checkpoint_truncate");

        assertEquals("checkpoint_truncate", receipt.get("action"));
        assertEquals("manual", receipt.get("trigger"));
        assertEquals("done", receipt.get("status"), receipt.toString());
        assertEquals(false, receipt.get("busy"));
        assertTrue(((Number) receipt.get("reclaimedBytes")).longValue() >= 0);
        assertTrue(receipt.containsKey("logFrames"));
        assertTrue(receipt.containsKey("checkpointedFrames"));
        assertTrue(receipt.containsKey("durationMs"));
        assertTrue(receipt.containsKey("before"));
        assertTrue(receipt.containsKey("after"));
        assertTrue(receipt.containsKey("finishedAt"));
        assertTrue(receipt.containsKey("message"));
        assertEquals(receipt, indexer.maintenanceSnapshot().get("last"));

        IllegalArgumentException unsupported = assertThrows(IllegalArgumentException.class,
            () -> indexer.runMaintenance("vacuum"));
        assertTrue(unsupported.getMessage().contains("checkpoint_truncate"), unsupported.getMessage());
        assertEquals("idle", indexer.maintenanceSnapshot().get("state"));
    }

    @Test
    void busyMaintenanceLockRejectsExplicitMaintenanceAndFullIndexWithoutBlockingButSkipsIncremental() throws Exception {
        indexer.index();
        String indexedAtBefore = storage.getIndexMetadata("last_indexed_at").orElse(null);

        ReentrantLock lock = maintenanceLockOf(indexer);
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            try {
                acquired.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        }, "maintenance-lock-holder");
        holder.start();
        try {
            assertTrue(acquired.await(5, TimeUnit.SECONDS), "维护锁持有线程未就绪");
            long start = System.nanoTime();
            ProjectBusyException busy = assertThrows(ProjectBusyException.class,
                () -> indexer.runMaintenance("checkpoint_truncate"));
            assertTrue(busy.getMessage().contains("checkpoint_truncate"), busy.getMessage());
            assertThrows(ProjectBusyException.class, () -> {
                try {
                    indexer.index();
                } catch (ProjectBusyException e) {
                    throw e;
                } catch (Exception e) {
                    fail("应抛出 ProjectBusyException 而不是 " + e, e);
                }
            });

            // 增量更新在锁被占用时直接跳过，不阻塞文件监听线程、不更新元数据
            indexer.incrementalReindex(List.of(app));
            assertFalse(indexer.isIndexing());
            assertEquals(indexedAtBefore, storage.getIndexMetadata("last_indexed_at").orElse(null));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs < 2_000, "忙时应立即返回，耗时=" + elapsedMs + "ms");
        } finally {
            release.countDown();
            holder.join(5_000);
        }
        assertFalse(holder.isAlive(), "维护锁持有线程应已退出");

        // 锁释放后维护恢复可用
        Map<String, Object> receipt = indexer.runMaintenance("checkpoint_truncate");
        assertEquals("done", receipt.get("status"), receipt.toString());
    }

    private static ReentrantLock maintenanceLockOf(Indexer target) throws Exception {
        Field field = Indexer.class.getDeclaredField("maintenanceLock");
        field.setAccessible(true);
        return (ReentrantLock) field.get(target);
    }
}
