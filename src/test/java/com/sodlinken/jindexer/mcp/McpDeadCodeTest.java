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
 * 端到端测试：detect_dead_code 的降噪、证据与置信度输出。
 */
class McpDeadCodeTest {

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
    void defaultReportExcludesFrameworkAndGeneratedSymbolsAndRanksTextEvidence() throws Exception {
        waitForIndex();

        JsonObject r = tool("detect_dead_code", "{}");
        JsonObject summary = r.getAsJsonObject("summary");
        assertFalse(summary.get("include_fields").getAsBoolean(), r.toString());
        assertTrue(summary.get("total_candidates").getAsInt() >= 1, r.toString());

        JsonArray dead = r.getAsJsonArray("dead_code");
        JsonObject lonely = findByName(dead, "lonelyHelper");
        assertNotNull(lonely, "零引用的 public 方法应作为 medium 候选进入默认结果: " + dead);
        // P0：public 方法属于 API 面，零使用只能给 medium；声明本身不再计入文本提及
        assertEquals("medium", lonely.get("confidence").getAsString(), lonely.toString());
        assertEquals("public_api_no_internal_usage", lonely.get("reason").getAsString(), lonely.toString());
        assertEquals(0, lonely.get("text_occurrences").getAsInt(), lonely.toString());
        assertTrue(lonely.has("evidence"), lonely.toString());
        assertTrue(summary.has("uncertain_total") && summary.has("uncertain_by_reason"), summary.toString());
        assertTrue(lonely.has("file") && lonely.has("line"), lonely.toString());

        // 字段默认折叠：不出现 orphanField / name / x / y
        assertNull(findByName(dead, "orphanField"), "默认不应输出字段: " + dead);
        assertNull(findByName(dead, "name"), "默认不应输出 DTO 字段: " + dead);
        assertNull(findByName(dead, "x"), "默认不应输出 record 组件: " + dead);

        // 跨类调用若无法精确解析，只进入 uncertain（默认折叠），不再作为高置信候选
        assertNull(findByName(dead, "crossFileUse"), "全仓多次出现的标识符不应作为候选: " + dead);

        // 注解/结构降噪结果计数
        JsonObject excluded = r.getAsJsonObject("excluded_by");
        assertTrue(excluded.get("field_excluded_by_default").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("lombok_dto").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("record_dto").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("framework_entrypoint").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("override_method").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("lombok_class_method").getAsInt() >= 1, excluded.toString());
        assertTrue(excluded.get("record_method").getAsInt() >= 1, excluded.toString());
        // 文本提及不再直接当作“已使用”排除，而是进入 uncertain（默认折叠）
        assertFalse(r.has("uncertain"), "默认 compact 不应展开 uncertain: " + r.keySet());
        assertFalse(summary.get("uncertain_expanded").getAsBoolean(), summary.toString());

        // 候选里不应出现被降噪的 DTO/record/框架回调符号
        assertNull(findByName(dead, "describe"), dead.toString());
        assertNull(findByName(dead, "tick"), dead.toString());
        assertNull(findByName(dead, "UserDto"), dead.toString());
        assertNull(findByName(dead, "Point"), dead.toString());

        // 文本扫描证据与覆盖率说明
        JsonObject textScan = r.getAsJsonObject("text_scan");
        assertTrue(textScan.get("performed").getAsBoolean(), r.toString());
        assertTrue(textScan.get("complete").getAsBoolean(), r.toString());
        assertTrue(textScan.get("files_scanned").getAsInt() >= 4, r.toString());
        assertTrue(r.get("coverage").getAsString().contains("候选"), r.toString());
        assertTrue(r.has("notice"), r.toString());
        assertTrue(r.has("project"), r.toString());
    }

    @Test
    void includeFieldsAndLimitAreHonoured() throws Exception {
        waitForIndex();

        JsonObject all = tool("detect_dead_code", "{\"include_fields\":true,\"limit\":200}");
        JsonObject summary = all.getAsJsonObject("summary");
        assertTrue(summary.get("include_fields").getAsBoolean(), all.toString());
        JsonArray dead = all.getAsJsonArray("dead_code");
        JsonObject orphanField = findByName(dead, "orphanField");
        assertNotNull(orphanField, "include_fields=true 时字段候选应可见: " + dead);
        assertEquals("FIELD", orphanField.get("kind").getAsString(), orphanField.toString());
        assertTrue(orphanField.has("is_field") && orphanField.get("is_field").getAsBoolean(), orphanField.toString());
        assertEquals("high", orphanField.get("confidence").getAsString(), orphanField.toString());
        JsonObject excluded = all.getAsJsonObject("excluded_by");
        assertTrue(excluded.has("record_component") && excluded.get("record_component").getAsInt() >= 1,
            "record 组件即使在 include_fields=true 时也应被排除: " + excluded);
        assertTrue(excluded.has("lombok_dto_field") && excluded.get("lombok_dto_field").getAsInt() >= 1,
            "Lombok DTO 字段应被排除: " + excluded);

        JsonObject limited = tool("detect_dead_code", "{\"limit\":1}");
        assertEquals(1, limited.getAsJsonArray("dead_code").size(), limited.toString());
        assertTrue(limited.getAsJsonObject("summary").get("truncated").getAsInt() >= 1, limited.toString());
        assertTrue(limited.getAsJsonObject("summary").get("total_candidates").getAsInt() >= 2, limited.toString());
    }

    // ==================== 夹具与辅助 ====================

    private static JsonObject findByName(JsonArray dead, String name) {
        for (JsonElement e : dead) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("name") && name.equals(o.get("name").getAsString())) return o;
        }
        return null;
    }

    private void writeFixtureFiles() throws Exception {
        write("src/main/java/com/example/Orphan.java", """
            package com.example;

            public class Orphan {
                private int orphanField = 1;

                public void lonelyHelper() {
                    String onlyLocal = "x";
                }

                @Override
                public String toString() {
                    return "Orphan";
                }
            }
            """);
        write("src/main/java/com/example/UsedFromOtherFile.java", """
            package com.example;

            public class UsedFromOtherFile {
                public void crossFileUse() {
                }
            }
            """);
        write("src/main/java/com/example/Caller.java", """
            package com.example;

            public class Caller {
                public void go() {
                    new UsedFromOtherFile().crossFileUse();
                }
            }
            """);
        write("src/main/java/com/example/UserDto.java", """
            package com.example;

            import lombok.Data;

            @Data
            public class UserDto {
                private String name;

                public String describe() {
                    return "user";
                }
            }
            """);
        write("src/main/java/com/example/Point.java", """
            package com.example;

            public record Point(int x, int y) {
                public int sum() {
                    return y;
                }
            }
            """);
        write("src/main/java/com/example/Job.java", """
            package com.example;

            import org.springframework.scheduling.annotation.Scheduled;
            import org.springframework.stereotype.Component;

            @Component
            public class Job {
                @Scheduled(fixedRate = 1000)
                public void tick() {
                }
            }
            """);
    }

    private void write(String relativePath, String content) throws Exception {
        Path file = projectDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private String invoke(String json) throws Exception {
        outBuffer.reset();
        HANDLE_MESSAGE.invoke(server, json);
        return outBuffer.toString(StandardCharsets.UTF_8);
    }

    private JsonObject tool(String name, String argumentsJson) throws Exception {
        String request = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name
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
                // 与后台进度通知交错的行，忽略后继续找响应行
            }
        }
        assertNotNull(response, "未找到工具响应(" + name + "): " + out);
        if (response.has("error")) fail("工具调用错误(" + name + "): " + response);
        JsonObject result = response.getAsJsonObject("result");
        if (result.has("isError") && result.get("isError").getAsBoolean()) {
            fail("工具返回错误(" + name + "): " + result);
        }
        JsonArray content = result.getAsJsonArray("content");
        String text = content.get(0).getAsJsonObject().get("text").getAsString();
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private JsonObject waitForIndex() throws Exception {
        JsonObject status = tool("index_status", "{}");
        if (isIdleAndIndexed(status)) return status;
        if (!hasActiveJob(status)) {
            JsonObject accepted = tool("reindex", "{}");
            assertEquals("accepted", accepted.get("status").getAsString(), accepted.toString());
            assertTrue(accepted.has("job_id"), accepted.toString());
        }
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = tool("index_status", "{}");
            String jobStatus = jobStatus(status);
            if ("failed".equals(jobStatus)) fail("后台索引失败: " + status);
            if (("succeeded".equals(jobStatus) || jobStatus == null) && isIdleAndIndexed(status)) return status;
            Thread.sleep(100);
        }
        fail("等待后台索引超时: " + status);
        return status;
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
