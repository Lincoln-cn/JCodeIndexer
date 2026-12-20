package com.sodlinken.jindexer.indexer;

import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.model.IndexResult;
import com.sodlinken.jindexer.model.Reference;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 索引写入引用解析的查找语义与性能前提：
 * - 简单名精确查找走 idx_symbols_name 索引，排序与旧回退逻辑（CLASS → METHOD → FIELD，再按 qualified_name）一致；
 * - 写入阶段按简单名/限定名都能把引用落到正确符号，且支持同一引用名称多条出现与批量插入。
 */
class IndexLookupPerformanceTest {

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private StorageService storage;
    private Indexer indexer;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new Config();
        config.setProjectRoot(tempDir);
        config.setDataDir(tempDir.resolve(".jindexer"));
        db = new DatabaseManager(config.getDbPath());
        db.initialize();
        storage = new StorageService(db);
        indexer = new Indexer(config, storage, db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private static Symbol symbol(Symbol.SymbolKind kind, String name, String qualifiedName, String file) {
        return new Symbol(0, file, 1, 9, kind, name, qualifiedName, kind + " " + name, "", "", 1, null);
    }

    @Test
    void simpleNameLookupPrefersClassThenMethodThenField() throws SQLException {
        long fieldId = storage.insertSymbol(symbol(Symbol.SymbolKind.FIELD, "Order", "com.example.Order.field", "F.java"));
        long methodId = storage.insertSymbol(symbol(Symbol.SymbolKind.METHOD, "Order", "com.example.Order.Order", "F.java"));
        long classId = storage.insertSymbol(symbol(Symbol.SymbolKind.CLASS, "Order", "com.example.Order", "F.java"));

        assertEquals(classId, storage.findSymbolIdBySimpleName("Order"), "同名时应优先解析到 CLASS");

        long classId2 = storage.insertSymbol(symbol(Symbol.SymbolKind.CLASS, "Alpha", "com.aaa.Alpha", "A.java"));
        storage.insertSymbol(symbol(Symbol.SymbolKind.CLASS, "Alpha", "com.zzz.Alpha", "Z.java"));
        assertEquals(classId2, storage.findSymbolIdBySimpleName("Alpha"), "同名 CLASS 取 qualified_name 字典序最小者");
        assertTrue(methodId > 0 && fieldId > 0);
        assertEquals(-1, storage.findSymbolIdBySimpleName("Missing"));
    }

    @Test
    void simpleNameLookupIsExactNotWildcard() throws SQLException {
        storage.insertSymbol(symbol(Symbol.SymbolKind.CLASS, "UserService", "com.example.UserService", "U.java"));
        storage.insertSymbol(symbol(Symbol.SymbolKind.CLASS, "fooXbar", "com.example.fooXbar", "U.java"));

        assertEquals(-1, storage.findSymbolIdBySimpleName("User"), "不能被 LIKE '%User%' 的包含匹配命中");
        assertEquals(-1, storage.findSymbolIdBySimpleName("foo_bar"), "下划线必须按字面字符精确匹配");
    }

    @Test
    void schemaCreatesSymbolNameIndexForExactLookups() throws SQLException {
        try (Statement st = db.getConnection().createStatement();
             ResultSet rs = st.executeQuery(
                 "SELECT name FROM sqlite_master WHERE type='index' AND name='idx_symbols_name'")) {
            assertTrue(rs.next(), "初始化时必须在既有库与新建库上都创建 idx_symbols_name");
        }
        try (Statement st = db.getConnection().createStatement();
             ResultSet rs = st.executeQuery(
                 "EXPLAIN QUERY PLAN SELECT id FROM symbols WHERE name = 'X' ORDER BY qualified_name LIMIT 1")) {
            StringBuilder plan = new StringBuilder();
            while (rs.next()) plan.append(rs.getString("detail")).append('\n');
            assertTrue(plan.toString().contains("idx_symbols_name"),
                "精确简单名查询必须使用索引而不是全表扫描: " + plan);
        }
    }

    @Test
    void indexingResolvesAndBatchesReferencesCorrectly() throws Exception {
        Files.createDirectories(tempDir.resolve("src/com/example"));
        Files.writeString(tempDir.resolve("src/com/example/A.java"), """
            package com.example;
            public class A {
                public void helper() {}
            }
            """);
        Files.writeString(tempDir.resolve("src/com/example/B.java"), """
            package com.example;
            import com.example.A;
            public class B {
                private A a;
                public void run() {
                    A first = a;
                    A second = first;
                    a.helper();
                }
            }
            """);

        IndexResult result = indexer.index();
        assertEquals(2, result.updatedFiles());
        assertTrue(result.errors().isEmpty(), "索引不应有错误: " + result.errors());

        long aClassId = storage.findSymbolIdByQualifiedName("com.example.A");
        assertTrue(aClassId > 0, "A 类应已写入符号表");
        List<Reference> refs = storage.findReferencesBySymbolName("com.example.A", 100);
        long fromB = refs.stream().filter(r -> r.fromFile().endsWith("B.java")).count();
        assertTrue(fromB >= 3, "B.java 对 A 的 import/字段类型/局部变量类型引用都应被解析保留，实际=" + fromB + "，全部=" + refs);

        long bClassId = storage.findSymbolIdByQualifiedName("com.example.B");
        assertTrue(bClassId > 0);
    }
}
