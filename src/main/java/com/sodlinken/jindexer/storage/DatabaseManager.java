package com.sodlinken.jindexer.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite 连接管理器
 */
public class DatabaseManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DatabaseManager.class);

    /** 写事务遇到 SQLite 忙锁时最多尝试的次数（含首次）。 */
    private static final int TX_MAX_ATTEMPTS = 3;
    /** 写事务重试的基础退避毫秒数，按尝试次数线性递增。 */
    private static final long TX_RETRY_BACKOFF_MS = 100L;

    private final String dbUrl;
    private final Path dbPath;
    private volatile Connection connection;
    /** 串行化单连接上的所有访问；可重入，供事务内嵌套创建/关闭语句使用。 */
    private final ReentrantLock accessLock = new ReentrantLock();
    /** 显式事务嵌套深度，仅在持有 accessLock 时读写。 */
    private int transactionDepth;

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
    public void initialize() throws SQLException {
        accessLock.lock();
        try {
            initializeLocked();
        } finally {
            accessLock.unlock();
        }
    }

    private void initializeLocked() throws SQLException {
        if (transactionDepth > 0) {
            throw new IllegalStateException("写事务执行中，禁止初始化数据库连接");
        }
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
    public void initializeReadOnly() throws SQLException {
        accessLock.lock();
        try {
            initializeReadOnlyLocked();
        } finally {
            accessLock.unlock();
        }
    }

    private void initializeReadOnlyLocked() throws SQLException {
        if (transactionDepth > 0) {
            throw new IllegalStateException("写事务执行中，禁止重新初始化数据库连接");
        }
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
     * 获取受互斥锁保护的连接代理（单连接模式）。
     *
     * <p>SQLite 的单连接同一时刻只能承载一个线程的事务：某线程调用
     * {@code setAutoCommit(false)} 后，另一线程即使在 autocommit 模式下复用同一连接，
     * 发出的写语句也会落入这个事务，并可能报
     * {@code cannot commit transaction - SQL statements in progress}，或在该行被
     * 提交/回滚时抛出 {@code cannot start a transaction within a transaction}。
     * 因此语句生命周期（创建到 close）由 {@link #accessLock} 保护，而不是仅在
     * {@code executeInTransaction} 上做方法级同步（那只同步了事务入口，锁不住
     * 并发的 autocommit 写入和读取）。</p>
     */
    public Connection getConnection() {
        accessLock.lock();
        try {
            return guardedConnection(rawConnection());
        } finally {
            accessLock.unlock();
        }
    }

    /** 获取当前原始连接并做可用性校验，调用方必须持有 accessLock（或处于仅由本类使用的初始化路径）。 */
    private Connection rawConnection() {
        Connection conn = connection;
        if (conn == null) {
            throw new IllegalStateException("数据库未初始化，请先调用 initialize()");
        }
        try {
            if (conn.isClosed()) {
                throw new IllegalStateException("数据库连接已关闭，请重新调用 initialize()");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("检查数据库连接状态失败", e);
        }
        return conn;
    }

    /**
     * 在事务中执行操作。事务全程独占连接互斥锁；同一线程内嵌套调用会被拒绝，
     * 不会把内层提交误当成外层提交。遇到 SQLite 忙锁时回滚并按退避重试。
     */
    public <T> T executeInTransaction(TransactionAction<T> action) throws Exception {
        Objects.requireNonNull(action, "action");
        accessLock.lock();
        try {
            if (transactionDepth > 0) {
                throw new IllegalStateException("不允许嵌套或重入事务：当前线程已有未结束的写事务");
            }
            transactionDepth++;
            try {
                Exception lastBusy = null;
                for (int attempt = 1; attempt <= TX_MAX_ATTEMPTS; attempt++) {
                    Connection conn = rawConnection();
                    if (!conn.getAutoCommit()) {
                        throw new IllegalStateException("数据库连接处于未结束的事务中（autoCommit=false），拒绝开启新事务");
                    }
                    boolean transactionStarted = false;
                    boolean committed = false;
                    try {
                        conn.setAutoCommit(false);
                        transactionStarted = true;
                        Connection guarded = guardedConnection(conn);
                        T result = action.execute(guarded);
                        conn.commit();
                        transactionStarted = false;
                        committed = true;
                        try {
                            conn.setAutoCommit(true);
                        } catch (SQLException restoreEx) {
                            throw new SQLException("事务已提交，但恢复 autoCommit 失败", restoreEx);
                        }
                        return result;
                    } catch (Exception e) {
                        boolean cleanupOk = true;
                        if (transactionStarted) {
                            try {
                                conn.rollback();
                            } catch (SQLException rollbackEx) {
                                cleanupOk = false;
                                log.error("事务回滚失败", rollbackEx);
                                e.addSuppressed(rollbackEx);
                            }
                            try {
                                conn.setAutoCommit(true);
                            } catch (SQLException restoreEx) {
                                cleanupOk = false;
                                log.error("恢复 autoCommit 失败", restoreEx);
                                e.addSuppressed(restoreEx);
                            }
                        }
                        // 已提交的事务绝不能因后续恢复 autoCommit 失败而重跑，否则会重复执行写动作。
                        if (cleanupOk && !committed && isBusyError(e) && attempt < TX_MAX_ATTEMPTS) {
                            lastBusy = e;
                            long delayMs = TX_RETRY_BACKOFF_MS * attempt;
                            log.warn("写事务遇到 SQLite 忙锁，回滚后等待 {} ms 重试（第 {}/{} 次）: {}",
                                    delayMs, attempt, TX_MAX_ATTEMPTS, e.getMessage());
                            try {
                                Thread.sleep(delayMs);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                e.addSuppressed(interrupted);
                                throw e;
                            }
                            continue;
                        }
                        throw e;
                    }
                }
                throw lastBusy != null ? lastBusy : new SQLException("写事务重试耗尽");
            } finally {
                transactionDepth--;
            }
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 判断异常链中是否包含 SQLite 忙锁（BUSY / LOCKED，含扩展错误码与 nextException）。
     * 仅用于决定是否重试；非忙锁错误（含事务重入引发的 SQLITE_ERROR）不会被当作忙锁吞掉。
     */
    public static boolean isBusyError(Throwable error) {
        if (error == null) {
            return false;
        }
        Set<Throwable> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>();
        pending.push(error);
        while (!pending.isEmpty()) {
            Throwable current = pending.pop();
            if (current == null || !seen.add(current)) {
                continue;
            }
            if (current instanceof SQLException sqlEx) {
                int primaryCode = sqlEx.getErrorCode() & 0xFF;
                if (primaryCode == 5 || primaryCode == 6) {
                    return true;
                }
                String state = sqlEx.getSQLState();
                if (state != null) {
                    String upperState = state.toUpperCase(Locale.ROOT);
                    if (upperState.contains("SQLITE_BUSY") || upperState.contains("SQLITE_LOCKED")) {
                        return true;
                    }
                }
                if (sqlEx.getNextException() != null) {
                    pending.push(sqlEx.getNextException());
                }
            }
            String message = current.getMessage();
            if (message != null) {
                String upper = message.toUpperCase(Locale.ROOT);
                if (upper.contains("SQLITE_BUSY") || upper.contains("SQLITE_LOCKED")
                        || upper.contains("DATABASE IS LOCKED") || upper.contains("DATABASE TABLE IS LOCKED")
                        || upper.contains("DATABASE SCHEMA IS LOCKED")) {
                    return true;
                }
            }
            if (current.getCause() != null && current.getCause() != current) {
                pending.push(current.getCause());
            }
        }
        return false;
    }

    private Connection guardedConnection(Connection raw) {
        return (Connection) Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new GuardedConnectionHandler(raw));
    }

    /**
     * 连接代理：非语句方法持锁委托；创建 Statement 时加锁，并把锁的所有权移交给
     * 返回的语句代理，由语句 close() 释放。
     */
    private final class GuardedConnectionHandler implements InvocationHandler {
        private final Connection delegate;

        private GuardedConnectionHandler(Connection delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "GuardedConnection[" + delegate + "]";
                    default -> invokeDelegate(delegate, method, args);
                };
            }
            String name = method.getName();
            if ("createStatement".equals(name) || "prepareStatement".equals(name) || "prepareCall".equals(name)) {
                accessLock.lock();
                try {
                    Object statement = invokeDelegate(delegate, method, args);
                    if (!(statement instanceof Statement stmt)) {
                        throw new IllegalStateException("JDBC 驱动未返回 Statement: " + name);
                    }
                    return guardedStatement(stmt);
                } catch (Throwable t) {
                    accessLock.unlock();
                    throw t;
                }
            }
            accessLock.lock();
            try {
                return invokeDelegate(delegate, method, args);
            } finally {
                accessLock.unlock();
            }
        }
    }

    private Object guardedStatement(Statement raw) {
        Class<?> iface;
        if (raw instanceof CallableStatement) {
            iface = CallableStatement.class;
        } else if (raw instanceof PreparedStatement) {
            iface = PreparedStatement.class;
        } else {
            iface = Statement.class;
        }
        return Proxy.newProxyInstance(
                DatabaseManager.class.getClassLoader(),
                new Class<?>[]{iface},
                new GuardedStatementHandler(raw));
    }

    /**
     * 语句代理：创建该语句时已持有 accessLock，在 close() 时释放一次并仅释放一次。
     * 未关闭的语句会持续持锁，这是有意为之：绝不能允许两个线程同时在一个 SQLite
     * 连接上留下未结束的语句/事务。调用方必须使用 try-with-resources。
     */
    private final class GuardedStatementHandler implements InvocationHandler {
        private final Statement delegate;
        private final Thread owner = Thread.currentThread();
        private final AtomicBoolean released = new AtomicBoolean(false);

        private GuardedStatementHandler(Statement delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "GuardedStatement[" + delegate + "]";
                    default -> invokeDelegate(delegate, method, args);
                };
            }
            if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                if (!released.compareAndSet(false, true)) {
                    return null;
                }
                try {
                    return invokeDelegate(delegate, method, args);
                } finally {
                    if (owner == Thread.currentThread()) {
                        accessLock.unlock();
                    } else {
                        log.error("JDBC 语句在创建线程之外的线程关闭，拒绝跨线程释放数据库访问锁");
                    }
                }
            }
            return invokeDelegate(delegate, method, args);
        }
    }

    private static Object invokeDelegate(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("无法调用 JDBC 连接/语句方法: " + method, e);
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
    public WalCheckpointResult checkpointWalTruncate() throws SQLException {
        accessLock.lock();
        try {
            Connection conn = rawConnection();
            try (Statement stmt = conn.createStatement();
                 java.sql.ResultSet rs = stmt.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if (rs.next()) {
                    return new WalCheckpointResult(rs.getInt(1) != 0, rs.getInt(2), rs.getInt(3));
                }
            }
            return new WalCheckpointResult(false, 0, 0);
        } finally {
            accessLock.unlock();
        }
    }

    /**
     * 观测当前存储占用：db/wal/shm 文件字节数 + 页大小、页数、freelist 页数。
     * 文件不存在时对应字节计为 0；PRAGMA 失败时页信息保守返回 0（不影响字节数）。
     */
    public StorageMetrics storageMetrics() {
        accessLock.lock();
        try {
            long dbBytes = fileSize(dbPath);
            long walBytes = fileSize(Path.of(dbPath + "-wal"));
            long shmBytes = fileSize(Path.of(dbPath + "-shm"));
            int pageSize = 0;
            int pageCount = 0;
            int freelistPages = 0;
            try {
                Connection conn = rawConnection();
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
        } finally {
            accessLock.unlock();
        }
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
        accessLock.lock();
        try {
            if (connection != null) {
                try {
                    connection.close();
                    log.info("数据库连接已关闭");
                } catch (SQLException e) {
                    log.error("关闭数据库连接失败", e);
                }
                connection = null;
            }
        } finally {
            accessLock.unlock();
        }
    }
}
