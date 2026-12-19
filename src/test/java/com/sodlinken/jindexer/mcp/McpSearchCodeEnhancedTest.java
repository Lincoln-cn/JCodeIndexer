package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.DatabaseManager;
import com.sodlinken.jindexer.storage.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * search_code 端到端测试：正则/通配/子串、include/exclude、分页、scope 与 file:line 标注。
 */
class McpSearchCodeEnhancedTest {

    private static final Method HANDLE_MESSAGE;

    static {
        try {
            HANDLE_MESSAGE = McpServer.class.getDeclaredMethod("handleMessage", String.class);
            HANDLE_MESSAGE.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final String ORDER_SERVICE = "src/main/java/demo/OrderService.java";
    private static final String ORDER_SERVICE_TEST = "src/test/java/demo/OrderServiceTest.java";

    @TempDir
    Path projectDir;

    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @BeforeEach
    void setUp() throws Exception {
        Path service = projectDir.resolve(ORDER_SERVICE);
        Files.createDirectories(service.getParent());
        Files.writeString(service, """
                package demo;

                import reactor.core.publisher.Mono;

                public class OrderService {
                    private final Repository repository;

                    public OrderService(Repository repository) {
                        this.repository = repository;
                    }

                    public Mono<String> createOrder(String cmd) {
                        return Mono.defer(() -> repository.save(cmd));
                    }

                    public String findOrders() {
                        return "orders";
                    }
                }
                """, StandardCharsets.UTF_8);

        Path payment = projectDir.resolve("src/main/java/demo/PaymentClient.java");
        Files.writeString(payment, """
                package demo;

                public class PaymentClient {
                    public void pay() {
                        retry(() -> gateway.charge());
                    }
                }
                """, StandardCharsets.UTF_8);

        Path test = projectDir.resolve(ORDER_SERVICE_TEST);
        Files.createDirectories(test.getParent());
        Files.writeString(test, """
                package demo;

                class OrderServiceTest {
                    void createOrderShouldDefer() {
                        Mono.defer(() -> Mono.just("ok"));
                    }
                }
                """, StandardCharsets.UTF_8);

        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);

        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
            StorageService storage = new StorageService(db);
            new Indexer(config, storage, db).index();
        } finally {
            db.close();
        }

        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void regexSearchWithPathFiltersAndScopeLabels() throws Exception {
        JsonObject prod = tool("search_code",
                "{\"query\":\"Mono\\\\.defer\",\"regex\":true,\"include\":\"src/main/**\"}");
        assertEquals("regex", prod.get("mode").getAsString(), prod.toString());
        assertEquals("local_scan", prod.get("scan").getAsString(), prod.toString());
        assertTrue(prod.get("total_chunks").getAsInt() >= 1, prod.toString());
        assertTrue(prod.get("total").getAsInt() >= 1, prod.toString());
        assertFalse(prod.get("has_more").getAsBoolean(), prod.toString());
        assertFalse(prod.has("next_offset") && !prod.get("next_offset").isJsonNull(), "无更多结果时 next_offset 应为空: " + prod);
        JsonObject prodScope = prod.getAsJsonObject("by_scope");
        assertEquals(0, prodScope.get("test").getAsInt(), "include=src/main/** 不应命中测试代码: " + prod);
        assertEquals(prod.get("total").getAsInt(), prodScope.get("production").getAsInt(), prod.toString());

        for (JsonElement el : prod.getAsJsonArray("chunks")) {
            JsonObject c = el.getAsJsonObject();
            assertEquals(ORDER_SERVICE, c.get("file").getAsString(), c.toString());
            assertEquals("production", c.get("scope").getAsString(), c.toString());
            assertEquals(c.get("file").getAsString() + ":" + c.get("line").getAsInt(),
                    c.get("file_line").getAsString(), c.toString());
            assertEquals(0, c.getAsJsonArray("highlights").size(), "正则查询不返回高亮区间: " + c);
        }
        for (JsonElement el : prod.getAsJsonArray("symbols")) {
            JsonObject s = el.getAsJsonObject();
            assertEquals(ORDER_SERVICE, s.get("file").getAsString(), s.toString());
            assertEquals("production", s.get("scope").getAsString(), s.toString());
            assertTrue(s.get("file_line").getAsString().startsWith(ORDER_SERVICE + ":"), s.toString());
        }

        // 不限定路径：生产与测试代码块都命中，并按 scope 归类
        JsonObject all = tool("search_code", "{\"query\":\"Mono\\\\.defer\",\"regex\":true}");
        JsonObject scope = all.getAsJsonObject("by_scope");
        assertTrue(scope.get("production").getAsInt() >= 1, all.toString());
        assertTrue(scope.get("test").getAsInt() >= 1, all.toString());
        assertEquals(all.get("total").getAsInt(),
                scope.get("production").getAsInt() + scope.get("test").getAsInt(), all.toString());
        assertTrue(hasChunk(all, ORDER_SERVICE_TEST, "test"), "应返回测试代码块并标注 scope=test: " + all);
        assertTrue(hasChunk(all, ORDER_SERVICE, "production"), all.toString());

        // exclude 生效：排除测试目录后不再有 test 命中
        JsonObject excluded = tool("search_code",
                "{\"query\":\"Mono\\\\.defer\",\"regex\":true,\"exclude\":\"src/test/**\"}");
        assertEquals(0, excluded.getAsJsonObject("by_scope").get("test").getAsInt(), excluded.toString());
        assertFalse(hasChunk(excluded, ORDER_SERVICE_TEST, "test"), excluded.toString());
        assertTrue(hasChunk(excluded, ORDER_SERVICE, "production"), excluded.toString());
    }

    @Test
    void keywordWildcardAndLiteralHighlights() throws Exception {
        JsonObject substring = tool("search_code",
                "{\"query\":\"createOrder\",\"include\":\"src/main/**\"}");
        assertEquals("substring", substring.get("mode").getAsString(), substring.toString());
        assertTrue(substring.get("total_symbols").getAsInt() >= 1, substring.toString());

        boolean symbolHighlighted = false;
        for (JsonElement el : substring.getAsJsonArray("symbols")) {
            JsonObject s = el.getAsJsonObject();
            if ("createOrder".equals(s.get("name").getAsString())) {
                JsonArray hl = s.getAsJsonArray("highlights");
                assertEquals(1, hl.size(), s.toString());
                assertEquals(0, hl.get(0).getAsJsonObject().get("start").getAsInt(), s.toString());
                assertEquals(11, hl.get(0).getAsJsonObject().get("end").getAsInt(), s.toString());
                symbolHighlighted = true;
            }
        }
        assertTrue(symbolHighlighted, "应返回 createOrder 符号并带精确高亮: " + substring);

        boolean chunkHighlighted = false;
        for (JsonElement el : substring.getAsJsonArray("chunks")) {
            JsonObject c = el.getAsJsonObject();
            if ("createOrder".equals(c.get("name").getAsString())) {
                assertTrue(c.getAsJsonArray("highlights").size() >= 1, "子串命中的代码块应有高亮: " + c);
                chunkHighlighted = true;
            }
        }
        assertTrue(chunkHighlighted, "应命中 createOrder 代码块: " + substring);

        // 通配符模式：? 恰好匹配单个字符（create?rder 命中 createOrder，create?Order 不命中）
        JsonObject wildcard = tool("search_code",
                "{\"query\":\"create?rder\",\"include\":\"src/main/**\"}");
        assertEquals("wildcard", wildcard.get("mode").getAsString(), wildcard.toString());
        boolean wildcardHit = false;
        for (JsonElement el : wildcard.getAsJsonArray("symbols")) {
            if ("createOrder".equals(el.getAsJsonObject().get("name").getAsString())) wildcardHit = true;
        }
        assertTrue(wildcardHit, "? 应匹配单个字符 create?rder → createOrder: " + wildcard);
        JsonObject noGap = tool("search_code",
                "{\"query\":\"create?Order\",\"include\":\"src/main/**\"}");
        assertEquals(0, noGap.get("total").getAsInt(), "? 不能匹配零个字符: " + noGap);
        for (JsonElement el : wildcard.getAsJsonArray("symbols")) {
            assertEquals(0, el.getAsJsonObject().getAsJsonArray("highlights").size(),
                    "通配符查询不返回高亮区间: " + el);
        }
        for (JsonElement el : wildcard.getAsJsonArray("chunks")) {
            assertEquals(0, el.getAsJsonObject().getAsJsonArray("highlights").size(),
                    "通配符查询不返回高亮区间: " + el);
        }

        // keyword 模式按字面量处理正则元字符：demoXOrderService 不应命中 demo.OrderService
        JsonObject literal = tool("search_code",
                "{\"query\":\"demoXOrderService\",\"include\":\"src/main/**\"}");
        assertEquals(0, literal.get("total").getAsInt(), literal.toString());
    }

    @Test
    void paginationCoversAllHitsWithoutDuplicates() throws Exception {
        JsonObject first = tool("search_code",
                "{\"query\":\"order\",\"include\":\"src/main/**\",\"limit\":1}");
        assertTrue(first.get("total_symbols").getAsInt() >= 2, "应至少有多个符号命中: " + first);
        assertTrue(first.get("total_chunks").getAsInt() >= 1, first.toString());
        assertEquals(1, first.get("limit").getAsInt(), first.toString());
        assertEquals(0, first.get("offset").getAsInt(), first.toString());
        assertEquals(1, first.get("returned_symbols").getAsInt(), first.toString());
        assertEquals(1, first.get("returned_chunks").getAsInt(), first.toString());
        assertEquals(1, first.get("returned_matches").getAsInt(), first.toString());
        assertEquals(3, first.get("returned").getAsInt(), first.toString());
        assertTrue(first.get("has_more").getAsBoolean(), first.toString());
        assertEquals(1, first.get("next_offset").getAsInt(), first.toString());

        Set<String> symbolKeys = new LinkedHashSet<>();
        Set<String> chunkKeys = new LinkedHashSet<>();
        Set<String> matchKeys = new LinkedHashSet<>();
        JsonObject page = first;
        int guard = 0;
        while (true) {
            for (JsonElement el : page.getAsJsonArray("symbols")) {
                JsonObject s = el.getAsJsonObject();
                String key = s.get("qualified_name").getAsString() + "@" + s.get("line").getAsInt();
                assertTrue(symbolKeys.add(key), "分页返回了重复符号: " + key);
            }
            for (JsonElement el : page.getAsJsonArray("chunks")) {
                JsonObject c = el.getAsJsonObject();
                String key = c.get("file").getAsString() + ":" + c.get("line").getAsInt()
                        + ":" + c.get("type").getAsString() + ":" + c.get("name").getAsString();
                assertTrue(chunkKeys.add(key), "分页返回了重复代码块: " + key);
            }
            for (JsonElement el : page.getAsJsonArray("matches")) {
                JsonObject m = el.getAsJsonObject();
                String key = m.get("file").getAsString() + ":" + m.get("line").getAsInt()
                        + ":" + m.get("column").getAsInt();
                assertTrue(matchKeys.add(key), "分页返回了重复行命中: " + key);
                assertEquals(m.get("file").getAsString() + ":" + m.get("line").getAsInt(),
                        m.get("file_line").getAsString(), m.toString());
                assertTrue("production".equals(m.get("scope").getAsString())
                        || "test".equals(m.get("scope").getAsString()), m.toString());
                assertTrue(m.get("line").getAsInt() >= 1 && m.get("column").getAsInt() >= 1, m.toString());
            }
            if (!page.get("has_more").getAsBoolean()) break;
            int next = page.get("next_offset").getAsInt();
            assertEquals(guard + 1, next, page.toString());
            assertTrue(++guard < 200, "分页未终止");
            page = tool("search_code", "{\"query\":\"order\",\"include\":\"src/main/**\",\"limit\":1,\"offset\":" + next + "}");
        }
        assertEquals(page.get("total_symbols").getAsInt(), symbolKeys.size(), "翻完所有页应得到全部符号命中");
        assertEquals(page.get("total_chunks").getAsInt(), chunkKeys.size(), "翻完所有页应得到全部代码块命中");
        assertEquals(page.get("total_matches").getAsInt(), matchKeys.size(), "翻完所有页应得到全部行命中");
        assertTrue(matchKeys.size() >= 1, "默认 source=all 应包含工作区文本行命中: " + page);
        assertEquals(page.get("total").getAsInt(), symbolKeys.size() + chunkKeys.size() + matchKeys.size(), page.toString());
        assertFalse(page.has("next_offset") && !page.get("next_offset").isJsonNull(), page.toString());
        assertTrue(symbolKeys.size() >= 2, "符号命中数: " + symbolKeys.size());
    }

    @Test
    void limitIsClampedAndInvalidArgumentsSurfaceReadableErrors() throws Exception {
        JsonObject clamped = tool("search_code",
                "{\"query\":\"order\",\"include\":\"src/main/**\",\"limit\":9999}");
        assertEquals(200, clamped.get("limit").getAsInt(), clamped.toString());

        JsonObject badRegex = rawCall("search_code", "{\"query\":\"(unclosed\",\"regex\":true}");
        assertTrue(badRegex.has("error"), badRegex.toString());
        assertTrue(badRegex.getAsJsonObject("error").get("message").getAsString().contains("正则表达式无效"), badRegex.toString());

        JsonObject emptyQuery = rawCall("search_code", "{\"query\":\"   \"}");
        assertTrue(emptyQuery.has("error"), emptyQuery.toString());
        assertTrue(emptyQuery.getAsJsonObject("error").get("message").getAsString().contains("query 不能为空"), emptyQuery.toString());

        JsonObject negOffset = rawCall("search_code", "{\"query\":\"order\",\"offset\":-1}");
        assertTrue(negOffset.has("error"), negOffset.toString());
        assertTrue(negOffset.getAsJsonObject("error").get("message").getAsString().contains("offset"), negOffset.toString());

        JsonObject zeroLimit = rawCall("search_code", "{\"query\":\"order\",\"limit\":0}");
        assertTrue(zeroLimit.has("error"), zeroLimit.toString());
        assertTrue(zeroLimit.getAsJsonObject("error").get("message").getAsString().contains("limit"), zeroLimit.toString());
    }

    // ==================== helpers ====================

    private boolean hasChunk(JsonObject response, String file, String scope) {
        for (JsonElement el : response.getAsJsonArray("chunks")) {
            JsonObject c = el.getAsJsonObject();
            if (file.equals(c.get("file").getAsString())) {
                assertEquals(scope, c.get("scope").getAsString(), c.toString());
                return true;
            }
        }
        return false;
    }

    private String invoke(String json) throws Exception {
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, json);
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    private JsonObject rawCall(String toolName, String argumentsJson) throws Exception {
        String request = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + toolName
                + "\",\"arguments\":" + (argumentsJson == null ? "{}" : argumentsJson) + "}}";
        String out = invoke(request);
        JsonObject response = null;
        for (String line : out.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject() && el.getAsJsonObject().has("id")
                        && el.getAsJsonObject().get("id").isJsonPrimitive()
                        && el.getAsJsonObject().get("id").getAsJsonPrimitive().isNumber()
                        && el.getAsJsonObject().get("id").getAsInt() == 7) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
                // 忽略与日志/通知交错的行
            }
        }
        assertNotNull(response, "未找到工具响应(" + toolName + "): " + out);
        return response;
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        JsonObject response = rawCall(name, argumentsJson);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }
}
