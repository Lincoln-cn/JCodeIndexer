package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 2.6.3 P2：AST 用法证据不完整时，detect_dead_code 不能给出 high/medium 候选，
 * 原本的候选项必须降级为 uncertain（usage_index_incomplete, confidence=low）。
 */
class DeadCodeCompletenessTest {

    @TempDir
    Path projectDir;

    private Config config;
    private DatabaseManager db;
    private StorageService storage;
    private Indexer indexer;
    private DeadCodeDetector detector;

    @BeforeEach
    void setUp() throws Exception {
        config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        Path src = projectDir.resolve("src/main/java/com/example/App.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
            package com.example;
            public class App {
                public void lonelyHelper() {}
                public void usedHelper() {}
                public void caller() { usedHelper(); }
            }
            """, StandardCharsets.UTF_8);

        db = new DatabaseManager(config.getDbPath());
        db.initialize();
        storage = new StorageService(db);
        indexer = new Indexer(config, storage, db);
        indexer.index();
        detector = new DeadCodeDetector(storage, projectDir);
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
    }

    @Test
    void completeIndexKeepsConfidentCandidates() throws Exception {
        DeadCodeDetector.Report report = detector.analyze(false, false);

        assertTrue(report.usageEvidenceComplete(), report.usageStatus());
        assertEquals("complete", report.usageStatus());
        assertEquals(Indexer.AST_USAGE_VERSION, report.astUsageVersion());
        assertEquals(0, report.astUsagePendingFiles());
        assertTrue(report.candidates().stream().anyMatch(c -> "lonelyHelper".equals(c.name())), report.toString());
        assertTrue(report.uncertain().stream().noneMatch(u -> "usage_index_incomplete".equals(u.reason())),
            report.uncertain().toString());
    }

    @Test
    void missingAstUsageVersionDegradesCandidatesToUncertain() throws Exception {
        storage.deleteIndexMetadata(Indexer.META_AST_USAGE_VERSION);

        DeadCodeDetector.Report report = detector.analyze(false, false);

        assertFalse(report.usageEvidenceComplete());
        assertEquals("ast_usage_missing", report.usageStatus());
        assertNull(report.astUsageVersion());
        assertTrue(report.candidates().isEmpty(),
            "AST 用法证据未回填时不得输出 dead_code 候选: " + report.candidates());
        DeadCodeDetector.DeadCodeInfo degraded = report.uncertain().stream()
            .filter(u -> "lonelyHelper".equals(u.name())).findFirst().orElse(null);
        assertNotNull(degraded, "原本的候选应进入 uncertain: " + report.uncertain());
        assertEquals("usage_index_incomplete", degraded.reason());
        assertEquals("low", degraded.confidence());
        assertEquals("uncertain", degraded.category());
        assertTrue(report.uncertainByReason().getOrDefault("usage_index_incomplete", 0) >= 1);
        assertTrue(report.coverage().contains("usage_status=ast_usage_missing"), report.coverage());
        assertTrue(report.coverage().contains("usage_index_incomplete"), report.coverage());
    }

    @Test
    void versionMismatchDegradesCandidates() throws Exception {
        storage.upsertIndexMetadata(Indexer.META_AST_USAGE_VERSION, "0");

        DeadCodeDetector.Report report = detector.analyze(false, false);

        assertFalse(report.usageEvidenceComplete());
        assertEquals("ast_usage_version_mismatch", report.usageStatus());
        assertEquals("0", report.astUsageVersion());
        assertTrue(report.candidates().isEmpty(), report.candidates().toString());
        assertTrue(report.uncertainByReason().getOrDefault("usage_index_incomplete", 0) >= 1);
    }

    @Test
    void pendingFailedFilesDegradeCandidatesUntilCleared() throws Exception {
        storage.upsertIndexMetadata(Indexer.META_AST_USAGE_FAILED_FILES, "src/main/java/com/example/App.java");

        DeadCodeDetector.Report report = detector.analyze(false, false);

        assertFalse(report.usageEvidenceComplete());
        assertEquals("ast_usage_pending_files", report.usageStatus());
        assertEquals(1, report.astUsagePendingFiles());
        assertTrue(report.candidates().isEmpty(), report.candidates().toString());
        assertTrue(report.uncertainByReason().getOrDefault("usage_index_incomplete", 0) >= 1);
        assertTrue(report.coverage().contains("待重试 Java 文件 1 个"), report.coverage());

        storage.deleteIndexMetadata(Indexer.META_AST_USAGE_FAILED_FILES);
        DeadCodeDetector.Report recovered = detector.analyze(false, false);
        assertTrue(recovered.usageEvidenceComplete());
        assertEquals("complete", recovered.usageStatus());
        assertTrue(recovered.candidates().stream().anyMatch(c -> "lonelyHelper".equals(c.name())));
    }

    @Test
    void backgroundIndexingDegradesCandidates() throws Exception {
        DeadCodeDetector.Report report = detector.analyze(false, true);

        assertFalse(report.usageEvidenceComplete());
        assertEquals("indexing", report.usageStatus());
        assertTrue(report.candidates().isEmpty(), report.candidates().toString());
        assertTrue(report.uncertainByReason().getOrDefault("usage_index_incomplete", 0) >= 1);
    }

    @Test
    void recordedVersionWithoutAnyUsagesIsStillComplete() throws Exception {
        try (Statement st = db.getConnection().createStatement()) {
            st.executeUpdate("DELETE FROM symbol_usages");
        }

        DeadCodeDetector.Report report = detector.analyze(false, false);

        // 健康的项目可能本来就没有任何用法记录（方法都未被调用），不能仅凭空表就判定回填缺失
        assertTrue(report.usageEvidenceComplete(), report.usageStatus());
        assertEquals("complete", report.usageStatus());
        assertTrue(report.candidates().stream().anyMatch(c -> "lonelyHelper".equals(c.name())), report.toString());
    }

    @Test
    void configEntryNullValueInIndexDoesNotBreakAstBackfill() throws Exception {
        // 回归对照：报告 P0 的 NULL ConfigEntry 值不应影响 ast_usage_version 写入；
        // 这里直接验证索引后元数据存在，避免"因异常导致版本永不落账"的旧行为复现。
        String version = storage.getIndexMetadata(Indexer.META_AST_USAGE_VERSION).orElse(null);
        assertEquals(Indexer.AST_USAGE_VERSION, version);
        try (PreparedStatement ps = db.getConnection().prepareStatement(
                "SELECT COUNT(*) FROM symbol_usages")) {
            try (var rs = ps.executeQuery()) {
                assertTrue(rs.next() && rs.getInt(1) > 0, "健康项目的 symbol_usages 应已写入");
            }
        }
    }
}
