package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sodlinken.jindexer.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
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
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 3.8.0 C2 (#18)：jcode_impact mode=tests 最小测试选择。
 */
class ImpactTestsFacadeTest {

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
        outBuffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuffer, true, StandardCharsets.UTF_8));
        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion></project>\n");
        write(".gitignore", ".jindexer/\ntarget/\n");

        write("src/main/java/com/example/Chain.java", """
            package com.example;
            public class Chain {
                public void a() { b(); }
                public void b() { c(); }
                public void c() { d(); }
                public void d() { }
            }
            """);
        write("src/test/java/com/example/ChainATest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class ChainATest {
                private Chain chain = new Chain();
                @Test void testA() { chain.a(); }
            }
            """);
        write("src/test/java/com/example/ChainBTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class ChainBTest {
                private Chain chain = new Chain();
                @Test void testB() { chain.b(); }
            }
            """);
        write("src/test/java/com/example/ChainDTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class ChainDTest {
                private Chain chain = new Chain();
                @Test void testD() { chain.d(); }
            }
            """);
        write("src/test/java/com/example/ChainParamTest.java", """
            package com.example;
            import org.junit.jupiter.params.ParameterizedTest;
            public class ChainParamTest {
                private Chain chain = new Chain();
                @ParameterizedTest
                void paramC() { chain.c(); }
            }
            """);

        write("src/main/java/com/example/Greeter.java", """
            package com.example;
            public interface Greeter {
                String greet();
            }
            """);
        write("src/main/java/com/example/GreeterImpl.java", """
            package com.example;
            public class GreeterImpl implements Greeter {
                @Override
                public String greet() { return "hi"; }
            }
            """);
        write("src/main/java/com/example/GreeterCaller.java", """
            package com.example;
            public class GreeterCaller {
                private Greeter greeter;
                public GreeterCaller(Greeter greeter) { this.greeter = greeter; }
                public String run() { return greeter.greet(); }
            }
            """);
        write("src/test/java/com/example/GreeterRunTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class GreeterRunTest {
                private GreeterCaller caller = new GreeterCaller(new GreeterImpl());
                @Test void runThroughInterface() { caller.run(); }
            }
            """);

        write("src/main/java/com/example/Lib.java", """
            package com.example;
            public class Lib {
                public void utility() { }
            }
            """);
        write("src/main/java/com/example/WeakCaller.java", """
            package com.example;
            public class WeakCaller {
                public void use() { utility(); }
            }
            """);
        write("src/test/java/com/example/WeakCallerTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class WeakCallerTest {
                private WeakCaller caller = new WeakCaller();
                @Test void weakUse() { caller.use(); }
            }
            """);

        write("src/main/java/com/example/Pricer.java", """
            package com.example;
            public class Pricer {
                public int price() { return 1; }
            }
            """);
        write("src/test/java/com/example/PricerTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class PricerTest {
                @Test void nothing() { }
            }
            """);

        write("src/main/java/com/example/Lonely.java", """
            package com.example;
            public class Lonely {
                public void alone() { }
            }
            """);

        write("src/main/java/com/example/AppService.java", """
            package com.example;
            public class AppService {
                public String alpha() { return "a"; }
                public String beta() { return "b"; }
                public String gamma() { return "g"; }
                public String delta() { return "d"; }
            }
            """);
        write("src/test/java/com/example/AppServiceAlphaTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class AppServiceAlphaTest {
                private AppService service = new AppService();
                @Test void usesAlpha() { service.alpha(); }
            }
            """);
        write("src/test/java/com/example/AppServiceBetaTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class AppServiceBetaTest {
                private AppService service = new AppService();
                @Test void usesBeta() { service.beta(); }
            }
            """);
        // #39：@Nested 测试类使用外层 @InjectMocks 风格字段、两层嵌套使用内层自有字段
        write("src/main/java/com/example/MonitoringController.java", """
            package com.example;
            public class MonitoringController {
                public String getConfiguration() { return "cfg"; }
                public String getMonitoringStatus() { return "ok"; }
            }
            """);
        write("src/test/java/com/example/MonitoringControllerTest.java", """
            package com.example;
            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;
            public class MonitoringControllerTest {
                private MonitoringController controller = new MonitoringController();

                @Nested
                class GetConfigurationTests {
                    @Test void returnsConfiguration() { controller.getConfiguration(); }
                }

                @Nested
                class StatusTests {
                    private MonitoringController inner = new MonitoringController();

                    @Nested
                    class DeepTests {
                        @Test void status() { inner.getMonitoringStatus(); }
                    }
                }
            }
            """);

        // #41：生命周期方法（外层/内层 @BeforeEach、@AfterEach、JUnit4 @Before、父类 @BeforeEach）
        write("src/main/java/com/example/Billing.java", """
            package com.example;
            public class Billing {
                public String audit() { return "a"; }
                public String cleanup() { return "c"; }
                public String innerSetup() { return "i"; }
                public String baseSetup() { return "b"; }
                public String charge() { return "x"; }
            }
            """);
        write("src/test/java/com/example/BillingTest.java", """
            package com.example;
            import org.junit.jupiter.api.AfterEach;
            import org.junit.jupiter.api.BeforeEach;
            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;
            public class BillingTest {
                private Billing billing = new Billing();

                @BeforeEach void setUp() { billing.audit(); }
                @AfterEach void tearDown() { billing.cleanup(); }

                @Test void charges() { billing.charge(); }
                @Test void chargesAgain() { billing.charge(); }

                @Nested
                class InnerTests {
                    @BeforeEach void innerSetUp() { billing.innerSetup(); }
                    @Test void refunds() { billing.charge(); }
                }
            }
            """);
        write("src/test/java/com/example/LegacyBillingTest.java", """
            package com.example;
            import org.junit.Before;
            import org.junit.Test;
            public class LegacyBillingTest {
                private Billing billing = new Billing();
                @Before public void init() { billing.audit(); }
                @Test public void legacyCharges() { billing.charge(); }
            }
            """);
        write("src/test/java/com/example/AbstractBillingTest.java", """
            package com.example;
            import org.junit.jupiter.api.BeforeEach;
            public abstract class AbstractBillingTest {
                protected Billing billing = new Billing();
                @BeforeEach void baseSetUp() { billing.baseSetup(); }
            }
            """);
        write("src/test/java/com/example/ConcreteBillingTest.java", """
            package com.example;
            import org.junit.jupiter.api.Test;
            public class ConcreteBillingTest extends AbstractBillingTest {
                private Billing billing = new Billing();
                @Test void concrete() { billing.charge(); }
            }
            """);
        server = startServer();
        awaitIndexed();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.shutdown();
        System.setOut(originalOut);
    }

    private McpServer startServer() throws Exception {
        outBuffer.reset();
        Config config = new Config();
        config.setProjectRoot(projectDir);
        config.setDataDir(projectDir.resolve(".jindexer"));
        config.setWatchEnabled(false);
        config.setAutoRefresh(false);
        config.setToolProfile("core");
        return new McpServer(config);
    }

    private void write(String relative, String content) throws Exception {
        Path p = projectDir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private JsonObject rpc(String method, String paramsJson) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", 18);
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
                    && el.getAsJsonObject().get("id").getAsInt() == 18) {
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

    private void awaitIndexed() throws Exception {
        long deadline = System.currentTimeMillis() + 120_000;
        boolean started = false;
        while (System.currentTimeMillis() < deadline) {
            JsonObject report = tool("jcode_index", "{\"mode\":\"status\"}").getAsJsonObject("report");
            int symbols = report.has("symbols") && !report.get("symbols").isJsonNull() ? report.get("symbols").getAsInt() : 0;
            boolean indexing = report.has("indexing") && report.get("indexing").getAsBoolean();
            JsonObject job = report.has("job") && report.get("job").isJsonObject() ? report.getAsJsonObject("job") : null;
            if (job != null && "failed".equals(job.has("status") ? job.get("status").getAsString() : "")) fail("索引失败: " + report);
            if (symbols > 0 && !indexing) return;
            if (!started && job == null) {
                tool("jcode_index", "{\"mode\":\"reindex\"}");
                started = true;
            }
            Thread.sleep(200);
        }
        fail("索引等待超时");
    }

    private int currentSymbols() throws Exception {
        JsonObject report = tool("jcode_index", "{\"mode\":\"status\"}").getAsJsonObject("report");
        return report.has("symbols") && !report.get("symbols").isJsonNull() ? report.get("symbols").getAsInt() : 0;
    }

    private void reindexAndWait(int minSymbols) throws Exception {
        tool("jcode_index", "{\"mode\":\"reindex\"}");
        long deadline = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(300);
            JsonObject report = tool("jcode_index", "{\"mode\":\"status\"}").getAsJsonObject("report");
            int symbols = report.has("symbols") && !report.get("symbols").isJsonNull() ? report.get("symbols").getAsInt() : 0;
            boolean indexing = report.has("indexing") && report.get("indexing").getAsBoolean();
            JsonObject job = report.has("job") && report.get("job").isJsonObject() ? report.getAsJsonObject("job") : null;
            if (job != null && "failed".equals(job.has("status") ? job.get("status").getAsString() : "")) fail("重索引失败: " + report);
            if (symbols >= minSymbols && !indexing) return;
        }
        fail("重索引等待超时");
    }

    private static JsonObject testFor(JsonObject response, String testSymbol) {
        for (JsonElement el : response.getAsJsonArray("tests")) {
            JsonObject t = el.getAsJsonObject();
            if (testSymbol.equals(t.get("test").getAsString())) return t;
        }
        return null;
    }

    private static JsonObject changeFor(JsonObject response, String symbol) {
        for (JsonElement el : response.getAsJsonArray("changes")) {
            JsonObject c = el.getAsJsonObject();
            if (symbol.equals(c.get("symbol").getAsString())) return c;
        }
        return null;
    }

    private static boolean gitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "git " + Arrays.toString(args) + " failed: " + out);
    }

    // ------------------------------------------------------------------------------------

    @Test
    void strongTestsAreLayeredByDepthWithPathEvidence() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"depth\":4,\"limit\":50}");
        for (String key : new String[]{"answer", "evidence", "counts", "tests", "changes", "weak_candidates",
            "suggested_commands", "risks", "verify", "next", "index", "truncated", "report"}) {
            assertTrue(r.has(key), "tests 响应缺少 " + key + ": " + r);
        }
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals(4, counts.get("tests_total").getAsInt(), r.toString());
        assertEquals(4, counts.get("returned").getAsInt(), r.toString());
        assertEquals(4, counts.get("tests_returned").getAsInt(), r.toString());
        assertEquals(1, counts.get("direct").getAsInt(), r.toString());
        assertEquals(3, counts.get("transitive").getAsInt(), r.toString());
        assertEquals(1, counts.get("changes_total").getAsInt(), r.toString());
        assertEquals(1, counts.get("covered_changes").getAsInt(), r.toString());
        assertEquals(0, counts.get("weak_candidates_total").getAsInt(), r.toString());
        assertFalse(counts.has("related_tests"), "旧 related_tests 字段应已移除: " + counts);
        assertFalse(r.has("related_tests"), "旧 related_tests 字段应已移除: " + r);

        JsonObject direct = testFor(r, "com.example.ChainDTest.testD");
        assertNotNull(direct, r.toString());
        assertEquals("com.example.ChainDTest#testD", direct.get("selector").getAsString(), direct.toString());
        assertEquals("com.example.ChainDTest", direct.get("test_class").getAsString(), direct.toString());
        assertEquals("testD", direct.get("method").getAsString(), direct.toString());
        assertEquals("src/test/java/com/example/ChainDTest.java", direct.get("file").getAsString(), direct.toString());
        assertTrue(direct.get("line").getAsInt() > 0, direct.toString());
        assertEquals("direct", direct.get("bucket").getAsString(), direct.toString());
        assertEquals(1, direct.get("depth").getAsInt(), direct.toString());
        assertEquals("inferred", direct.get("confidence").getAsString(), direct.toString());
        JsonObject dCover = direct.getAsJsonArray("covers").get(0).getAsJsonObject();
        assertEquals("com.example.Chain.d", dCover.get("changed_symbol").getAsString(), dCover.toString());
        assertEquals("direct", dCover.get("bucket").getAsString(), dCover.toString());
        assertEquals("inferred", dCover.get("confidence").getAsString(), dCover.toString());
        JsonObject dEdge = dCover.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("com.example.ChainDTest.testD", dEdge.get("from").getAsString(), dEdge.toString());
        assertEquals("com.example.Chain.d", dEdge.get("to").getAsString(), dEdge.toString());
        assertEquals("direct_call", dEdge.get("kind").getAsString(), dEdge.toString());
        assertEquals("inferred", dEdge.get("confidence").getAsString(), dEdge.toString());
        assertEquals("src/test/java/com/example/ChainDTest.java", dEdge.get("file").getAsString(), dEdge.toString());
        assertTrue(dEdge.get("line").getAsInt() > 0, dEdge.toString());

        JsonObject deep = testFor(r, "com.example.ChainATest.testA");
        assertNotNull(deep, r.toString());
        assertEquals("transitive", deep.get("bucket").getAsString(), deep.toString());
        assertEquals(4, deep.get("depth").getAsInt(), deep.toString());
        assertEquals("inferred", deep.get("confidence").getAsString(), deep.toString());
        JsonObject aCover = deep.getAsJsonArray("covers").get(0).getAsJsonObject();
        assertEquals("transitive", aCover.get("bucket").getAsString(), aCover.toString());
        assertEquals(4, aCover.get("depth").getAsInt(), aCover.toString());
        String reason = aCover.get("reason").getAsString();
        assertEquals("com.example.ChainATest.testA → com.example.Chain.a → com.example.Chain.b → com.example.Chain.c → com.example.Chain.d", reason, aCover.toString());
        JsonArray aEdges = aCover.getAsJsonArray("edges");
        assertEquals(4, aEdges.size(), aCover.toString());
        assertEquals("inferred", aEdges.get(0).getAsJsonObject().get("confidence").getAsString(), aCover.toString());
        assertEquals("exact", aEdges.get(1).getAsJsonObject().get("confidence").getAsString(), aCover.toString());
        assertEquals("exact", aEdges.get(3).getAsJsonObject().get("confidence").getAsString(), aCover.toString());
        assertEquals("com.example.Chain.d", aEdges.get(3).getAsJsonObject().get("to").getAsString(), aCover.toString());

        JsonObject param = testFor(r, "com.example.ChainParamTest.paramC");
        assertNotNull(param, r.toString());
        assertEquals("transitive", param.get("bucket").getAsString(), param.toString());
        assertEquals(2, param.get("depth").getAsInt(), param.toString());

        JsonObject change = changeFor(r, "com.example.Chain.d");
        assertNotNull(change, r.toString());
        assertEquals("method", change.get("kind").getAsString(), change.toString());
        assertEquals("covered", change.get("status").getAsString(), change.toString());
        assertEquals(4, change.get("covered_by_tests").getAsInt(), change.toString());

        String answer = r.get("answer").getAsString();
        assertTrue(answer.contains("强关联测试 4 个（direct 1、transitive 3）"), answer);
        assertTrue(answer.contains("本页返回 4 条"), answer);
        assertTrue(answer.contains("不能据此跳过测试") || answer.contains("弱候选"), answer);
        assertTrue(r.getAsJsonArray("risks").toString().contains("静态调用图"), r.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("inferred"), r.toString());
        String verify = r.getAsJsonArray("verify").toString();
        assertTrue(verify.contains("git grep -n -F 'd'"), verify);
        assertTrue(verify.contains("read "), verify);
        assertFalse(r.getAsJsonArray("evidence").isEmpty(), r.toString());

        JsonArray commands = r.getAsJsonArray("suggested_commands");
        assertEquals(1, commands.size(), r.toString());
        JsonObject cmd = commands.get(0).getAsJsonObject();
        assertEquals("maven", cmd.get("tool").getAsString(), cmd.toString());
        assertFalse(cmd.get("executed").getAsBoolean(), cmd.toString());
        assertEquals(4, cmd.get("covers_tests").getAsInt(), cmd.toString());
        String command = cmd.get("command").getAsString();
        assertTrue(command.startsWith("mvn -Dtest="), command);
        assertTrue(command.contains("com.example.ChainDTest#testD"), command);
        assertTrue(command.endsWith(" test"), command);
    }

    @Test
    void inferredInterfaceDispatchIsTransitiveWithInferredConfidence() throws Exception {
        JsonObject r = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.GreeterImpl.greet\",\"depth\":3,\"limit\":50}");
        JsonObject t = testFor(r, "com.example.GreeterRunTest.runThroughInterface");
        assertNotNull(t, r.toString());
        assertEquals("transitive", t.get("bucket").getAsString(), t.toString());
        assertEquals("inferred", t.get("confidence").getAsString(), t.toString());
        assertEquals(3, t.get("depth").getAsInt(), t.toString());
        JsonObject cover = t.getAsJsonArray("covers").get(0).getAsJsonObject();
        assertEquals("com.example.GreeterImpl.greet", cover.get("changed_symbol").getAsString(), cover.toString());
        JsonArray edges = cover.getAsJsonArray("edges");
        assertEquals(3, edges.size(), cover.toString());
        assertEquals("com.example.GreeterRunTest.runThroughInterface", edges.get(0).getAsJsonObject().get("from").getAsString(), cover.toString());
        assertEquals("com.example.GreeterCaller.run", edges.get(0).getAsJsonObject().get("to").getAsString(), cover.toString());
        assertEquals("inferred", edges.get(0).getAsJsonObject().get("confidence").getAsString(), cover.toString());
        JsonObject impl = edges.get(2).getAsJsonObject();
        assertEquals("com.example.Greeter.greet", impl.get("from").getAsString(), impl.toString());
        assertEquals("com.example.GreeterImpl.greet", impl.get("to").getAsString(), impl.toString());
        assertEquals("interface_impl", impl.get("kind").getAsString(), impl.toString());
        assertEquals("inferred", impl.get("confidence").getAsString(), impl.toString());
        assertTrue(r.getAsJsonArray("risks").toString().contains("inferred"), r.toString());
    }

    @Test
    void weakCandidatesStayOutOfStrongTests() throws Exception {
        JsonObject weak = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Lib.utility\",\"depth\":3}");
        JsonObject counts = weak.getAsJsonObject("counts");
        assertEquals(0, counts.get("tests_total").getAsInt(), weak.toString());
        assertEquals(0, counts.get("tests_returned").getAsInt(), weak.toString());
        assertEquals(1, counts.get("weak_candidates_total").getAsInt(), weak.toString());
        assertEquals(1, counts.get("weak_candidates_returned").getAsInt(), weak.toString());
        assertEquals(1, counts.get("weak_only_changes").getAsInt(), weak.toString());
        assertEquals(0, weak.getAsJsonArray("tests").size(), weak.toString());
        JsonObject w = weak.getAsJsonArray("weak_candidates").get(0).getAsJsonObject();
        assertEquals("name_only_path", w.get("bucket").getAsString(), w.toString());
        assertEquals("com.example.Lib.utility", w.get("changed_symbol").getAsString(), w.toString());
        assertEquals("com.example.WeakCallerTest.weakUse", w.get("test").getAsString(), w.toString());
        assertEquals("com.example.WeakCallerTest", w.get("test_class").getAsString(), w.toString());
        assertEquals("weakUse", w.get("method").getAsString(), w.toString());
        assertEquals("name_only", w.get("confidence").getAsString(), w.toString());
        assertTrue(w.get("line").getAsInt() > 0, w.toString());
        JsonArray wedges = w.getAsJsonArray("edges");
        assertTrue(wedges.size() >= 2, w.toString());
        JsonObject lastEdge = wedges.get(wedges.size() - 1).getAsJsonObject();
        assertEquals("name_only", lastEdge.get("confidence").getAsString(), lastEdge.toString());
        assertEquals("com.example.Lib.utility", lastEdge.get("to").getAsString(), lastEdge.toString());
        JsonObject change = changeFor(weak, "com.example.Lib.utility");
        assertEquals("weak_only", change.get("status").getAsString(), change.toString());
        String answer = weak.get("answer").getAsString();
        assertTrue(answer.contains("未发现与这些改动关联的测试，不能据此跳过测试"), answer);
        assertTrue(answer.contains("弱候选"), answer);
        assertTrue(weak.getAsJsonArray("risks").toString().contains("name_only_path"), weak.toString());

        JsonObject np = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Pricer.price\",\"depth\":2}");
        assertEquals(0, np.getAsJsonObject("counts").get("tests_total").getAsInt(), np.toString());
        JsonObject pattern = null;
        for (JsonElement el : np.getAsJsonArray("weak_candidates")) {
            if ("name_pattern".equals(el.getAsJsonObject().get("bucket").getAsString())) pattern = el.getAsJsonObject();
        }
        assertNotNull(pattern, np.toString());
        assertEquals("PricerTest", pattern.get("test_class").getAsString(), pattern.toString());
        assertEquals("Pricer", pattern.get("source_class").getAsString(), pattern.toString());
        assertEquals("NAME_PATTERN", pattern.get("mapping_type").getAsString(), pattern.toString());
        assertTrue(pattern.get("file").getAsString().endsWith("PricerTest.java"), pattern.toString());
        assertFalse(pattern.has("edges"), "name_pattern 不是调用路径，不应有 edges: " + pattern);
        assertEquals("weak_only", changeFor(np, "com.example.Pricer.price").get("status").getAsString(), np.toString());
        assertTrue(np.getAsJsonArray("risks").toString().contains("name_pattern"), np.toString());

        JsonObject none = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Lonely.alone\",\"depth\":2}");
        assertEquals(0, none.getAsJsonObject("counts").get("tests_total").getAsInt(), none.toString());
        assertEquals(0, none.getAsJsonObject("counts").get("weak_candidates_total").getAsInt(), none.toString());
        assertEquals("no_test_found", changeFor(none, "com.example.Lonely.alone").get("status").getAsString(), none.toString());
        assertTrue(none.get("answer").getAsString().contains("未发现与这些改动关联的测试，不能据此跳过测试"), none.toString());

        JsonObject unknown = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.NoSuchThing\",\"depth\":2}");
        assertEquals(0, unknown.getAsJsonObject("counts").get("changes_total").getAsInt(), unknown.toString());
        assertTrue(unknown.get("answer").getAsString().contains("不能据此跳过测试"), unknown.toString());
        assertTrue(unknown.getAsJsonArray("risks").toString().contains("未匹配到索引"), unknown.toString());
    }

    @Test
    void gitDiffLocatesChangedMethodsAndFilesIsWholeFile() throws Exception {
        Assumptions.assumeTrue(gitAvailable(), "git 不可用，跳过 git diff 用例");
        git(projectDir, "init", "-q");
        git(projectDir, "config", "user.email", "test@example.com");
        git(projectDir, "config", "user.name", "test");
        git(projectDir, "add", "-A");
        git(projectDir, "commit", "-q", "-m", "base");

        // 行级变更：只改 beta 与 gamma 两行，alpha / delta 保持不变
        write("src/main/java/com/example/AppService.java", """
            package com.example;
            public class AppService {
                public String alpha() { return "a"; }
                public String beta() { return "changed"; }
                public String gamma() { return alpha(); }
                public String delta() { return "d"; }
            }
            """);

        JsonObject r = tool("jcode_impact", "{\"mode\":\"tests\",\"base\":\"HEAD\",\"depth\":3,\"limit\":50}");
        JsonObject counts = r.getAsJsonObject("counts");
        assertEquals(2, counts.get("changes_total").getAsInt(), r.toString());
        assertEquals(2, counts.get("changes_listed").getAsInt(), r.toString());
        Set<String> changed = new HashSet<>();
        for (JsonElement el : r.getAsJsonArray("changes")) changed.add(el.getAsJsonObject().get("symbol").getAsString());
        assertTrue(changed.contains("com.example.AppService.beta"), r.toString());
        assertTrue(changed.contains("com.example.AppService.gamma"), r.toString());
        assertFalse(changed.contains("com.example.AppService.alpha"), "未改动的 alpha 不应出现: " + r);
        assertFalse(changed.contains("com.example.AppService.delta"), "未改动的 delta 不应出现: " + r);
        assertEquals("covered", changeFor(r, "com.example.AppService.beta").get("status").getAsString(), r.toString());
        assertEquals("no_test_found", changeFor(r, "com.example.AppService.gamma").get("status").getAsString(), r.toString());
        JsonObject t = testFor(r, "com.example.AppServiceBetaTest.usesBeta");
        assertNotNull(t, r.toString());
        assertEquals("direct", t.get("bucket").getAsString(), t.toString());

        // 明确 files[]：整文件变更，alpha / delta 也算改动
        JsonObject all = tool("jcode_impact", "{\"mode\":\"tests\",\"files\":[\"src/main/java/com/example/AppService.java\"],\"depth\":3,\"limit\":50}");
        assertEquals(4, all.getAsJsonObject("counts").get("changes_total").getAsInt(), all.toString());
        assertEquals(4, all.getAsJsonObject("counts").get("changes_analyzed").getAsInt(), all.toString());
        assertEquals(4, all.getAsJsonArray("changes").size(), all.toString());
        assertFalse(all.getAsJsonObject("counts").get("changes_truncated").getAsBoolean(), all.toString());
        Set<String> allSyms = new HashSet<>();
        for (JsonElement el : all.getAsJsonArray("changes")) allSyms.add(el.getAsJsonObject().get("symbol").getAsString());
        assertTrue(allSyms.contains("com.example.AppService.alpha"), all.toString());
        assertTrue(allSyms.contains("com.example.AppService.delta"), all.toString());
        assertNotNull(testFor(all, "com.example.AppServiceAlphaTest.usesAlpha"), all.toString());
        assertEquals("covered", changeFor(all, "com.example.AppService.alpha").get("status").getAsString(), all.toString());

        // max_changes 截断：按文件/行号取前 1 个
        JsonObject truncated = tool("jcode_impact", "{\"mode\":\"tests\",\"files\":[\"src/main/java/com/example/AppService.java\"],\"max_changes\":1,\"depth\":3}");
        JsonObject tc = truncated.getAsJsonObject("counts");
        assertEquals(4, tc.get("changes_total").getAsInt(), truncated.toString());
        assertEquals(1, tc.get("changes_listed").getAsInt(), truncated.toString());
        // #40：changes_analyzed 才是实际分析的符号数；状态计数只针对已分析集合
        assertEquals(1, tc.get("changes_analyzed").getAsInt(), truncated.toString());
        assertEquals(1, truncated.getAsJsonArray("changes").size(), truncated.toString());
        assertEquals(1, truncated.getAsJsonObject("report").get("changes_analyzed").getAsInt(), truncated.toString());
        assertEquals(4, truncated.getAsJsonObject("report").get("changes_total").getAsInt(), truncated.toString());
        assertEquals(1, tc.get("covered_changes").getAsInt() + tc.get("weak_only_changes").getAsInt() + tc.get("uncovered_changes").getAsInt(),
            "状态计数应等于已分析的变更数: " + truncated);
        assertTrue(tc.get("changes_truncated").getAsBoolean(), truncated.toString());
        assertEquals("changes_truncated", truncated.get("truncated_reason").getAsString(), truncated.toString());
        assertTrue(truncated.get("truncated").getAsBoolean(), truncated.toString());
        assertEquals("com.example.AppService.alpha", changeFor(truncated, "com.example.AppService.alpha").get("symbol").getAsString(), truncated.toString());
        assertTrue(truncated.getAsJsonArray("risks").toString().contains("max_changes"), truncated.toString());
        String truncAnswer = truncated.get("answer").getAsString();
        assertTrue(truncAnswer.contains("命中 4 个变更符号"), truncAnswer);
        assertTrue(truncAnswer.contains("受 max_changes=1 上限仅分析前 1 个"), truncAnswer);
        assertTrue(truncAnswer.contains("其余 3 个未纳入本次测试选择"), truncAnswer);
        assertFalse(truncAnswer.contains("只列前"), "不应声称只列前 1 个（实际只分析了 1 个）: " + truncAnswer);
        assertTrue(truncAnswer.contains("已分析集合的变更状态"), truncAnswer);

        // 边界：max_changes=20（默认值）与 50（上限）都足以分析全部 4 个
        JsonObject twenty = tool("jcode_impact", "{\"mode\":\"tests\",\"files\":[\"src/main/java/com/example/AppService.java\"],\"max_changes\":20,\"depth\":3,\"limit\":50}");
        assertEquals(4, twenty.getAsJsonObject("counts").get("changes_analyzed").getAsInt(), twenty.toString());
        assertEquals(4, twenty.getAsJsonObject("counts").get("changes_listed").getAsInt(), twenty.toString());
        assertFalse(twenty.getAsJsonObject("counts").get("changes_truncated").getAsBoolean(), twenty.toString());
        JsonObject fifty = tool("jcode_impact", "{\"mode\":\"tests\",\"files\":[\"src/main/java/com/example/AppService.java\"],\"max_changes\":50,\"depth\":3,\"limit\":50}");
        assertEquals(4, fifty.getAsJsonObject("counts").get("changes_analyzed").getAsInt(), fifty.toString());
        assertEquals(4, fifty.getAsJsonArray("changes").size(), fifty.toString());
        assertFalse(fifty.getAsJsonObject("counts").get("changes_truncated").getAsBoolean(), fifty.toString());
        assertTrue(fifty.get("answer").getAsString().contains("分析 4 个变更符号"), fifty.toString());

        // 两个提交之间比较
        git(projectDir, "add", "-A");
        git(projectDir, "commit", "-q", "-m", "change");
        JsonObject between = tool("jcode_impact", "{\"mode\":\"tests\",\"base\":\"HEAD~1\",\"head\":\"HEAD\",\"depth\":3}");
        assertEquals(2, between.getAsJsonObject("counts").get("changes_total").getAsInt(), between.toString());
        assertTrue(between.getAsJsonArray("risks").toString().contains("变化") || between.getAsJsonArray("risks").toString().contains("静态调用图"), between.toString());

        // 未跟踪的新源文件：base 为空时与 HEAD 比较，需要索引里有它
        int before = currentSymbols();
        write("src/main/java/com/example/NewFeature.java", """
            package com.example;
            public class NewFeature {
                public void fresh() { }
            }
            """);
        reindexAndWait(before + 1);
        JsonObject untracked = tool("jcode_impact", "{\"mode\":\"tests\",\"base\":\"HEAD\",\"depth\":2}");
        JsonObject uc = untracked.getAsJsonObject("counts");
        assertEquals(1, uc.get("changes_total").getAsInt(), untracked.toString());
        assertNotNull(changeFor(untracked, "com.example.NewFeature.fresh"), untracked.toString());
        assertEquals("no_test_found", changeFor(untracked, "com.example.NewFeature.fresh").get("status").getAsString(), untracked.toString());
    }

    @Test
    void summaryOnlyPaginationAndValidation() throws Exception {
        JsonObject page1 = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"limit\":2,\"depth\":4}");
        JsonObject c1 = page1.getAsJsonObject("counts");
        assertEquals(4, c1.get("tests_total").getAsInt(), page1.toString());
        assertEquals(2, c1.get("returned").getAsInt(), page1.toString());
        assertEquals(2, c1.get("tests_returned").getAsInt(), page1.toString());
        assertEquals(2, page1.getAsJsonArray("tests").size(), page1.toString());
        assertTrue(page1.get("answer").getAsString().contains("本页返回 2 条"), page1.toString());
        assertTrue(c1.get("has_more").getAsBoolean(), page1.toString());
        assertTrue(page1.get("truncated").getAsBoolean(), page1.toString());
        assertEquals("limit", page1.get("truncated_reason").getAsString(), page1.toString());
        assertEquals("limit", page1.getAsJsonObject("report").get("stop_reason").getAsString(), page1.toString());
        assertTrue(page1.get("next").isJsonObject(), "应返回 next 对象（含 cursor）: " + page1);
        JsonObject next1 = page1.getAsJsonObject("next");
        assertTrue(next1.has("cursor") && next1.get("cursor").isJsonPrimitive(), "应返回 next.cursor: " + page1);
        String cursor = next1.get("cursor").getAsString();
        Set<String> firstTests = new HashSet<>();
        for (JsonElement el : page1.getAsJsonArray("tests")) firstTests.add(el.getAsJsonObject().get("test").getAsString());

        JsonObject page2 = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"limit\":2,\"depth\":4,\"cursor\":\"" + cursor + "\"}");
        assertEquals(2, page2.getAsJsonArray("tests").size(), page2.toString());
        for (JsonElement el : page2.getAsJsonArray("tests")) {
            assertFalse(firstTests.contains(el.getAsJsonObject().get("test").getAsString()), "翻页不应重复: " + el);
        }
        assertTrue(page2.get("next").isJsonNull(), page2.toString());
        assertFalse(page2.get("truncated").getAsBoolean(), page2.toString());

        JsonObject mismatch = callRaw("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"limit\":2,\"depth\":3,\"cursor\":\"" + cursor + "\"}");
        assertTrue(mismatch.toString().contains("cursor 与当前工具或查询条件不匹配"), mismatch.toString());

        JsonObject summary = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"limit\":2,\"depth\":4,\"summary_only\":true}");
        for (String key : new String[]{"answer", "counts", "risks", "verify", "next", "index", "truncated", "expanded", "detail_omitted"}) {
            assertTrue(summary.has(key), "summary_only 缺少 " + key + ": " + summary);
        }
        for (String absent : new String[]{"tests", "evidence", "report", "changes", "weak_candidates", "suggested_commands"}) {
            assertFalse(summary.has(absent), "summary_only 不应包含 " + absent + ": " + summary);
        }
        JsonObject sc = summary.getAsJsonObject("counts");
        assertEquals(0, sc.get("returned").getAsInt(), summary.toString());
        assertEquals(0, sc.get("tests_returned").getAsInt(), summary.toString());
        assertEquals(4, sc.get("tests_total").getAsInt(), summary.toString());
        assertTrue(sc.get("has_more").getAsBoolean(), summary.toString());
        assertTrue(summary.get("truncated").getAsBoolean(), summary.toString());
        assertEquals("limit", summary.get("truncated_reason").getAsString(), summary.toString());
        assertFalse(summary.get("expanded").getAsBoolean(), summary.toString());
        assertTrue(summary.get("detail_omitted").getAsBoolean(), summary.toString());
        assertTrue(summary.get("next").isJsonObject() && summary.getAsJsonObject("next").get("cursor").isJsonPrimitive(),
            "summary_only 也应返回 next.cursor 对象: " + summary);
        String summaryAnswer = summary.get("answer").getAsString();
        assertFalse(summaryAnswer.contains("本页返回"), "summary_only 不应声称本页返回明细: " + summaryAnswer);
        assertTrue(summaryAnswer.contains("摘要模式"), summaryAnswer);
        assertTrue(summaryAnswer.contains("counts.returned=0"), summaryAnswer);
        // #42：summary_only 不返回 report/suggested_commands，answer 不得让模型直接去查看未返回字段
        assertFalse(summaryAnswer.contains("请查看 risks 与 report"), summaryAnswer);
        assertTrue(summaryAnswer.contains("去掉 summary_only 后可查看 report 与 tests 明细"), summaryAnswer);
        assertTrue(summaryAnswer.contains("预计建议命令"), summaryAnswer);
        assertTrue(summaryAnswer.contains("摘要模式不返回"), summaryAnswer);
        assertTrue(summaryAnswer.contains("去掉 summary_only 后查看 suggested_commands"), summaryAnswer);
        assertFalse(summaryAnswer.contains("建议命令 1 条（仅建议，未执行）"), summaryAnswer);

        // #42：未截断的 summary_only 也不得引用未返回的 report
        JsonObject summaryFull = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"depth\":4,\"limit\":50,\"summary_only\":true}");
        String fullAnswer = summaryFull.get("answer").getAsString();
        assertFalse(fullAnswer.contains("report"), fullAnswer);
        assertFalse(summaryFull.has("report"), summaryFull.toString());
        assertTrue(fullAnswer.contains("摘要模式（summary_only=true）不返回 tests 明细"), fullAnswer);
        assertFalse(fullAnswer.contains("本页返回"), fullAnswer);

        JsonObject expanded = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"limit\":2,\"depth\":4,\"cursor\":\"" + summary.getAsJsonObject("next").get("cursor").getAsString() + "\"}");
        assertEquals(2, expanded.getAsJsonArray("tests").size(), expanded.toString());
        assertEquals(2, expanded.getAsJsonObject("counts").get("returned").getAsInt(), expanded.toString());
        assertTrue(expanded.get("answer").getAsString().contains("本页返回 2 条"), expanded.toString());

        // 参数校验：旧的类名/符号别名显式报错，不退化成默认 git diff
        JsonObject legacy = callRaw("jcode_impact", "{\"mode\":\"tests\",\"class_name\":\"com.example.Chain\"}");
        assertTrue(legacy.toString().contains("不再接受参数 class_name"), legacy.toString());
        JsonObject legacy2 = callRaw("jcode_impact", "{\"mode\":\"tests\",\"symbol_name\":\"com.example.Chain.a\"}");
        assertTrue(legacy2.toString().contains("不再接受参数 symbol_name"), legacy2.toString());
        JsonObject badDir = callRaw("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.a\",\"direction\":\"callees\"}");
        assertTrue(badDir.toString().contains("不使用 direction"), badDir.toString());
        JsonObject badFiles = callRaw("jcode_impact", "{\"mode\":\"tests\",\"files\":\"src/main/java/com/example/Chain.java\"}");
        assertTrue(badFiles.toString().contains("files 需要字符串数组"), badFiles.toString());
        JsonObject badDepth = callRaw("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.a\",\"depth\":-1}");
        assertTrue(badDepth.toString().contains("depth 需在 0–5"), badDepth.toString());
        JsonObject badMax = callRaw("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.a\",\"max_changes\":0}");
        assertTrue(badMax.toString().contains("max_changes 需在 1–50"), badMax.toString());
        JsonObject clamped = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Chain.d\",\"depth\":99,\"limit\":999,\"max_changes\":999}");
        assertTrue(clamped.get("answer").getAsString().contains("最多展开 5 跳"), clamped.toString());
        assertEquals(200, clamped.getAsJsonObject("report").get("limit").getAsInt(), clamped.toString());

        JsonObject list = rpc("tools/list", "{}");
        JsonArray tools = list.getAsJsonObject("result").getAsJsonArray("tools");
        JsonObject impact = null;
        for (JsonElement e : tools) if ("jcode_impact".equals(e.getAsJsonObject().get("name").getAsString())) impact = e.getAsJsonObject();
        assertNotNull(impact);
        String schema = impact.getAsJsonObject("inputSchema").toString();
        for (String token : new String[]{"files", "head", "max_changes", "tests", "weak_candidates", "suggested_commands", "class_name"}) {
            assertTrue(schema.contains(token), "schema 应包含 " + token + ": " + schema);
        }
    }

    @Test
    void nestedTestsUseRunnableBinaryNamesAndResolveEnclosingFields() throws Exception {
        // #39：@Nested 里的 @Test 用外层 @InjectMocks 风格字段调用被测方法
        JsonObject r = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.MonitoringController.getConfiguration\",\"depth\":3,\"limit\":50}");
        assertEquals(1, r.getAsJsonObject("counts").get("tests_total").getAsInt(), r.toString());
        JsonObject t = testFor(r, "com.example.MonitoringControllerTest$GetConfigurationTests.returnsConfiguration");
        assertNotNull(t, r.toString());
        assertEquals("com.example.MonitoringControllerTest$GetConfigurationTests", t.get("test_class").getAsString(), t.toString());
        assertEquals("returnsConfiguration", t.get("method").getAsString(), t.toString());
        assertEquals("com.example.MonitoringControllerTest$GetConfigurationTests#returnsConfiguration", t.get("selector").getAsString(), t.toString());
        assertEquals("direct", t.get("bucket").getAsString(), t.toString());
        assertEquals("inferred", t.get("confidence").getAsString(), t.toString());
        assertEquals(1, t.get("depth").getAsInt(), t.toString());
        JsonObject cover = t.getAsJsonArray("covers").get(0).getAsJsonObject();
        assertEquals("com.example.MonitoringController.getConfiguration", cover.get("changed_symbol").getAsString(), cover.toString());
        JsonObject edge = cover.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("com.example.MonitoringControllerTest$GetConfigurationTests.returnsConfiguration", edge.get("from").getAsString(), edge.toString());
        assertEquals("com.example.MonitoringController.getConfiguration", edge.get("to").getAsString(), edge.toString());
        assertEquals("direct_call", edge.get("kind").getAsString(), edge.toString());
        assertEquals("inferred", edge.get("confidence").getAsString(), edge.toString());
        assertEquals("src/test/java/com/example/MonitoringControllerTest.java", edge.get("file").getAsString(), edge.toString());
        assertTrue(edge.get("line").getAsInt() > 0, edge.toString());
        assertEquals("covered", changeFor(r, "com.example.MonitoringController.getConfiguration").get("status").getAsString(), r.toString());
        assertFalse(r.getAsJsonArray("suggested_commands").isEmpty(), r.toString());
        String command = r.getAsJsonArray("suggested_commands").get(0).getAsJsonObject().get("command").getAsString();
        assertTrue(command.contains("MonitoringControllerTest$GetConfigurationTests#returnsConfiguration"), command);

        // 两层 @Nested 且使用内层（直接外层）自有字段
        JsonObject deep = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.MonitoringController.getMonitoringStatus\",\"depth\":3,\"limit\":50}");
        JsonObject dt = testFor(deep, "com.example.MonitoringControllerTest$StatusTests$DeepTests.status");
        assertNotNull(dt, deep.toString());
        assertEquals("com.example.MonitoringControllerTest$StatusTests$DeepTests", dt.get("test_class").getAsString(), dt.toString());
        assertEquals("com.example.MonitoringControllerTest$StatusTests$DeepTests#status", dt.get("selector").getAsString(), dt.toString());
        assertEquals("inferred", dt.get("confidence").getAsString(), dt.toString());
        assertEquals("covered", changeFor(deep, "com.example.MonitoringController.getMonitoringStatus").get("status").getAsString(), deep.toString());
        assertEquals(0, deep.getAsJsonObject("counts").get("weak_only_changes").getAsInt(), deep.toString());
    }

    @Test
    void lifecycleMethodsCoverTheirTestClassesAsStrongCoverage() throws Exception {
        // #41：改动 JUnit 生命周期方法本身（@BeforeEach/@AfterEach/@Before/父类 @BeforeEach）时，归属测试类的 @Test 是强关联
        JsonObject before = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.BillingTest.setUp\",\"depth\":2,\"limit\":50}");
        JsonObject bc = before.getAsJsonObject("counts");
        assertEquals(3, bc.get("tests_total").getAsInt(), before.toString());
        assertEquals(0, bc.get("weak_only_changes").getAsInt(), before.toString());
        assertEquals(0, bc.get("uncovered_changes").getAsInt(), before.toString());
        assertEquals("covered", changeFor(before, "com.example.BillingTest.setUp").get("status").getAsString(), before.toString());
        assertEquals(3, changeFor(before, "com.example.BillingTest.setUp").get("covered_by_tests").getAsInt(), before.toString());
        JsonObject charges = testFor(before, "com.example.BillingTest.charges");
        assertNotNull(charges, before.toString());
        assertNotNull(testFor(before, "com.example.BillingTest.chargesAgain"), before.toString());
        assertNotNull(testFor(before, "com.example.BillingTest$InnerTests.refunds"), before.toString());
        assertEquals("direct", charges.get("bucket").getAsString(), charges.toString());
        assertEquals("exact", charges.get("confidence").getAsString(), charges.toString());
        assertEquals(0, charges.get("depth").getAsInt(), charges.toString());
        JsonObject cover = null;
        for (JsonElement el : charges.getAsJsonArray("covers")) {
            if ("com.example.BillingTest.setUp".equals(el.getAsJsonObject().get("changed_symbol").getAsString())) cover = el.getAsJsonObject();
        }
        assertNotNull(cover, charges.toString());
        String reason = cover.get("reason").getAsString();
        assertTrue(reason.contains("lifecycle:@BeforeEach"), cover.toString());
        assertTrue(reason.contains("com.example.BillingTest.setUp"), cover.toString());
        JsonObject le = cover.getAsJsonArray("edges").get(0).getAsJsonObject();
        assertEquals("com.example.BillingTest.charges", le.get("from").getAsString(), le.toString());
        assertEquals("com.example.BillingTest.setUp", le.get("to").getAsString(), le.toString());
        assertEquals("lifecycle", le.get("kind").getAsString(), le.toString());
        assertEquals("exact", le.get("confidence").getAsString(), le.toString());
        assertEquals("src/test/java/com/example/BillingTest.java", le.get("file").getAsString(), le.toString());
        assertTrue(le.get("line").getAsInt() > 0, le.toString());
        assertFalse(before.getAsJsonArray("suggested_commands").isEmpty(), before.toString());
        assertEquals(3, before.getAsJsonArray("suggested_commands").get(0).getAsJsonObject().get("covers_tests").getAsInt(), before.toString());
        String cmd = before.getAsJsonArray("suggested_commands").get(0).getAsJsonObject().get("command").getAsString();
        assertTrue(cmd.contains("com.example.BillingTest#charges+chargesAgain"), cmd);
        assertTrue(cmd.contains("com.example.BillingTest$InnerTests#refunds"), cmd);
        assertTrue(before.get("answer").getAsString().contains("强关联测试 3 个"), before.toString());

        // 外层 @AfterEach → 所属类及其 @Nested 的 @Test
        JsonObject after = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.BillingTest.tearDown\",\"depth\":2,\"limit\":50}");
        assertEquals(3, after.getAsJsonObject("counts").get("tests_total").getAsInt(), after.toString());
        JsonObject ac = testFor(after, "com.example.BillingTest$InnerTests.refunds");
        assertNotNull(ac, after.toString());
        assertTrue(ac.getAsJsonArray("covers").get(0).getAsJsonObject().get("reason").getAsString().contains("lifecycle:@AfterEach"), ac.toString());
        assertEquals("covered", changeFor(after, "com.example.BillingTest.tearDown").get("status").getAsString(), after.toString());

        // 内层 @BeforeEach 只覆盖内层 @Test
        JsonObject inner = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.BillingTest$InnerTests.innerSetUp\",\"depth\":2,\"limit\":50}");
        assertEquals(1, inner.getAsJsonObject("counts").get("tests_total").getAsInt(), inner.toString());
        assertNotNull(testFor(inner, "com.example.BillingTest$InnerTests.refunds"), inner.toString());
        assertTrue(inner.get("answer").getAsString().contains("强关联测试 1 个"), inner.toString());
        assertEquals("covered", changeFor(inner, "com.example.BillingTest$InnerTests.innerSetUp").get("status").getAsString(), inner.toString());

        // 父类 @BeforeEach → 覆盖继承它的子类 @Test
        JsonObject base = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.AbstractBillingTest.baseSetUp\",\"depth\":2,\"limit\":50}");
        assertEquals(1, base.getAsJsonObject("counts").get("tests_total").getAsInt(), base.toString());
        JsonObject bt = testFor(base, "com.example.ConcreteBillingTest.concrete");
        assertNotNull(bt, base.toString());
        assertTrue(bt.getAsJsonArray("covers").get(0).getAsJsonObject().get("reason").getAsString().contains("lifecycle:@BeforeEach"), bt.toString());
        assertEquals("covered", changeFor(base, "com.example.AbstractBillingTest.baseSetUp").get("status").getAsString(), base.toString());

        // JUnit 4 @Before 同样计入所属类的 JUnit 4 测试
        JsonObject legacy = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.LegacyBillingTest.init\",\"depth\":2,\"limit\":50}");
        assertEquals(1, legacy.getAsJsonObject("counts").get("tests_total").getAsInt(), legacy.toString());
        JsonObject lt = testFor(legacy, "com.example.LegacyBillingTest.legacyCharges");
        assertNotNull(lt, legacy.toString());
        assertTrue(lt.getAsJsonArray("covers").get(0).getAsJsonObject().get("reason").getAsString().contains("lifecycle:@Before"), lt.toString());
        assertEquals("covered", changeFor(legacy, "com.example.LegacyBillingTest.init").get("status").getAsString(), legacy.toString());

        // 普通测试方法调用仍按调用图覆盖（未被生命周期逻辑打乱）
        JsonObject charge = tool("jcode_impact", "{\"mode\":\"tests\",\"name\":\"com.example.Billing.charge\",\"depth\":2,\"limit\":50}");
        assertEquals(5, charge.getAsJsonObject("counts").get("tests_total").getAsInt(), charge.toString());
        JsonObject ct = testFor(charge, "com.example.BillingTest.charges");
        assertNotNull(ct, charge.toString());
        assertEquals("direct", ct.get("bucket").getAsString(), ct.toString());
        assertTrue(ct.get("confidence").getAsString().equals("inferred") || ct.get("confidence").getAsString().equals("exact"), ct.toString());
        assertTrue(charge.get("answer").getAsString().contains("强关联测试 5 个"), charge.toString());
    }
}
