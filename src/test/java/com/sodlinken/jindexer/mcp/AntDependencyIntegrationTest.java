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
 * Ant/Ivy 依赖索引与 find_dependencies 集成测试（issue #10）：
 * ivy.xml、build.xml 内联 Ivy 声明、嵌套 ivy.xml 默认被扫描并可通过 dep_type=IVY 查询。
 */
class AntDependencyIntegrationTest {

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
        write("ivy.xml", """
            <?xml version="1.0" encoding="UTF-8"?>
            <ivy-module version="2.0">
              <info organisation="com.example" module="demo" revision="1.0.0"/>
              <dependencies>
                <dependency org="org.springframework" name="spring-core" rev="6.1.0" conf="compile->default(compile)"/>
                <dependency org="org.junit.jupiter" name="junit-jupiter" rev="5.10.0" conf="test->default(*)"/>
                <dependency org="com.mysql" name="mysql-connector-j" rev="8.3.0" conf="runtime->default(runtime)"/>
                <dependency org="org.projectlombok" name="lombok" rev="1.18.30" conf="provided->default"/>
              </dependencies>
            </ivy-module>
            """);
        write("build.xml", """
            <project name="demo" default="jar">
              <target name="resolve">
                <taskdef name="ivy" classname="org.apache.ivy.ant.IvyTask"/>
                <ivy:resolve/>
              </target>
              <target name="extra">
                <dependency file="libs/local-only.jar"/>
                <dependency org="org.slf4j" name="slf4j-api" rev="2.0.9" conf="compile"/>
              </target>
            </project>
            """);
        write("tools/ivy.xml", """
            <ivy-module version="2.0">
              <info organisation="com.example" module="tools" revision="1.0.0"/>
              <dependencies>
                <dependency org="commons-io" name="commons-io" rev="2.15.1" conf="compile"/>
              </dependencies>
            </ivy-module>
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
    void findsIvyDependenciesFromIvyXmlBuildXmlAndNestedModules() throws Exception {
        waitForIndex();

        JsonObject ivy = tool("find_dependencies", "{\"query\":\"*\",\"dep_type\":\"IVY\",\"limit\":50}");
        assertEquals(6, ivy.get("total").getAsInt(), ivy.toString());
        JsonArray deps = ivy.getAsJsonArray("dependencies");
        assertEquals(6, deps.size(), ivy.toString());
        for (JsonElement e : deps) {
            assertEquals("IVY", e.getAsJsonObject().get("type").getAsString(), e.toString());
        }
        assertTrue(ivy.has("notice"), "检测到 Ant 构建文件时应返回 notice: " + ivy);
        assertTrue(ivy.get("notice").getAsString().contains("Ivy"), ivy.toString());

        JsonObject spring = findByArtifact(deps, "spring-core");
        assertNotNull(spring, ivy.toString());
        assertEquals("org.springframework", spring.get("group_id").getAsString());
        assertEquals("6.1.0", spring.get("version").getAsString());
        assertEquals("compile", spring.get("scope").getAsString());
        assertEquals("ivy.xml", spring.get("file").getAsString());

        JsonObject junit = findByArtifact(deps, "junit-jupiter");
        assertNotNull(junit, ivy.toString());
        assertEquals("test", junit.get("scope").getAsString());

        JsonObject mysql = findByArtifact(deps, "mysql-connector-j");
        assertNotNull(mysql, ivy.toString());
        assertEquals("runtime", mysql.get("scope").getAsString());

        JsonObject lombok = findByArtifact(deps, "lombok");
        assertNotNull(lombok, ivy.toString());
        assertEquals("provided", lombok.get("scope").getAsString());

        JsonObject slf4j = findByArtifact(deps, "slf4j-api");
        assertNotNull(slf4j, "build.xml 中带 org/name/rev 的 Ivy dependency 应被解析: " + ivy);
        assertEquals("build.xml", slf4j.get("file").getAsString());
        assertEquals("2.0.9", slf4j.get("version").getAsString());

        JsonObject commonsIo = findByArtifact(deps, "commons-io");
        assertNotNull(commonsIo, "子目录中的 ivy.xml 也应按扫描范围解析: " + ivy);
        assertEquals("tools/ivy.xml", commonsIo.get("file").getAsString());
        assertEquals("2.15.1", commonsIo.get("version").getAsString());

        // file 级无关 <dependency file="..."> 不应进入依赖表
        JsonArray files = ivy.getAsJsonArray("dependencies");
        for (JsonElement e : files) {
            assertNotEquals("local-only.jar", e.getAsJsonObject().get("artifact_id").getAsString());
        }

        JsonObject filtered = tool("find_dependencies", "{\"query\":\"junit\",\"dep_type\":\"ivy\",\"limit\":20}");
        assertEquals(1, filtered.get("total").getAsInt(), filtered.toString());
        assertEquals("junit-jupiter", filtered.getAsJsonArray("dependencies").get(0).getAsJsonObject().get("artifact_id").getAsString());

        JsonObject none = tool("find_dependencies", "{\"query\":\"*\",\"dep_type\":\"GRADLE\",\"limit\":20}");
        assertEquals(0, none.get("total").getAsInt(), none.toString());
    }

    @Test
    void rejectsUnknownDependencyType() throws Exception {
        waitForIndex();
        JsonObject bad = rawTool("find_dependencies", "{\"query\":\"*\",\"dep_type\":\"npm\"}");
        assertTrue(bad.has("error"), bad.toString());
        assertTrue(bad.getAsJsonObject("error").get("message").getAsString().contains("dep_type"), bad.toString());
    }

    private static JsonObject findByArtifact(JsonArray deps, String artifactId) {
        for (JsonElement e : deps) {
            JsonObject o = e.getAsJsonObject();
            if (artifactId.equals(o.get("artifact_id").getAsString())) return o;
        }
        return null;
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
