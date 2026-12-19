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

import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * search_code 新检索引擎（正则 / 路径过滤 / 分页 / 生产-测试标注）的存储层测试。
 */
class CodeSearchEngineTest {

    private static final String ORDER_SERVICE = "src/main/java/com/acme/OrderService.java";
    private static final String ORDER_SERVICE_TEST = "src/test/java/com/acme/OrderServiceTest.java";
    private static final String PAYMENT_CLIENT = "src/main/java/com/acme/PaymentClient.java";

    @TempDir
    Path tempDir;

    private DatabaseManager db;
    private StorageService storage;

    @BeforeEach
    void setUp() throws Exception {
        db = new DatabaseManager(tempDir.resolve("index.db"));
        db.initialize();
        storage = new StorageService(db);

        symbol(ORDER_SERVICE, 10, 6, SymbolKind.METHOD, "createOrder");
        symbol(ORDER_SERVICE, 12, 20, SymbolKind.METHOD, "findOrders");
        symbol(ORDER_SERVICE, 10, 60, SymbolKind.CLASS, "OrderService");
        symbol(PAYMENT_CLIENT, 10, 50, SymbolKind.CLASS, "PaymentClient");
        symbol(ORDER_SERVICE_TEST, 10, 40, SymbolKind.CLASS, "OrderServiceTest");

        chunk(ORDER_SERVICE, "createOrder",
                "public Mono<Order> createOrder(OrderCmd cmd) {\n    return Mono.defer(() -> repository.save(cmd));\n}");
        chunk(PAYMENT_CLIENT, "pay",
                "public void pay() { retry(() -> gateway.charge()); }");
        chunk(ORDER_SERVICE_TEST, "createOrderShouldDefer",
                "void createOrderShouldDefer() { Mono.defer(() -> Mono.just(1)); }");
        chunk("target/generated-sources/com/acme/OrderService.java", "createOrder",
                "public Mono<Order> createOrder() { return Mono.defer(() -> repository.save(null)); }");
        chunk("module-a/target/classes/com/acme/OrderService.java", "createOrder",
                "generated Mono.defer(() -> repository.save(null))");
        chunk(".git/hooks/OrderService.java", "createOrder",
                "Mono.defer(() -> gitObject)");
    }

    @AfterEach
    void tearDown() {
        storage.close();
        db.close();
    }

    private void symbol(String file, int line, int endLine, SymbolKind kind, String name) throws Exception {
        storage.insertSymbol(new Symbol(0, file, line, endLine, kind, name, "com.acme." + name,
                kind.name().toLowerCase() + " " + name, "", "", 1, ""));
    }

    private void chunk(String file, String name, String content) throws Exception {
        storage.insertChunk(new Chunk(0, file, ChunkType.METHOD, 12, 20, name, content,
                "com.acme", name, "signature " + name));
    }

    private static CodeSearchEngine.Request request(String query, boolean regex, String include, String exclude, int offset, int limit) {
        return new CodeSearchEngine.Request(query, regex, include, exclude, offset, limit);
    }

    @Test
    void regexMatchesChunkContentAndIsCaseSensitiveByDefault() throws Exception {
        CodeSearchEngine.Page main = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "src/main/**", null, 0, 20));
        assertEquals(0, main.totalSymbols(), "签名里没有 Mono.defer，不应命中符号");
        assertEquals(1, main.totalChunks(), "只应命中生产代码 createOrder 的代码块");
        Chunk c = main.chunks().get(0);
        assertEquals(ORDER_SERVICE, c.filePath());
        assertEquals("createOrder", c.name());
        assertEquals(1, main.productionHits());
        assertEquals(0, main.testHits());

        CodeSearchEngine.Page lower = CodeSearchEngine.search(storage,
                request("mono\\.defer", true, "src/main/**", null, 0, 20));
        assertEquals(0, lower.totalChunks(), "regex=true 默认区分大小写");

        CodeSearchEngine.Page insensitive = CodeSearchEngine.search(storage,
                request("(?i)mono\\.defer", true, "src/main/**", null, 0, 20));
        assertEquals(1, insensitive.totalChunks(), "(?i) 内联标志可忽略大小写");
    }

    @Test
    void regexMatchesSymbolFields() throws Exception {
        CodeSearchEngine.Page page = CodeSearchEngine.search(storage,
                request("(?i)paymentc.*ent$", true, "src/main/**", null, 0, 20));
        assertEquals(0, page.totalChunks());
        assertEquals(1, page.totalSymbols());
        assertEquals("PaymentClient", page.symbols().get(0).name());
    }

    @Test
    void keywordWithoutWildcardIsCaseInsensitiveSubstring() throws Exception {
        CodeSearchEngine.Page page = CodeSearchEngine.search(storage,
                request("CREATEORDER", false, "src/main/**", null, 0, 20));
        assertEquals(1, page.totalSymbols(), "只应命中 createOrder 这一个符号（不区分大小写）");
        assertEquals("createOrder", page.symbols().get(0).name());
        assertEquals(1, page.totalChunks(), "只应命中生产代码中包含 createOrder 的代码块");
        assertEquals(ORDER_SERVICE, page.chunks().get(0).filePath());

        // 通配符：* 与 ?
        CodeSearchEngine.Page wildcard = CodeSearchEngine.search(storage,
                request("payment?lient", false, "src/main/**", null, 0, 20));
        assertEquals(1, wildcard.totalSymbols());
        assertEquals("PaymentClient", wildcard.symbols().get(0).name());
        assertEquals(0, wildcard.totalChunks());

        CodeSearchEngine.Page star = CodeSearchEngine.search(storage,
                request("create*order", false, "src/main/**", null, 0, 20));
        assertEquals(1, star.totalSymbols());
        assertEquals("createOrder", star.symbols().get(0).name());
    }

    @Test
    void keywordModeTreatsRegexMetacharactersLiterally() throws Exception {
        // keyword 模式下 '.' 不是正则通配符：comXacme 不应命中 com.acme
        CodeSearchEngine.Page dot = CodeSearchEngine.search(storage,
                request("comXacme", false, "src/main/**", null, 0, 20));
        assertEquals(0, dot.totalSymbols(), "keyword 模式不应把 '.' 当正则任意字符");
        assertEquals(0, dot.totalChunks());

        // 字面量 com.acme 命中包名/限定名
        CodeSearchEngine.Page literal = CodeSearchEngine.search(storage,
                request("com.acme", false, "src/main/**", null, 0, 20));
        assertEquals(4, literal.totalSymbols(), "4 个生产符号的限定名均含 com.acme");
        assertEquals(2, literal.totalChunks(), "src/main 下两个代码块的 packageName 均为 com.acme");
    }

    @Test
    void defaultExcludesSkipTargetAndGitDirectories() throws Exception {
        CodeSearchEngine.Page page = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, null, null, 0, 50));
        Set<String> files = page.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet());
        assertEquals(Set.of(ORDER_SERVICE, ORDER_SERVICE_TEST), files, "target 与 .git 下的命中应被默认排除");
        assertTrue(page.symbols().isEmpty());
        assertEquals(1, page.productionHits());
        assertEquals(1, page.testHits());

        // 显式 include 一个被默认排除的构建目录仍应被默认 exclude 挡住
        CodeSearchEngine.Page explicitlyTarget = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "target/**", null, 0, 50));
        assertEquals(0, explicitlyTarget.totalChunks(), "默认排除优先于 include");
    }

    @Test
    void includeAndExcludeGlobs() throws Exception {
        // 含 / 的模式从项目根匹配
        CodeSearchEngine.Page mainOnly = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "src/main/**", null, 0, 50));
        assertEquals(Set.of(ORDER_SERVICE), mainOnly.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet()));

        // ** 匹配任意层
        CodeSearchEngine.Page deep = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "**/OrderService*.java", null, 0, 50));
        assertEquals(Set.of(ORDER_SERVICE, ORDER_SERVICE_TEST), deep.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet()));

        // 自定义 exclude 生效
        CodeSearchEngine.Page withoutTests = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, null, "src/test/**,**/OrderServiceTest.java", 0, 50));
        assertEquals(Set.of(ORDER_SERVICE), withoutTests.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet()));

        // 无通配符：相对路径子串
        CodeSearchEngine.Page substring = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "Payment", null, 0, 50));
        assertEquals(0, substring.totalChunks());
        CodeSearchEngine.Page nameSubstring = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "acme/OrderService", null, 0, 50));
        assertEquals(Set.of(ORDER_SERVICE, ORDER_SERVICE_TEST), nameSubstring.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet()));

        // 有通配符但无 /：只匹配文件名（basename）
        CodeSearchEngine.Page basename = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "OrderService*.java", null, 0, 50));
        assertEquals(Set.of(ORDER_SERVICE, ORDER_SERVICE_TEST), basename.chunks().stream().map(Chunk::filePath).collect(Collectors.toSet()));

        // 多个模式以逗号分隔
        CodeSearchEngine.Page multi = CodeSearchEngine.search(storage,
                request("Mono\\.defer", true, "src/main/**, src/test/**", null, 0, 50));
        assertEquals(2, multi.totalChunks());
    }

    @Test
    void paginationHasExactTotalsAndCoherentPages() throws Exception {
        // query "order"（子串）：src/main 下符号 OrderService / createOrder / findOrders（3），代码块 createOrder（1）
        CodeSearchEngine.Page first = CodeSearchEngine.search(storage,
                request("order", false, "src/main/**", null, 0, 2));
        assertEquals(2, first.limit());
        assertEquals(0, first.offset());
        assertEquals(3, first.totalSymbols());
        assertEquals(1, first.totalChunks());
        assertEquals(2, first.symbols().size());
        assertEquals(1, first.chunks().size());
        assertTrue(first.hasMore());
        assertEquals(2L, first.nextOffset());

        CodeSearchEngine.Page second = CodeSearchEngine.search(storage,
                request("order", false, "src/main/**", null, 2, 2));
        assertEquals(1, second.symbols().size());
        assertEquals(0, second.chunks().size());
        assertEquals(3, second.totalSymbols());
        assertEquals(1, second.totalChunks());
        assertFalse(second.hasMore());
        assertNull(second.nextOffset());

        Set<String> names = Stream.concat(first.symbols().stream(), second.symbols().stream())
                .map(Symbol::name).collect(Collectors.toSet());
        assertEquals(Set.of("OrderService", "createOrder", "findOrders"), names);

        CodeSearchEngine.Page beyond = CodeSearchEngine.search(storage,
                request("order", false, "src/main/**", null, 99, 10));
        assertTrue(beyond.symbols().isEmpty());
        assertTrue(beyond.chunks().isEmpty());
        assertEquals(3, beyond.totalSymbols(), "越界页仍返回精确总数");
        assertFalse(beyond.hasMore());
        assertNull(beyond.nextOffset());
    }

    @Test
    void limitIsClampedAndArgumentsValidated() throws Exception {
        CodeSearchEngine.Page clamped = CodeSearchEngine.search(storage,
                request("order", false, "src/main/**", null, 0, 5000));
        assertEquals(CodeSearchEngine.MAX_LIMIT, clamped.limit());

        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class, () -> CodeSearchEngine.search(storage,
                request("   ", false, null, null, 0, 10)));
        assertTrue(empty.getMessage().contains("query"));

        IllegalArgumentException badRegex = assertThrows(IllegalArgumentException.class, () -> CodeSearchEngine.search(storage,
                request("(unclosed", true, null, null, 0, 10)));
        assertTrue(badRegex.getMessage().contains("正则"), badRegex.getMessage());

        assertThrows(IllegalArgumentException.class, () -> CodeSearchEngine.search(storage,
                request("order", false, null, null, -1, 10)));
        assertThrows(IllegalArgumentException.class, () -> CodeSearchEngine.search(storage,
                request("order", false, null, null, 0, 0)));
    }

    @Test
    void scopeClassificationIsHeuristicByPath() {
        assertTrue(CodeSearchEngine.isTestPath("src/test/java/com/acme/OrderServiceTest.java"));
        assertTrue(CodeSearchEngine.isTestPath("module-a/src/test/kotlin/com/acme/Foo.kt"));
        assertTrue(CodeSearchEngine.isTestPath("src/it/java/com/acme/FooIT.java"));
        assertTrue(CodeSearchEngine.isTestPath("app/src/androidTest/java/com/acme/FooTest.java"));
        assertTrue(CodeSearchEngine.isTestPath("src/testFixtures/java/com/acme/Foo.java"));
        assertTrue(CodeSearchEngine.isTestPath("src/main/java/com/acme/FooTest.java"));
        assertTrue(CodeSearchEngine.isTestPath("src/main/java/com/acme/FooTests.kt"));
        assertTrue(CodeSearchEngine.isTestPath("src/main/java/com/acme/FooIT.java"));
        assertTrue(CodeSearchEngine.isTestPath("src/main/java/com/acme/FooSpec.scala"));
        assertTrue(CodeSearchEngine.isTestPath("tests/helpers.py"));
        assertTrue(CodeSearchEngine.isTestPath("src\\test\\java\\com\\acme\\FooTest.java"));

        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/OrderService.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/Contest.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/Attest.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/Protest.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/Tester.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/FooTestHelper.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/ittest/Foo.java"));
        assertFalse(CodeSearchEngine.isTestPath("src/main/java/com/acme/Test.java.bak"));
    }
}
