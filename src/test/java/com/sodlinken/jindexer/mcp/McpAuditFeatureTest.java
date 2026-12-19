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
 * 端到端测试：真实 McpServer + 临时 Java/YAML 项目 + 后台索引，
 * 覆盖条件装配评估、配置键追踪与调用图覆盖率标注三类审计能力。
 */
class McpAuditFeatureTest {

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

    // ==================== 条件装配 ====================

    @Test
    void conditionalBeansFollowAssumedConfigAndStayUnknownWithoutIt() throws Exception {
        waitForIndex();

        JsonObject off = tool("find_conditional_beans",
            "{\"config_overrides\":\"jairouter.security.jwt.enabled=false\",\"include_unknown\":true}");
        assertTrue(off.toString().contains("jairouter.security.jwt.enabled"), "假设应被回显: " + off);
        assertTrue(off.getAsJsonArray("absent").toString().contains("jwtService"),
            "假设 enabled=false 时 jwtService 应列为将缺席: " + off);
        assertTrue(off.getAsJsonArray("unknown").toString().contains("codec"),
            "@ConditionalOnMissingBean 必须归入 unknown 而不是 absent: " + off);
        assertTrue(off.getAsJsonObject("summary").get("absent").getAsInt() >= 1, off.toString());
        assertTrue(off.getAsJsonObject("summary").get("unknown").getAsInt() >= 1, off.toString());

        // 默认折叠 unknown：只保留计数，明细只在 include_unknown=true 时展开
        JsonObject folded = tool("find_conditional_beans",
            "{\"config_overrides\":\"jairouter.security.jwt.enabled=false\"}");
        assertTrue(folded.getAsJsonObject("summary").get("unknown").getAsInt() >= 1, folded.toString());
        assertTrue(folded.get("unknown_folded").getAsBoolean(), folded.toString());
        assertEquals(0, folded.getAsJsonArray("unknown").size(), folded.toString());
        assertFalse(folded.getAsJsonArray("beans").toString().contains("codec"),
            "默认不应展开 unknown 明细: " + folded);
        assertTrue(folded.getAsJsonArray("absent").toString().contains("jwtService"), folded.toString());
        assertTrue(folded.get("hint").getAsString().contains("include_unknown=true"), folded.toString());

        JsonObject none = tool("find_conditional_beans", "{\"include_unknown\":true}");
        assertFalse(none.getAsJsonArray("present").toString().contains("jwtService"),
            "未给出假设值时不能声称 jwtService 存在（matchIfMissing 不等于已知取值）: " + none);
        assertTrue(none.getAsJsonArray("unknown").toString().contains("jwtService"),
            "未给出假设值时 jwtService 应为 unknown: " + none);

        JsonObject on = tool("find_conditional_beans",
            "{\"config_overrides\":\"jairouter.security.jwt.enabled=true\"}");
        assertTrue(on.getAsJsonArray("present").toString().contains("jwtService"),
            "假设 enabled=true 时 jwtService 应列为存在（havingValue=true 匹配）: " + on);
        assertTrue(on.has("coverage"), on.toString());
    }

    // ==================== 配置键追踪 ====================

    @Test
    void traceConfigKeyConnectsYamlBindingsAndReadSites() throws Exception {
        waitForIndex();

        JsonObject r = tool("trace_config_key", "{\"config_key\":\"jairouter.security.jwt.enabled\"}");
        assertTrue(r.getAsJsonArray("config_entries").size() >= 1, "应命中 application.yml 中的键: " + r);
        assertTrue(r.getAsJsonArray("config_entries").toString().contains("application.yml"), r.toString());
        assertTrue(r.getAsJsonArray("bindings").toString().contains("enabled"),
            "应命中 @ConfigurationProperties 字段 enabled: " + r);

        JsonObject camel = tool("trace_config_key", "{\"config_key\":\"jairouter.security.jwt.tokenHeaderName\"}");
        assertTrue(camel.getAsJsonArray("bindings").toString().contains("tokenHeaderName"),
            "camelCase 查询应按 relaxed binding 命中 token-header-name: " + camel);

        JsonObject timeout = tool("trace_config_key", "{\"config_key\":\"app.timeout\"}");
        assertTrue(timeout.getAsJsonArray("bindings").toString().contains("timeout"),
            "应命中 @Value 字段: " + timeout);
        assertTrue(timeout.getAsJsonArray("config_entries").size() >= 1, timeout.toString());

        JsonObject mode = tool("trace_config_key", "{\"config_key\":\"app.mode\"}");
        assertTrue(mode.getAsJsonArray("bindings").toString().contains("getProperty"),
            "应命中 Environment.getProperty 读取点: " + mode);

        JsonObject parent = tool("trace_config_key", "{\"config_key\":\"jairouter.security.jwt\"}");
        assertTrue(parent.getAsJsonObject("summary").get("bindings").getAsInt() >= 2,
            "父键应关联其下所有绑定: " + parent);

        JsonObject miss = tool("trace_config_key", "{\"config_key\":\"no.such.key\"}");
        assertEquals(0, miss.getAsJsonArray("config_entries").size(), miss.toString());
        assertEquals(0, miss.getAsJsonArray("bindings").size(), miss.toString());
        assertTrue(miss.get("coverage").getAsString().contains("空结果"));
    }

    // ==================== 调用图 ====================

    @Test
    void callGraphHonoursLambdasMethodReferencesAndCoverage() throws Exception {
        waitForIndex();

        // run → lambda 体内 this.handle(v)：已解析为限定名，精确调用方
        JsonObject callers = tool("get_call_graph",
            "{\"method_name\":\"com.example.Flow.handle\",\"direction\":\"callers\"}");
        assertEquals("exact", callers.get("match_mode").getAsString(), callers.toString());
        assertTrue(callers.getAsJsonArray("callers").toString().contains("com.example.Flow.run"),
            "lambda 体内调用应被记录为 run 的调用: " + callers);
        JsonObject coverage = callers.getAsJsonObject("coverage");
        assertNotNull(coverage.get("limitations"), callers.toString());
        assertFalse(coverage.get("complete").getAsBoolean(), callers.toString());

        // fanout → this::deliver 方法引用：以名称保留，宽松查询 deliver 的调用方
        JsonObject loose = tool("get_call_graph",
            "{\"method_name\":\"com.example.Flow.deliver\",\"direction\":\"callers\"}");
        assertEquals("loose_name_only", loose.get("match_mode").getAsString(), loose.toString());
        assertTrue(loose.getAsJsonArray("callers").toString().contains("com.example.Flow.fanout"),
            "方法引用调用方应被宽松匹配命中: " + loose);
        assertTrue(loose.getAsJsonArray("callers").toString().contains("unresolved_name_match"),
            "宽松匹配项必须标注 unresolved_name_match: " + loose);
        assertTrue(loose.has("notice"), "宽松匹配必须带提示: " + loose);

        // fanout 的 callees 应包含 method_reference 记录
        JsonObject fanout = tool("get_call_graph",
            "{\"method_name\":\"com.example.Flow.fanout\",\"direction\":\"callees\"}");
        JsonArray callees = fanout.getAsJsonArray("callees");
        boolean hasReference = false;
        boolean hasKind = false;
        boolean hasResolvedFlag = false;
        for (JsonElement e : callees) {
            JsonObject c = e.getAsJsonObject();
            if (c.has("kind") && "method_reference".equals(c.get("kind").getAsString())) hasKind = true;
            if (c.has("resolved_file") && c.get("resolved_file").isJsonPrimitive()) hasResolvedFlag = true;
            if (c.toString().contains("method_reference") && c.toString().contains("::deliver")) hasReference = true;
        }
        assertTrue(hasKind, "callees 必须标注 kind: " + fanout);
        assertTrue(hasReference, "fanout 的 callees 应包含方法引用边 this::deliver: " + fanout);
        assertTrue(hasResolvedFlag, "callees 必须标注是否已解析: " + fanout);

        // 空结果必须带诚实提示而非暗示“无调用”
        JsonObject none = tool("get_call_graph",
            "{\"method_name\":\"com.example.Flow.noSuchMethod\",\"direction\":\"callers\"}");
        assertEquals(0, none.get("total").getAsInt(), none.toString());
        assertTrue(none.has("notice"), "空调用图结果必须附带提示: " + none);
    }

    // ==================== 夹具与辅助 ====================

    private void writeFixtureFiles() throws Exception {
        write("src/main/resources/application.yml", """
            jairouter:
              security:
                jwt:
                  enabled: false
                  token-header-name: X-Token
            app:
              timeout: 3000
              mode: prod
            """);
        write("src/main/java/com/example/JwtProperties.java", """
            package com.example;

            import org.springframework.boot.context.properties.ConfigurationProperties;

            @ConfigurationProperties(prefix = "jairouter.security.jwt")
            public class JwtProperties {
                private boolean enabled;
                private String tokenHeaderName;

                public boolean isEnabled() { return enabled; }
                public void setEnabled(boolean enabled) { this.enabled = enabled; }
                public String getTokenHeaderName() { return tokenHeaderName; }
                public void setTokenHeaderName(String tokenHeaderName) { this.tokenHeaderName = tokenHeaderName; }
            }
            """);
        write("src/main/java/com/example/JwtAutoConfig.java", """
            package com.example;

            import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
            import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
            import org.springframework.context.annotation.Bean;
            import org.springframework.context.annotation.Configuration;

            @Configuration
            public class JwtAutoConfig {
                @Bean
                @ConditionalOnProperty(prefix = "jairouter.security.jwt", name = "enabled", havingValue = "true", matchIfMissing = true)
                public Object jwtService() {
                    return new Object();
                }

                @Bean
                @ConditionalOnMissingBean
                public Object codec() {
                    return new Object();
                }
            }
            """);
        write("src/main/java/com/example/ConfigReader.java", """
            package com.example;

            import org.springframework.beans.factory.annotation.Value;
            import org.springframework.core.env.Environment;
            import org.springframework.stereotype.Component;

            @Component
            public class ConfigReader {
                @Value("${app.timeout:3000}")
                private long timeout;

                private final Environment env;

                public ConfigReader(Environment env) {
                    this.env = env;
                }

                public String mode() {
                    return env.getProperty("app.mode", "default");
                }
            }
            """);
        write("src/main/java/com/example/Flow.java", """
            package com.example;

            import java.util.List;

            public class Flow {
                private final Repo repo;

                public Flow(Repo repo) {
                    this.repo = repo;
                }

                public void handle(String v) {
                    this.repo.save(v);
                }

                public void run(List<String> values) {
                    this.repo.stream().forEach(v -> this.handle(v));
                    this.repo.stream().map(this::handle);
                }

                public void fanout() {
                    this.repo.stream().forEach(this::deliver);
                }

                public void deliver(String v) {
                    this.repo.save(v);
                }

                interface Repo {
                    void save(String v);
                    java.util.stream.Stream<String> stream();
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
            assertTrue(accepted.toString().contains("index_status"), accepted.toString());
        }
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            status = tool("index_status", "{}");
            String jobStatus = jobStatus(status);
            if ("failed".equals(jobStatus)) fail("后台索引失败: " + status);
            if ("succeeded".equals(jobStatus) && isIdleAndIndexed(status)) return status;
            if (jobStatus == null && isIdleAndIndexed(status)) return status;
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
