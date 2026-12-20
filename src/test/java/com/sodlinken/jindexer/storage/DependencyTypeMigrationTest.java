package com.sodlinken.jindexer.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * issue #10：旧库 dependencies.dep_type 的 CHECK 约束只有 POM/GRADLE/PACKAGE_JSON，
 * 初始化时必须幂等迁移为允许 IVY，并保留既有行。
 */
class DependencyTypeMigrationTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesLegacyDependencyTableToAcceptIvyAndKeepsData() throws Exception {
        Path db = tempDir.resolve("legacy.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = conn.createStatement()) {
            st.execute("""
                CREATE TABLE dependencies (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    file_path TEXT NOT NULL,
                    line INTEGER NOT NULL,
                    group_id TEXT,
                    artifact_id TEXT NOT NULL,
                    version TEXT,
                    scope TEXT,
                    dep_type TEXT NOT NULL CHECK(dep_type IN ('POM','GRADLE','PACKAGE_JSON')),
                    classifier TEXT
                )
                """);
            st.execute("CREATE INDEX idx_dependencies_artifact ON dependencies(artifact_id)");
            st.execute("INSERT INTO dependencies (file_path, line, group_id, artifact_id, version, scope, dep_type, classifier) "
                + "VALUES ('pom.xml', 12, 'org.springframework', 'spring-core', '6.1.0', 'compile', 'POM', NULL)");
            // 旧约束必须拒绝 IVY
            assertThrows(Exception.class, () -> st.execute(
                "INSERT INTO dependencies (file_path, line, group_id, artifact_id, version, scope, dep_type, classifier) "
                    + "VALUES ('ivy.xml', 5, 'org.slf4j', 'slf4j-api', '2.0.9', 'compile', 'IVY', NULL)"));
        }

        try (DatabaseManager manager = new DatabaseManager(db)) {
            manager.initialize();
            try (Statement st = manager.getConnection().createStatement()) {
                String sql;
                try (ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='dependencies'")) {
                    assertTrue(rs.next());
                    sql = rs.getString(1);
                }
                assertTrue(sql.contains("'IVY'"), "迁移后 CHECK 约束应包含 IVY: " + sql);

                st.execute("INSERT INTO dependencies (file_path, line, group_id, artifact_id, version, scope, dep_type, classifier) "
                    + "VALUES ('ivy.xml', 5, 'org.slf4j', 'slf4j-api', '2.0.9', 'compile', 'IVY', NULL)");
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(CASE WHEN dep_type='IVY' THEN 1 ELSE 0 END), "
                    + "SUM(CASE WHEN dep_type='POM' AND artifact_id='spring-core' THEN 1 ELSE 0 END) FROM dependencies")) {
                    assertTrue(rs.next());
                    assertEquals(2, rs.getInt(1), "旧数据应保留");
                    assertEquals(1, rs.getInt(2));
                    assertEquals(1, rs.getInt(3));
                }
                // 四个索引仍在
                int indexes = 0;
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND tbl_name='dependencies' "
                    + "AND name IN ('idx_dependencies_artifact','idx_dependencies_group','idx_dependencies_file','idx_dependencies_type')")) {
                    assertTrue(rs.next());
                    indexes = rs.getInt(1);
                }
                assertEquals(4, indexes);
            }
        }
    }

    @Test
    void freshDatabaseAlreadyAcceptsIvy() throws Exception {
        Path db = tempDir.resolve("fresh.db");
        try (DatabaseManager manager = new DatabaseManager(db)) {
            manager.initialize();
            try (Statement st = manager.getConnection().createStatement()) {
                st.execute("INSERT INTO dependencies (file_path, line, group_id, artifact_id, version, scope, dep_type, classifier) "
                    + "VALUES ('ivy.xml', 1, 'org.slf4j', 'slf4j-api', '2.0.9', 'compile', 'IVY', NULL)");
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM dependencies WHERE dep_type='IVY'")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
            }
        }
    }
}
