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
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心 #13：多项目模式不再静默使用配置里的第一个项目，所有业务工具必须显式给 project。
 */
class McpProjectRequiredTest {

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
    private Path rootA;
    private Path rootB;

    @BeforeEach
    void setUp() throws Exception {
        originalOut = System.out;
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        rootA = tempDir.resolve("alpha");
        rootB = tempDir.resolve("beta");
        write(rootA, "src/main/java/demo/AlphaController.java", """
            package demo;
            public class AlphaController {
                public String alphaPing() { return "alpha"; }
            }
            """);
        write(rootB, "src/main/java/demo/BetaService.java", """
            package demo;
            public class BetaService {
                public String betaPing() { return "beta"; }
            }
            """);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private void write(Path root, String relative, String content) throws Exception {
        Path p = root.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private void start(String profile) throws Exception {
        if (server != null) server.shutdown();
        outBuffer.reset();
        Config config = new Config();
        config.setDataDir(tempDir.resolve("workspace/.jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false);
        config.setToolProfile(profile);
        config.setProjects(List.of(new Config.Project("alpha", rootA), new Config.Project("beta", rootB)));
        server = new McpServer(config);
        // 初始化握手，之后按 MCP 协议发请求。
        HANDLE_MESSAGE.invoke(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
    }

    private JsonObject rpc(String method, String paramsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 19);
        request.addProperty("method", method);
        request.add("params", JsonParser.parseString(paramsJson));
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, request.toString());
        String out = outBuffer.toString(StandardCharsets.UTF_8);
        JsonObject response = null;
        for (String line : out.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                JsonElement el = JsonParser.parseString(line.trim());
                if (el.isJsonObject() && el.getAsJsonObject().has("id")
                    && el.getAsJsonObject().get("id").isJsonPrimitive()
                    && el.getAsJsonObject().get("id").getAsJsonPrimitive().isNumber()
                    && el.getAsJsonObject().get("id").getAsInt() == 19) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
            }
        }
        assertNotNull(response, "未找到响应: " + out);
        return response;
    }

    private JsonObject callRaw(String name, String argsJson) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", JsonParser.parseString(argsJson == null ? "{}" : argsJson));
        return rpc("tools/call", params.toString());
    }

    private JsonObject tool(String name, String argsJson) throws Exception {
        JsonObject response = callRaw(name, argsJson);
        assertFalse(response.has("error"), "工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        assertFalse(result.has("isError") && result.get("isError").getAsBoolean(), "工具返回错误(" + name + "): " + result);
        return JsonParser.parseString(result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
    }

    private String errorText(JsonObject response) {
        if (response.has("error")) return response.getAsJsonObject("error").toString();
        return response.toString();
    }

    @Test
    void businessToolsRejectMissingNullBlankProjectWhileExplicitProjectWorks() throws Exception {
        start("core");
        for (String args : new String[]{"{}", "{\"project\":null}", "{\"project\":\"   \"}"}) {
            JsonObject missing = callRaw("jcode_routes", args);
            String text = errorText(missing);
            assertTrue(text.contains("PROJECT_REQUIRED"), "缺少 project 必须拒绝: " + text);
            assertTrue(text.contains("alpha") && text.contains("beta"), "错误应列出可用项目: " + text);
        }
        JsonObject precheckMissing = callRaw("jcode_impact", "{\"mode\":\"precheck\",\"name\":\"alphaPing\"}");
        assertTrue(errorText(precheckMissing).contains("PROJECT_REQUIRED"), errorText(precheckMissing));
        assertFalse(precheckMissing.toString().contains("改动前体检"), "缺 project 不得已经生成体检结论");

        JsonObject explicit = tool("jcode_routes", "{\"project\":\"beta\",\"query\":\"/none\"}");
        assertTrue(explicit.has("answer") && explicit.has("index"), explicit.toString());
        assertFalse(explicit.get("answer").getAsString().contains("alpha"), explicit.toString());

        JsonObject unknown = callRaw("jcode_routes", "{\"project\":\"gamma\"}");
        assertTrue(errorText(unknown).contains("项目不存在: gamma"), errorText(unknown));
    }

    @Test
    void missingProjectIsInvalidParamsErrorNotInternalFailure() throws Exception {
        start("core");
        for (String args : new String[]{"{}", "{\"project\":null}", "{\"project\":\"   \"}"}) {
            JsonObject response = callRaw("jcode_index", args);
            JsonObject error = response.getAsJsonObject("error");
            assertNotNull(error, "缺少 project 必须返回 JSON-RPC error: " + response);
            assertEquals(-32602, error.get("code").getAsInt(), "参数错误应返回 -32602: " + response);
            String message = error.get("message").getAsString();
            assertTrue(message.contains("PROJECT_REQUIRED"), message);
            assertTrue(message.contains("alpha") && message.contains("beta"), message);
            assertFalse(message.contains("Tool execution failed"), "参数错误不得伪装成 -32603 执行失败: " + message);
            JsonObject data = error.getAsJsonObject("data");
            assertNotNull(data, "错误应带 data: " + response);
            assertEquals("PROJECT_REQUIRED", data.get("code").getAsString(), response.toString());
            JsonArray available = data.getAsJsonArray("available_projects");
            List<String> names = new ArrayList<>();
            available.forEach(e -> names.add(e.getAsString()));
            assertTrue(names.contains("alpha") && names.contains("beta"), response.toString());
        }
        JsonObject explicit = tool("jcode_index", "{\"project\":\"beta\"}");
        assertTrue(explicit.has("report"), explicit.toString());

        start("full");
        JsonObject legacyMissing = callRaw("search_symbols", "{\"query\":\"alpha\"}");
        JsonObject legacyError = legacyMissing.getAsJsonObject("error");
        assertNotNull(legacyError, legacyMissing.toString());
        assertEquals(-32602, legacyError.get("code").getAsInt(), "full 档参数错误也应是 -32602: " + legacyMissing);
        assertTrue(legacyError.get("message").getAsString().contains("PROJECT_REQUIRED"), legacyMissing.toString());
    }

    @Test
    void fullLegacySearchAlsoRequiresProjectAndSchemasAdvertiseIt() throws Exception {
        start("core");
        JsonObject coreList = rpc("tools/list", "{}");
        JsonArray coreTools = coreList.getAsJsonObject("result").getAsJsonArray("tools");
        List<String> names = new ArrayList<>();
        for (JsonElement e : coreTools) {
            JsonObject t = e.getAsJsonObject();
            String name = t.get("name").getAsString();
            names.add(name);
            JsonObject schema = t.getAsJsonObject("inputSchema");
            JsonObject props = schema.getAsJsonObject("properties");
            if ("jcode_index".equals(name)) {
                assertTrue(props.has("project"), "jcode_index 多项目下应接受可选 project: " + schema);
            } else {
                assertTrue(props.has("project"), "core facade " + name + " 必须声明 project: " + schema);
                assertNotNull(props.getAsJsonObject("project").get("description"), schema.toString());
                assertTrue(props.getAsJsonObject("project").get("description").getAsString().contains("多项目模式下必需"), schema.toString());
            }
        }
        assertEquals(6, names.size(), names.toString());

        start("full");
        for (String args : new String[]{"{\"query\":\"alpha\"}", "{\"query\":\"alpha\",\"project\":null}", "{\"query\":\"alpha\",\"project\":\"  \"}"}) {
            JsonObject missing = callRaw("search_symbols", args);
            String text = errorText(missing);
            assertTrue(text.contains("PROJECT_REQUIRED"), "search_symbols 缺少 project 必须拒绝: " + text);
            assertFalse(missing.toString().contains("results"), "拒绝时不得返回任何项目的命中: " + text);
        }
        JsonObject list = tool("list_projects", "{}");
        assertTrue(list.toString().contains("alpha") && list.toString().contains("beta"), list.toString());
        assertEquals("alpha", list.has("default_project") ? list.get("default_project").getAsString() : "", list.toString());

        JsonObject fullList = rpc("tools/list", "{}");
        JsonObject search = null;
        for (JsonElement e : fullList.getAsJsonObject("result").getAsJsonArray("tools")) {
            if ("search_symbols".equals(e.getAsJsonObject().get("name").getAsString())) search = e.getAsJsonObject();
        }
        assertNotNull(search, "full 档应保留 search_symbols");
        JsonObject schema = search.getAsJsonObject("inputSchema");
        assertTrue(schema.getAsJsonObject("properties").has("project"), schema.toString());
        assertTrue(schema.getAsJsonArray("required").toString().contains("project"), "多项目下 search_symbols required 应包含 project: " + schema);
    }

    @Test
    void singleProjectModeKeepsDefaultProjectCompatibility() throws Exception {
        if (server != null) server.shutdown();
        outBuffer.reset();
        Config config = new Config();
        config.setProjectRoot(rootA);
        config.setDataDir(rootA.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false);
        config.setToolProfile("core");
        server = new McpServer(config);
        HANDLE_MESSAGE.invoke(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
        JsonObject r = tool("jcode_routes", "{}");
        assertTrue(r.has("answer") && r.has("index"), r.toString());
        JsonArray tools = rpc("tools/list", "{}").getAsJsonObject("result").getAsJsonArray("tools");
        JsonObject routes = null;
        for (JsonElement e : tools) if ("jcode_routes".equals(e.getAsJsonObject().get("name").getAsString())) routes = e.getAsJsonObject();
        assertNotNull(routes);
        assertFalse(routes.getAsJsonObject("inputSchema").has("required"), "单项目下不应强制 project");
    }

    @Test
    void projectPathAndUniqueDirectoryNameResolveToCanonicalAlias() throws Exception {
        Path rootC = tempDir.resolve("gamma/alpha");
        write(rootC, "src/main/java/demo/GammaService.java", """
            package demo;
            public class GammaService {
                public String gammaPing() { return "gamma"; }
            }
            """);
        if (server != null) server.shutdown();
        outBuffer.reset();
        Config config = new Config();
        config.setDataDir(tempDir.resolve("workspace-alias/.jindexer"));
        config.setWatchEnabled(false);
        config.setAutoIndexOnStart(false);
        config.setAutoRefresh(false);
        config.setToolProfile("core");
        // 别名与目录名刻意不同：alpha-dir -> core-api、beta -> worker、嵌套 alpha -> gamma
        config.setProjects(List.of(
            new Config.Project("core-api", rootA),
            new Config.Project("worker", rootB),
            new Config.Project("gamma", rootC)));
        server = new McpServer(config);
        HANDLE_MESSAGE.invoke(server, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");

        // 绝对路径（反斜杠由 Gson 正确转义）应落到配置别名，而不是把项目路径当作未知项目名。
        JsonObject byPath = tool("jcode_routes", "{\"project\":" + new com.google.gson.Gson().toJson(rootB.toString()) + "}");
        JsonObject pathIndex = byPath.getAsJsonObject("index");
        assertEquals("worker", pathIndex.get("project").getAsString(), byPath.toString());
        assertEquals(rootB.toAbsolutePath().normalize().toString().replace('\\', '/'), pathIndex.get("project_root").getAsString(), byPath.toString());

        // 唯一目录名（beta 不属于任何别名）仅在唯一匹配时解析为 worker。
        JsonObject byDir = tool("jcode_routes", "{\"project\":\"beta\"}");
        assertEquals("worker", byDir.getAsJsonObject("index").get("project").getAsString(), byDir.toString());

        // 唯一相对路径后缀（gamma/alpha）只命中 gamma，不模糊命中 core-api 的 alpha。
        JsonObject bySuffix = tool("jcode_routes", "{\"project\":\"gamma/alpha\"}");
        assertEquals("gamma", bySuffix.getAsJsonObject("index").get("project").getAsString(), bySuffix.toString());
        JsonObject byParentSuffix = tool("jcode_routes", "{\"project\":" + new com.google.gson.Gson().toJson(tempDir.getFileName() + "/beta") + "}");
        assertEquals("worker", byParentSuffix.getAsJsonObject("index").get("project").getAsString(), byParentSuffix.toString());
        JsonObject unknownSuffix = callRaw("jcode_routes", "{\"project\":" + new com.google.gson.Gson().toJson(tempDir.getFileName() + "/gamma/missing") + "}");
        assertTrue(errorText(unknownSuffix).contains("项目不存在"), errorText(unknownSuffix));

        // 同名目录 alpha 有两个项目：必须拒绝歧义，不能静默挑第一个。
        JsonObject ambiguous = callRaw("jcode_routes", "{\"project\":\"alpha\"}");
        String ambiguousText = errorText(ambiguous);
        assertTrue(ambiguousText.contains("项目目录名不唯一"), ambiguousText);
        assertTrue(ambiguousText.contains("core-api") && ambiguousText.contains("gamma"), ambiguousText);
        assertFalse(ambiguousText.contains("answer"), "歧义时不得生成任何查询结论: " + ambiguousText);

        // 不存在的路径不得模糊匹配到第一个项目。
        Path missingRoot = tempDir.resolve("other/not-configured");
        JsonObject unknownPath = callRaw("jcode_routes", "{\"project\":" + new com.google.gson.Gson().toJson(missingRoot.toString()) + "}");
        String unknownText = errorText(unknownPath);
        assertTrue(unknownText.contains("项目不存在"), unknownText);
        assertFalse(unknownPath.toString().contains("改动前体检"), unknownText);
    }
}
