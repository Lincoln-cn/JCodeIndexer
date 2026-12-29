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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心 3.9.0 / C3：jcode_config(mode:"chain") 与 full 档 trace_config_chain —— 配置项 → 绑定字段 → 静态读取点 → 调用图 → 注解行为入口。
 * 覆盖四层语义分离（配置项存在 ≠ 绑定存在 ≠ 静态读取 ≠ 运行时生效）、gaps 的否定声明边界、relaxed binding、
 * callees 方向的 config_reader 入口语义、条件装配关系（inferred）、不透明 cursor 分页、summary_only 与 JSON-RPC -32602 参数错误。
 */
class ConfigChainFacadeTest {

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

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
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

    // ------------------------------------------------------------ fixture

    private void writeFixtureFiles() throws Exception {
        write("src/main/resources/application.yml", """
            demo:
              cache:
                enabled: true
                ttl-seconds: 30
              mail:
                host: smtp.example.com
              unused:
                value: x
              record:
                label: hello
              extra:
                mode: fast
              threshold:
                limit: 5
            """);
        write("src/main/java/com/example/DemoProperties.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "demo.cache")
            public class DemoProperties {
                private boolean enabled;
                private long ttlSeconds;

                public boolean isEnabled() {
                    return enabled;
                }

                public void setEnabled(boolean enabled) {
                    this.enabled = enabled;
                }

                public long getTtlSeconds() {
                    return ttlSeconds;
                }

                public void setTtlSeconds(long ttlSeconds) {
                    this.ttlSeconds = ttlSeconds;
                }
            }
            """);
        write("src/main/java/com/example/CacheService.java", """
            package com.example;

            import org.springframework.stereotype.Component;

            @Component
            public class CacheService {
                private final DemoProperties props;

                public CacheService(DemoProperties props) {
                    this.props = props;
                }

                public String describe() {
                    return props.isEnabled() + ":" + props.getTtlSeconds();
                }
            }
            """);
        write("src/main/java/com/example/MailSettings.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Value;
            import org.springframework.stereotype.Component;

            @Component
            public class MailSettings {
                @Value("${demo.mail.host}")
                private String host;

                public String getHost() {
                    return host;
                }
            }
            """);
        write("src/main/java/com/example/UnreadSettings.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Value;
            import org.springframework.stereotype.Component;

            @Component
            public class UnreadSettings {
                @Value("${demo.unused.value}")
                private String value;

                public String getValue() {
                    return value;
                }
            }
            """);
        write("src/main/java/com/example/RecordProperties.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "demo.record")
            public record RecordProperties(String label) {
                public String describe() {
                    return label();
                }
            }
            """);
        write("src/main/java/com/example/EnvReader.java", """
            package com.example;

            import org.springframework.core.env.Environment;
            import org.springframework.stereotype.Component;

            @Component
            public class EnvReader {
                private final Environment env;

                public EnvReader(Environment env) {
                    this.env = env;
                }

                public String mode() {
                    return label(env.getProperty("demo.extra.mode"));
                }

                private String label(String value) {
                    return "[" + value + "]";
                }
            }
            """);
        write("src/main/java/com/example/ThresholdService.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Value;
            import org.springframework.scheduling.annotation.Scheduled;
            import org.springframework.stereotype.Component;

            @Component
            public class ThresholdService {
                @Value("${demo.threshold.limit:10}")
                private int limit;

                @Scheduled(fixedDelay = 5000)
                public void check() {
                    if (limit < 0) {
                        throw new IllegalStateException("negative limit");
                    }
                }
            }
            """);
        write("src/main/java/com/example/MailClient.java", """
            package com.example;

            public class MailClient {
                public String host() {
                    return "mail";
                }
            }
            """);
        write("src/main/java/com/example/MailToggle.java", """
            package com.example;

            import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
            import org.springframework.context.annotation.Bean;
            import org.springframework.context.annotation.Configuration;

            @Configuration
            public class MailToggle {
                @Bean
                @ConditionalOnProperty(prefix = "demo.mail", name = "host")
                public MailClient mailClient() {
                    return new MailClient();
                }
            }
            """);
        write("src/main/java/com/example/DemoController.java", """
            package com.example;

            import org.springframework.scheduling.annotation.Scheduled;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class DemoController {
                private final CacheService cacheService;
                private final MailSettings mailSettings;

                public DemoController(CacheService cacheService, MailSettings mailSettings) {
                    this.cacheService = cacheService;
                    this.mailSettings = mailSettings;
                }

                @GetMapping("/cache")
                public String cache() {
                    return cacheService.describe();
                }

                @Scheduled(fixedDelay = 1000)
                public void reportMail() {
                    mailSettings.getHost();
                }
            }
            """);
    }

    private void write(String relative, String content) throws Exception {
        Path p = projectDir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ helpers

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

    private JsonObject rawTool(String name, String argumentsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 8);
        request.addProperty("method", "tools/call");
        JsonObject params = new JsonObject();
        params.addProperty("name", name);
        params.add("arguments", JsonParser.parseString(argumentsJson == null ? "{}" : argumentsJson));
        request.add("params", params);
        return rpc(request.toString(), 8);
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

    private JsonObject chain(String argsJson) throws Exception {
        JsonObject a = JsonParser.parseString(argsJson).getAsJsonObject();
        a.addProperty("mode", "chain");
        return tool("jcode_config", a.toString());
    }

    private static JsonArray arr(JsonObject o, String key) {
        assertTrue(o.has(key) && o.get(key).isJsonArray(), "缺少数组字段 " + key + ": " + o);
        return o.getAsJsonArray(key);
    }

    private static List<JsonObject> objs(JsonObject o, String key) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonElement e : arr(o, key)) out.add(e.getAsJsonObject());
        return out;
    }

    // ------------------------------------------------------------ tests

    @Test
    void chainGetterPathReachesRouteAndCarriesEnvelope() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.cache.enabled\"}");
        for (String key : new String[]{"answer", "evidence", "counts", "chains", "config_entries", "bindings",
            "conditional_usages", "gaps", "coverage", "verify", "next", "index", "truncated", "truncated_reason", "report"}) {
            assertTrue(r.has(key), "信封缺少 " + key + ": " + r);
        }
        assertFalse(r.has("expanded"), r.toString());
        String answer = r.get("answer").getAsString();
        assertTrue(answer.contains("jcode_config chain"), answer);
        assertTrue(answer.contains("demo.cache.enabled"), answer);

        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals("callers", counts.get("direction").getAsString());
        assertEquals(3, counts.get("depth").getAsInt());
        assertTrue(counts.get("bindings_total").getAsInt() >= 1, counts.toString());
        assertTrue(counts.get("value_reads").getAsInt() >= 1, counts.toString());
        assertTrue(counts.get("getter_refs").getAsInt() >= 1, counts.toString());
        assertTrue(counts.get("config_entries_total").getAsInt() >= 1, counts.toString());
        assertEquals(counts.get("total").getAsInt(), counts.get("chains_total").getAsInt());
        assertEquals(counts.get("chains_total").getAsInt(), counts.get("chains_returned").getAsInt());
        assertEquals("callers", r.getAsJsonObject("report").get("direction").getAsString());
        assertEquals(counts.get("value_reads").getAsInt(), r.getAsJsonObject("report").get("value_reads").getAsInt());

        // 配置项条目：exact 命中、带 file:line
        boolean entryFound = false;
        for (JsonObject e : objs(r, "config_entries")) {
            if ("demo.cache.enabled".equals(e.get("key").getAsString())) {
                entryFound = true;
                assertEquals("exact", e.get("match_type").getAsString());
                assertTrue(e.get("line").getAsInt() > 0, e.toString());
                assertTrue(e.get("file").getAsString().endsWith("application.yml"), e.toString());
            }
        }
        assertTrue(entryFound, "未找到配置项 demo.cache.enabled: " + r.get("config_entries"));

        // 绑定：@ConfigurationProperties 字段
        JsonObject bound = null;
        for (JsonObject b : objs(r, "bindings")) {
            if ("demo.cache.enabled".equals(b.get("config_key").getAsString())) bound = b;
        }
        assertNotNull(bound, "未找到绑定: " + r.get("bindings"));
        assertEquals("enabled", bound.get("field_name").getAsString());
        assertEquals("exact", bound.get("match_type").getAsString());
        assertEquals("com.example.DemoProperties", bound.get("owner_qualified_name").getAsString());
        assertTrue(bound.get("binding_type").getAsString().contains("ConfigurationProperties"), bound.toString());
        assertEquals(1, bound.get("getter_refs").getAsInt(), bound.toString());
        assertEquals(1, bound.get("value_reads").getAsInt(), bound.toString());

        // 链路：getter 调用 → describe → cache()（@GetMapping http_route）
        JsonObject routeChain = null;
        for (JsonObject c : objs(r, "chains")) {
            JsonObject ep = c.getAsJsonObject("entry_point");
            if ("http_route".equals(ep.get("kind").getAsString())) routeChain = c;
        }
        assertNotNull(routeChain, "未找到到 http_route 的链路: " + r.get("chains"));
        assertEquals("callers", routeChain.get("direction").getAsString());
        assertEquals(1, routeChain.get("depth").getAsInt(), routeChain.toString());
        // DemoController 通过字段 cacheService 调用 describe：现有调用图对“字段接收者”的推断置信度为 inferred，
        // 链路整体置信度取读取点(exact)与图边(inferred)的较弱者 → inferred。
        assertEquals("inferred", routeChain.get("confidence").getAsString(), routeChain.toString());
        JsonObject ep = routeChain.getAsJsonObject("entry_point");
        assertTrue(ep.get("detail").getAsString().contains("/cache"), ep.toString());
        assertTrue(ep.get("symbol").getAsString().contains("DemoController"), ep.toString());
        JsonArray steps = routeChain.getAsJsonArray("steps");
        assertEquals(2, steps.size(), routeChain.toString());
        JsonObject first = steps.get(0).getAsJsonObject();
        assertEquals("getter_call", first.get("kind").getAsString(), first.toString());
        assertEquals("com.example.CacheService.describe", first.get("from").getAsString());
        assertEquals("com.example.DemoProperties.isEnabled", first.get("to").getAsString());
        assertTrue(first.get("line").getAsInt() > 0, first.toString());
        JsonObject second = steps.get(1).getAsJsonObject();
        // callers 方向的图边按调用方向记录（from=调用方，to=被调用方），从读取点向外依次排列
        assertEquals("com.example.DemoController.cache", second.get("from").getAsString());
        assertEquals("com.example.CacheService.describe", second.get("to").getAsString());
        assertEquals("direct_call", second.get("kind").getAsString(), second.toString());
        assertEquals("inferred", second.get("confidence").getAsString(), second.toString());

        // 3 层语义都在结果里：条目、绑定、读取点；且 answer 不承诺运行时生效
        assertTrue(objs(r, "gaps").isEmpty(), "该场景不应有 gaps: " + r.get("gaps"));
        assertFalse(answer.contains("运行时一定会生效"), answer);
        assertTrue(answer.contains("静态"), answer);
        // evidence 引用读取点 file:line
        JsonArray evidence = arr(r, "evidence");
        assertFalse(evidence.isEmpty(), r.toString());
        JsonObject ev0 = evidence.get(0).getAsJsonObject();
        assertEquals("config_chain", ev0.get("kind").getAsString());
        assertEquals("com.example.CacheService.describe", ev0.get("symbol").getAsString());
        assertTrue(ev0.get("line").getAsInt() > 0, ev0.toString());
        // verify 给出可复现命令
        boolean grep = false;
        for (JsonElement v : arr(r, "verify")) if (v.getAsString().startsWith("git grep -n -F 'demo.cache.enabled'")) grep = true;
        assertTrue(grep, r.get("verify").toString());
        assertTrue(r.get("next").isJsonNull(), "单页完整结果 next 应为 null: " + r.get("next"));
    }

    @Test
    void chainValueToScheduledAndConditionalGate() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.mail.host\"}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals(1, counts.get("bindings_total").getAsInt(), counts.toString());

        JsonObject scheduled = null;
        for (JsonObject c : objs(r, "chains")) {
            if ("scheduled".equals(c.getAsJsonObject("entry_point").get("kind").getAsString())) scheduled = c;
        }
        assertNotNull(scheduled, "未找到到 @Scheduled 入口的链路: " + r.get("chains"));
        assertEquals(0, scheduled.get("depth").getAsInt(), scheduled.toString());
        assertEquals("com.example.DemoController.reportMail",
            scheduled.getAsJsonObject("entry_point").get("symbol").getAsString(), scheduled.toString());
        JsonObject step0 = scheduled.getAsJsonArray("steps").get(0).getAsJsonObject();
        assertEquals("getter_call", step0.get("kind").getAsString(), step0.toString());
        assertEquals("com.example.DemoController.reportMail", step0.get("from").getAsString(), step0.toString());
        assertEquals("com.example.MailSettings.getHost", step0.get("to").getAsString(), step0.toString());

        // 条件装配关系：inferred，不冒充运行时结论
        List<JsonObject> conds = objs(r, "conditional_usages");
        assertEquals(1, conds.size(), r.get("conditional_usages").toString());
        JsonObject cond = conds.get(0);
        assertEquals("demo.mail.host", cond.get("key").getAsString());
        assertEquals("exact", cond.get("match_type").getAsString());
        assertEquals("@ConditionalOnProperty", cond.get("annotation").getAsString());
        assertEquals("com.example.MailToggle.mailClient", cond.get("target").getAsString());
        assertEquals("bean_method", cond.get("target_kind").getAsString());
        assertEquals("self", cond.get("scope").getAsString());
        assertEquals("unknown", cond.get("evaluation").getAsString());
        assertEquals("conditional_gate", cond.get("relation").getAsString());
        assertEquals("inferred", cond.get("confidence").getAsString());
        assertTrue(cond.get("line").getAsInt() > 0, cond.toString());
        String conditionText = cond.get("condition").getAsString();
        assertTrue(conditionText.contains("prefix=") && conditionText.contains("demo.mail"), cond.toString());
        assertTrue(conditionText.contains("name=") && conditionText.contains("host"), cond.toString());
        assertTrue(r.get("answer").getAsString().contains("conditional_usages 1 条"), r.get("answer").getAsString());
        assertTrue(r.get("answer").getAsString().contains("inferred"));
    }

    @Test
    void chainDirectFieldReadToScheduled() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.threshold.limit\"}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals(1, counts.get("field_reads").getAsInt(), counts.toString());
        assertEquals(0, counts.get("getter_refs").getAsInt(), counts.toString());
        JsonObject bound = objs(r, "bindings").get(0);
        assertTrue(bound.get("binding_type").getAsString().contains("Value"), bound.toString());
        assertEquals("limit", bound.get("field_name").getAsString());

        JsonObject ch = null;
        for (JsonObject c : objs(r, "chains")) {
            if ("scheduled".equals(c.getAsJsonObject("entry_point").get("kind").getAsString())) ch = c;
        }
        assertNotNull(ch, "未找到字段直读到 @Scheduled 的链路: " + r.get("chains"));
        JsonObject step0 = ch.getAsJsonArray("steps").get(0).getAsJsonObject();
        assertEquals("field_read", step0.get("kind").getAsString(), ch.toString());
        assertEquals("com.example.ThresholdService.check", step0.get("from").getAsString(), ch.toString());
        assertEquals("com.example.ThresholdService.limit", step0.get("to").getAsString(), ch.toString());
        assertEquals("exact", step0.get("confidence").getAsString(), ch.toString());
        assertEquals(0, ch.get("depth").getAsInt(), ch.toString());
    }

    @Test
    void chainZeroReaderAndUnreachedEntryAreGapsNotNegativeClaims() throws Exception {
        waitForIndex();

        // 未被任何静态读取点读取：value_reads=0 → no_static_reader gap，而不是“未使用”的结论
        JsonObject unread = chain("{\"config_key\":\"demo.unused.value\"}");
        JsonObject uc = unread.getAsJsonObject("counts");
        assertEquals(1, uc.get("bindings_total").getAsInt(), uc.toString());
        assertEquals(0, uc.get("value_reads").getAsInt(), uc.toString());
        assertEquals(0, uc.get("chains_returned").getAsInt(), uc.toString());
        assertEquals(0, arr(unread, "chains").size());
        assertTrue(objs(unread, "gaps").stream().anyMatch(g -> "no_static_reader".equals(g.get("kind").getAsString())),
            unread.get("gaps").toString());
        String ua = unread.get("answer").getAsString();
        assertTrue(ua.contains("value_reads=0"), ua);
        assertTrue(ua.contains("不等于运行时未使用"), ua);
        assertTrue(ua.contains("no_static_reader"), ua);
        assertEquals("exact", objs(unread, "config_entries").get(0).get("match_type").getAsString());
        assertEquals(0, objs(unread, "conditional_usages").size());

        // 有静态读取点但到不了注解行为入口：no_entry_within_depth，不是“没有行为”
        JsonObject env = chain("{\"config_key\":\"demo.extra.mode\"}");
        JsonObject ec = env.getAsJsonObject("counts");
        assertEquals(0, ec.get("getter_refs").getAsInt(), ec.toString());
        assertEquals(1, ec.get("environment_reads").getAsInt(), ec.toString());
        assertEquals(0, ec.get("chains_returned").getAsInt(), ec.toString());
        JsonObject envBound = objs(env, "bindings").get(0);
        assertEquals("Environment", envBound.get("binding_type").getAsString(), envBound.toString());
        JsonObject gap = null;
        for (JsonObject g : objs(env, "gaps")) if ("no_entry_within_depth".equals(g.get("kind").getAsString())) gap = g;
        assertNotNull(gap, env.get("gaps").toString());
        assertEquals("environment_read", gap.get("reader_kind").getAsString(), gap.toString());
        assertEquals("com.example.EnvReader.mode", gap.get("reader_method").getAsString(), gap.toString());
        assertEquals("callers", gap.get("direction").getAsString(), gap.toString());
        assertEquals(3, gap.get("depth").getAsInt(), gap.toString());
        String ea = env.get("answer").getAsString();
        assertTrue(ea.contains("gaps 1 条"), ea);
        assertFalse(ea.contains("运行时未使用"), "不应把 gaps 写成运行时结论: " + ea);
    }

    @Test
    void chainCalleesDirectionUsesConfigReaderEntryPoint() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.extra.mode\",\"direction\":\"callees\",\"depth\":2}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals("callees", counts.get("direction").getAsString());
        assertEquals(2, counts.get("depth").getAsInt());
        List<JsonObject> chains = objs(r, "chains");
        assertFalse(chains.isEmpty(), "callees 方向应列出读取方法的下游方法: " + r);
        JsonObject down = null;
        for (JsonObject c : chains) {
            assertEquals("callees", c.get("direction").getAsString(), c.toString());
            JsonObject ep = c.getAsJsonObject("entry_point");
            assertEquals("config_reader", ep.get("kind").getAsString(), c.toString());
            assertEquals("com.example.EnvReader.mode", ep.get("symbol").getAsString(), c.toString());
            assertTrue(ep.get("detail").getAsString().contains("非注解行为入口"), ep.toString());
            boolean reachesLabel = false;
            for (JsonElement s : c.getAsJsonArray("steps")) {
                if ("com.example.EnvReader.label".equals(s.getAsJsonObject().get("to").getAsString())) reachesLabel = true;
            }
            if (reachesLabel) down = c;
        }
        assertNotNull(down, "未找到 EnvReader.mode → EnvReader.label 的下游链路: " + chains);
        assertEquals(1, down.get("depth").getAsInt(), down.toString());
        JsonObject s0 = down.getAsJsonArray("steps").get(0).getAsJsonObject();
        assertEquals("environment_read", s0.get("kind").getAsString(), down.toString());
        assertEquals("org.springframework.core.env.Environment.getProperty", s0.get("to").getAsString(), down.toString());
        JsonObject s1 = down.getAsJsonArray("steps").get(1).getAsJsonObject();
        assertEquals("com.example.EnvReader.mode", s1.get("from").getAsString(), down.toString());
        assertEquals("com.example.EnvReader.label", s1.get("to").getAsString(), down.toString());
        assertTrue(objs(r, "gaps").stream().noneMatch(g -> "no_entry_within_depth".equals(g.get("kind").getAsString())),
            "callees 方向不应产生 callers 的 no_entry_within_depth: " + r.get("gaps"));
        assertTrue(r.get("answer").getAsString().contains("config_reader"), r.get("answer").getAsString());
    }

    @Test
    void chainPaginationIsOpaqueAndHasNoGaps() throws Exception {
        waitForIndex();
        JsonObject full = chain("{\"config_key\":\"demo.cache\",\"limit\":50}");
        JsonObject fc = full.getAsJsonObject("counts");
        int n = fc.get("total").getAsInt();
        assertTrue(n >= 2, "父键 demo.cache 应关联多个子绑定链路: " + full);
        assertEquals(n, fc.get("chains_returned").getAsInt(), fc.toString());
        assertEquals(n, arr(full, "chains").size());
        assertTrue(full.get("next").isJsonNull(), full.get("next").toString());

        Set<String> keysFull = new LinkedHashSet<>();
        for (JsonObject c : objs(full, "chains")) keysFull.add(c.get("binding_ref").getAsString() + "|" + c.getAsJsonArray("steps").get(0).getAsJsonObject().get("to").getAsString());
        assertEquals(n, keysFull.size(), "完整结果内部出现重复链路: " + keysFull);

        // limit=1 翻页：不透明 cursor、无重复无遗漏
        Set<String> keysPaged = new LinkedHashSet<>();
        String cursor = null;
        int pages = 0;
        while (true) {
            String args = "{\"config_key\":\"demo.cache\",\"limit\":1" + (cursor == null ? "" : ",\"cursor\":\"" + cursor + "\"") + "}";
            JsonObject page = chain(args);
            pages++;
            List<JsonObject> ch = objs(page, "chains");
            assertEquals(1, ch.size(), page.toString());
            assertEquals(1, page.getAsJsonObject("counts").get("returned").getAsInt(), page.toString());
            assertEquals(n, page.getAsJsonObject("counts").get("total").getAsInt(), page.toString());
            assertTrue(page.get("evidence").getAsJsonArray().size() <= 5);
            JsonObject c = ch.get(0);
            String key = c.get("binding_ref").getAsString() + "|" + c.getAsJsonArray("steps").get(0).getAsJsonObject().get("to").getAsString();
            assertTrue(keysPaged.add(key), "翻页出现重复链路: " + key);
            JsonElement next = page.get("next");
            if (next.isJsonNull()) break;
            assertTrue(next.isJsonObject() && next.getAsJsonObject().has("cursor"), "next 应为对象 {\"cursor\":...}: " + next);
            cursor = next.getAsJsonObject().get("cursor").getAsString();
            assertTrue(pages <= n + 1, "翻页过多，可能死循环");
        }
        assertEquals(n, pages, "页数应等于链路总数");
        assertEquals(keysFull, keysPaged, "翻页并集应与完整结果一致");
    }

    @Test
    void chainSummaryOnlyOmitsDetailsAndDoesNotConsumeACursor() throws Exception {
        waitForIndex();
        JsonObject full = chain("{\"config_key\":\"demo.cache\",\"limit\":1}");
        int n = full.getAsJsonObject("counts").get("total").getAsInt();
        assertTrue(n >= 2, full.getAsJsonObject("counts").toString());
        String firstCursor = full.getAsJsonObject("next").get("cursor").getAsString();
        String firstKey = full.getAsJsonArray("chains").get(0).getAsJsonObject().get("binding_ref").getAsString()
            + "|" + full.getAsJsonArray("chains").get(0).getAsJsonObject().getAsJsonArray("steps").get(0).getAsJsonObject().get("to").getAsString();

        JsonObject sum = chain("{\"config_key\":\"demo.cache\",\"limit\":1,\"summary_only\":true}");
        for (String key : new String[]{"answer", "counts", "verify", "next", "index", "truncated", "expanded", "detail_omitted"}) {
            assertTrue(sum.has(key), "summary_only 缺少 " + key + ": " + sum);
        }
        for (String absent : new String[]{"chains", "evidence", "report", "bindings", "config_entries", "gaps"}) {
            assertFalse(sum.has(absent), "summary_only 不应展开 " + absent + ": " + sum);
        }
        assertFalse(sum.get("expanded").getAsBoolean());
        assertTrue(sum.get("detail_omitted").getAsBoolean());
        assertEquals(0, sum.getAsJsonObject("counts").get("returned").getAsInt(), sum.getAsJsonObject("counts").toString());
        assertEquals(n, sum.getAsJsonObject("counts").get("total").getAsInt(), sum.getAsJsonObject("counts").toString());
        assertTrue(sum.get("answer").getAsString().contains("摘要模式不返回 chains 明细"), sum.get("answer").getAsString());
        assertFalse(sum.get("next").isJsonNull(), "有后续链路时 summary_only 也应返回 next.cursor: " + sum.get("next"));

        // 用 summary_only 返回的 cursor 切回明细：offset 未被摘要调用消耗，仍从第 1 条开始
        String c = sum.getAsJsonObject("next").get("cursor").getAsString();
        JsonObject detail = chain("{\"config_key\":\"demo.cache\",\"limit\":1,\"cursor\":\"" + c + "\"}");
        assertFalse(detail.has("detail_omitted"), detail.toString());
        JsonObject first = detail.getAsJsonArray("chains").get(0).getAsJsonObject();
        String k = first.get("binding_ref").getAsString() + "|" + first.getAsJsonArray("steps").get(0).getAsJsonObject().get("to").getAsString();
        assertEquals(firstKey, k, "摘要调用不应推进分页 offset: " + detail);
        assertFalse(firstCursor.isBlank());
    }

    @Test
    void chainRecordAccessorIsInferredAndNeverClaimedRuntime() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.record.label\"}");
        JsonObject c = r.getAsJsonObject("counts");
        assertEquals(1, c.get("bindings_total").getAsInt(), c.toString());
        assertEquals(1, c.get("value_reads").getAsInt(), c.toString());
        assertEquals(1, c.get("getter_refs").getAsInt(), c.toString());
        JsonObject b = objs(r, "bindings").get(0);
        assertEquals("label", b.get("field_name").getAsString(), b.toString());
        assertEquals(1, b.get("getter_refs").getAsInt(), b.toString());
        assertTrue(b.get("accessors").toString().contains("RecordProperties.label"), b.toString());
        // 读取来自 record 隐式同名访问器的推断，说明注记必须出现
        assertTrue(r.has("notes") && r.get("notes").toString().contains("record"), r.has("notes") ? r.get("notes").toString() : "");
        // describe 没有调用方、本身也不是行为入口 → no_entry_within_depth（gaps 而非“无行为”）
        JsonObject gap = null;
        for (JsonObject g : objs(r, "gaps")) if ("no_entry_within_depth".equals(g.get("kind").getAsString())) gap = g;
        assertNotNull(gap, r.get("gaps").toString());
        assertEquals("getter_call", gap.get("reader_kind").getAsString(), gap.toString());
        assertEquals("com.example.RecordProperties.describe", gap.get("reader_method").getAsString(), gap.toString());
        assertTrue(r.get("answer").getAsString().contains("不同层次"), "不得把静态推断写成运行时生效: " + r.get("answer").getAsString());
    }

    @Test
    void chainEmptyHitExplainsWhyEmptyIsNotProofOfUnused() throws Exception {
        waitForIndex();
        JsonObject r = chain("{\"config_key\":\"demo.no.such.key\"}");
        JsonObject c = r.getAsJsonObject("counts");
        assertEquals(0, c.get("config_entries_total").getAsInt(), c.toString());
        assertEquals(0, c.get("bindings_total").getAsInt(), c.toString());
        assertEquals(0, c.get("total").getAsInt(), c.toString());
        assertTrue(objs(r, "chains").isEmpty());
        assertTrue(objs(r, "gaps").isEmpty());
        assertTrue(objs(r, "evidence").isEmpty(), r.get("evidence").toString());
        assertTrue(r.has("evidence_note"), r.toString());
        String a = r.get("answer").getAsString();
        assertTrue(a.contains("配置项与绑定均未命中"), a);
        assertTrue(a.contains("空结果不是「未使用」的证明"), a);
        assertFalse(r.get("truncated").getAsBoolean(), r.get("truncated").toString());
        assertTrue(r.get("next").isJsonNull());
    }

    @Test
    void chainEntriesWithoutBindingsStillWarnInsteadOfClaimingUsage() throws Exception {
        waitForIndex();
        // demo.orphan.key 不在 yml 中；构造一个只有配置项、没有静态绑定的父键：demo.orphan 也不存在 →
        // 改用 demo.mail.host 所在文件的父键 demo.record：entry（demo.record.label）存在 + 绑定存在，不属于本分支。
        // 本测试聚焦“仅有条目无绑定”的语义：换一个仅有 YAML 条目、无任何 @ConfigurationProperties/@Value 的键。
        write("src/main/resources/extra-orphan.yml", "demo:\n  orphan:\n    key: some-value\n");
        // 触发一次全量重索引以纳入新配置文件
        JsonObject accepted = tool("jcode_index", "{\"mode\":\"reindex\"}");
        assertEquals("accepted", accepted.getAsJsonObject("report").get("status").getAsString(), accepted.toString());
        long deadline = System.currentTimeMillis() + 60_000;
        JsonObject r = null;
        while (System.currentTimeMillis() < deadline) {
            r = chain("{\"config_key\":\"demo.orphan.key\"}");
            if (r.getAsJsonObject("counts").get("config_entries_total").getAsInt() > 0) break;
            Thread.sleep(300);
        }
        assertNotNull(r);
        JsonObject c = r.getAsJsonObject("counts");
        assertTrue(c.get("config_entries_total").getAsInt() >= 1, "重索引后应命中孤立的配置项条目: " + c);
        assertEquals(0, c.get("bindings_total").getAsInt(), c.toString());
        assertEquals(0, c.get("total").getAsInt(), c.toString());
        String a = r.get("answer").getAsString();
        assertTrue(a.contains("未匹配到任何 @ConfigurationProperties / @Value / Environment 静态绑定字段"), a);
        assertTrue(a.contains("不能据此判定为未使用"), a);
        assertEquals("exact", objs(r, "config_entries").stream()
            .filter(e -> "demo.orphan.key".equals(e.get("key").getAsString())).findFirst().orElseThrow().get("match_type").getAsString());
    }

    @Test
    void chainErrorsUseJsonRpcInvalidParams() throws Exception {
        waitForIndex();
        JsonObject resp = rawTool("jcode_config", "{\"mode\":\"chain\"}");
        assertTrue(resp.has("error"), "缺少 config_key 应报 JSON-RPC error: " + resp);
        JsonObject err = resp.getAsJsonObject("error");
        assertEquals(-32602, err.get("code").getAsInt(), err.toString());
        String msg = err.toString();
        assertTrue(msg.contains("config_key"), msg);

        JsonObject resp2 = rawTool("jcode_config", "{\"mode\":\"chain\",\"config_key\":\"demo.cache.enabled\",\"direction\":\"sideways\"}");
        assertTrue(resp2.has("error"), resp2.toString());
        assertEquals(-32602, resp2.getAsJsonObject("error").get("code").getAsInt(), resp2.toString());
        assertTrue(resp2.getAsJsonObject("error").toString().contains("direction"), resp2.toString());

        JsonObject resp3 = rawTool("jcode_config", "{\"mode\":\"chain\",\"config_key\":\"demo.cache.enabled\",\"depth\":-1}");
        assertTrue(resp3.has("error"), resp3.toString());
        assertEquals(-32602, resp3.getAsJsonObject("error").get("code").getAsInt(), resp3.toString());

        JsonObject resp4 = rawTool("jcode_config", "{\"mode\":\"chain\",\"config_key\":\"demo.cache.enabled\",\"limit\":0}");
        assertTrue(resp4.has("error"), resp4.toString());
        assertEquals(-32602, resp4.getAsJsonObject("error").get("code").getAsInt(), resp4.toString());

        // depth 超过 5 截到 5；limit 超过 200 截到 200（不报错）
        JsonObject clamped = chain("{\"config_key\":\"demo.cache.enabled\",\"depth\":99,\"limit\":100000}");
        assertEquals(5, clamped.getAsJsonObject("counts").get("depth").getAsInt(), clamped.getAsJsonObject("counts").toString());
        assertEquals(200, clamped.getAsJsonObject("report").get("limit").getAsInt(), clamped.getAsJsonObject("report").toString());
    }

    @Test
    void fullProfileExposesTraceConfigChainDirectlyAndShapesChains() throws Exception {
        waitForIndex();
        server.shutdown();
        server = startServer("full");
        List<String> names = toolNames();
        assertTrue(names.contains("trace_config_chain"), names.toString());

        JsonObject r = tool("trace_config_chain", "{\"config_key\":\"demo.cache\"}");
        for (String key : new String[]{"config_key", "normalized_key", "direction", "depth", "summary", "config_entries",
            "bindings", "chains", "conditional_usages", "gaps", "coverage", "total", "returned", "offset", "limit",
            "has_more"}) {
            assertTrue(r.has(key), "trace_config_chain 缺少 " + key + ": " + r);
        }
        assertFalse(r.has("answer"), "底层工具不套 facade 信封: " + r.keySet());
        int total = r.get("total").getAsInt();
        assertTrue(total >= 2, r.toString());
        assertEquals(total, r.getAsJsonArray("chains").size(), r.toString());
        assertEquals(5, r.get("limit").getAsInt(), "默认 limit 应为 5: " + r.get("limit"));
        assertFalse(r.get("has_more").getAsBoolean(), r.toString());
        // 与既有底层工具一致：无后续页时 next_offset / stop_reason 为 null（JSON 序列化后可能省略该键）
        assertFalse(r.has("next_offset") && !r.get("next_offset").isJsonNull(), r.toString());
        assertFalse(r.has("stop_reason") && !r.get("stop_reason").isJsonNull(), r.toString());
        assertEquals("demo.cache", r.get("config_key").getAsString());
        assertEquals("callers", r.get("direction").getAsString());
        assertEquals(3, r.get("depth").getAsInt());

        // relaxed binding：camelCase 查询键规范化后与 kebab 绑定一致
        JsonObject relaxed = tool("trace_config_chain", "{\"config_key\":\"demo.cache.ttlSeconds\",\"limit\":1}");
        assertEquals("demo.cache.ttl-seconds", relaxed.get("normalized_key").getAsString(), relaxed.toString());
        assertEquals("ttlSeconds", relaxed.getAsJsonArray("bindings").get(0).getAsJsonObject().get("field_name").getAsString(), relaxed.toString());
        JsonObject ch = relaxed.getAsJsonArray("chains").get(0).getAsJsonObject();
        assertEquals("com.example.DemoProperties.getTtlSeconds", ch.getAsJsonArray("steps").get(0).getAsJsonObject().get("to").getAsString(), ch.toString());

        // 直接工具的参数校验也走 -32602
        JsonObject bad = rawTool("trace_config_chain", "{}");
        assertTrue(bad.has("error"), bad.toString());
        assertEquals(-32602, bad.getAsJsonObject("error").get("code").getAsInt(), bad.toString());

        // full 档不应暴露 facade
        JsonObject noFacade = rawTool("jcode_config", "{\"mode\":\"chain\",\"config_key\":\"demo.cache.enabled\"}");
        assertTrue(noFacade.has("error"), noFacade.toString());
    }
}
