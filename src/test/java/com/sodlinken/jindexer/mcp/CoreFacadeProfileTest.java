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
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心 3.0.0 M1：ToolProfile（core 档恰好 6 个任务型 facade）+ answer-first 信封 + 不透明 cursor 分页。
 */
class CoreFacadeProfileTest {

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
        originalOut = System.out;
        writeFixtureFiles();
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        server = startServer("core");
    }

    private McpServer startServer(String profile) throws Exception {
        outBuffer.reset();
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setToolProfile(profile);
        return new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private void writeFixtureFiles() throws Exception {
        write("src/main/java/com/example/DemoController.java", """
            package com.example;

            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class DemoController {
                private String label;

                public String getLabel() {
                    return label;
                }

                public void setLabel(String value) {
                    this.label = value;
                }

                @GetMapping("/demo")
                public String ping() {
                    return helper();
                }

                private String helper() {
                    return "x";
                }

                public String callHelperManyTimes() {
                    StringBuilder sb = new StringBuilder();
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    sb.append(helper());
                    return sb.toString();
                }

                public void lonelyPublicMethod() {
                    int unused = 1;
                    unused++;
                }
            }
            """);
        write("src/main/java/com/example/HalfWired.java", """
            package com.example;

            import org.springframework.stereotype.Component;

            @Component
            public class HalfWired {
                private String value;

                public void setValue(String value) {
                    this.value = value;
                }

                public String getValue() {
                    return value;
                }
            }
            """);
        write("src/main/java/com/example/WireClient.java", """
            package com.example;

            public class WireClient {
                public String use(HalfWired half) {
                    return half.getValue();
                }
            }
            """);
        write("src/main/resources/application.yml", """
            demo:
              label: hello
              orphan_key: nobody-reads
            """);
    }

    private void write(String relative, String content) throws Exception {
        Path p = projectDir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private String invoke(String request) throws Exception {
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, request);
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    private JsonObject rpc(String request, int id) throws Exception {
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
                    && el.getAsJsonObject().get("id").getAsInt() == id) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
            }
        }
        assertNotNull(response, "未找到响应: " + out);
        return response;
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 7);
        request.addProperty("method", "tools/call");
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", JsonParser.parseString(argumentsJson == null ? "{}" : argumentsJson));
        request.add("params", params);
        JsonObject response = rpc(request.toString(), 7);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private List<String> toolNames() throws Exception {
        JsonObject response = rpc("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{}}", 3);
        JsonArray tools = response.getAsJsonObject("result").getAsJsonArray("tools");
        List<String> names = new ArrayList<>();
        for (JsonElement t : tools) names.add(t.getAsJsonObject().get("name").getAsString());
        return names;
    }

    private JsonObject waitForIndex() throws Exception {
        JsonObject status = tool("jcode_index", "{\"mode\":\"status\"}");
        JsonObject report = status.getAsJsonObject("report");
        boolean started = false;
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = tool("jcode_index", "{\"mode\":\"status\"}");
            report = status.getAsJsonObject("report");
            int symbols = report.has("symbols") && !report.get("symbols").isJsonNull() ? report.get("symbols").getAsInt() : 0;
            boolean indexing = report.has("indexing") && report.get("indexing").getAsBoolean();
            JsonObject job = report.has("job") && report.get("job").isJsonObject() ? report.getAsJsonObject("job") : null;
            String jobStatus = job != null && job.has("status") ? job.get("status").getAsString() : "";
            if (symbols > 0 && !indexing) return status;
            if (jobStatus.equals("failed")) fail("索引失败: " + report);
            if (!started && job == null) {
                JsonObject accepted = tool("jcode_index", "{\"mode\":\"reindex\"}");
                assertEquals("accepted", accepted.getAsJsonObject("report").get("status").getAsString(), accepted.toString());
                started = true;
            }
            Thread.sleep(300);
        }
        fail("索引等待超时: " + report);
        return status;
    }

    @Test
    void coreProfileExposesExactlySixTaskFacades() throws Exception {
        List<String> names = toolNames();
        assertEquals(List.of("jcode_impact", "jcode_routes", "jcode_beans", "jcode_config", "jcode_audit", "jcode_index"), names);
    }

    @Test
    void fullProfileRemainsDefaultAndKeepsLegacyToolCount() throws Exception {
        server.shutdown();
        server = startServer("full");
        List<String> names = toolNames();
        // 单项目 full 档 32 个；多项目会额外注册 list_projects/search_all_projects（共 34）
        assertEquals(32, names.size(), "单项目 full 档工具数应保持 32: " + names);
        assertTrue(names.contains("detect_dead_code"));
        assertTrue(names.contains("find_references"));
        assertFalse(names.contains("jcode_impact"));
    }

    @Test
    void profileIsolationBlocksCrossProfileTools() throws Exception {
        JsonObject response = rpc("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"detect_dead_code\",\"arguments\":{}}}", 9);
        assertTrue(response.has("error"), "core 档不应允许直接调用 full 工具: " + response);
        assertTrue(response.getAsJsonObject("error").toString().contains("tool_not_available_in_core_profile"), response.toString());

        server.shutdown();
        server = startServer("full");
        JsonObject fullResponse = rpc("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"jcode_impact\",\"arguments\":{}}}", 10);
        assertTrue(fullResponse.has("error"), "full 档不应暴露 facade: " + fullResponse);
        assertTrue(fullResponse.getAsJsonObject("error").toString().contains("tool_not_available_in_full_profile"), fullResponse.toString());
    }

    @Test
    void impactBriefEnvelopeAndCursorPaginationHaveNoDuplicatesOrGaps() throws Exception {
        waitForIndex();
        JsonObject first = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":4}");
        for (String key : new String[]{"answer", "evidence", "next", "index", "truncated", "report"}) {
            assertTrue(first.has(key), "信封缺少 " + key + ": " + first);
        }
        assertFalse(first.get("answer").getAsString().isBlank());
        assertTrue(first.getAsJsonArray("evidence").size() <= 5, first.toString());
        JsonObject index = first.getAsJsonObject("index");
        for (String key : new String[]{"state", "commit", "head", "committed_line"}) {
            assertTrue(index.has(key), "index 戳缺少 " + key + ": " + index);
        }
        assertTrue(first.get("truncated").getAsBoolean(), first.toString());
        assertFalse(first.has("references"), "brief 模式不应携带底层列表: " + first.keySet());
        JsonObject ev = first.getAsJsonArray("evidence").get(0).getAsJsonObject();
        for (String key : new String[]{"file", "line", "symbol", "kind"}) assertTrue(ev.has(key), "evidence 缺少 " + key + ": " + ev);
        assertTrue(first.get("next").isJsonObject() && first.getAsJsonObject("next").has("cursor"), first.toString());
        assertTrue(first.get("answer").getAsString().contains("next.cursor"), "还有下一页时 answer 应提示继续: " + first);

        Set<String> seen = new HashSet<>();
        JsonObject current = first;
        int pages = 0;
        while (current.get("next").isJsonObject() && current.getAsJsonObject("next").has("cursor")) {
            pages++;
            assertTrue(pages <= 20, "分页疑似未推进: " + current);
            for (JsonElement e : current.getAsJsonArray("evidence")) {
                JsonObject item = e.getAsJsonObject();
                String id = item.get("file").getAsString() + ":" + item.get("line").getAsInt();
                assertTrue(seen.add(id), "分页出现重复证据 " + id);
            }
            String cursor = current.getAsJsonObject("next").get("cursor").getAsString();
            current = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":4,\"cursor\":\"" + cursor + "\"}");
        }
        assertFalse(seen.isEmpty());
        assertTrue(pages >= 3, "应至少翻 4 页，实际翻页 " + pages + " 次: " + first);
        assertTrue(current.get("truncated").getAsBoolean() == false, "末页 truncated 应为 false: " + current);
        assertTrue(current.get("next").isJsonNull(), "末页 next 应为 null: " + current);
        assertFalse(current.get("answer").getAsString().contains("next.cursor"), "末页 answer 不应再提示继续翻页: " + current);

        // 篡改 cursor 的工具/查询归属应被拒绝
        JsonObject wrong = rpc("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"jcode_routes\",\"arguments\":{\"cursor\":\"" + first.getAsJsonObject("next").get("cursor").getAsString() + "\"}}}", 11);
        assertTrue(wrong.has("error"), "cursor 不应可跨工具复用: " + wrong);
    }

    @Test
    void verboseReturnsUnderlyingShapedResultAlongsideEnvelope() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":50,\"verbose\":true}");
        assertTrue(r.has("references"), "verbose 应包含底层列表: " + r.keySet());
        assertTrue(r.has("answer") && r.has("evidence") && r.has("index"));
        assertTrue(r.getAsJsonArray("references").size() >= 14, r.toString());
        assertTrue(r.get("truncated").getAsBoolean() == false || r.get("next").isJsonObject());
    }

    @Test
    void otherFacadesReturnAnswerFirstStructure() throws Exception {
        waitForIndex();
        JsonObject routes = tool("jcode_routes", "{\"query\":\"/demo\"}");
        assertTrue(routes.has("answer") && routes.has("evidence") && routes.has("index"), routes.toString());
        assertTrue(routes.get("answer").getAsString().contains("路由"), routes.toString());
        JsonObject routeEv = routes.getAsJsonArray("evidence").get(0).getAsJsonObject();

        JsonObject beans = tool("jcode_beans", "{\"mode\":\"by_annotation\",\"annotation_name\":\"RestController\"}");
        assertTrue(beans.get("answer").getAsString().contains("符号"), beans.toString());

        JsonObject cfg = tool("jcode_config", "{\"mode\":\"audit\"}");
        assertTrue(cfg.get("answer").getAsString().contains("配置审计"), cfg.toString());
        assertTrue(cfg.has("report"), cfg.toString());
        // key 参数按 mode 映射到 config_key / config_prefix（schema 承诺的别名）
        JsonObject cfgByKey = tool("jcode_config", "{\"mode\":\"trace\",\"key\":\"demo.label\"}");
        assertTrue(cfgByKey.get("answer").getAsString().contains("配置查询"), cfgByKey.toString());
        JsonObject bindingsByKey = tool("jcode_config", "{\"mode\":\"bindings\",\"key\":\"demo\"}");
        assertTrue(bindingsByKey.get("answer").getAsString().contains("配置查询"), bindingsByKey.toString());

        JsonObject audit = tool("jcode_audit", "{\"mode\":\"half_wired\"}");
        assertTrue(audit.has("answer") && audit.has("evidence") && audit.has("report"), audit.toString());
        assertTrue(audit.get("answer").getAsString().contains("读写不对称"), audit.toString());

        JsonObject auditAll = tool("jcode_audit", "{\"mode\":\"dead_code\",\"limit\":5}");
        assertTrue(auditAll.has("answer") && auditAll.has("evidence"), auditAll.toString());
        assertTrue(auditAll.getAsJsonObject("report").has("summary"), auditAll.toString());

        JsonObject idx = tool("jcode_index", "{\"mode\":\"status\"}");
        assertTrue(idx.get("answer").getAsString().contains("索引状态"), idx.toString());
        assertTrue(idx.getAsJsonObject("index").has("committed_line"), idx.toString());
        assertFalse(routeEv.get("file").getAsString().isBlank());
    }
}
