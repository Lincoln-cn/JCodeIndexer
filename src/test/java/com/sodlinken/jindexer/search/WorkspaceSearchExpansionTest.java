package com.sodlinken.jindexer.search;

import com.sodlinken.jindexer.model.Chunk;
import com.sodlinken.jindexer.model.Chunk.ChunkType;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.Symbol.SymbolKind;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * search 范围扩大（工作区文本扫描）的引擎级测试：空索引也能搜到代码、三种 source、行/列映射、
 * include/exclude、分页、扫描上限的如实标注，以及生产/测试启发式分类。
 */
class WorkspaceSearchExpansionTest {

    @TempDir
    Path projectDir;

    private DatabaseManager db;
    private StorageService storage;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(projectDir.resolve(".jindexer"));
        db = new DatabaseManager(projectDir.resolve(".jindexer/index.db"));
        db.initialize();
        storage = new StorageService(db);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (storage != null) storage.close();
        if (db != null) db.close();
    }

    // ==================== helpers ====================

    private Path write(String rel, String content) throws Exception {
        Path p = projectDir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p;
    }

    private Path writeBytes(String rel, byte[] bytes) throws Exception {
        Path p = projectDir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, bytes);
        return p;
    }

    private static CodeSearchEngine.Request req(String query, boolean regex, String include, String exclude,
                                                int offset, int limit, String source) {
        return new CodeSearchEngine.Request(query, regex, include, exclude, offset, limit, source);
    }

    private List<String> fileLines(CodeSearchEngine.Page page) {
        List<String> out = new ArrayList<>();
        for (CodeSearchEngine.LineMatch m : page.matches()) out.add(m.filePath() + ":" + m.line());
        return out;
    }

    private void insertGhostData() throws Exception {
        storage.insertSymbol(new Symbol(0, "GhostIndexOnly.java", 1, 5, SymbolKind.METHOD, "deferGhost",
                "demo.GhostIndexOnly.deferGhost", "Mono.defer deferGhost()", "", "", 1, ""));
        storage.insertChunk(new Chunk(0, "GhostIndexOnly.java", ChunkType.METHOD, 1, 5, "deferGhost",
                "Mono.defer(() -> ghostIndexOnly);", "demo", "GhostIndexOnly", "void deferGhost()"));
    }

    // ==================== tests ====================

    @Test
    void workspaceMatchesFoundEvenWhenIndexIsEmpty() throws Exception {
        write("src/main/java/demo/OrderService.java", String.join("\n",
                "package demo;",
                "public class OrderService {",
                "    public void createOrder() {",
                "        Mono.defer(() -> gateway.charge());",
                "    }",
                "}") + "\n");
        write("src/test/java/demo/OrderServiceTest.java", String.join("\n",
                "package demo;",
                "class OrderServiceTest {",
                "    void t() { Mono.defer(() -> Mono.just(1)); }",
                "}") + "\n");
        // 默认排除目录下的同名文本不应被命中
        write("target/generated/Gen.java", "Mono.defer(() -> generated);\n");
        write("build/gen.txt", "Mono.defer build\n");
        write(".git/hooks/note.txt", "Mono.defer git\n");
        write("node_modules/pkg/index.js", "Mono.defer node\n");
        write(".idea/workspace.xml", "Mono.defer idea\n");
        write("sub/target/classes/Gen.java", "Mono.defer nested target\n");
        // 二进制（含 NUL）即使前面有可读文本也应跳过
        writeBytes("src/main/resources/blob.bin", new byte[]{'M', 'o', 'n', 'o', '.', 'd', 'e', 'f', 'e', 'r', 0, 'x'});
        // 超过 2 MiB 的文件跳过
        byte[] big = new byte[(int) CodeSearchEngine.MAX_SCAN_FILE_BYTES + 1];
        Arrays.fill(big, (byte) 'x');
        writeBytes("src/main/resources/big.txt", big);
        // 空文件计入已扫描但不产生命中
        write("src/main/resources/empty.txt", "");

        assertTrue(storage.listAllSymbols(10).isEmpty(), "前置条件：索引为空");
        assertTrue(storage.listAllChunks(10).isEmpty(), "前置条件：索引为空");

        CodeSearchEngine.Page page = CodeSearchEngine.search(projectDir, storage,
                req("Mono\\.defer", true, null, null, 0, 20, "all"));

        assertEquals(0, page.totalSymbols(), page.toString());
        assertEquals(0, page.totalChunks(), page.toString());
        assertEquals(2, page.totalMatches(), "应命中生产 1 行 + 测试 1 行: " + fileLines(page));
        assertEquals(1, page.productionHits());
        assertEquals(1, page.testHits());
        assertEquals(List.of("src/main/java/demo/OrderService.java:4", "src/test/java/demo/OrderServiceTest.java:3"),
                fileLines(page));

        CodeSearchEngine.LineMatch prod = page.matches().get(0);
        assertEquals("src/main/java/demo/OrderService.java", prod.filePath());
        assertEquals(4, prod.line());
        assertEquals(9, prod.column(), "8 个前导空格后 Mono.defer 从第 9 列开始");
        assertEquals("        Mono.defer(() -> gateway.charge());", prod.text());

        CodeSearchEngine.ScanStats stats = page.scanStats();
        assertEquals(3, stats.filesScanned(), "只应扫描 2 个 Java 文件 + 1 个空文本文件: " + stats);
        assertEquals(1, stats.filesSkippedLarge(), stats.toString());
        assertEquals(1, stats.filesSkippedBinary(), stats.toString());
        assertEquals(0, stats.filesSkippedUnreadable(), stats.toString());
        assertFalse(stats.truncated(), stats.toString());
        assertEquals(CodeSearchEngine.STOP_NONE, stats.stopReason(), stats.toString());
        long expectedBytes = Files.size(projectDir.resolve("src/main/java/demo/OrderService.java"))
                + Files.size(projectDir.resolve("src/test/java/demo/OrderServiceTest.java"))
                + Files.size(projectDir.resolve("src/main/resources/empty.txt"));
        assertEquals(expectedBytes, stats.bytesScanned(), stats.toString());
    }

    @Test
    void sourceModesSelectCorpus() throws Exception {
        insertGhostData();
        write("src/main/java/demo/Real.java", "class Real {\n    void call() { Mono.defer(() -> real); }\n}\n");

        CodeSearchEngine.Page indexOnly = CodeSearchEngine.search(projectDir, storage,
                req("defer", false, null, null, 0, 20, "index"));
        assertEquals(1, indexOnly.totalChunks(), "index 模式只扫索引: " + indexOnly);
        assertEquals(1, indexOnly.totalSymbols(), "符号签名 Mono.defer deferGhost() 命中: " + indexOnly);
        assertEquals(0, indexOnly.totalMatches(), "index 模式不扫工作区文件");
        assertTrue(indexOnly.matches().isEmpty());
        assertEquals(CodeSearchEngine.ScanStats.none(), indexOnly.scanStats(), "index 模式不应产生扫描统计");

        CodeSearchEngine.Page filesOnly = CodeSearchEngine.search(projectDir, storage,
                req("defer", false, null, null, 0, 20, "files"));
        assertEquals(0, filesOnly.totalSymbols());
        assertEquals(0, filesOnly.totalChunks());
        assertEquals(1, filesOnly.totalMatches(), "files 模式只看工作区: " + fileLines(filesOnly));
        assertEquals(List.of("src/main/java/demo/Real.java:2"), fileLines(filesOnly));
        assertTrue(filesOnly.scanStats().filesScanned() >= 1);

        CodeSearchEngine.Page all = CodeSearchEngine.search(projectDir, storage,
                req("defer", false, null, null, 0, 20, "all"));
        assertEquals(all.totalSymbols() + all.totalChunks(), indexOnly.total());
        assertEquals(all.totalMatches(), filesOnly.totalMatches());
        assertEquals(all.total(), indexOnly.total() + filesOnly.total());
        assertEquals(all.productionHits(), indexOnly.productionHits() + filesOnly.productionHits());
        assertEquals(all.testHits(), indexOnly.testHits() + filesOnly.testHits());
        assertEquals("all", CodeSearchEngine.normalizeSource(null));
        assertEquals("all", CodeSearchEngine.normalizeSource("   "));
        assertEquals("files", CodeSearchEngine.normalizeSource(" FILES "));
        assertEquals("index", CodeSearchEngine.normalizeSource("Index"));

        IllegalArgumentException badSource = assertThrows(IllegalArgumentException.class,
                () -> CodeSearchEngine.search(projectDir, storage, req("defer", false, null, null, 0, 20, "everything")));
        assertTrue(badSource.getMessage().contains("source 只能是"), badSource.getMessage());

        IllegalArgumentException badRegex = assertThrows(IllegalArgumentException.class,
                () -> CodeSearchEngine.search(projectDir, storage, req("(unclosed", true, null, null, 0, 20, "all")));
        assertTrue(badRegex.getMessage().contains("正则表达式无效"), badRegex.getMessage());
    }

    @Test
    void lineColumnMappingHandlesCrlfTrailingWhitespaceAndOneMatchPerLine() throws Exception {
        String content = "class Notes {\r\n"
                + "    // TODO: fix THING   \r\n"
                + "    int thing = 1;\r\n"
                + "    int thing2 = 2; // thing again\r\n"
                + "}";
        write("src/main/app/Notes.java", content);

        CodeSearchEngine.Page page = CodeSearchEngine.search(projectDir, storage,
                req("thing", false, null, null, 0, 20, "files"));

        assertEquals(3, page.totalMatches(), "同一行内出现多次只记一次（THING/thing/thing again 所在三行）: " + page.matches());
        assertEquals(List.of("src/main/app/Notes.java:2", "src/main/app/Notes.java:3", "src/main/app/Notes.java:4"),
                fileLines(page));
        CodeSearchEngine.LineMatch second = page.matches().get(0);
        assertEquals(18, second.column(), "行首 4 空格后 \"// TODO: fix \" 共 17 个字符");
        assertEquals("    // TODO: fix THING", second.text(), "行尾空白应去除、保留前导缩进");
        CodeSearchEngine.LineMatch third = page.matches().get(1);
        assertEquals(9, third.column());
        assertEquals("    int thing = 1;", third.text());
        CodeSearchEngine.LineMatch fourth = page.matches().get(2);
        assertEquals(9, fourth.column(), "thing2 中第一个 thing 起始列");
        assertEquals("    int thing2 = 2; // thing again", fourth.text(), "整行原样返回（列只指向第一个匹配）");
    }

    @Test
    void crossLineRegexAndLongLinesAreReportedHonestly() throws Exception {
        write("src/main/app/Flow.java", "line1\nSTART anchor\nmiddle\nEND tail\n");
        StringBuilder longLine = new StringBuilder("    prefix THING ");
        longLine.append("x".repeat(CodeSearchEngine.MAX_TEXT_LENGTH * 2));
        longLine.append("\n");
        write("src/main/app/Long.java", longLine.toString());

        CodeSearchEngine.Page cross = CodeSearchEngine.search(projectDir, storage,
                req("START[\\s\\S]*?END", true, null, null, 0, 20, "files"));
        assertEquals(1, cross.totalMatches(), cross.matches().toString());
        assertEquals(List.of("src/main/app/Flow.java:2"), fileLines(cross));
        CodeSearchEngine.LineMatch m = cross.matches().get(0);
        assertEquals(2, m.line(), "跨行匹配只记起始行");
        assertEquals(1, m.column(), "START 在起始行第 1 列");
        assertEquals("START anchor", m.text(), "text 只包含匹配起始的那一行");

        CodeSearchEngine.Page clipped = CodeSearchEngine.search(projectDir, storage,
                req("THING", false, null, null, 0, 20, "files"));
        assertEquals(1, clipped.totalMatches());
        String text = clipped.matches().get(0).text();
        assertEquals(CodeSearchEngine.MAX_TEXT_LENGTH + 1, text.length(), "超长行截断为 300 字符 + 省略号");
        assertTrue(text.endsWith("…"), "截断标记");
        assertTrue(text.startsWith("    prefix THING "), text);
    }

    @Test
    void paginationCountsMatchesExactlyAcrossScopes() throws Exception {
        write("src/main/app/Pag.java", String.join("\n",
                "needle one", "needle two", "needle three", "needle four", "other", "needle five") + "\n");
        write("src/test/app/PagTest.java", String.join("\n", "needle test one", "needle test two") + "\n");

        CodeSearchEngine.Page first = CodeSearchEngine.search(projectDir, storage,
                req("needle", false, null, null, 0, 2, "files"));
        assertEquals(7, first.totalMatches());
        assertEquals(5, first.productionHits());
        assertEquals(2, first.testHits());
        assertEquals(2, first.matches().size());
        assertTrue(first.hasMore());
        assertEquals(2L, first.nextOffset());
        assertEquals(7L, first.total());

        Set<String> keys = new LinkedHashSet<>();
        int offset = 0;
        CodeSearchEngine.Page page = first;
        while (true) {
            for (CodeSearchEngine.LineMatch m : page.matches()) {
                assertTrue(keys.add(m.filePath() + ":" + m.line() + ":" + m.column()), "分页不应重复: " + m);
            }
            if (!page.hasMore()) break;
            offset = page.nextOffset().intValue();
            assertTrue(offset <= 7, "分页不应无限进行: " + offset);
            page = CodeSearchEngine.search(projectDir, storage, req("needle", false, null, null, offset, 2, "files"));
        }
        assertEquals(7, keys.size(), "翻完所有页应得到全部 7 个行命中");
        assertNull(page.nextOffset(), "最后一页没有下一页");

        CodeSearchEngine.Page beyond = CodeSearchEngine.search(projectDir, storage,
                req("needle", false, null, null, 100, 2, "files"));
        assertEquals(7, beyond.totalMatches(), "越界 offset 仍返回精确总数");
        assertTrue(beyond.matches().isEmpty());
        assertFalse(beyond.hasMore());
        assertNull(beyond.nextOffset());
    }

    @Test
    void includeExcludeAndDefaultExclusionForWorkspaceText() throws Exception {
        write("src/main/app/OrderService.java", "order in prod java\n");
        write("src/main/app/OrderHelper.kt", "order in prod kotlin\n");
        write("src/main/app/Main.java", "order in main\n");
        write("src/test/app/OrderServiceTest.java", "order in test\n");
        write("target/generated/OrderGenerated.java", "order in target\n");
        write("sub/target/Another.java", "order in nested target\n");

        // include 只保留 src/main/**
        CodeSearchEngine.Page mainOnly = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "src/main/**", null, 0, 50, "files"));
        assertEquals(3, mainOnly.totalMatches(), fileLines(mainOnly).toString());
        assertEquals(0, mainOnly.testHits());
        assertEquals(3, mainOnly.productionHits());
        assertTrue(fileLines(mainOnly).contains("src/main/app/Main.java:1"));

        // 只按文件名通配：*.java 不命中 .kt
        CodeSearchEngine.Page javaOnly = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "*.java", null, 0, 50, "files"));
        assertEquals(Set.of("src/main/app/OrderService.java:1", "src/main/app/Main.java:1",
                "src/test/app/OrderServiceTest.java:1"), new LinkedHashSet<>(fileLines(javaOnly)), fileLines(javaOnly).toString());
        assertEquals(1, javaOnly.testHits());
        assertEquals(2, javaOnly.productionHits());

        // Order*.java 按 basename 命中生产与测试两个 Order 开头文件
        CodeSearchEngine.Page orderNamed = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "Order*.java", null, 0, 50, "files"));
        assertEquals(Set.of("src/main/app/OrderService.java:1", "src/test/app/OrderServiceTest.java:1"),
                new LinkedHashSet<>(fileLines(orderNamed)), fileLines(orderNamed).toString());

        // exclude 排除测试目录
        CodeSearchEngine.Page excluded = CodeSearchEngine.search(projectDir, storage,
                req("order", false, null, "src/test/**", 0, 50, "files"));
        assertEquals(0, excluded.testHits());
        assertEquals(3, excluded.productionHits(), fileLines(excluded).toString());

        // exclude 文件名通配
        CodeSearchEngine.Page noKotlin = CodeSearchEngine.search(projectDir, storage,
                req("order", false, null, "*.kt", 0, 50, "files"));
        assertEquals(3, noKotlin.totalMatches(), "排除 OrderHelper.kt 后应剩 3 行");
        assertEquals(Set.of("src/main/app/OrderService.java:1", "src/main/app/Main.java:1",
                "src/test/app/OrderServiceTest.java:1"), new LinkedHashSet<>(fileLines(noKotlin)), fileLines(noKotlin).toString());

        // include + exclude 联合：src/main/** 去掉 OrderService.java 剩 Helper.kt 与 Main.java
        CodeSearchEngine.Page combined = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "src/main/**", "**/OrderService.java", 0, 50, "files"));
        assertEquals(Set.of("src/main/app/OrderHelper.kt:1", "src/main/app/Main.java:1"),
                new LinkedHashSet<>(fileLines(combined)), fileLines(combined).toString());

        // 默认排除优先于 include：target/** 被显式 include 也不会命中
        CodeSearchEngine.Page targetOnly = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "target/**", null, 0, 50, "files"));
        assertEquals(0, targetOnly.totalMatches(), "默认排除目录应优先于 include: " + fileLines(targetOnly));
        assertEquals(0, targetOnly.productionHits() + targetOnly.testHits());
        assertEquals(0, targetOnly.scanStats().filesScanned(), "被过滤的文件不会进入扫描统计");

        // 无通配符：按相对路径子串匹配
        CodeSearchEngine.Page substring = CodeSearchEngine.search(projectDir, storage,
                req("order", false, "src/main/app/OrderService.java", null, 0, 50, "files"));
        assertEquals(1, substring.totalMatches());
        assertEquals("src/main/app/OrderService.java:1", fileLines(substring).get(0));
    }

    @Test
    void scanCapsReportTruncationHonestly() throws Exception {
        Path first = write("a/First.java", "needle in first\n");
        write("b/Second.java", "needle in second\n");
        write("c/Third.java", "needle in third\n");
        long firstSize = Files.size(first);

        CodeSearchEngine.Page byFiles = CodeSearchEngine.searchWorkspaceOnly(projectDir,
                req("needle", false, null, null, 0, 10, "files"), 2, Long.MAX_VALUE);
        assertEquals(2, byFiles.scanStats().filesScanned(), byFiles.scanStats().toString());
        assertTrue(byFiles.scanStats().truncated(), "达到文件数上限必须标注 truncated");
        assertEquals(CodeSearchEngine.STOP_MAX_FILES, byFiles.scanStats().stopReason());
        assertEquals(2, byFiles.totalMatches(), "只统计实际扫描过的文件: " + fileLines(byFiles));
        assertEquals(List.of("a/First.java:1", "b/Second.java:1"), fileLines(byFiles));

        CodeSearchEngine.Page byBytes = CodeSearchEngine.searchWorkspaceOnly(projectDir,
                req("needle", false, null, null, 0, 10, "files"), 100, firstSize + 1);
        assertEquals(1, byBytes.scanStats().filesScanned(), byBytes.scanStats().toString());
        assertTrue(byBytes.scanStats().truncated());
        assertEquals(CodeSearchEngine.STOP_MAX_TOTAL_BYTES, byBytes.scanStats().stopReason());
        assertEquals(firstSize, byBytes.scanStats().bytesScanned());
        assertEquals(1, byBytes.totalMatches());
        assertEquals(List.of("a/First.java:1"), fileLines(byBytes));

        CodeSearchEngine.Page nothingFits = CodeSearchEngine.searchWorkspaceOnly(projectDir,
                req("needle", false, null, null, 0, 10, "files"), 100, firstSize - 1);
        assertEquals(0, nothingFits.scanStats().filesScanned());
        assertTrue(nothingFits.scanStats().truncated());
        assertEquals(CodeSearchEngine.STOP_MAX_TOTAL_BYTES, nothingFits.scanStats().stopReason());
        assertEquals(0, nothingFits.totalMatches());

        CodeSearchEngine.Page unlimited = CodeSearchEngine.searchWorkspaceOnly(projectDir,
                req("needle", false, null, null, 0, 10, "files"), 100, Long.MAX_VALUE);
        assertEquals(3, unlimited.scanStats().filesScanned());
        assertFalse(unlimited.scanStats().truncated());
        assertEquals(CodeSearchEngine.STOP_NONE, unlimited.scanStats().stopReason());
        assertEquals(3, unlimited.totalMatches());
    }

    @Test
    void testPathHeuristicsAreScopeOnly() {
        // 测试目录（任意层）
        assertTrue(CodeSearchEngine.isTestPath("src/test/java/A/OrderServiceTest.java"));
        assertTrue(CodeSearchEngine.isTestPath("src/it/java/A/ItCase.java"));
        assertTrue(CodeSearchEngine.isTestPath("module-a/src/test/kotlin/A.kt"));
        assertTrue(CodeSearchEngine.isTestPath("src/androidTest/java/A/FlowTest.kt"));
        assertTrue(CodeSearchEngine.isTestPath("src/testFixtures/java/A/Fixture.java"));
        assertTrue(CodeSearchEngine.isTestPath("web/__tests__/order.js"));
        assertTrue(CodeSearchEngine.isTestPath("src\\test\\java\\A\\OrderServiceTest.java"));
        // 测试命名
        assertTrue(CodeSearchEngine.isTestPath("src/main/java/A/OrderTest.java"));
        assertTrue(CodeSearchEngine.isTestPath("OrderTests.java"));
        assertTrue(CodeSearchEngine.isTestPath("OrderIT.java"));
        assertTrue(CodeSearchEngine.isTestPath("order_test.go"));
        assertTrue(CodeSearchEngine.isTestPath("test_app.py"));
        assertTrue(CodeSearchEngine.isTestPath("order.spec.ts"));
        assertTrue(CodeSearchEngine.isTestPath("order.test.tsx"));
        assertTrue(CodeSearchEngine.isTestPath("order_test.sh"));
        assertTrue(CodeSearchEngine.isTestPath("worker-test.ps1"));
        // 不应误判为测试
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/A/Contest.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/A/Tester.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/A/Attest.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/A/TestingSupport.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/resources/application-test.yml"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/attest/Order.java"));
        assertFalse(CodeSearchEngine.isTestPath(null));
        assertFalse(CodeSearchEngine.isTestPath("   "));
    }
}
