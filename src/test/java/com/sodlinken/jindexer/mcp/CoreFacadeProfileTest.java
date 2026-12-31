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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心 3.0.0 M1：ToolProfile（core 档恰好 6 个任务型 facade）+ answer-first 信封 + 不透明 cursor 分页。
 */
class CoreFacadeProfileTest {

    private static final Method HANDLE_MESSAGE;
    private static final Method INDEX_COMMIT_LINE;

    static {
        try {
            HANDLE_MESSAGE = McpServer.class.getDeclaredMethod("handleMessage", String.class);
            HANDLE_MESSAGE.setAccessible(true);
            INDEX_COMMIT_LINE = McpServer.class.getDeclaredMethod("indexCommitLine", Map.class);
            INDEX_COMMIT_LINE.setAccessible(true);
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
              cache:
                redis:
                  enabled: true
            """);
        write("src/main/java/com/example/CacheProperties.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "demo.cache")
            public class CacheProperties {
                private Redis redis;

                public Redis getRedis() {
                    return redis;
                }

                public void setRedis(Redis redis) {
                    this.redis = redis;
                }

                public String runtimeMode(org.springframework.core.env.Environment environment) {
                    return environment.getProperty("demo.runtime.mode");
                }

                public static class Redis {
                    private boolean enabled;

                    public boolean isEnabled() {
                        return enabled;
                    }

                    public void setEnabled(boolean enabled) {
                        this.enabled = enabled;
                    }
                }
            }
            """);
        write("src/main/java/com/example/TagsHeaderController.java", """
            package com.example;

            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.PutMapping;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class TagsHeaderController {
                @GetMapping("/demo/tags-header")
                public String readTagsHeader() {
                    return "get";
                }

                @PutMapping("/demo/tags-header")
                public String writeTagsHeader(String body) {
                    return body;
                }
            }
            """);
        // 3.6.1：与真实 jairouter 场景一致，父键下 3 个绑定 + 3 个 YAML 叶子，合计 6 条可列证据。
        write("src/main/resources/config/router/tags-header.yml", """
            demo:
              routing:
                tags-header:
                  enabled: true
                  allowed-prefix: x-
                  sync-interval-ms: 30000
            """);
        write("src/main/java/com/example/TagsHeaderProperties.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "demo.routing.tags-header")
            public class TagsHeaderProperties {
                private boolean enabled;
                private String allowedPrefix;
                private long syncIntervalMs;

                public boolean isEnabled() {
                    return enabled;
                }

                public void setEnabled(boolean enabled) {
                    this.enabled = enabled;
                }

                public String getAllowedPrefix() {
                    return allowedPrefix;
                }

                public void setAllowedPrefix(String allowedPrefix) {
                    this.allowedPrefix = allowedPrefix;
                }

                public long getSyncIntervalMs() {
                    return syncIntervalMs;
                }

                public void setSyncIntervalMs(long syncIntervalMs) {
                    this.syncIntervalMs = syncIntervalMs;
                }
            }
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
        // 单项目 full 档 33 个（3.9.0 C3 新增 trace_config_chain）；多项目会额外注册 list_projects/search_all_projects（共 35）
        assertEquals(33, names.size(), "单项目 full 档工具数应为 33（含 trace_config_chain）: " + names);
        assertTrue(names.contains("trace_config_chain"));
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
        assertEquals("read " + ev.get("file").getAsString() + ":" + ev.get("line").getAsInt(), ev.get("verify").getAsString(),
            "每条证据应自带可复核命令: " + ev);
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

    @Test
    void configTraceBriefCarriesParentBindingEvidenceAndReadCoverage() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_config", "{\"mode\":\"trace\",\"key\":\"demo.cache.redis.enabled\"}");
        assertTrue(r.getAsJsonObject("report").getAsJsonObject("summary").get("bindings").getAsInt() >= 1, r.toString());
        assertTrue(r.getAsJsonArray("evidence").size() >= 1, "命中绑定时 brief evidence 不能为空: " + r);
        JsonObject binding = null;
        for (JsonElement e : r.getAsJsonArray("evidence")) {
            JsonObject ev = e.getAsJsonObject();
            if ("config_binding".equals(ev.get("kind").getAsString())) { binding = ev; break; }
        }
        assertNotNull(binding, "应有 kind=config_binding 的 evidence: " + r);
        assertEquals("parent_prefix", binding.get("match_type").getAsString(), binding.toString());
        assertEquals("com.example.CacheProperties.redis", binding.get("field_path").getAsString(),
            "field_path 应是字段符号的完整限定名，不能再重复拼接字段名: " + binding);
        assertEquals("com.example.CacheProperties.redis", binding.get("owner_qualified_name").getAsString(), binding.toString());
        assertEquals("com.example.CacheProperties.redis", binding.get("symbol").getAsString(), binding.toString());
        assertTrue(r.get("answer").getAsString().contains("字段路径示例：com.example.CacheProperties.redis"),
            "answer 应直接给出已命中字段的完整路径示例: " + r.get("answer").getAsString());
        assertFalse(r.get("answer").getAsString().contains("redis.redis"), "answer 不应重复字段名: " + r.get("answer").getAsString());
        assertFalse(binding.get("file").getAsString().isBlank(), binding.toString());
        assertTrue(binding.get("line").getAsInt() > 0, binding.toString());
        JsonObject summary = r.getAsJsonObject("report").getAsJsonObject("summary");
        assertEquals(0, summary.get("value_reads").getAsInt(), summary.toString());
        assertTrue(summary.get("value_reads_note").getAsString().contains("静态可解析"), summary.toString());
        assertTrue(r.get("answer").getAsString().contains("parent_prefix"), r.get("answer").getAsString());
        assertFalse(r.has("bindings"), "brief 不应返回完整 bindings 底层列表: " + r.keySet());
    }

    @Test
    void configTraceDoesNotClaimAnUnprovenChildKeyWasFound() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.cache.redis.no-such-key-jcodeindex-check\"}");
        String answer = r.get("answer").getAsString();
        assertFalse(answer.contains("找到 1 条结果"),
            "parent_prefix 只承接父键，不能开头就说找到该子键的结果: " + answer);
        assertTrue(answer.contains("仅父键前缀承接"), answer);
        assertTrue(answer.contains("未精确命中该子键"), answer);
        assertTrue(answer.contains("未证明该叶子键存在"), answer);
        JsonObject summary = r.getAsJsonObject("report").getAsJsonObject("summary");
        assertTrue(summary.get("parent_prefix_only").getAsBoolean(), summary.toString());
        assertEquals(0, summary.get("exact_key_matches").getAsInt(), summary.toString());
        assertEquals(1, r.getAsJsonArray("evidence").size(), r.toString());
        JsonObject binding = r.getAsJsonArray("evidence").get(0).getAsJsonObject();
        assertEquals("parent_prefix", binding.get("match_type").getAsString(), binding.toString());
        assertTrue(binding.get("note").getAsString().contains("未证明该子键存在"), binding.toString());
        assertTrue(answer.contains("不表示该子键已配置、已绑定或已读取"), answer);
        JsonObject byMatch = summary.getAsJsonObject("bindings_by_match");
        assertEquals(1, byMatch.get("parent_prefix").getAsInt(), byMatch.toString());
        assertEquals(0, byMatch.has("exact") ? byMatch.get("exact").getAsInt() : 0, byMatch.toString());
    }

    @Test
    void configTraceBriefDisclosesEvidenceOmissionAndVerboseProvidesEveryList() throws Exception {
        waitForIndex();
        JsonObject brief = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.routing.tags-header\"}");
        JsonObject summary = brief.getAsJsonObject("report").getAsJsonObject("summary");
        assertEquals(3, summary.get("config_entries_returned").getAsInt(), brief.toString());
        assertEquals(3, summary.get("bindings_returned").getAsInt(), brief.toString());
        assertEquals(5, brief.getAsJsonArray("evidence").size(), brief.toString());
        assertTrue(brief.get("evidence_truncated").getAsBoolean(), brief.toString());
        assertEquals(6, brief.get("evidence_total").getAsInt(), brief.toString());
        assertEquals(1, brief.get("evidence_omitted").getAsInt(), brief.toString());
        String note = brief.get("evidence_note").getAsString();
        assertTrue(note.contains("省略 1 条"), note);
        assertTrue(note.contains("verbose"), note);
        for (String text : List.of("config_entries", "bindings")) {
            assertTrue(note.contains(text), "省略说明应指出可在 verbose 查看哪些完整列表: " + note);
        }

        JsonObject verbose = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.routing.tags-header\",\"verbose\":true}");
        assertEquals(3, verbose.getAsJsonArray("config_entries").size(), verbose.toString());
        assertEquals(3, verbose.getAsJsonArray("bindings").size(), verbose.toString());
        assertTrue(verbose.getAsJsonArray("config_entries").toString().contains("sync-interval-ms"),
            "verbose 应包含第三个 YAML 叶子 sync-interval-ms: " + verbose);
        assertTrue(verbose.get("evidence_truncated").getAsBoolean(), verbose.toString());
        assertTrue(verbose.get("evidence_note").getAsString().contains("verbose"), verbose.get("evidence_note").getAsString());

        // R2 回归：brief evidence 的展示上限固定 5 条（不随 limit 放大，避免大 limit 时 token 膨胀），
        // 但 limit>=6 时 page 本身已取到全部 3+3 条，绝不能静默少给：必须显式披露省略数量并指向 verbose 全量。
        JsonObject wide = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.routing.tags-header\",\"limit\":10}");
        JsonObject wSummary = wide.getAsJsonObject("report").getAsJsonObject("summary");
        assertEquals(3, wSummary.get("config_entries_returned").getAsInt(), wide.toString());
        assertEquals(3, wSummary.get("bindings_returned").getAsInt(), wide.toString());
        assertEquals(5, wide.getAsJsonArray("evidence").size(), wide.toString());
        assertTrue(wide.get("evidence_truncated").getAsBoolean(), wide.toString());
        assertEquals(6, wide.get("evidence_total").getAsInt(), wide.toString());
        assertEquals(1, wide.get("evidence_omitted").getAsInt(), wide.toString());
        assertTrue(wide.get("evidence_note").getAsString().contains("verbose"), wide.get("evidence_note").getAsString());
        JsonObject wideVerbose = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.routing.tags-header\",\"limit\":10,\"verbose\":true}");
        assertTrue(wideVerbose.toString().contains("sync-interval-ms"), "verbose 全量列表应含第 6 条 sync-interval-ms: " + wideVerbose);

        // R2 回归：limit=2 时页被截断 → truncated=true 且有继续方式（next.cursor / report.pagination）；不静默少给。
        JsonObject narrow = tool("jcode_config", "{\"mode\":\"trace\",\"config_key\":\"demo.routing.tags-header\",\"limit\":2}");
        assertTrue(narrow.get("truncated").getAsBoolean(), narrow.toString());
        assertTrue(narrow.has("next") && narrow.get("next").isJsonObject(), narrow.toString());
        JsonObject pgs = narrow.getAsJsonObject("report").getAsJsonObject("pagination");
        assertTrue(pgs.getAsJsonObject("bindings").get("has_more").getAsBoolean(), narrow.toString());
        assertTrue(pgs.getAsJsonObject("config_entries").get("has_more").getAsBoolean(), narrow.toString());
    }

    @Test
    void configTraceDoesNotInventFieldPathForEnvironmentRead() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_config", "{\"mode\":\"trace\",\"key\":\"demo.runtime.mode\"}");
        JsonObject binding = null;
        for (JsonElement e : r.getAsJsonArray("evidence")) {
            JsonObject ev = e.getAsJsonObject();
            if ("config_binding".equals(ev.get("kind").getAsString())
                && "Environment".equals(ev.get("binding_type").getAsString())) {
                binding = ev;
                break;
            }
        }
        assertNotNull(binding, "Environment 字面量读取应作为 config_binding evidence 返回: " + r);
        assertEquals("com.example.CacheProperties.runtimeMode", binding.get("owner_qualified_name").getAsString(), binding.toString());
        assertEquals("com.example.CacheProperties.runtimeMode", binding.get("symbol").getAsString(),
            "方法内读取点应以所属方法作为符号，不能伪造字段路径: " + binding);
        assertFalse(binding.has("field_path"), "Environment 读取点的所属符号是 METHOD，不应生成 field_path: " + binding);
        assertFalse(binding.get("symbol").getAsString().contains(".getProperty"),
            "不能把读取方法名 getProperty 拼成字段/成员路径: " + binding);
    }

    @Test
    void routesEvidenceCarriesMethodPathAndHandlerForEveryRoute() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_routes", "{\"query\":\"/demo/tags-header\"}");
        assertEquals(2, r.getAsJsonObject("report").get("total").getAsInt(), r.toString());
        Set<String> methods = new HashSet<>();
        Set<String> handlers = new HashSet<>();
        Set<String> symbols = new HashSet<>();
        for (JsonElement e : r.getAsJsonArray("evidence")) {
                JsonObject ev = e.getAsJsonObject();
                assertEquals("/demo/tags-header", ev.get("full_path").getAsString(), ev.toString());
                assertEquals(ev.get("full_path").getAsString(), ev.get("path").getAsString(), "path 应保留为 full_path 的别名: " + ev);
                assertTrue(ev.has("base_path") && ev.get("base_path").isJsonPrimitive(), "evidence 应保留 base_path（即使为空串）: " + ev);
                assertFalse(ev.get("method_path").getAsString().isBlank(), "evidence 应保留方法级 method_path: " + ev);
                assertTrue(ev.get("handler_resolved").getAsBoolean(), "evidence 应标注 handler 已解析: " + ev);
                assertTrue(ev.get("handler_symbol_id").getAsLong() > 0, "evidence 应保留 handler 方法符号 ID: " + ev);
                assertFalse(ev.get("http_method").getAsString().isBlank(), ev.toString());
            assertFalse(ev.get("java_method").getAsString().isBlank(), ev.toString());
            methods.add(ev.get("http_method").getAsString());
            handlers.add(ev.get("java_method").getAsString());
            symbols.add(ev.get("symbol").getAsString());
            assertTrue(ev.get("symbol").getAsString().endsWith(ev.get("java_method").getAsString()), "symbol 应是 handler 方法而不是 DTO: " + ev);
        }
        assertEquals(Set.of("GET", "PUT"), methods, r.toString());
        assertEquals(Set.of("readTagsHeader", "writeTagsHeader"), handlers, r.toString());
        assertEquals(2, symbols.size(), "同控制器两条路由的 symbol 必须可区分: " + r);
    }

    @Test
    void auditBriefExposesReasonCodesReviewBucketsAndDistributions() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_audit", "{\"mode\":\"all\",\"include_uncertain\":true,\"limit\":50}");
        JsonObject summary = r.getAsJsonObject("report").getAsJsonObject("summary");
        assertTrue(summary.getAsJsonArray("dead_code_reason_distribution").size() >= 1, summary.toString());
        assertTrue(summary.get("high_confidence").getAsInt() + summary.get("medium_confidence").getAsInt() >= 1, summary.toString());
        assertTrue(summary.has("uncertain_top_reasons") && summary.has("uncertain_top_reason_share"), summary.toString());
        assertTrue(r.getAsJsonArray("evidence").size() >= 1, r.toString());
        for (JsonElement e : r.getAsJsonArray("evidence")) {
            JsonObject ev = e.getAsJsonObject();
            assertFalse(ev.get("reason_code").getAsString().isBlank(), ev.toString());
            assertFalse(ev.get("reason_label").getAsString().isBlank(), ev.toString());
            assertFalse(ev.get("review_bucket").getAsString().isBlank(), ev.toString());
            assertTrue(ev.get("review_priority").getAsInt() >= 1, ev.toString());
        }
        assertTrue(r.get("answer").getAsString().contains("原因分布"), r.get("answer").getAsString());
        assertTrue(r.get("answer").getAsString().contains("默认折叠") || r.get("answer").getAsString().contains("已展开"), r.get("answer").getAsString());
    }

    @Test
    void auditFiltersActuallyApplyAndSummaryExplainsExpansionState() throws Exception {
        waitForIndex();
        JsonObject all = tool("jcode_audit", "{\"mode\":\"all\",\"include_uncertain\":false,\"summary_only\":true}");
        JsonObject counts = all.getAsJsonObject("counts");
        assertEquals(0, counts.get("returned").getAsInt(), counts.toString());
        assertFalse(counts.has("truncated"), "summary_only counts 不应暴露内部截断页计数: " + counts);
        assertFalse(counts.has("pagination"), counts.toString());
        assertFalse(counts.get("expanded").getAsBoolean(), counts.toString());
        assertTrue(all.get("detail_omitted").getAsBoolean(), all.toString());
        assertFalse(all.has("report"), "summary_only 顶层不应包含明细 report: " + all.keySet());
        assertFalse(all.has("evidence"), "summary_only 顶层不应包含 evidence 列表: " + all.keySet());
        assertEquals("matched_results", counts.get("total_scope").getAsString(), counts.toString());
        assertTrue(counts.get("uncertain_total").getAsInt() >= 0 && counts.has("uncertain_expanded"), counts.toString());
        assertTrue(all.get("answer").getAsString().contains("uncertain"), all.get("answer").getAsString());
        assertTrue(counts.has("dead_code_reason_distribution"), "summary_only 也应带可读原因分布: " + counts);
        assertTrue(counts.getAsJsonArray("dead_code_reason_distribution").size() >= 1, counts.toString());
        assertTrue(all.get("answer").getAsString().contains("原因分布"), all.get("answer").getAsString());

        JsonObject high = tool("jcode_audit", "{\"mode\":\"all\",\"min_confidence\":\"high\",\"summary_only\":true,\"include_fields\":true}");
        JsonObject highCounts = high.getAsJsonObject("counts");
        assertEquals(0, highCounts.get("medium_confidence").getAsInt(), "min_confidence=high 应过滤掉中置信: " + high.toString());
        assertTrue(highCounts.get("all_candidates_total").getAsInt() >= highCounts.get("total_candidates").getAsInt(), high.toString());
        assertEquals("high", highCounts.getAsJsonObject("filters").get("min_confidence").getAsString(), high.toString());

        JsonObject highNoMatch = tool("jcode_audit", "{\"mode\":\"all\",\"min_confidence\":\"high\",\"summary_only\":true,\"include_fields\":true,\"limit\":1}");
        JsonObject noMatchCounts = highNoMatch.getAsJsonObject("counts");
        assertEquals(0, noMatchCounts.get("total_candidates").getAsInt(), highNoMatch.toString());
        assertTrue(noMatchCounts.get("filtered_out_candidates").getAsInt() > 0, highNoMatch.toString());
        assertFalse(noMatchCounts.get("has_more").getAsBoolean(), "matched_results=0 时不能因辅助列表还有分页而 has_more=true: " + highNoMatch);
        assertTrue(highNoMatch.get("next").isJsonNull(), "matched_results=0 时 next.cursor 必须为 null: " + highNoMatch);
        assertFalse(highNoMatch.get("truncated").getAsBoolean(), highNoMatch.toString());
        String noMatchNote = noMatchCounts.get("note").getAsString();
        assertTrue(noMatchNote.contains("没有") || noMatchNote.contains("无更多") || noMatchNote.contains("next=null"), noMatchNote);

        JsonObject highBrief = tool("jcode_audit", "{\"mode\":\"all\",\"min_confidence\":\"high\",\"include_fields\":true,\"limit\":1}");
        assertTrue(highBrief.getAsJsonArray("evidence").isEmpty(), highBrief.toString());
        assertTrue(highBrief.get("next").isJsonNull(), "matched_results=0 的 brief 也不能给出可翻页 cursor: " + highBrief);
        assertFalse(highBrief.get("truncated").getAsBoolean(), highBrief.toString());

        // 辅助诊断列表自身被字节预算截断时，也不能污染 matched_results=0 的 has_more/truncated。
        JsonObject highTiny = tool("jcode_audit", "{\"mode\":\"all\",\"min_confidence\":\"high\",\"summary_only\":true,\"include_fields\":true,\"limit\":1,\"max_result_bytes\":1024}");
        JsonObject tinyCounts = highTiny.getAsJsonObject("counts");
        assertEquals(0, tinyCounts.get("total_candidates").getAsInt(), highTiny.toString());
        assertFalse(tinyCounts.get("has_more").getAsBoolean(), highTiny.toString());
        assertTrue(highTiny.get("next").isJsonNull(), highTiny.toString());
        assertFalse(highTiny.get("truncated").getAsBoolean(), highTiny.toString());

        JsonObject filtered = tool("jcode_audit", "{\"mode\":\"all\",\"reason\":\"public_api_no_internal_usage\",\"include_fields\":true,\"limit\":100}");
        JsonObject fReport = filtered.getAsJsonObject("report");
        JsonObject fSummary = fReport.getAsJsonObject("summary");
        assertEquals("public_api_no_internal_usage", fSummary.getAsJsonObject("filters").get("reason").getAsString(), fSummary.toString());
        for (JsonElement e : filtered.getAsJsonArray("evidence")) {
            assertEquals("public_api_no_internal_usage", e.getAsJsonObject().get("reason_code").getAsString(), filtered.toString());
        }
        assertTrue(fSummary.get("filtered_out_candidates").getAsInt() >= 0, fSummary.toString());
        JsonObject bad = rpc("{\"jsonrpc\":\"2.0\",\"id\":32,\"method\":\"tools/call\",\"params\":{\"name\":\"jcode_audit\",\"arguments\":{\"mode\":\"all\",\"min_confidence\":\"certain\"}}}", 32);
        assertTrue(bad.has("error") || bad.getAsJsonObject("result").toString().contains("invalid_min_confidence"), "非法 min_confidence 必须明确报错: " + bad);
    }

    @Test
    void zeroResultsExplainNegativeClaimSafetyInline() throws Exception {
        waitForIndex();
        JsonObject r = tool("jcode_routes", "{\"query\":\"/this-route-does-not-exist-xyz\"}");
        JsonObject idx = r.getAsJsonObject("index");
        assertTrue(idx.get("negative_claim_safe").getAsBoolean(), r.toString());
        assertTrue(idx.get("fresh").getAsBoolean(), r.toString());
        assertTrue(r.get("answer").getAsString().contains("可作为否定证据"), r.get("answer").getAsString());
        assertTrue(r.get("answer").getAsString().contains("verify"), "零结果 answer 应同时保留复核边界: " + r.get("answer").getAsString());
        assertTrue(r.getAsJsonArray("evidence").isEmpty(), r.toString());
        assertTrue(r.get("evidence_note").getAsString().contains("零命中"), r.toString());
        JsonObject miss = tool("jcode_config", "{\"mode\":\"trace\",\"key\":\"no.such.key\"}");
        String ans = miss.get("answer").getAsString();
        assertTrue(ans.contains("可作为否定证据") || ans.contains("不能作为否定证据"), ans);
        assertTrue(ans.contains("negative_claim_safe"), ans);
    }

    @Test
    void summaryOnlyCountsDoNotConsumeAPageAndCursorSurvivesProjectionSwitch() throws Exception {
        waitForIndex();
        JsonObject summary = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":3,\"summary_only\":true}");
        JsonObject counts = summary.getAsJsonObject("counts");
        assertEquals(0, counts.get("returned").getAsInt(), counts.toString());
        assertFalse(counts.get("expanded").getAsBoolean(), counts.toString());
        assertFalse(counts.has("truncated"), counts.toString());
        assertFalse(summary.has("report"), summary.toString());
        assertFalse(summary.has("evidence"), "summary_only 不应返回 evidence: " + summary.keySet());
        assertTrue(summary.getAsJsonObject("next").has("cursor"), summary.toString());
        String cursor = summary.getAsJsonObject("next").get("cursor").getAsString();

        JsonObject first = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":3,\"cursor\":\"" + cursor + "\"}");
        assertTrue(first.has("report") && first.has("evidence"), first.toString());
        assertEquals(counts.get("total").getAsInt(), first.getAsJsonObject("report").get("total").getAsInt(), first.toString());
        JsonObject firstPagination = first.getAsJsonObject("report").getAsJsonObject("pagination");
        assertTrue(firstPagination.toString().contains("offset"), firstPagination.toString());
        assertEquals(0, firstPagination.get("offset").getAsInt(), "从 summary_only 的 cursor 展开必须从 offset 0 开始而不是跳过隐藏页: " + first);
        assertEquals(3, first.getAsJsonArray("evidence").size(), first.toString());

        // verbose/detail/full 只是投影切换，不应让 cursor 失效。
        if (first.getAsJsonObject("next") != null && first.getAsJsonObject("next").has("cursor")) {
            String next = first.getAsJsonObject("next").get("cursor").getAsString();
            JsonObject verbose = tool("jcode_impact", "{\"mode\":\"references\",\"symbol_name\":\"helper\",\"limit\":3,\"verbose\":true,\"cursor\":\"" + next + "\"}");
            assertTrue(verbose.get("answer").getAsString().contains("找到"), verbose.toString());
        }
        // 查询条件真实改变时，明确报 cursor 不匹配而不是静默返回空页。
        JsonObject wrong = rpc("{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"tools/call\",\"params\":{\"name\":\"jcode_impact\",\"arguments\":{\"mode\":\"references\",\"symbol_name\":\"differentSymbol\",\"limit\":3,\"cursor\":\"" + cursor + "\"}}}", 31);
        assertTrue(wrong.has("error"), wrong.toString());
        assertTrue(wrong.getAsJsonObject("error").toString().contains("cursor"), wrong.toString());
    }

    @Test
    void legacyWorktreeDigestWithoutCountUsesExplicitUnknownWording() throws Exception {
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("state", "fresh");
        health.put("indexing", false);
        health.put("last_indexed_commit", "abcdef1234567890");
        health.put("head_commit", "abcdef1234567890");
        health.put("index_worktree_digest", "0123456789abcdef");
        health.put("current_worktree_digest", "0123456789abcdef");
        health.put("indexed_worktree_dirty_files", null);
        health.put("current_worktree_dirty_files", 3);
        String line = String.valueOf(INDEX_COMMIT_LINE.invoke(null, health));
        assertTrue(line.contains("脏文件数未知/摘要 0123456789abcdef"), line);
        assertTrue(line.contains("脏文件 3 个/摘要 0123456789abcdef"), line);
        assertFalse(line.contains("?"), "未知数量必须用明确文案，不能输出 ?: " + line);
    }
}
