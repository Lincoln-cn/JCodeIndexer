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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MCP 端到端：search_code 默认覆盖工作区文本（空索引也可检索）、source 选择语料、search_all_projects
 * 复用同一检索引擎，以及 health / list_projects 的索引就绪度字段（state/indexing/notice/index_notice）。
 */
class McpWorkspaceSearchAndReadinessTest {

    private static final Method HANDLE_MESSAGE;

    static {
        try {
            HANDLE_MESSAGE = McpServer.class.getDeclaredMethod("handleMessage", String.class);
            HANDLE_MESSAGE.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TempDir
    Path tempDir;

    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        if (originalOut != null) System.setOut(originalOut);
    }

    // ==================== helpers ====================

    private void write(Path root, String rel, String content) throws Exception {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private void startServer(Config config) {
        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        server = new McpServer(config);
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

    private static List<String> keys(JsonArray array) {
        List<String> out = new ArrayList<>();
        for (JsonElement el : array) out.add(el.getAsJsonObject().get("name").getAsString());
        return out;
    }

    private static void assertMatchEntry(JsonObject m) {
        assertNotNull(m.get("file").getAsString());
        assertTrue(m.get("line").getAsInt() >= 1, m.toString());
        assertTrue(m.get("column").getAsInt() >= 1, m.toString());
        assertEquals(m.get("file").getAsString() + ":" + m.get("line").getAsInt(),
                m.get("file_line").getAsString(), m.toString());
        assertTrue("production".equals(m.get("scope").getAsString()) || "test".equals(m.get("scope").getAsString()), m.toString());
        assertNotNull(m.get("text"));
    }

    private Config singleConfig(Path root) {
        Config config = new Config();
        config.setProjectRoot(root);
        config.setDataDir(root.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        // 本测试验证空索引的静态查询结果与提示，关闭工具入口的自动后台刷新
        config.setAutoRefresh(false);
        return config;
    }

    // ==================== tests ====================

    @Test
    void searchCodeFindsWorkspaceTextEvenWhenIndexIsEmptyAndReportsReadiness() throws Exception {
        write(tempDir, "src/main/java/demo/OrderService.java", String.join("\n",
                "package demo;",
                "public class OrderService {",
                "    public String ledger() { return \"ledger of production\"; }",
                "}") + "\n");
        write(tempDir, "src/test/java/demo/OrderServiceTest.java", String.join("\n",
                "package demo;",
                "class OrderServiceTest {",
                "    void ledgerTest() { assertEquals(\"ledger\", \"ledger\"); }",
                "}") + "\n");
        write(tempDir, "target/generated/Gen.java", "class Gen { String ledger = \"ignored\"; }\n");
        startServer(singleConfig(tempDir));

        JsonObject all = tool("search_code", "{\"query\":\"ledger\"}");
        assertEquals("all", all.get("source").getAsString(), all.toString());
        assertEquals(0, all.get("total_symbols").getAsInt(), "索引为空，符号命中应为 0");
        assertEquals(0, all.get("total_chunks").getAsInt(), "索引为空，代码块命中应为 0");
        assertEquals(2, all.get("total_matches").getAsInt(), "工作区文本应命中生产 1 行 + 测试 1 行: " + all);
        assertEquals(2, all.get("total").getAsInt(), all.toString());
        assertEquals(2, all.get("returned_matches").getAsInt(), all.toString());
        assertEquals(2, all.get("returned").getAsInt(), all.toString());
        assertEquals(0, all.get("returned_symbols").getAsInt(), all.toString());
        assertEquals(0, all.get("returned_chunks").getAsInt(), all.toString());
        assertFalse(all.get("has_more").getAsBoolean(), all.toString());
        assertFalse(all.has("next_offset") && !all.get("next_offset").isJsonNull(), all.toString());
        assertEquals("substring", all.get("mode").getAsString(), all.toString());
        assertEquals("local_scan", all.get("scan").getAsString(), all.toString());

        JsonArray matches = all.getAsJsonArray("matches");
        assertEquals(2, matches.size(), all.toString());
        JsonObject prod = matches.get(0).getAsJsonObject();
        assertMatchEntry(prod);
        assertEquals("src/main/java/demo/OrderService.java", prod.get("file").getAsString());
        assertEquals(3, prod.get("line").getAsInt());
        assertEquals("production", prod.get("scope").getAsString());
        assertEquals("    public String ledger() { return \"ledger of production\"; }", prod.get("text").getAsString(),
                "同一行出现两次也只记一个匹配，text 为整行");
        assertEquals("test", matches.get(1).getAsJsonObject().get("scope").getAsString());
        assertEquals("src/test/java/demo/OrderServiceTest.java", matches.get(1).getAsJsonObject().get("file").getAsString());
        for (JsonElement el : matches) {
            assertNotEquals("target/generated/Gen.java", el.getAsJsonObject().get("file").getAsString(),
                    "默认排除目录不应出现在工作区命中中");
        }

        JsonObject byScope = all.getAsJsonObject("by_scope");
        assertEquals(1, byScope.get("production").getAsInt(), all.toString());
        assertEquals(1, byScope.get("test").getAsInt(), all.toString());
        assertEquals(all.get("total").getAsInt(), byScope.get("production").getAsInt() + byScope.get("test").getAsInt());

        List<String> sources = new ArrayList<>();
        for (JsonElement el : all.getAsJsonArray("sources")) sources.add(el.getAsString());
        assertEquals(List.of("index", "files"), sources, all.toString());

        JsonObject scan = all.getAsJsonObject("workspace_scan");
        assertEquals(2, scan.get("files_scanned").getAsInt(), all.toString());
        assertEquals(0, scan.get("files_skipped_large").getAsInt(), all.toString());
        assertEquals(0, scan.get("files_skipped_binary").getAsInt(), all.toString());
        assertEquals(0, scan.get("files_skipped_unreadable").getAsInt(), all.toString());
        assertTrue(scan.get("bytes_scanned").getAsLong() > 0, all.toString());
        assertFalse(scan.get("truncated").getAsBoolean(), all.toString());
        assertEquals("none", scan.get("stop_reason").getAsString(), all.toString());

        // 空索引的提示必须显式出现在查询结果中，避免把空结果误读为“没有代码/没有调用”
        JsonObject notice = all.getAsJsonObject("index_notice");
        assertEquals("empty", notice.get("state").getAsString(), all.toString());
        assertEquals("none", notice.get("detection").getAsString(), all.toString());
        assertTrue(notice.get("message").getAsString().contains("索引为空"), all.toString());
        assertTrue(notice.get("message").getAsString().contains("reindex"), all.toString());

        // source=index：只看索引（此时为空），不触碰工作区
        JsonObject indexOnly = tool("search_code", "{\"query\":\"ledger\",\"source\":\"index\"}");
        assertEquals("index", indexOnly.get("source").getAsString(), indexOnly.toString());
        assertEquals(0, indexOnly.get("total").getAsInt(), indexOnly.toString());
        assertEquals(0, indexOnly.get("total_matches").getAsInt());
        assertEquals(0, indexOnly.getAsJsonArray("matches").size());
        assertEquals(List.of("index"), List.of(indexOnly.getAsJsonArray("sources").get(0).getAsString()));
        assertEquals(0, indexOnly.getAsJsonObject("workspace_scan").get("files_scanned").getAsInt());
        assertEquals("empty", indexOnly.getAsJsonObject("index_notice").get("state").getAsString());

        // source=files + 分页：limit=1 时只返回第一条，但 total_matches 为精确总数
        JsonObject firstPage = tool("search_code", "{\"query\":\"ledger\",\"source\":\"files\",\"limit\":1}");
        assertEquals("files", firstPage.get("source").getAsString());
        assertEquals(1, firstPage.getAsJsonArray("matches").size(), firstPage.toString());
        assertEquals(1, firstPage.get("returned_matches").getAsInt(), firstPage.toString());
        assertEquals(2, firstPage.get("total_matches").getAsInt(), firstPage.toString());
        assertEquals(2, firstPage.get("total").getAsInt(), firstPage.toString());
        assertTrue(firstPage.get("has_more").getAsBoolean(), firstPage.toString());
        assertEquals(1, firstPage.get("next_offset").getAsInt(), firstPage.toString());
        assertEquals(2, firstPage.getAsJsonObject("by_scope").get("production").getAsInt()
                + firstPage.getAsJsonObject("by_scope").get("test").getAsInt(), firstPage.toString());
        assertEquals(0, firstPage.get("total_symbols").getAsInt());
        assertEquals(0, firstPage.get("total_chunks").getAsInt());
        List<String> fileSources = new ArrayList<>();
        for (JsonElement el : firstPage.getAsJsonArray("sources")) fileSources.add(el.getAsString());
        assertEquals(List.of("files"), fileSources, firstPage.toString());

        JsonObject badSource = rawCall("search_code", "{\"query\":\"ledger\",\"source\":\"everything\"}");
        assertTrue(badSource.has("error"), badSource.toString());
        assertTrue(badSource.getAsJsonObject("error").get("message").getAsString().contains("source 只能是"),
                badSource.toString());

        // health：顶层与环境一致的就绪度汇总 + 每个项目的 state/indexing/notice/index_notice
        JsonObject health = tool("health", "{}");
        assertEquals("ok", health.get("status").getAsString(), health.toString());
        assertEquals(1, health.get("projects").getAsInt(), health.toString());
        assertEquals(0, health.get("ready_projects").getAsInt(), health.toString());
        assertEquals(1, health.get("empty_projects").getAsInt(), health.toString());
        assertEquals(0, health.get("stale_projects").getAsInt(), health.toString());
        assertEquals(0, health.get("indexing_projects").getAsInt(), health.toString());
        JsonObject stat = health.getAsJsonArray("project_stats").get(0).getAsJsonObject();
        assertEquals("empty", stat.get("state").getAsString(), health.toString());
        assertFalse(stat.get("indexing").getAsBoolean(), health.toString());
        assertTrue(stat.get("notice").getAsString().contains("索引为空"), health.toString());
        assertEquals("empty", stat.getAsJsonObject("index_notice").get("state").getAsString(), health.toString());
        assertEquals(0, stat.get("symbols").getAsInt(), health.toString());
        assertEquals(0, stat.get("files").getAsInt(), health.toString());
    }

    @Test
    void freshIndexedProjectIsReadyAndAddsNoNotice() throws Exception {
        write(tempDir, "src/main/java/demo/OrderService.java", String.join("\n",
                "package demo;",
                "public class OrderService {",
                "    public String ledger() { return \"ledger\"; }",
                "}") + "\n");
        Config config = singleConfig(tempDir);
        DatabaseManager db = new DatabaseManager(config.getDbPath());
        try {
            db.initialize();
            StorageService storage = new StorageService(db);
            new Indexer(config, storage, db).index();
            storage.close();
        } finally {
            db.close();
        }
        startServer(config);

        JsonObject health = tool("health", "{}");
        assertEquals(1, health.get("ready_projects").getAsInt(), health.toString());
        assertEquals(0, health.get("empty_projects").getAsInt(), health.toString());
        assertEquals(0, health.get("stale_projects").getAsInt(), health.toString());
        JsonObject stat = health.getAsJsonArray("project_stats").get(0).getAsJsonObject();
        assertEquals("fresh", stat.get("state").getAsString(), health.toString());
        assertFalse(stat.get("indexing").getAsBoolean(), health.toString());
        assertEquals("", stat.get("notice").getAsString(), health.toString());
        assertFalse(stat.has("index_notice"), health.toString());
        assertTrue(stat.get("symbols").getAsInt() >= 1, health.toString());

        JsonObject found = tool("search_code", "{\"query\":\"ledger\",\"include\":\"src/main/**\"}");
        assertEquals("all", found.get("source").getAsString(), found.toString());
        assertTrue(found.get("total_chunks").getAsInt() >= 1, "索引代码块应命中: " + found);
        assertEquals(1, found.get("total_matches").getAsInt(), "工作区行命中同样生效: " + found);
        assertEquals(found.get("total_symbols").getAsInt() + found.get("total_chunks").getAsInt()
                + found.get("total_matches").getAsInt(), found.get("total").getAsInt(), found.toString());
        assertFalse(found.has("index_notice"), "fresh 且未在索引时不应附加 index_notice: " + found);
    }

    @Test
    void searchAllProjectsUsesSameEngineAndFlagsUnreadyProjects() throws Exception {
        Path rootA = tempDir.resolve("projects/alpha");
        Path rootB = tempDir.resolve("projects/beta");
        write(rootA, "src/main/java/a/AlphaService.java",
                "package a;\npublic class AlphaService {\n    String token = \"alpha_token\";\n}\n");
        write(rootB, "src/main/java/b/BetaService.java",
                "package b;\npublic class BetaService {\n    String token = \"beta_token\";\n}\n");
        write(rootB, "src/test/java/b/BetaServiceTest.java",
                "package b;\nclass BetaServiceTest {\n    String token = \"test_token\";\n}\n");

        Config config = new Config();
        config.setDataDir(tempDir.resolve("workspace/.jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false);
        config.setProjects(List.of(new Config.Project("alpha", rootA), new Config.Project("beta", rootB)));
        startServer(config);

        JsonObject listed = tool("list_projects", "{}");
        assertEquals(2, listed.get("total").getAsInt(), listed.toString());
        assertEquals("alpha", listed.get("default_project").getAsString(), listed.toString());
        assertEquals(0, listed.get("ready").getAsInt(), listed.toString());
        assertEquals(2, listed.get("not_ready").getAsInt(), listed.toString());
        for (JsonElement el : listed.getAsJsonArray("projects")) {
            JsonObject p = el.getAsJsonObject();
            assertEquals("empty", p.get("state").getAsString(), p.toString());
            assertFalse(p.get("indexing").getAsBoolean(), p.toString());
            assertFalse(p.get("notice").getAsString().isEmpty(), p.toString());
            assertEquals("empty", p.getAsJsonObject("index_notice").get("state").getAsString(), p.toString());
        }

        JsonObject health = tool("health", "{}");
        assertEquals(2, health.get("projects").getAsInt(), health.toString());
        assertEquals(0, health.get("ready_projects").getAsInt(), health.toString());
        assertEquals(2, health.get("empty_projects").getAsInt(), health.toString());
        assertEquals(0, health.get("stale_projects").getAsInt(), health.toString());
        for (JsonElement el : health.getAsJsonArray("project_stats")) {
            JsonObject stat = el.getAsJsonObject();
            assertEquals("empty", stat.get("state").getAsString(), stat.toString());
            assertTrue(stat.get("notice").getAsString().contains("索引为空"), stat.toString());
            assertTrue(stat.has("index_notice"), stat.toString());
        }

        // 跨项目搜索：与 search_code 共用引擎，两个空索引项目都能搜到工作区文本
        JsonObject filesOnly = tool("search_all_projects", "{\"query\":\"token\",\"source\":\"files\"}");
        assertEquals(2, filesOnly.get("projects_total").getAsInt(), filesOnly.toString());
        assertEquals(2, filesOnly.get("projects_searched").getAsInt(), filesOnly.toString());
        assertEquals(0, filesOnly.getAsJsonArray("errors").size(), filesOnly.toString());
        assertEquals(3, filesOnly.get("total").getAsInt(), filesOnly.toString());
        assertEquals(3, filesOnly.get("returned").getAsInt(), filesOnly.toString());
        JsonArray results = filesOnly.getAsJsonArray("results");
        assertEquals(2, results.size(), filesOnly.toString());
        JsonObject alpha = results.get(0).getAsJsonObject();
        JsonObject beta = results.get(1).getAsJsonObject();
        assertEquals("alpha", alpha.get("project").getAsString(), alpha.toString());
        assertEquals("beta", beta.get("project").getAsString(), beta.toString());
        assertEquals(1, alpha.get("total_matches").getAsInt(), alpha.toString());
        assertEquals(2, beta.get("total_matches").getAsInt(), beta.toString());
        assertEquals(10, alpha.get("limit").getAsInt(), "search_all_projects 省略 limit 时默认 10: " + alpha);
        assertEquals(10, beta.get("limit").getAsInt(), "search_all_projects 省略 limit 时默认 10: " + beta);
        assertEquals(1, beta.getAsJsonObject("by_scope").get("test").getAsInt(), beta.toString());
        assertEquals(1, beta.getAsJsonObject("by_scope").get("production").getAsInt(), beta.toString());
        JsonObject alphaMatch = alpha.getAsJsonArray("matches").get(0).getAsJsonObject();
        assertMatchEntry(alphaMatch);
        assertEquals("src/main/java/a/AlphaService.java", alphaMatch.get("file").getAsString());
        assertEquals("production", alphaMatch.get("scope").getAsString());
        assertEquals("files", alpha.get("source").getAsString(), alpha.toString());
        assertEquals(List.of("files"), List.of(alpha.getAsJsonArray("sources").get(0).getAsString()), alpha.toString());
        assertTrue(alpha.getAsJsonObject("workspace_scan").has("truncated"), alpha.toString());
        assertEquals("empty", alpha.getAsJsonObject("index_notice").get("state").getAsString(), alpha.toString());
        assertEquals("empty", beta.getAsJsonObject("index_notice").get("state").getAsString(), beta.toString());
        assertFalse(alpha.has("error"), alpha.toString());

        // 正则 + include + source=all：每个项目只保留生产代码
        JsonObject mainOnly = tool("search_all_projects",
                "{\"query\":\"toke[n]\",\"regex\":true,\"include\":\"src/main/**\",\"source\":\"all\"}");
        assertEquals(2, mainOnly.get("total").getAsInt(), mainOnly.toString());
        assertEquals(0, mainOnly.getAsJsonArray("errors").size(), mainOnly.toString());
        for (JsonElement el : mainOnly.getAsJsonArray("results")) {
            JsonObject r = el.getAsJsonObject();
            assertEquals(1, r.get("total_matches").getAsInt(), r.toString());
            assertEquals(0, r.getAsJsonObject("by_scope").get("test").getAsInt(), r.toString());
            assertFalse(r.get("matches").getAsJsonArray().isEmpty(), r.toString());
        }

        // include 指向默认排除目录：应为空而不是“全仓库命中”
        JsonObject targetOnly = tool("search_all_projects",
                "{\"query\":\"token\",\"include\":\"target/**\",\"source\":\"files\"}");
        assertEquals(0, targetOnly.get("total").getAsInt(), targetOnly.toString());

        // 某个项目级错误不应让整个跨项目查询失败：只见于 errors 与该项目的 error 字段
        JsonObject badSource = tool("search_all_projects", "{\"query\":\"token\",\"source\":\"bogus\"}");
        assertEquals(0, badSource.get("projects_searched").getAsInt(), badSource.toString());
        assertEquals(2, badSource.getAsJsonArray("errors").size(), badSource.toString());
        assertEquals(0, badSource.get("total").getAsInt(), badSource.toString());
        for (JsonElement el : badSource.getAsJsonArray("results")) {
            JsonObject r = el.getAsJsonObject();
            assertTrue(r.has("error"), r.toString());
            assertTrue(r.get("error").getAsString().contains("source 只能是"), r.toString());
        }
    }

    @Test
    void registeredToolSchemasExposeNewSearchAndReadinessFields() throws Exception {
        startServer(singleConfig(tempDir));
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
        String out = outBuffer.toString(StandardCharsets.UTF_8);
        // 逐行解析，找到 id=1 的响应
        JsonObject response = null;
        for (String line : out.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject() && el.getAsJsonObject().has("id")
                        && el.getAsJsonObject().get("id").isJsonPrimitive()
                        && el.getAsJsonObject().get("id").getAsJsonPrimitive().isNumber()
                        && el.getAsJsonObject().get("id").getAsInt() == 1) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
                // 忽略非 JSON 行
            }
        }
        assertNotNull(response, "未找到 tools/list 响应: " + out);
        JsonArray tools = response.getAsJsonObject("result").getAsJsonArray("tools");
        JsonObject searchCode = null;
        JsonObject health = null;
        for (JsonElement el : tools) {
            JsonObject t = el.getAsJsonObject();
            if ("search_code".equals(t.get("name").getAsString())) searchCode = t;
            if ("health".equals(t.get("name").getAsString())) health = t;
        }
        assertNotNull(searchCode, out);
        JsonObject searchProps = searchCode.getAsJsonObject("inputSchema").getAsJsonObject("properties");
        assertTrue(searchProps.has("source"), searchCode.toString());
        assertEquals("all", searchProps.getAsJsonObject("source").get("default").getAsString(), searchCode.toString());
        for (String key : List.of("query", "regex", "include", "exclude", "offset", "limit")) {
            assertTrue(searchProps.has(key), "search_code 应保留参数 " + key + ": " + searchCode);
        }
        assertTrue(searchCode.get("description").getAsString().contains("matches"), searchCode.toString());
        assertTrue(searchCode.get("description").getAsString().contains("workspace_scan"), searchCode.toString());
        assertNotNull(health, out);
        assertTrue(health.get("description").getAsString().contains("state"), health.toString());
        // 单项目模式：list_projects/search_all_projects 不注册
        List<String> names = keys(tools);
        assertFalse(names.contains("list_projects"), "单项目模式不应注册 list_projects");
        assertFalse(names.contains("search_all_projects"), "单项目模式不应注册 search_all_projects");
        assertTrue(names.contains("search_code"));
    }
}
