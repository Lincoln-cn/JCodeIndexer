package com.sodlinken.jindexer.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * SQLite 连接管理器
 */
public class DatabaseManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DatabaseManager.class);

    private final String dbUrl;
    private final Path dbPath;
    private volatile Connection connection;

    public DatabaseManager(Path dbPath) {
        Path absolute = dbPath.toAbsolutePath();
        this.dbPath = absolute;
        this.dbUrl = "jdbc:sqlite:" + absolute;
        try {
            Files.createDirectories(absolute.getParent());
        } catch (Exception e) {
            throw new RuntimeException("无法创建数据目录: " + absolute.getParent(), e);
        }
    }

    /** 主数据库文件的绝对路径。 */
    public Path getDbPath() {
        return dbPath;
    }

    /**
     * 初始化数据库：建立连接 + 执行 DDL + 完整性检查
     */
    public synchronized void initialize() throws SQLException {
        if (connection != null) {
            try {
                if (!connection.isClosed()) return;
            } catch (SQLException e) {
                log.warn("检查连接状态失败，重新初始化", e);
            }
        }

        log.info("初始化数据库: {}", dbUrl);
        try {
            connection = DriverManager.getConnection(dbUrl);
        } catch (SQLException e) {
            // 数据库可能损坏，尝试删除重建
            log.warn("数据库连接失败，尝试删除重建: {}", e.getMessage());
            try {
                if (connection != null) connection.close();
            } catch (SQLException ignored) {}
            connection = null;

            // 删除损坏的数据库文件
            try {
                String dbPathStr = dbUrl.substring("jdbc:sqlite:".length());
                Files.deleteIfExists(Path.of(dbPathStr));
                Files.deleteIfExists(Path.of(dbPathStr + "-wal"));
                Files.deleteIfExists(Path.of(dbPathStr + "-shm"));
                log.info("已删除损坏的数据库文件");
            } catch (Exception ignored) {}

            // 重新连接
            connection = DriverManager.getConnection(dbUrl);
        }

        // PRAGMA 必须在事务外执行
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("PRAGMA foreign_keys=ON");
            stmt.execute("PRAGMA busy_timeout=5000");
            stmt.execute("PRAGMA synchronous=NORMAL");
            stmt.execute("PRAGMA cache_size=-64000");
            stmt.execute("PRAGMA mmap_size=268435456");
            // 增量写入（文件监听/增量索引）期间按页数自动 checkpoint，避免 WAL 无限增长
            stmt.execute("PRAGMA wal_autocheckpoint=1000");
        }

        // 完整性检查
        try (Statement stmt = connection.createStatement()) {
            var rs = stmt.executeQuery("PRAGMA integrity_check");
            if (rs.next()) {
                String result = rs.getString(1);
                if (!"ok".equals(result)) {
                    log.warn("数据库完整性检查异常: {}", result);
                }
            }
        }

        // DDL 在事务内执行
        connection.setAutoCommit(false);
        try (Statement stmt = connection.createStatement()) {
            for (String ddl : Schema.allDDL()) {
                if (!ddl.startsWith("PRAGMA")) {
                    stmt.execute(ddl);
                }
            }
            connection.commit();
        } catch (Exception e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackEx) {
                e.addSuppressed(rollbackEx);
            }
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }

        // 执行数据库迁移（v1.0.1: 添加继承关系字段）
        runMigrations();

        log.info("数据库初始化完成");
    }

    /**
     * 只读初始化：仅打开已存在的数据库连接并设置 query_only，不建表、不执行迁移、不写任何数据。
     * 供 audit CLI 等只读消费者使用，避免审计动作触发长时间索引，也不会在连接失败时删除数据库。
     *
     * @throws SQLException 数据库文件不存在、损坏或无法打开
     */
    public synchronized void initializeReadOnly() throws SQLException {
        if (connection != null) {
            try {
                if (!connection.isClosed()) return;
            } catch (SQLException ignored) {
                // 连接已失效，重新打开只读连接
            }
        }
        if (!Files.isRegularFile(dbPath)) {
            throw new SQLException("索引数据库不存在: " + dbPath);
        }
        connection = DriverManager.getConnection(dbUrl);
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA busy_timeout=5000");
            stmt.execute("PRAGMA query_only=ON");
        }
    }

    /**
     * 执行数据库迁移
     * ALTER TABLE 语句会自动忽略已存在的字段
     */
    private void runMigrations() {
        try (Statement stmt = connection.createStatement()) {
            // v1.0.1: 添加继承关系字段
            for (String sql : Schema.migrationV1_0_1()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 字段已存在，忽略（SQLite 报 "duplicate column name"，MySQL 报 "Duplicate column"）
                    if (!isColumnAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.1.1: 添加 Kotlin 特有字段
            for (String sql : Schema.migrationV1_1_1()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 字段已存在，忽略
                    if (!isColumnAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.2.1: 添加注解表
            for (String sql : Schema.migrationV1_2_1()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 表/索引已存在，忽略
                    if (!isTableOrIndexAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.3.1: 添加 Scala 特有字段
            for (String sql : Schema.migrationV1_3_1()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 字段已存在，忽略
                    if (!isColumnAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.6.0: 添加 API 路由、Bean 依赖、测试映射表
            for (String sql : Schema.migrationV1_6_0()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 表/索引已存在，忽略
                    if (!isTableOrIndexAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.7.0: 添加索引元数据、代码度量表
            for (String sql : Schema.migrationV1_7_0()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 表/索引已存在，忽略
                    if (!e.getMessage().contains("already exists")) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.8.0: 添加 bean_sources 表、code_metrics 复杂度字段
            for (String sql : Schema.migrationV1_8_0()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 表/列已存在，忽略
                    if (!isColumnAlreadyExists(e) && !e.getMessage().contains("already exists")) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v1.9.0（索引格式 4）: 添加 symbol_usages 表
            for (String sql : Schema.migrationV1_9_0()) {
                try {
                    stmt.execute(sql);
                    log.debug("迁移执行成功: {}", sql);
                } catch (SQLException e) {
                    // 表/索引已存在，忽略
                    if (!isTableOrIndexAlreadyExists(e)) {
                        log.warn("迁移执行失败: {}", sql, e);
                    }
                }
            }
            // v2.9.0: dependencies.dep_type 增加 IVY（Ant/Ivy 依赖）。SQLite 不支持修改 CHECK 约束，需重建表。
            migrateDependencyTypes(stmt);
        } catch (SQLException e) {
            log.warn("迁移过程出错", e);
        }
    }

    /**
     * 将旧版 dependencies 表的 dep_type CHECK 约束扩展为包含 IVY。
     * 通过探测 sqlite_master 中的建表语句幂等执行；新库直接建表已包含 IVY，不受影响。
     */
    private void migrateDependencyTypes(Statement stmt) throws SQLException {
        String createSql = null;
        try (ResultSet rs = stmt.executeQuery(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='dependencies'")) {
            if (rs.next()) {
                createSql = rs.getString(1);
            }
        }
        if (createSql == null || createSql.contains("'IVY'")) {
            return;
        }
        log.info("迁移 dependencies.dep_type 约束以支持 IVY 依赖类型");
        stmt.execute("""
            CREATE TABLE dependencies__ivy_migration (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                file_path TEXT NOT NULL,
                line INTEGER NOT NULL,
                group_id TEXT,
                artifact_id TEXT NOT NULL,
                version TEXT,
                scope TEXT,
                dep_type TEXT NOT NULL CHECK(dep_type IN ('POM','GRADLE','PACKAGE_JSON','IVY')),
                classifier TEXT
            )
            """);
        stmt.execute("""
            INSERT INTO dependencies__ivy_migration
                (id, file_path, line, group_id, artifact_id, version, scope, dep_type, classifier)
            SELECT id, file_path, line, group_id, artifact_id, version, scope, dep_type, classifier
            FROM dependencies
            """);
        stmt.execute("DROP TABLE dependencies");
        stmt.execute("ALTER TABLE dependencies__ivy_migration RENAME TO dependencies");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dependencies_artifact ON dependencies(artifact_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dependencies_group ON dependencies(group_id)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dependencies_file ON dependencies(file_path)");
        stmt.execute("CREATE INDEX IF NOT EXISTS idx_dependencies_type ON dependencies(dep_type)");
    }

    /**
     * 判断异常是否表示列已存在
     */
    private static boolean isColumnAlreadyExists(SQLException e) {
        String msg = e.getMessage();
        return msg != null && (
            msg.contains("duplicate column name") ||  // SQLite
            msg.contains("Duplicate column") ||       // MySQL
            msg.contains("already exists")            // 通用
        );
    }

    /**
     * 判断异常是否表示表或索引已存在
     */
    private static boolean isTableOrIndexAlreadyExists(SQLException e) {
        String msg = e.getMessage();
        return msg != null && (
            msg.contains("already exists") ||         // 通用
            msg.contains("duplicate column name") ||  // SQLite (列已存在)
            msg.contains("Duplicate column")          // MySQL
        );
    }

    /**
     * 获取当前连接（单连接模式）
     */
    public Connection getConnection() {
        if (connection == null) {
            throw new IllegalStateException("数据库未初始化，请先调用 initialize()");
        }
        try {
            if (connection.isClosed()) {
                throw new IllegalStateException("数据库连接已关闭，请重新调用 initialize()");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("检查数据库连接状态失败", e);
        }
        return connection;
    }

    /**
     * 在事务中执行操作（synchronized，SQLite 单连接不支持并发写）
     */
    public synchronized <T> T executeInTransaction(TransactionAction<T> action) throws Exception {
        Connection conn = getConnection();
        boolean origAutoCommit = conn.getAutoCommit();
        try {
            conn.setAutoCommit(false);
            T result = action.execute(conn);
            conn.commit();
            return result;
        } catch (Exception e) {
            try {
                conn.rollback();
            } catch (SQLException rollbackEx) {
                log.error("事务回滚失败", rollbackEx);
                e.addSuppressed(rollbackEx);
            }
            throw e;
        } finally {
            try {
                conn.setAutoCommit(origAutoCommit);
            } catch (SQLException e) {
                log.error("恢复 autoCommit 失败", e);
            }
        }
    }

    /**
     * 执行无返回值的事务操作
     */
    public void executeInTransactionVoid(TransactionAction<Void> action) throws Exception {
        executeInTransaction(action);
    }

    @FunctionalInterface
    public interface TransactionAction<T> {
        T execute(Connection conn) throws Exception;
    }

    /** PRAGMA wal_checkpoint(TRUNCATE) 的结果行：busy=1 表示有其他连接占用，未能完全截断。 */
    public record WalCheckpointResult(boolean busy, int logFrames, int checkpointedFrames) {}

    /**
     * 尝试把 WAL 合并回主库并截断 -wal 文件。SQLite 在存在其他连接时不会抛错而是返回 busy=1，
     * 由调用方决定是否记录日志；本方法本身不修改事务状态。
     */
    public synchronized WalCheckpointResult checkpointWalTruncate() throws SQLException {
        Connection conn = getConnection();
        try (Statement stmt = conn.createStatement();
             java.sql.ResultSet rs = stmt.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (rs.next()) {
                return new WalCheckpointResult(rs.getInt(1) != 0, rs.getInt(2), rs.getInt(3));
            }
        }
        return new WalCheckpointResult(false, 0, 0);
    }

    /**
     * 观测当前存储占用：db/wal/shm 文件字节数 + 页大小、页数、freelist 页数。
     * 文件不存在时对应字节计为 0；PRAGMA 失败时页信息保守返回 0（不影响字节数）。
     */
    public synchronized StorageMetrics storageMetrics() {
        long dbBytes = fileSize(dbPath);
        long walBytes = fileSize(Path.of(dbPath + "-wal"));
        long shmBytes = fileSize(Path.of(dbPath + "-shm"));
        int pageSize = 0;
        int pageCount = 0;
        int freelistPages = 0;
        try {
            Connection conn = getConnection();
            try (Statement stmt = conn.createStatement()) {
                try (java.sql.ResultSet rs = stmt.executeQuery("PRAGMA page_size")) {
                    if (rs.next()) pageSize = rs.getInt(1);
                }
                try (java.sql.ResultSet rs = stmt.executeQuery("PRAGMA page_count")) {
                    if (rs.next()) pageCount = rs.getInt(1);
                }
                try (java.sql.ResultSet rs = stmt.executeQuery("PRAGMA freelist_count")) {
                    if (rs.next()) freelistPages = rs.getInt(1);
                }
            }
        } catch (Exception e) {
            log.debug("读取 SQLite 存储指标失败（仅返回文件体积）: {}", e.getMessage());
        }
        return new StorageMetrics(dbBytes, walBytes, shmBytes, pageSize, pageCount, freelistPages);
    }

    private static long fileSize(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.size(path) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    @Override
    public void close() {
        if (connection != null) {
            try {
                connection.close();
                log.info("数据库连接已关闭");
            } catch (SQLException e) {
                log.error("关闭数据库连接失败", e);
            }
            connection = null;
        }
    }
}
