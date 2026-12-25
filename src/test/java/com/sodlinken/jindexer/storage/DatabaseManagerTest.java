package com.sodlinken.jindexer.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseManagerTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tempDir.resolve("test.db"));
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void initializeCreatesDatabase() throws SQLException {
        db.initialize();
        Connection conn = db.getConnection();
        assertNotNull(conn);
        assertFalse(conn.isClosed());
    }

    @Test
    void initializeIdempotent() throws SQLException {
        db.initialize();
        db.initialize(); // Second call should not fail
        Connection conn = db.getConnection();
        assertNotNull(conn);
    }

    @Test
    void getConnectionBeforeInitializeThrows() {
        assertThrows(IllegalStateException.class, () -> db.getConnection());
    }

    @Test
    void closeThenGetConnectionThrows() throws SQLException {
        db.initialize();
        db.close();
        assertThrows(IllegalStateException.class, () -> db.getConnection());
    }

    @Test
    void walCheckpointTruncateIsSafeToCallAfterWrites() throws Exception {
        db.initialize();
        // 初始化过程中的建表/迁移写入会生成 WAL frame；独占连接下 TRUNCATE checkpoint 应能完成
        DatabaseManager.WalCheckpointResult first = db.checkpointWalTruncate();
        assertNotNull(first);
        assertFalse(first.busy(), "唯一连接执行 checkpoint 不应 busy: " + first);
        assertTrue(first.logFrames() >= 0 && first.checkpointedFrames() >= 0, first.toString());
        assertEquals(first.logFrames(), first.checkpointedFrames(), "完整 checkpoint 应处理全部 frame: " + first);

        DatabaseManager.WalCheckpointResult second = db.checkpointWalTruncate();
        assertFalse(second.busy(), second.toString());
        assertEquals(second.logFrames(), second.checkpointedFrames(), second.toString());
    }

    @Test
    void executeInTransactionSuccess() throws Exception {
        db.initialize();

        String result = db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT 'hello'")) {
                ResultSet rs = stmt.executeQuery();
                return rs.next() ? rs.getString(1) : null;
            }
        });

        assertEquals("hello", result);
    }

    @Test
    void executeInTransactionRollback() throws Exception {
        db.initialize();

        // Insert a row
        db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO symbols (file_path, start_line, end_line, kind, name, qualified_name) VALUES (?, ?, ?, ?, ?, ?)")) {
                stmt.setString(1, "test.java");
                stmt.setInt(2, 1);
                stmt.setInt(3, 10);
                stmt.setString(4, "CLASS");
                stmt.setString(5, "Test");
                stmt.setString(6, "com.Test");
                stmt.executeUpdate();
            }
            return null;
        });

        // Verify inserted
        int count = db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM symbols")) {
                ResultSet rs = stmt.executeQuery();
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
        assertEquals(1, count);

        // Transaction that throws should rollback
        assertThrows(Exception.class, () -> db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO symbols (file_path, start_line, end_line, kind, name, qualified_name) VALUES (?, ?, ?, ?, ?, ?)")) {
                stmt.setString(1, "test2.java");
                stmt.setInt(2, 1);
                stmt.setInt(3, 10);
                stmt.setString(4, "CLASS");
                stmt.setString(5, "Test2");
                stmt.setString(6, "com.Test2");
                stmt.executeUpdate();
            }
            throw new RuntimeException("Intentional failure");
        }));

        // Verify rollback - still only 1 row
        count = db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM symbols")) {
                ResultSet rs = stmt.executeQuery();
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
        assertEquals(1, count);
    }

    @Test
    void executeInTransactionVoid() throws Exception {
        db.initialize();

        db.executeInTransactionVoid(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO symbols (file_path, start_line, end_line, kind, name, qualified_name) VALUES (?, ?, ?, ?, ?, ?)")) {
                stmt.setString(1, "test.java");
                stmt.setInt(2, 1);
                stmt.setInt(3, 10);
                stmt.setString(4, "CLASS");
                stmt.setString(5, "Test");
                stmt.setString(6, "com.Test");
                stmt.executeUpdate();
            }
            return null;
        });

        int count = db.executeInTransaction(conn -> {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM symbols")) {
                ResultSet rs = stmt.executeQuery();
                return rs.next() ? rs.getInt(1) : 0;
            }
        });
        assertEquals(1, count);
    }

    @Test
    void initializeCreatesSchema() throws SQLException {
        db.initialize();
        Connection conn = db.getConnection();

        // Verify tables exist
        String[] tables = {"symbols", "code_references", "calls", "chunks", "config_entries", "dependencies", "file_meta"};
        for (String table : tables) {
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name=?")) {
                stmt.setString(1, table);
                ResultSet rs = stmt.executeQuery();
                assertTrue(rs.next(), "Table " + table + " should exist");
            }
        }
    }

    @Test
    void initializeSetsPragmas() throws SQLException {
        db.initialize();
        Connection conn = db.getConnection();

        // Check WAL mode
        try (PreparedStatement stmt = conn.prepareStatement("PRAGMA journal_mode")) {
            ResultSet rs = stmt.executeQuery();
            assertTrue(rs.next());
            assertEquals("wal", rs.getString(1));
        }

        // Check foreign keys
        try (PreparedStatement stmt = conn.prepareStatement("PRAGMA foreign_keys")) {
            ResultSet rs = stmt.executeQuery();
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void closeIsIdempotent() throws SQLException {
        db.initialize();
        db.close();
        db.close(); // Should not throw
    }

    // ==================== 事务重入/并发/忙锁（#11） ====================

    private static void insertSymbol(Connection conn, String path) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "INSERT INTO symbols (file_path, start_line, end_line, kind, name, qualified_name) VALUES (?, ?, ?, ?, ?, ?)")) {
            stmt.setString(1, path);
            stmt.setInt(2, 1);
            stmt.setInt(3, 10);
            stmt.setString(4, "CLASS");
            stmt.setString(5, "Test");
            stmt.setString(6, "com.Test");
            stmt.executeUpdate();
        }
    }

    private static int countSymbols(Connection conn) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM symbols");
             ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    @Test
    void nestedTransactionIsRejectedAndOuterTransactionSurvives() throws Exception {
        db.initialize();

        int count = db.executeInTransaction(conn -> {
            assertThrows(IllegalStateException.class, () -> db.executeInTransaction(inner -> {
                insertSymbol(inner, "inner.java");
                return null;
            }));
            assertThrows(IllegalStateException.class, () -> db.executeInTransactionVoid(inner -> {
                insertSymbol(inner, "inner-void.java");
                return null;
            }));
            insertSymbol(conn, "outer.java");
            return countSymbols(conn);
        });

        assertEquals(1, count, "内层重入事务必须被拒绝，且不能影响外层事务");
        assertEquals(1, countSymbols(db.getConnection()), "外层事务提交后应仅包含外层写入");
    }

    @Test
    void concurrentRawReadsAndWriteTransactionsAreSerialized() throws Exception {
        db.initialize();
        int writerThreads = 4;
        int readerThreads = 4;
        int writesPerWriter = 8;
        int readsPerReader = 30;
        ExecutorService pool = Executors.newFixedThreadPool(writerThreads + readerThreads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> futures = new ArrayList<>();

        for (int w = 0; w < writerThreads; w++) {
            final int writerId = w;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < writesPerWriter; i++) {
                        final String path = "Writer" + writerId + "_" + i + ".java";
                        Integer count = db.executeInTransaction(conn -> {
                            insertSymbol(conn, path);
                            return countSymbols(conn);
                        });
                        assertTrue(count != null && count > 0, "事务内应能读到已插入数据");
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            }));
        }
        for (int r = 0; r < readerThreads; r++) {
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < readsPerReader; i++) {
                        // 直接使用共享连接入口（经互斥代理）：与写事务并发时不应报 BUSY 或嵌套事务错误
                        Connection conn = db.getConnection();
                        try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM symbols");
                             ResultSet rs = stmt.executeQuery()) {
                            assertTrue(rs.next());
                            assertTrue(rs.getInt(1) >= 0);
                        }
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            }));
        }

        start.countDown();
        try {
            pool.shutdown();
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "并发读写测试超时，可能存在语句未关闭导致锁泄漏");
            for (Future<?> future : futures) {
                future.get(); // 传播断言错误
            }
            assertTrue(errors.isEmpty(), "并发读写不应失败: " + errors);
            assertEquals(writerThreads * writesPerWriter, countSymbols(db.getConnection()));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 另开一条连接持有写锁，验证 manager 的写事务在 SQLITE_BUSY 后能退避重试并最终成功。
     * 将 manager 连接 busy_timeout 调小以使重试路径在测试中稳定触发，避免依赖 5 秒默认等待。
     */
    @Test
    void transientBusyLockIsRetriedUntilWriterReleases() throws Exception {
        db.initialize();
        Connection pragmaConn = db.getConnection();
        try (Statement stmt = pragmaConn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout=100");
        }
        DatabaseManager blockerDb = new DatabaseManager(tempDir.resolve("test.db"));
        blockerDb.initialize();
        Connection blocker = blockerDb.getConnection();
        Thread releaser = null;
        try {
            blocker.setAutoCommit(false);
            insertSymbol(blocker, "blocker.java");
            releaser = new Thread(() -> {
                try {
                    Thread.sleep(450);
                    blocker.commit();
                    blocker.setAutoCommit(true);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            releaser.start();

            db.executeInTransaction(conn -> {
                insertSymbol(conn, "after-release.java");
                return null;
            });
            releaser.join(10_000);
            assertFalse(releaser.isAlive(), "锁释放线程未结束");
        } finally {
            if (releaser != null) releaser.join(10_000);
            blocker.close();
            blockerDb.close();
        }
        assertEquals(2, countSymbols(db.getConnection()), "重试后两个写事务都应已提交");
    }

    @Test
    void exhaustedBusyLockRollsBackAndConnectionRemainsUsable() throws Exception {
        db.initialize();
        Connection pragmaConn = db.getConnection();
        try (Statement stmt = pragmaConn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout=50");
        }
        DatabaseManager blockerDb = new DatabaseManager(tempDir.resolve("test.db"));
        blockerDb.initialize();
        Connection blocker = blockerDb.getConnection();
        try {
            blocker.setAutoCommit(false);
            insertSymbol(blocker, "blocker.java");

            Exception thrown = assertThrows(Exception.class, () -> db.executeInTransaction(conn -> {
                insertSymbol(conn, "never-committed.java");
                return null;
            }));
            assertTrue(DatabaseManager.isBusyError(thrown), "忙锁耗尽应保留原始 SQLite 忙锁异常: " + thrown);
        } finally {
            blocker.commit();
            blocker.setAutoCommit(true);
            blocker.close();
            blockerDb.close();
        }
        // 重试耗尽后必须回滚干净、恢复连接状态，后续写事务可正常进行，且不留半写数据
        db.executeInTransaction(conn -> {
            insertSymbol(conn, "after-exhaustion.java");
            return null;
        });
        assertEquals(2, countSymbols(db.getConnection()));
    }

    @Test
    void isBusyErrorClassifiesSqliteBusyAndLockedOnly() {
        assertTrue(DatabaseManager.isBusyError(new SQLException("The database file is locked", "SQLITE_BUSY", 5)));
        assertTrue(DatabaseManager.isBusyError(new SQLException("[SQLITE_BUSY] database is locked", "HY000", 5)));
        assertTrue(DatabaseManager.isBusyError(new SQLException("SQLITE_LOCKED: database table is locked", "HY000", 6)));
        assertTrue(DatabaseManager.isBusyError(new RuntimeException("wrapper", new SQLException("locked", "SQLITE_BUSY", 5))));
        assertFalse(DatabaseManager.isBusyError(new SQLException("no such table: foo", "HY000", 1)));
        assertFalse(DatabaseManager.isBusyError(new SQLException("syntax error", "SQLITE_ERROR", 1)));
        assertFalse(DatabaseManager.isBusyError(new IllegalStateException("other failure")));
    }
}
