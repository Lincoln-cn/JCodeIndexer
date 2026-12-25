package com.sodlinken.jindexer.mcp;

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
 * 3.3.0 降 token：facade 默认页 5、summary_only 先计数、verify 核实命令、index.fresh 可靠性标记。
 */
class FacadeTokenEconomyTest {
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
        Path src = projectDir.resolve("src/main/java/com/example/Demo.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, """
            package com.example;

            public class Demo {
                public void run() {
                    helper(); helper(); helper(); helper(); helper();
                    helper(); helper(); helper();
                }

                private String helper() {
                    return "x";
                }
            }
            """, StandardCharsets.UTF_8);
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setToolProfile("core");
        server = new McpServer(config);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        outBuffer.reset();
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 7);
        request.addProperty("method", "tools/call");
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", JsonParser.parseString(argumentsJson));
        request.add("params", params);
        HANDLE_MESSAGE.invoke(server, request.toString());
        JsonObject response = null;
        for (String line : outBuffer.toString(StandardCharsets.UTF_8).split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject() && el.getAsJsonObject().has("id") && el.getAsJsonObject().get("id").getAsInt() == 7) {
                    response = el.getAsJsonObject();
                }
            } catch (Exception ignore) {
            }
        }
        assertNotNull(response, "未找到响应");
        JsonObject result = response.getAsJsonObject("result");
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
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
            boolean hasJob = report.has("job") && report.get("job") != null && report.get("job").isJsonObject();
            String jobStatus = hasJob && report.getAsJsonObject("job").has("status")
                ? report.getAsJsonObject("job").get("status").getAsString() : "";
            if (symbols > 0 && !indexing) return status;
            if (jobStatus.equals("failed")) fail("索引失败: " + report);
            if (!started && !hasJob) {
                tool("jcode_index", "{\"mode\":\"reindex\"}");
                started = true;
            }
            Thread.sleep(300);
        }
        fail("索引等待超时: " + report);
        return status;
    }

    @Test
    void defaultPageIsFiveAndSummaryOnlyOmitsEvidence() throws Exception {
        waitForIndex();
        JsonObject brief = tool("jcode_impact", "{\"mode\":\"references\",\"name\":\"helper\"}");
        assertEquals(5, brief.getAsJsonArray("evidence").size(), brief.toString());
        assertTrue(brief.get("next").isJsonObject(), brief.toString());
        JsonObject next = brief.getAsJsonObject("next");
        assertTrue(next.has("cursor"), brief.toString());
        assertTrue(brief.has("verify"), brief.toString());
        assertTrue(brief.has("report"), brief.toString());
        assertTrue(brief.getAsJsonObject("index").has("fresh"), brief.toString());

        JsonObject summary = tool("jcode_impact", "{\"mode\":\"references\",\"name\":\"helper\",\"summary_only\":true}");
        assertFalse(summary.has("evidence"), summary.toString());
        assertFalse(summary.has("report"), summary.toString());
        assertTrue(summary.getAsJsonObject("counts").get("total").getAsInt() >= 8, summary.toString());
        assertTrue(summary.getAsJsonObject("counts").get("has_more").getAsBoolean(), summary.toString());
        assertTrue(summary.getAsJsonArray("verify").size() > 0, summary.toString());
        String verify = summary.getAsJsonArray("verify").get(0).getAsString();
        assertTrue(verify.contains("git grep -n -F 'helper'"), verify);
        assertTrue(summary.has("index"), summary.toString());
        assertTrue(summary.has("truncated"), summary.toString());
    }

    @Test
    void zeroReferenceAnswerCarriesEvidenceModeCaveat() throws Exception {
        waitForIndex();
        JsonObject zero = tool("jcode_impact", "{\"mode\":\"references\",\"name\":\"neverMentionedAnywhere\"}");
        String answer = zero.get("answer").getAsString();
        assertTrue(answer.contains("证据模式"), answer);
        assertTrue(answer.contains("git grep"), answer);
    }
}
