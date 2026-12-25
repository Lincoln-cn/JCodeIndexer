package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 索引健康度评估：空索引 / 旧版本索引（缺少 index_format_version）/ 新格式索引新鲜度。
 */
class IndexHealthAssessorTest {

    @TempDir
    Path projectDir;

    private Config config;
    private DatabaseManager db;
    private StorageService storage;
    private Indexer indexer;
    private IndexHealthAssessor assessor;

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
        assessor = new IndexHealthAssessor(config, storage, 0);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void emptyIndexIsEmptyAndCarriesNoFormatVersion() throws Exception {
        Map<String, Object> health = assessor.assess(false);

        assertEquals("empty", health.get("state"), health.toString());
        assertEquals("none", health.get("detection"), health.toString());
        assertNull(health.get("index_format_version"), health.toString());
        assertTrue(String.valueOf(health.get("message")).contains("reindex"), health.toString());
        assertTrue(assessor.needsNotice(health));
    }

    @Test
    void fullIndexRecordsFormatVersionAndIsFresh() throws Exception {
        writeApp();
        indexer.index();

        assertEquals(Indexer.INDEX_FORMAT_VERSION, storage.getIndexMetadata(Indexer.META_FORMAT_VERSION).orElse(null));
        Map<String, Object> health = assessor.assess(false);

        assertEquals("fresh", health.get("state"), health.toString());
        assertEquals(Indexer.INDEX_FORMAT_VERSION, health.get("index_format_version"), health.toString());
        assertNotEquals("legacy", health.get("detection"), health.toString());
        assertNotNull(health.get("last_indexed_at_ms"), health.toString());
        assertFalse(assessor.needsNotice(health));
    }

    @Test
    void freshIndexAssessedAsIndexingIsDowngradedWithoutPollutingCache() throws Exception {
        writeApp();
        indexer.index();

        Map<String, Object> fresh = assessor.assess(false);
        assertEquals("fresh", fresh.get("state"), fresh.toString());
        assertFalse(assessor.needsNotice(fresh));

        // 即使底层元数据快照已被缓存为 fresh，索引进行中也不得向调用方报告 fresh
        Map<String, Object> indexing = assessor.assess(true);
        assertEquals(Boolean.TRUE, indexing.get("indexing"), indexing.toString());
        assertEquals("stale", indexing.get("state"), indexing.toString());
        assertEquals("indexing", indexing.get("detection"), indexing.toString());
        assertTrue(assessor.needsNotice(indexing));
        assertEquals("fresh", fresh.get("state"), "assess(true) 不得修改外部持有的快照或缓存中的底层快照");

        // 只降级本次返回的副本：索引结束（indexing=false）时缓存中的真实新鲜度仍可直接复用，无需等待 TTL
        Map<String, Object> afterIndexing = assessor.assess(false);
        assertEquals("fresh", afterIndexing.get("state"), afterIndexing.toString());
        assertEquals(Boolean.FALSE, afterIndexing.get("indexing"), afterIndexing.toString());
        assertFalse(assessor.needsNotice(afterIndexing));
    }

    @Test
    void legacyIndexWithoutFormatVersionIsStale() throws Exception {
        writeApp();
        indexer.index();
        deleteMetadata(Indexer.META_FORMAT_VERSION);

        Map<String, Object> health = assessor.assess(false);

        assertEquals("stale", health.get("state"), "旧版本建立的索引不能显示为就绪: " + health);
        assertEquals("legacy", health.get("detection"), health.toString());
        assertNull(health.get("index_format_version"), health.toString());
        assertNull(health.get("changed_files"), health.toString());
        String message = String.valueOf(health.get("message"));
        assertTrue(message.contains("旧版本") && message.contains("reindex"), message);
        assertTrue(assessor.needsNotice(health));
    }

    @Test
    void legacyIndexWithOlderFormatVersionIsStale() throws Exception {
        writeApp();
        indexer.index();
        storage.upsertIndexMetadata(Indexer.META_FORMAT_VERSION, "1");

        Map<String, Object> health = assessor.assess(false);

        assertEquals("stale", health.get("state"), health.toString());
        assertEquals("legacy", health.get("detection"), health.toString());
        assertEquals("1", health.get("index_format_version"), health.toString());
        assertTrue(String.valueOf(health.get("message")).contains("旧版本"), health.toString());
    }

    @Test
    void legacyIndexWithUnknownFormatStringIsStale() throws Exception {
        writeApp();
        indexer.index();
        storage.upsertIndexMetadata(Indexer.META_FORMAT_VERSION, "not-a-number");

        Map<String, Object> health = assessor.assess(false);

        assertEquals("stale", health.get("state"), health.toString());
        assertEquals("legacy", health.get("detection"), health.toString());
    }

    @Test
    void fullReindexAfterLegacyRestoresFreshState() throws Exception {
        writeApp();
        indexer.index();
        deleteMetadata(Indexer.META_FORMAT_VERSION);

        assertEquals("legacy", assessor.assess(false).get("detection"));

        indexer.index();
        Map<String, Object> health = assessor.assess(false);

        assertEquals("fresh", health.get("state"), health.toString());
        assertEquals(Indexer.INDEX_FORMAT_VERSION, health.get("index_format_version"), health.toString());
        assertFalse(assessor.needsNotice(health));
    }

    @Test
    void incrementalReindexKeepsFormatVersionAndFallsBackToMtime() throws Exception {
        Path app = writeApp();
        indexer.index();
        Files.writeString(app, Files.readString(app, StandardCharsets.UTF_8) + "\n// touched\n", StandardCharsets.UTF_8);

        indexer.incrementalReindex(List.of(app));

        assertEquals(Indexer.INDEX_FORMAT_VERSION, storage.getIndexMetadata(Indexer.META_FORMAT_VERSION).orElse(null));
        assertEquals("", storage.getIndexMetadata("last_indexed_commit").orElse(null));
        Map<String, Object> health = assessor.assess(false);

        assertEquals("mtime", health.get("detection"), "增量更新后按 mtime 判断，不能被误判为旧版本索引: " + health);
        assertNotEquals("legacy", health.get("detection"), health.toString());
        assertNotEquals("empty", health.get("state"), health.toString());
        assertEquals(Indexer.INDEX_FORMAT_VERSION, health.get("index_format_version"), health.toString());
    }

    @Test
    void scopeFingerprintIsRecordedAndConfigChangeMakesIndexStaleUntilFullReindex() throws Exception {
        writeApp();
        Path configFile = projectDir.resolve(".jindexer/config.yaml");
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, "include_patterns:\n  - \"**/*.java\"\n", StandardCharsets.UTF_8);

        indexer.index();

        String storedFingerprint = storage.getIndexMetadata(Indexer.META_SCOPE_FINGERPRINT).orElse(null);
        assertNotNull(storedFingerprint, "全量索引必须记录扫描范围指纹");
        assertTrue(storedFingerprint.startsWith("scope-v1:"), storedFingerprint);
        Map<String, Object> fresh = assessor.assess(false);
        assertEquals("fresh", fresh.get("state"), fresh.toString());
        assertEquals(storedFingerprint, fresh.get("scope_fingerprint"), fresh.toString());
        assertEquals(storedFingerprint, fresh.get("current_scope_fingerprint"), fresh.toString());

        // 长驻进程不重启：只改磁盘上的扫描范围配置
        Files.writeString(configFile,
            "include_patterns:\n  - \"**/*.java\"\n  - \"**/*.py\"\n", StandardCharsets.UTF_8);

        Map<String, Object> stale = assessor.assess(false);
        assertEquals("stale", stale.get("state"), stale.toString());
        assertEquals("scope_changed", stale.get("detection"), stale.toString());
        assertNull(stale.get("changed_files"), stale.toString());
        assertEquals(storedFingerprint, stale.get("scope_fingerprint"), stale.toString());
        assertNotEquals(storedFingerprint, stale.get("current_scope_fingerprint"), stale.toString());
        assertTrue(String.valueOf(stale.get("message")).contains("全量重建"), stale.toString());
        assertTrue(assessor.needsNotice(stale));

        // 全量重建前 Indexer 会重新读取配置，完成后指纹一致且恢复 fresh
        indexer.index();
        Map<String, Object> reindexed = assessor.assess(false);
        assertEquals("fresh", reindexed.get("state"), reindexed.toString());
        assertEquals(reindexed.get("scope_fingerprint"), reindexed.get("current_scope_fingerprint"), reindexed.toString());
        assertNotEquals(storedFingerprint, reindexed.get("scope_fingerprint"), "新范围应写入新的指纹");
    }

    @Test
    void invalidScopeConfigReportsConfigErrorAndKeepsLastValidScope() throws Exception {
        writeApp();
        Path configFile = projectDir.resolve(".jindexer/config.yaml");
        Files.createDirectories(configFile.getParent());
        Files.writeString(configFile, "include_patterns:\n  - \"**/*.java\"\n", StandardCharsets.UTF_8);
        indexer.index();
        assertArrayEquals(new String[]{"**/*.java"}, config.getIncludePatterns());

        Files.writeString(configFile, "include_patterns: 123\n", StandardCharsets.UTF_8);

        Map<String, Object> health = assessor.assess(false);
        assertEquals("unknown", health.get("state"), health.toString());
        assertEquals("config_error", health.get("detection"), health.toString());
        assertNull(health.get("changed_files"), health.toString());
        String message = String.valueOf(health.get("message"));
        assertTrue(message.contains("扫描范围配置非法"), message);
        assertTrue(message.contains("沿用上一次有效配置"), message);
        assertTrue(assessor.needsNotice(health));
        assertArrayEquals(new String[]{"**/*.java"}, config.getIncludePatterns(),
            "非法配置不得覆盖上一次有效范围");

        // 修正配置后无需完整重建即可恢复 fresh（范围与已建索引一致）
        Files.writeString(configFile, "include_patterns:\n  - \"**/*.java\"\n", StandardCharsets.UTF_8);
        Map<String, Object> fixed = assessor.assess(false);
        assertEquals("fresh", fixed.get("state"), fixed.toString());
        assertEquals("", fixed.get("message"), fixed.toString());
    }

    @Test
    void completeIndexReportsAstUsageComplete() throws Exception {
        writeApp();
        indexer.index();

        Map<String, Object> health = assessor.assess(false);
        assertEquals("fresh", health.get("state"), health.toString());
        assertEquals(Indexer.AST_USAGE_VERSION, health.get("ast_usage_version"), health.toString());
        assertEquals(Boolean.TRUE, health.get("ast_usage_complete"), health.toString());
        assertEquals(0, health.get("ast_usage_pending_files"), health.toString());
        assertEquals(List.of(), health.get("ast_usage_pending_sample"), health.toString());
    }

    @Test
    void missingAstUsageVersionIsStaleWithDedicatedDetection() throws Exception {
        writeApp();
        indexer.index();
        deleteMetadata(Indexer.META_AST_USAGE_VERSION);

        Map<String, Object> health = assessor.assess(false);
        assertEquals("stale", health.get("state"),
            "格式为当前版本但 AST 用法证据版本缺失时不能被误报为就绪: " + health);
        assertEquals("ast_usage_missing", health.get("detection"), health.toString());
        assertEquals(Boolean.FALSE, health.get("ast_usage_complete"), health.toString());
        assertNull(health.get("ast_usage_version"), health.toString());
        assertTrue(String.valueOf(health.get("message")).contains("AST 用法"), health.toString());
        assertTrue(assessor.needsNotice(health));
    }

    @Test
    void pendingAstUsageFailureFilesAreStaleAndReported() throws Exception {
        writeApp();
        indexer.index();
        storage.upsertIndexMetadata(Indexer.META_AST_USAGE_VERSION, Indexer.AST_USAGE_VERSION);
        storage.upsertIndexMetadata(Indexer.META_AST_USAGE_FAILED_FILES, "src/main/java/demo/App.java");

        Map<String, Object> health = assessor.assess(false);
        assertEquals("stale", health.get("state"), health.toString());
        assertEquals("ast_usage_incomplete", health.get("detection"), health.toString());
        assertEquals(Boolean.FALSE, health.get("ast_usage_complete"), health.toString());
        assertEquals(1, health.get("ast_usage_pending_files"), health.toString());
        assertEquals(List.of("src/main/java/demo/App.java"), health.get("ast_usage_pending_sample"), health.toString());
        assertTrue(String.valueOf(health.get("message")).contains("降级为不确定"), health.toString());
        assertTrue(assessor.needsNotice(health));
    }

    // ==================== helpers ====================

    private Path writeApp() throws Exception {
        Path app = projectDir.resolve("src/main/java/demo/App.java");
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package demo;\npublic class App {\n    public String greet() { return \"hi\"; }\n}\n", StandardCharsets.UTF_8);
        return app;
    }

    private void deleteMetadata(String key) throws Exception {
        try (PreparedStatement ps = db.getConnection().prepareStatement("DELETE FROM index_metadata WHERE key = ?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        }
    }
}
