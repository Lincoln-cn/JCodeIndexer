package com.sodlinken.jindexer.mcp;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一输出协议（offset/limit 分页、真实 total、字段投影、紧凑模式、字节预算、多列表分页）单元测试。
 */
class OutputShaperTest {

    private static JsonObject args(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            String k = (String) kv[i];
            Object v = kv[i + 1];
            if (v instanceof Number n) o.addProperty(k, n);
            else if (v instanceof Boolean b) o.addProperty(k, b);
            else if (v instanceof String s) o.addProperty(k, s);
            else if (v instanceof List<?> l) {
                var arr = new com.google.gson.JsonArray();
                for (Object x : l) arr.add((String) x);
                o.add(k, arr);
            }
        }
        return o;
    }

    private static Map<String, Object> item(int i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", String.format("item-%02d", i));
        m.put("qualified_name", "com.example.Item.item" + i);
        m.put("file", "src/main/java/com/example/Item.java");
        m.put("line", 10 + i);
        m.put("kind", "METHOD");
        m.put("signature", "void item" + i + "()");
        return m;
    }

    private static Map<String, Object> rawSymbols(int n) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < n; i++) list.add(item(i));
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("symbols", list);
        raw.put("total", n);
        return raw;
    }

    private static int intOf(Map<String, Object> m, String key) {
        return ((Number) m.get(key)).intValue();
    }

    private static int intOf(Object m, String key) {
        return ((Number) ((Map<?, ?>) m).get(key)).intValue();
    }

    @Test
    void singleListPaginatesWithRealTotalAndNoDuplicates() {
        Map<String, Object> raw = rawSymbols(5);
        List<String> seen = new ArrayList<>();

        Map<String, Object> p1 = OutputShaper.shape("find_symbol", raw, args("limit", 2), 32768);
        assertEquals(5, intOf(p1, "total"));
        assertEquals(2, intOf(p1, "returned"));
        assertEquals(0, intOf(p1, "offset"));
        assertEquals(2, intOf(p1, "limit"));
        assertEquals(true, p1.get("has_more"));
        assertEquals(2, intOf(p1, "next_offset"));
        assertEquals("limit", p1.get("stop_reason"));
        for (Object o : (List<?>) p1.get("symbols")) seen.add(String.valueOf(((Map<?, ?>) o).get("name")));

        Map<String, Object> p2 = OutputShaper.shape("find_symbol", raw, args("limit", 2, "offset", 2), 32768);
        assertEquals(2, intOf(p2, "returned"));
        assertEquals(4, intOf(p2, "next_offset"));
        assertEquals(true, p2.get("has_more"));
        for (Object o : (List<?>) p2.get("symbols")) seen.add(String.valueOf(((Map<?, ?>) o).get("name")));

        Map<String, Object> p3 = OutputShaper.shape("find_symbol", raw, args("limit", 2, "offset", 4), 32768);
        assertEquals(1, intOf(p3, "returned"));
        assertEquals(false, p3.get("has_more"));
        assertNull(p3.get("next_offset"));
        assertNull(p3.get("stop_reason"));
        for (Object o : (List<?>) p3.get("symbols")) seen.add(String.valueOf(((Map<?, ?>) o).get("name")));

        assertEquals(5, seen.size());
        assertEquals(5, seen.stream().distinct().count());
    }

    @Test
    void limitIsClampedAndBadArgumentsAreRejected() {
        Map<String, Object> out = OutputShaper.shape("find_symbol", rawSymbols(2), args("limit", 999), 32768);
        assertEquals(200, intOf(out, "limit"));
        assertEquals(2, intOf(out, "returned"));
        assertEquals(true, out.get("limit_clamped"));
        assertEquals(false, out.get("has_more"));

        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
            () -> OutputShaper.shape("find_symbol", rawSymbols(1), args("offset", -1), 32768));
        assertTrue(e1.getMessage().contains("offset"));
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
            () -> OutputShaper.shape("find_symbol", rawSymbols(1), args("limit", 0), 32768));
        assertTrue(e2.getMessage().contains("limit"));
        IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class,
            () -> OutputShaper.shape("find_symbol", rawSymbols(1), args("detail", "verbose"), 32768));
        assertTrue(e3.getMessage().contains("detail"));
        IllegalArgumentException e4 = assertThrows(IllegalArgumentException.class,
            () -> OutputShaper.shape("find_symbol", rawSymbols(1), args("max_result_bytes", 10), 32768));
        assertTrue(e4.getMessage().contains("max_result_bytes"));
    }

    @Test
    void fieldsProjectionKeepsIdentityFieldsAndRejectsUnknownFields() {
        Map<String, Object> raw = rawSymbols(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> it = (Map<String, Object>) ((List<?>) raw.get("symbols")).getFirst();
        it.put("context", "x".repeat(400));
        it.put("payload", "y".repeat(50));

        Map<String, Object> compact = OutputShaper.shape("find_symbol", raw, args("fields", List.of("name", "context", "payload")), 32768);
        @SuppressWarnings("unchecked")
        Map<String, Object> c0 = (Map<String, Object>) ((List<?>) compact.get("symbols")).getFirst();
        // 白名单外字段被丢弃（kind/signature），身份字段始终保留
        assertFalse(c0.containsKey("kind"));
        assertFalse(c0.containsKey("signature"));
        assertTrue(c0.containsKey("qualified_name"));
        assertTrue(c0.containsKey("file"));
        assertTrue(c0.containsKey("line"));
        assertTrue(c0.containsKey("payload"));
        assertEquals(160, String.valueOf(c0.get("context")).length());
        assertEquals(true, c0.get("context_truncated"));

        Map<String, Object> full = OutputShaper.shape("find_symbol", raw, args("fields", List.of("name", "context", "payload"), "detail", "full"), 32768);
        @SuppressWarnings("unchecked")
        Map<String, Object> f0 = (Map<String, Object>) ((List<?>) full.get("symbols")).getFirst();
        assertEquals(400, String.valueOf(f0.get("context")).length());
        assertFalse(f0.containsKey("context_truncated"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> OutputShaper.shape("find_symbol", raw, args("fields", List.of("name", "no_such_field")), 32768));
        assertTrue(e.getMessage().contains("invalid_fields"));
        assertTrue(e.getMessage().contains("no_such_field"));
    }

    @Test
    void byteBudgetStopsWithResumableNextOffset() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", "entry-" + i);
            m.put("payload", "p".repeat(220) + i);
            list.add(m);
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("bindings", list);
        raw.put("total", 30);

        Map<String, Object> p1 = OutputShaper.shape("find_config_bindings", raw, args("limit", 50, "max_result_bytes", 1024), 32768);
        int r1 = intOf(p1, "returned");
        assertTrue(r1 > 0 && r1 < 30, "budget should cut before all 30 items: " + r1);
        assertEquals("byte_budget", p1.get("stop_reason"));
        assertEquals(true, p1.get("has_more"));
        assertEquals(r1, intOf(p1, "next_offset"));

        Map<String, Object> p2 = OutputShaper.shape("find_config_bindings", raw,
            args("limit", 50, "max_result_bytes", 1024, "offset", r1), 32768);
        assertTrue(intOf(p2, "returned") > 0);
        @SuppressWarnings("unchecked")
        String lastOfP1 = String.valueOf(((Map<String, Object>) ((List<?>) p1.get("bindings")).getLast()).get("name"));
        @SuppressWarnings("unchecked")
        String firstOfP2 = String.valueOf(((Map<String, Object>) ((List<?>) p2.get("bindings")).getFirst()).get("name"));
        assertEquals("entry-" + (r1 - 1), lastOfP1);
        assertEquals("entry-" + r1, firstOfP2);

        // 单条超大也要保证前进：首条超过预算仍返回，next_offset 至少 +1
        Map<String, Object> huge = new LinkedHashMap<>();
        huge.put("name", "huge");
        huge.put("payload", "z".repeat(5000));
        Map<String, Object> rawHuge = new LinkedHashMap<>();
        rawHuge.put("project", "demo");
        rawHuge.put("bindings", List.of(huge, huge));
        rawHuge.put("total", 2);
        Map<String, Object> ph = OutputShaper.shape("find_config_bindings", rawHuge, args("limit", 50, "max_result_bytes", 1024), 32768);
        assertEquals(1, intOf(ph, "returned"));
        assertEquals(true, ph.get("has_more"));
        assertEquals(1, intOf(ph, "next_offset"));
        assertEquals("byte_budget", ph.get("stop_reason"));
    }

    @Test
    void multiListUsesPerListPaginationAndSafeTopLevelNextOffset() {
        List<Map<String, Object>> callers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("method", "caller" + i);
            m.put("file", "C.java");
            m.put("line", i + 1);
            callers.add(m);
        }
        List<Map<String, Object>> callees = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("method", "callee" + i);
            m.put("file", "D.java");
            m.put("line", i + 1);
            m.put("payload", "q".repeat(700));
            callees.add(m);
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("callers", callers);
        raw.put("callees", callees);
        raw.put("total", 5);

        Map<String, Object> out = OutputShaper.shape("get_call_graph", raw,
            args("limit", 10, "max_result_bytes", 1024), 32768);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> pg = (Map<String, Map<String, Object>>) out.get("pagination");
        assertEquals(2, pg.get("callers").get("total"));
        assertEquals(2, pg.get("callers").get("returned"));
        assertEquals(false, pg.get("callers").get("has_more"));
        assertNull(pg.get("callers").get("stop_reason"));
        assertEquals(3, pg.get("callees").get("total"));
        assertEquals(1, pg.get("callees").get("returned"));
        assertEquals("byte_budget", pg.get("callees").get("stop_reason"));
        assertEquals(1, pg.get("callees").get("next_offset"));
        // 顶层 next_offset 取仍有后续数据的列表的最小推进量（callees=1），保证不丢条目
        assertEquals(3, intOf(out, "returned"));
        assertEquals(true, out.get("has_more"));
        assertEquals(1, intOf(out, "next_offset"));
        assertEquals("byte_budget", out.get("stop_reason"));

        // 全量视图：limit=2，callers 只有 2 条但 callees 有 3 条
        Map<String, Object> out2 = OutputShaper.shape("get_call_graph", raw, args("limit", 2), 32768);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> pg2 = (Map<String, Map<String, Object>>) out2.get("pagination");
        assertEquals(2, pg2.get("callers").get("returned"));
        assertEquals(false, pg2.get("callers").get("has_more"));
        assertEquals(2, pg2.get("callees").get("returned"));
        assertEquals(true, pg2.get("callees").get("has_more"));
        assertEquals(2, intOf(pg2.get("callees"), "next_offset"));
        assertEquals(5, intOf(out2, "total"));
        assertEquals(4, intOf(out2, "returned"));
        assertEquals(true, out2.get("has_more"));
        assertEquals(2, intOf(out2, "next_offset"));
    }

    @Test
    void conditionalBeansNamesFollowCurrentPageAndSummaryCountsAreFixed() {
        Map<String, Object> pBean = new LinkedHashMap<>();
        pBean.put("name", "presentBean");
        pBean.put("qualified_name", "com.example.PresentBean");
        pBean.put("evaluation", "match");
        Map<String, Object> aBean = new LinkedHashMap<>();
        aBean.put("name", "absentBean");
        aBean.put("qualified_name", "com.example.AbsentBean");
        aBean.put("evaluation", "mismatch");

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", 5);
        summary.put("present", 1);
        summary.put("absent", 1);
        summary.put("unknown", 3);
        summary.put("returned", 2);
        summary.put("truncated", 0);
        summary.put("unknown_expanded", false);

        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("assumptions", Map.of());
        raw.put("summary", summary);
        raw.put("present", List.of("com.example.PresentBean"));
        raw.put("absent", List.of("com.example.AbsentBean"));
        raw.put("unknown", List.of());
        raw.put("unknown_total", 3);
        raw.put("unknown_folded", true);
        raw.put("beans", List.of(aBean, pBean));
        raw.put("coverage", "静态评估");

        Map<String, Object> out = OutputShaper.shape("find_conditional_beans", raw, args("limit", 1), 32768);
        assertEquals(1, intOf(out, "returned"));
        assertEquals(2, intOf(out, "total"));
        assertEquals(true, out.get("has_more"));
        assertEquals(1, intOf(out, "next_offset"));
        assertEquals(List.of(), out.get("present"));
        assertEquals(List.of("com.example.AbsentBean"), out.get("absent"));
        assertEquals(List.of(), out.get("unknown"));

        @SuppressWarnings("unchecked")
        Map<String, Object> s = (Map<String, Object>) out.get("summary");
        assertEquals(1, intOf(s, "returned"));
        assertEquals(1, intOf(s, "truncated"));
        assertEquals(5, intOf(s, "total"));
        assertEquals(3, intOf(s, "unknown"));
        assertEquals(3, intOf(out, "unknown_total"));
        assertEquals(true, out.get("unknown_folded"));
    }

    @Test
    void traceConfigKeySummaryReportsPerListReturnedCounts() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("config_key", "app.jwt.enabled");
        raw.put("normalized_key", "app.jwt.enabled");
        raw.put("config_entries", List.of(Map.of("key", "app.jwt.enabled", "value", "true", "file", "application.yml", "line", 3),
            Map.of("key", "app.jwt.enabled", "value", "false", "file", "application-test.yml", "line", 4)));
        raw.put("bindings", List.of(Map.of("config_key", "app.jwt.enabled", "field_name", "enabled", "file", "AppProps.java", "line", 8),
            Map.of("config_key", "app.jwt.enabled", "field_name", "enabled", "file", "JwtProps.java", "line", 9),
            Map.of("config_key", "app.jwt.enabled", "field_name", "enabled", "file", "OtherProps.java", "line", 10)));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("config_entries", 2);
        summary.put("bindings", 3);
        summary.put("config_entries_returned", 2);
        summary.put("bindings_returned", 3);
        raw.put("summary", summary);

        Map<String, Object> out = OutputShaper.shape("trace_config_key", raw, args("limit", 1), 32768);
        assertTrue(out.containsKey("total"));
        assertEquals(5, intOf(out, "total"));
        assertEquals(2, intOf(out, "returned"));
        assertEquals(1, intOf(out, "next_offset"));
        @SuppressWarnings("unchecked")
        Map<String, Object> s = (Map<String, Object>) out.get("summary");
        assertEquals(1, intOf(s, "config_entries_returned"));
        assertEquals(1, intOf(s, "bindings_returned"));
        assertEquals(2, intOf(s, "config_entries"));
        assertEquals(3, intOf(s, "bindings"));
    }

    @Test
    void deadCodeUncertainListIsOptionalAndHasIndependentPagination() {
        List<Map<String, Object>> dead = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", "d" + i);
            d.put("reason", "public_api_no_internal_usage");
            dead.add(d);
        }
        Map<String, Object> unc = new LinkedHashMap<>();
        unc.put("name", "u0");
        unc.put("reason", "text_mention_only");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_candidates", 3);
        summary.put("returned", 3);
        summary.put("truncated", 0);
        summary.put("uncertain_expanded", false);
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("summary", summary);
        raw.put("dead_code", dead);
        raw.put("total", 3);

        Map<String, Object> folded = OutputShaper.shape("detect_dead_code", raw, args("limit", 1), 32768);
        assertFalse(folded.containsKey("uncertain"));
        assertEquals(3, intOf(folded, "total"));
        assertEquals(1, intOf(folded, "returned"));
        assertEquals(true, folded.get("has_more"));
        assertEquals(1, intOf(folded, "next_offset"));
        @SuppressWarnings("unchecked")
        Map<String, Object> pg = (Map<String, Object>) folded.get("pagination");
        assertTrue(pg.containsKey("dead_code"));
        assertFalse(pg.containsKey("uncertain"));
        assertEquals(3, intOf((Object) pg.get("dead_code"), "total"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sf = (Map<String, Object>) folded.get("summary");
        assertEquals(1, intOf(sf, "returned"));
        assertEquals(2, intOf(sf, "truncated"));

        raw.put("uncertain", List.of(unc));
        summary.put("uncertain_expanded", true);
        Map<String, Object> expanded = OutputShaper.shape("detect_dead_code", raw, args("limit", 2), 32768);
        assertTrue(expanded.containsKey("uncertain"));
        @SuppressWarnings("unchecked")
        Map<String, Object> pg2 = (Map<String, Object>) expanded.get("pagination");
        assertEquals(3, intOf(pg2.get("dead_code"), "total"));
        assertEquals(2, intOf(pg2.get("dead_code"), "returned"));
        assertEquals(true, ((Map<?, ?>) pg2.get("dead_code")).get("has_more"));
        assertEquals(2, intOf(pg2.get("dead_code"), "next_offset"));
        assertEquals(1, intOf(pg2.get("uncertain"), "total"));
        assertEquals(1, intOf(pg2.get("uncertain"), "returned"));
        assertEquals(false, ((Map<?, ?>) pg2.get("uncertain")).get("has_more"));
        assertEquals(3, intOf(expanded, "total"));
        assertEquals(3, intOf(expanded, "returned"));
        assertEquals(true, expanded.get("has_more"));
        assertEquals(2, intOf(expanded, "next_offset"));
    }

    @Test
    void singleListToolUsesHandlerCountTotalForPagination() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", i + 1);
            e.put("file", "src/main/resources/application.yml");
            e.put("line", 10 + i);
            e.put("key", "app.key" + i);
            e.put("value", "v" + i);
            e.put("type", "YAML");
            e.put("content", "app.key" + i + ": v" + i);
            entries.add(e);
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("project", "demo");
        raw.put("config_entries", entries);
        raw.put("total", 25); // 模拟 handler 用独立 COUNT(*) 返回的真实总数

        Map<String, Object> p1 = OutputShaper.shape("search_config", raw, args("limit", 2), 32768);
        assertEquals(25, intOf(p1, "total"));
        assertEquals(2, intOf(p1, "returned"));
        assertEquals(true, p1.get("has_more"));
        assertEquals(2, intOf(p1, "next_offset"));
        assertEquals("limit", p1.get("stop_reason"));

        Map<String, Object> p2 = OutputShaper.shape("search_config", raw, args("limit", 2, "offset", 2), 32768);
        assertEquals(25, intOf(p2, "total"));
        assertEquals(1, intOf(p2, "returned"), "本次取回只剩 1 条，不应把 total 压低到 3");
        assertEquals(true, p2.get("has_more"));
        assertEquals(3, intOf(p2, "next_offset"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> page = (List<Map<String, Object>>) p2.get("config_entries");
        assertEquals(1, page.size());
        assertEquals("app.key2", page.get(0).get("key"));
    }
}
