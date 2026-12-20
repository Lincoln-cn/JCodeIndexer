package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * search_config / find_dependencies：LIKE 字面量转义、真实 COUNT(*) total 与统一分页游标。
 */
class McpSearchDependencyPagingTest {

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
    Path projectDir;

    private PrintStream originalOut;
    private ByteArrayOutputStream outBuffer;
    private McpServer server;

    @BeforeEach
    void setUp() throws Exception {
        write("src/main/java/com/example/App.java", """
            package com.example;
            public class App {
                public void run() { }
            }
            """);
        write("pom.xml", """
            <?xml version="1.0" encoding="UTF-8"?>
            <project>
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>demo</artifactId>
                <version>1.0.0</version>
                <dependencies>
                    <dependency><groupId>com.example</groupId><artifactId>alpha-core</artifactId><version>1.0.0</version></dependency>
                    <dependency><groupId>com.example</groupId><artifactId>a_b-core</artifactId><version>1.0.0</version></dependency>
                    <dependency><groupId>com.example</groupId><artifactId>axb-core</artifactId><version>1.0.0</version></dependency>
                    <dependency><groupId>com.acme</groupId><artifactId>gamma</artifactId><version>2.0.0</version><scope>test</scope></dependency>
                </dependencies>
            </project>
            """);
        write("src/main/resources/application.yml", """
            app:
              name: demo
              percent: 100 percent
              under_score: x
            """);
        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    @Test
    void searchConfigTreatsPercentAsLiteralAndPagesWithRealTotal() throws Exception {
        waitForIndex();

        // 文件里没有任何字面量 '%' 或形如 app?name 的片段：
        // 未转义时 '%' / '_' 会被 LIKE 当通配符而命中全部 3 条（content 是整份 YAML），转义后应为 0 条。
        JsonObject percentLiteral = tool("search_config", "{\"query\":\"%\",\"limit\":20}");
        assertEquals(0, percentLiteral.get("total").getAsInt(), percentLiteral.toString());
        assertEquals(0, percentLiteral.getAsJsonArray("config_entries").size(), percentLiteral.toString());

        // app_name 里的 '_' 若当通配符可匹配 app.name；字面量匹配不应命中。
        JsonObject underscoreLiteral = tool("search_config", "{\"query\":\"app_name\",\"limit\":20}");
        assertEquals(0, underscoreLiteral.get("total").getAsInt(), underscoreLiteral.toString());

        // 键含 '_' 的真实查询仍按字面量命中（content 为整份文件，故该文件 3 条都命中）。
        JsonObject underScore = tool("search_config", "{\"query\":\"under_score\",\"limit\":20}");
        assertEquals(3, underScore.get("total").getAsInt(), underScore.toString());
        assertTrue(underScore.toString().contains("under_score"), underScore.toString());

        JsonObject p1 = tool("search_config", "{\"query\":\"\",\"limit\":1}");
        int total = p1.get("total").getAsInt();
        assertEquals(3, total, p1.toString());
        assertEquals(1, p1.getAsJsonArray("config_entries").size());
        assertTrue(p1.get("has_more").getAsBoolean());
        assertEquals(1, p1.get("next_offset").getAsInt());
        String key1 = p1.getAsJsonArray("config_entries").get(0).getAsJsonObject().get("key").getAsString();

        JsonObject p2 = tool("search_config", "{\"query\":\"\",\"limit\":1,\"offset\":" + p1.get("next_offset").getAsInt() + "}");
        assertEquals(total, p2.get("total").getAsInt(), "翻页时 total 必须保持真实总数: " + p2);
        assertEquals(1, p2.getAsJsonArray("config_entries").size());
        assertTrue(p2.get("has_more").getAsBoolean());
        assertEquals(2, p2.get("next_offset").getAsInt());
        String key2 = p2.getAsJsonArray("config_entries").get(0).getAsJsonObject().get("key").getAsString();
        assertNotEquals(key1, key2);
    }

    @Test
    void searchConfigRejectsBadTypeAndLimit() throws Exception {
        waitForIndex();
        // 工具参数异常时 McpServer 发 JSON-RPC error 对象（而不是 result.isError）。
        JsonObject badType = rawTool("search_config", "{\"query\":\"\",\"config_type\":\"xml\"}");
        assertTrue(badType.has("error"), badType.toString());
        assertTrue(badType.getAsJsonObject("error").get("message").getAsString().contains("config_type"), badType.toString());

        JsonObject badLimit = rawTool("search_config", "{\"query\":\"\",\"limit\":-1}");
        assertTrue(badLimit.has("error"), badLimit.toString());
        assertTrue(badLimit.getAsJsonObject("error").get("message").getAsString().contains("limit"), badLimit.toString());
    }

    @Test
    void findDependenciesEscapesUnderscoreAndSupportsPaging() throws Exception {
        waitForIndex();

        JsonObject literal = tool("find_dependencies", "{\"query\":\"a_b\",\"limit\":20}");
        JsonArray deps = literal.getAsJsonArray("dependencies");
        assertEquals(1, literal.get("total").getAsInt(), literal.toString());
        assertEquals(1, deps.size(), literal.toString());
        assertEquals("a_b-core", deps.get(0).getAsJsonObject().get("artifact_id").getAsString());

        JsonObject p1 = tool("find_dependencies", "{\"query\":\"*\",\"limit\":1}");
        assertEquals(4, p1.get("total").getAsInt(), p1.toString());
        assertEquals(1, p1.getAsJsonArray("dependencies").size());
        assertTrue(p1.get("has_more").getAsBoolean());
        assertEquals(1, p1.get("next_offset").getAsInt());

        JsonObject p4 = tool("find_dependencies", "{\"query\":\"*\",\"limit\":1,\"offset\":3}");
        assertEquals(4, p4.get("total").getAsInt(), p4.toString());
        assertEquals(1, p4.getAsJsonArray("dependencies").size());
        assertFalse(p4.get("has_more").getAsBoolean(), p4.toString());

        JsonObject badType = rawTool("find_dependencies", "{\"query\":\"*\",\"dep_type\":\"npm\"}");
        assertTrue(badType.has("error"), badType.toString());
        assertTrue(badType.getAsJsonObject("error").get("message").getAsString().contains("dep_type"), badType.toString());
    }

    private void write(String relativePath, String content) throws Exception {
        Path file = projectDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private JsonObject rawTool(String name, String argumentsJson) throws Exception {
        String request = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name
            + "\",\"arguments\":" + (argumentsJson == null ? "{}" : argumentsJson) + "}}";
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, request);
        String out = outBuffer.toString(StandardCharsets.UTF_8);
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
            }
        }
        assertNotNull(response, "未找到工具响应(" + name + "): " + out);
        return response;
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        JsonObject response = rawTool(name, argumentsJson);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        JsonArray content = result.getAsJsonArray("content");
        String text = content.get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private void waitForIndex() throws Exception {
        JsonObject status = tool("index_status", "{}");
        if (isIdleAndIndexed(status)) return;
        if (!hasActiveJob(status)) {
            JsonObject accepted = tool("reindex", "{}");
            assertEquals("accepted", accepted.get("status").getAsString(), accepted.toString());
        }
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = tool("index_status", "{}");
            String jobStatus = jobStatus(status);
            if ("failed".equals(jobStatus)) fail("后台索引失败: " + status);
            if (("succeeded".equals(jobStatus) || jobStatus == null) && isIdleAndIndexed(status)) return;
            Thread.sleep(100);
        }
        fail("等待后台索引超时: " + status);
    }

    private static boolean hasActiveJob(JsonObject status) {
        if (!status.has("job") || !status.get("job").isJsonObject()) return false;
        String s = jobStatus(status);
        return "queued".equals(s) || "running".equals(s);
    }

    private static String jobStatus(JsonObject status) {
        if (status.has("job") && status.get("job").isJsonObject()) {
            JsonElement job = status.get("job");
            if (job.getAsJsonObject().has("status")) return job.getAsJsonObject().get("status").getAsString();
        }
        return null;
    }

    private static boolean isIdleAndIndexed(JsonObject status) {
        return status.has("symbols") && status.get("symbols").getAsInt() > 0
            && !(status.has("indexing") && status.get("indexing").getAsBoolean());
    }
}
