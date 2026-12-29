package com.sodlinken.jindexer.mcp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统一的列表型工具输出协议：offset/limit 分页、真实总数、字段投影、紧凑模式与 UTF-8 字节预算。
 *
 * <p>调用方（McpServer）在进入处理函数前把 limit 提升为一个足够大的值，使处理函数返回完整列表；
 * 本类负责在真正输出前切片、投影并按预算截断。这样每个工具都能给出真实 total，而不必逐个重写 SQL。</p>
 */
final class OutputShaper {

    static final int INFLATED_LIMIT = 1_000_000;
    static final int MIN_BYTES = 1024;
    static final int MAX_BYTES = 524_288;
    static final int DEFAULT_MAX_BYTES = 32_768;
    private static final int CONTEXT_LIMIT = 160;
    private static final Gson GSON = new Gson();

    private OutputShaper() {}

    /** 需要分页/投影的列表型工具规格：列表键、默认 limit、上限。多列表工具对所有列表应用相同 offset/limit。 */
    record Spec(List<String> listKeys, int defaultLimit, int maxLimit) {
        boolean multi() { return listKeys.size() > 1; }
    }

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();
    static {
        single("find_symbol", "symbols", 20, 200);
        single("find_references", "references", 50, 200);
        multi("get_call_graph", List.of("callers", "callees"), 50, 200);
        // search_code 已有自己的分页，只追加统一 pagination 元数据，不在此处切片
        multi("search_code", List.of("symbols", "chunks", "matches"), 20, 200);
        multi("get_file_info", List.of("symbols", "chunks"), 200, 200);
        single("search_config", "config_entries", 20, 200);
        single("find_dependencies", "dependencies", 20, 200);
        single("find_implementations", "implementations", 20, 200);
        single("find_overrides", "overrides", 20, 200);
        single("find_usages", "usages", 50, 200);
        single("find_annotations", "annotations", 20, 200);
        single("find_by_annotation", "symbols", 20, 200);
        single("find_api_routes", "routes", 50, 200);
        multi("get_type_hierarchy", List.of("parents", "children"), 50, 200);
        single("get_bean_dependencies", "dependencies", 20, 200);
        single("get_bean_dependents", "dependents", 20, 200);
        single("find_bean_sources", "sources", 20, 200);
        single("find_config_bindings", "bindings", 20, 200);
        single("find_conditional_beans", "beans", 100, 200);
        multi("trace_config_key", List.of("config_entries", "bindings"), 50, 200);
        multi("audit_config_tree", List.of("unbound_config_keys", "bound_but_unread_fields"), 50, 200);
        single("trace_config_chain", "chains", 5, 200);
        single("complexity_report", "methods", 50, 200);
        multi("detect_dead_code", List.of("dead_code", "uncertain", "framework_usage", "read_write_asymmetry"), 50, 500);
        single("find_circular_deps", "cycles", 20, 200);
        single("find_related_tests", "related_tests", 10, 200);
        single("search_symbols", "symbols", 20, 200);
    }

    private static void single(String tool, String key, int def, int max) { SPECS.put(tool, new Spec(List.of(key), def, max)); }
    private static void multi(String tool, List<String> keys, int def, int max) { SPECS.put(tool, new Spec(keys, def, max)); }

    static boolean handles(String tool) { return SPECS.containsKey(tool); }

    /** 提升处理函数内部的 limit，使其读取完整列表；原始 limit 仍由 shape 使用。 */
    static JsonObject inflatedArgs(String tool, JsonObject args) {
        Spec spec = SPECS.get(tool);
        if (spec == null || "search_code".equals(tool)) return args;
        JsonObject copy = args == null ? new JsonObject() : args.deepCopy();
        copy.addProperty("limit", INFLATED_LIMIT);
        return copy;
    }

    /** 解析后的公共分页参数。 */
    record Params(int offset, int limit, boolean limitClamped, String detail, List<String> fields, int maxBytes) {}

    static Params parse(String tool, JsonObject args, int configMaxBytes) {
        Spec spec = SPECS.get(tool);
        int def = spec == null ? 20 : spec.defaultLimit();
        int max = spec == null ? 200 : spec.maxLimit();
        int offset = 0;
        if (args != null && args.has("offset") && !args.get("offset").isJsonNull()) {
            JsonElement el = args.get("offset");
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("参数无效: offset 必须是非负整数");
            }
            double d = el.getAsDouble();
            if (d != Math.rint(d) || d < 0 || d > Integer.MAX_VALUE) throw new IllegalArgumentException("参数无效: offset 必须是非负整数");
            offset = (int) d;
        }
        int requested = def;
        if (args != null && args.has("limit") && !args.get("limit").isJsonNull()) {
            JsonElement el = args.get("limit");
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("参数无效: limit 必须是大于 0 的整数");
            }
            double d = el.getAsDouble();
            if (d != Math.rint(d) || d <= 0 || d > Integer.MAX_VALUE) throw new IllegalArgumentException("参数无效: limit 必须是大于 0 的整数");
            requested = (int) d;
        }
        boolean clamped = requested > max;
        int limit = Math.min(requested, max);
        String detail = "compact";
        if (args != null && args.has("detail") && !args.get("detail").isJsonNull()) {
            detail = args.get("detail").getAsString().trim().toLowerCase();
            if (!detail.equals("compact") && !detail.equals("full")) {
                throw new IllegalArgumentException("参数无效: detail 只能是 compact 或 full");
            }
        }
        List<String> fields = null;
        if (args != null && args.has("fields") && !args.get("fields").isJsonNull()) {
            JsonElement el = args.get("fields");
            LinkedHashSet<String> fs = new LinkedHashSet<>();
            if (el.isJsonArray()) {
                for (JsonElement f : el.getAsJsonArray()) fs.add(f.getAsString());
            } else if (el.isJsonPrimitive()) {
                for (String f : el.getAsString().split(",")) if (!f.isBlank()) fs.add(f.trim());
            } else {
                throw new IllegalArgumentException("参数无效: fields 必须是字符串数组或逗号分隔字符串");
            }
            if (fs.isEmpty()) throw new IllegalArgumentException("参数无效: fields 不能为空");
            fields = new ArrayList<>(fs);
        }
        int maxBytes = Math.max(MIN_BYTES, Math.min(MAX_BYTES, configMaxBytes <= 0 ? DEFAULT_MAX_BYTES : configMaxBytes));
        if (args != null && args.has("max_result_bytes") && !args.get("max_result_bytes").isJsonNull()) {
            JsonElement el = args.get("max_result_bytes");
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("参数无效: max_result_bytes 必须是整数（范围 " + MIN_BYTES + ".." + MAX_BYTES + "）");
            }
            double d = el.getAsDouble();
            if (d != Math.rint(d) || d < MIN_BYTES || d > MAX_BYTES) {
                throw new IllegalArgumentException("参数无效: max_result_bytes 必须是整数（范围 " + MIN_BYTES + ".." + MAX_BYTES + "）");
            }
            maxBytes = (int) d;
        }
        return new Params(offset, limit, clamped, detail, fields, maxBytes);
    }

    /**
     * 对工具结果应用统一输出协议。返回新的有序 Map；非列表工具原样返回。
     */
    static Map<String, Object> shape(String tool, Map<String, Object> raw, JsonObject originalArgs, int configMaxBytes) {
        Spec spec = SPECS.get(tool);
        if (spec == null || raw == null) return raw;
        Params p = parse(tool, originalArgs, configMaxBytes);

        if ("search_code".equals(tool)) {
            return shapeSearchCode(raw, p);
        }

        // 收集所有列表的全量
        Map<String, List<?>> fullLists = new LinkedHashMap<>();
        List<String> activeKeys = new ArrayList<>();
        for (String key : spec.listKeys()) {
            if (raw.containsKey(key) || key.equals(spec.listKeys().get(0))) activeKeys.add(key);
        }
        for (String key : activeKeys) {
            Object v = raw.get(key);
            if (v instanceof List<?> l) fullLists.put(key, new ArrayList<>(l));
            else fullLists.put(key, new ArrayList<>());
        }

        // fields 白名单校验
        Set<String> allowed = new LinkedHashSet<>();
        for (List<?> l : fullLists.values()) {
            for (Object o : l) if (o instanceof Map<?, ?> m) for (Object k : m.keySet()) allowed.add(String.valueOf(k));
        }
        if (p.fields() != null) {
            List<String> unknown = new ArrayList<>();
            for (String f : p.fields()) if (!allowed.contains(f)) unknown.add(f);
            if (!unknown.isEmpty()) {
                throw new IllegalArgumentException("invalid_fields: fields 包含未知字段 " + unknown + "；可用字段: " + allowed);
            }
        }

        Map<String, Map<String, Object>> paginations = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> pages = new LinkedHashMap<>();
        boolean anyMore = false;
        String topStop = null;
        int totalReturned = 0;
        for (String key : activeKeys) {
            List<?> full = fullLists.get(key);
            List<Map<String, Object>> items = new ArrayList<>();
            int total = full.size();
            // 单列表工具若 handler 另给了真实 COUNT(*) 总数（如 search_config / find_dependencies），
            // 以真实总数为准，使 has_more / next_offset 不被本次取回的行数截断。
            if (spec.listKeys().size() == 1 && raw.get("total") instanceof Number rawTotal
                    && rawTotal.longValue() > total && rawTotal.longValue() <= Integer.MAX_VALUE) {
                total = rawTotal.intValue();
            }
            int start = Math.min(p.offset(), total);
            int end = Math.min(start + p.limit(), total);
            int budgetUsed = 0;
            String stopReason = null;
            int returned = 0;
            // handler 的 COUNT(*) 可能大于本次取回的行数（比如超过单次取回上限），
            // 分页元数据仍以 total 为准，但切片不能越过实际取回列表的长度。
            for (int i = start; i < end && i < full.size(); i++) {
                Map<String, Object> shaped = projectItem(full.get(i), p, tool);
                int bytes = utf8Bytes(GSON.toJson(shaped));
                // 至少返回一条，保证 next_offset 一定前进（续取不死循环）；单条超过预算时截断本次列表
                if (returned > 0 && budgetUsed + bytes > p.maxBytes()) {
                    stopReason = "byte_budget";
                    break;
                }
                budgetUsed += bytes;
                items.add(shaped);
                returned++;
            }
            boolean hasMore = start + returned < total;
            if (stopReason == null) {
                if (hasMore) stopReason = "limit";
            }
            if (hasMore) anyMore = true;
            if (topStop == null || "byte_budget".equals(stopReason)) topStop = stopReason;
            Map<String, Object> pg = new LinkedHashMap<>();
            pg.put("offset", p.offset());
            pg.put("limit", p.limit());
            pg.put("total", total);
            pg.put("returned", returned);
            pg.put("has_more", hasMore);
            pg.put("next_offset", hasMore ? p.offset() + returned : null);
            pg.put("stop_reason", stopReason);
            if (p.limitClamped()) pg.put("limit_clamped", true);
            paginations.put(key, pg);
            pages.put(key, items);
            totalReturned += returned;
        }

        // 重新组织输出：标量与元信息在前，明细数组在中，覆盖说明等在后；保证字节截断时元信息已输出。
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (activeKeys.contains(e.getKey())) continue;
            if (Set.of("total", "returned", "offset", "limit", "has_more", "next_offset", "stop_reason", "limit_clamped", "hint_codes", "pagination").contains(e.getKey())) continue;
            out.put(e.getKey(), e.getValue());
        }
        if (spec.multi()) {
            if (raw.containsKey("total")) {
                // 保留原语义：get_call_graph.total=各列表之和；detect_dead_code.total=候选数（不含折叠的 uncertain）
                out.put("total", raw.get("total"));
            } else {
                int grandTotal = 0;
                for (String key : activeKeys) grandTotal += ((Number) paginations.get(key).get("total")).intValue();
                out.put("total", grandTotal);
            }
            out.put("offset", p.offset());
            out.put("limit", p.limit());
            out.put("returned", totalReturned);
            out.put("has_more", anyMore);
            // 多列表各自独立按字节预算截断时返回条数可能不同：取仍有后续数据的列表中最小推进量，保证不丢条目
            Integer advance = null;
            for (String key : activeKeys) {
                Map<String, Object> pg = paginations.get(key);
                if (Boolean.TRUE.equals(pg.get("has_more"))) {
                    int r = ((Number) pg.get("returned")).intValue();
                    advance = advance == null ? r : Math.min(advance, r);
                }
            }
            out.put("next_offset", anyMore && advance != null ? p.offset() + advance : null);
            out.put("stop_reason", anyMore ? (topStop != null ? topStop : "limit") : null);
            if (p.limitClamped()) out.put("limit_clamped", true);
        } else {
            String key = spec.listKeys().get(0);
            Map<String, Object> pg = paginations.get(key);
            out.put("total", pg.get("total"));
            out.put("returned", pg.get("returned"));
            out.put("offset", pg.get("offset"));
            out.put("limit", pg.get("limit"));
            out.put("has_more", pg.get("has_more"));
            out.put("next_offset", pg.get("next_offset"));
            out.put("stop_reason", pg.get("stop_reason"));
            if (p.limitClamped()) out.put("limit_clamped", true);
        }
        if (p.detail().equals("compact")) addHintCodes(out, raw);
        if (spec.multi()) out.put("pagination", paginations);
        for (String key : activeKeys) out.put(key, pages.get(key));
        if ("find_conditional_beans".equals(tool)) trimConditionalBeanNames(out, pages.get("beans"));
        fixSummary(out, raw, spec, pages, paginations, p);
        return out;
    }

    /**
     * find_conditional_beans 的 present/absent/unknown 名称数组与 beans 明细是同一批数据：
     * 明细被分页/Budget 截断后，名称数组也只保留当前页的条目，避免处理函数收到 inflated limit 后输出全量名称。
     */
    private static void trimConditionalBeanNames(Map<String, Object> out, List<Map<String, Object>> beans) {
        List<String> present = new ArrayList<>();
        List<String> absent = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (Map<String, Object> b : beans) {
            String name = String.valueOf(b.get("qualified_name"));
            Object ev = b.get("evaluation");
            if ("match".equals(ev)) present.add(name);
            else if ("mismatch".equals(ev)) absent.add(name);
            else unknown.add(name);
        }
        out.put("present", present);
        out.put("absent", absent);
        out.put("unknown", unknown);
    }

    private static Map<String, Object> shapeSearchCode(Map<String, Object> raw, Params p) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        String detail = p.detail();
        int offset = num(raw.get("offset"), p.offset());
        int limit = num(raw.get("limit"), p.limit());
        boolean clamped = p.limitClamped() || limit < p.limit();
        Map<String, Object> pagination = new LinkedHashMap<>();
        String[][] pairs = {{"symbols", "total_symbols", "returned_symbols"}, {"chunks", "total_chunks", "returned_chunks"}, {"matches", "total_matches", "returned_matches"}};
        boolean anyMore = false;
        for (String[] t : pairs) {
            Object listObj = raw.get(t[0]);
            int total = num(raw.get(t[1]), listObj instanceof List<?> l ? l.size() : 0);
            int returned = num(raw.get(t[2]), listObj instanceof List<?> l ? l.size() : 0);
            boolean hasMore = returned < total && returned >= limit;
            anyMore |= hasMore;
            Map<String, Object> pg = new LinkedHashMap<>();
            pg.put("offset", offset);
            pg.put("limit", limit);
            pg.put("total", total);
            pg.put("returned", returned);
            pg.put("has_more", hasMore);
            pg.put("next_offset", hasMore ? offset + limit : null);
            pg.put("stop_reason", hasMore ? "limit" : null);
            pagination.put(t[0], pg);
        }
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (e.getKey().equals("stop_reason")) continue;
            out.put(e.getKey(), e.getValue());
        }
        // 把 stop_reason 放到明细数组之前（若存在）: 简单重新排序
        LinkedHashMap<String, Object> ordered = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : out.entrySet()) {
            if (e.getKey().equals("symbols") || e.getKey().equals("chunks") || e.getKey().equals("matches")) continue;
            ordered.put(e.getKey(), e.getValue());
        }
        if (!ordered.containsKey("has_more")) ordered.put("has_more", anyMore);
        ordered.put("stop_reason", anyMore ? "limit" : null);
        if (clamped) ordered.put("limit_clamped", true);
        if (detail.equals("compact")) addHintCodes(ordered, raw);
        ordered.put("pagination", pagination);
        for (String k : List.of("symbols", "chunks", "matches")) if (raw.containsKey(k)) ordered.put(k, raw.get(k));
        return ordered;
    }

    private static int num(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }

    /** 修正随分页变化的摘要计数（returned / truncated）。 */
    private static void fixSummary(Map<String, Object> out, Map<String, Object> raw, Spec spec,
                                   Map<String, List<Map<String, Object>>> pages,
                                   Map<String, Map<String, Object>> paginations, Params p) {
        if (!(raw.get("summary") instanceof Map<?, ?> sm)) return;
        String key = spec.listKeys().get(0);
        Map<String, Object> pg = paginations.get(key);
        LinkedHashMap<String, Object> summary = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : sm.entrySet()) summary.put(String.valueOf(e.getKey()), e.getValue());
        int returned = ((Number) pg.get("returned")).intValue();
        int total = ((Number) pg.get("total")).intValue();
        if (summary.containsKey("returned")) summary.put("returned", returned);
        int totalForTruncated = total;
        if (summary.get("total_candidates") instanceof Number n) totalForTruncated = n.intValue();
        if (summary.containsKey("truncated")) summary.put("truncated", Math.max(0, totalForTruncated - p.offset() - returned));
        // 多列表工具（trace_config_key）按列表分别 *_returned
        for (String listKey : spec.listKeys()) {
            Map<String, Object> listPg = paginations.get(listKey);
            if (listPg == null) continue;
            String rk = listKey + "_returned";
            if (summary.containsKey(rk)) summary.put(rk, ((Number) listPg.get("returned")).intValue());
        }
        out.put("summary", summary);
    }

    private static Map<String, Object> projectItem(Object raw, Params p, String tool) {
        if (!(raw instanceof Map<?, ?> m)) return new LinkedHashMap<>();
        LinkedHashMap<String, Object> item = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            Object v = e.getValue();
            if (p.fields() != null && !p.fields().contains(k) && !identityField(k)) continue;
            if (p.detail().equals("compact") && v instanceof String s && isContextField(k) && s.length() > CONTEXT_LIMIT) {
                item.put(k, s.substring(0, CONTEXT_LIMIT));
                item.put("context_truncated", true);
            } else {
                item.put(k, v);
            }
        }
        return item;
    }

    private static boolean identityField(String k) {
        return k.equals("id") || k.equals("name") || k.equals("qualified_name") || k.equals("file") || k.equals("line")
                || k.equals("from_file") || k.equals("from_line") || k.equals("method") || k.equals("config_key")
                || k.equals("field_name") || k.equals("http_method") || k.equals("path");
    }

    private static boolean isContextField(String k) {
        return k.equals("context") || k.equals("content");
    }

    private static void addHintCodes(Map<String, Object> out, Map<String, Object> raw) {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        Object notice = raw.get("notice");
        if (notice instanceof String s && !s.isBlank()) {
            if (s.contains("索引为空")) codes.add("index_empty");
            if (s.contains("旧版本")) codes.add("legacy_index");
            if (s.contains("进行中")) codes.add("indexing");
            if (s.contains("覆盖")) codes.add("coverage_limited");
            if (s.contains("名称级") || s.contains("宽松")) codes.add("name_based_match");
            if (codes.isEmpty()) codes.add("see_notice");
        }
        Object cov = raw.get("coverage");
        if (cov instanceof String s) {
            if (s.contains("不完整") || s.contains("未覆盖") || s.contains("不能") || s.contains("不保证") || s.contains("不包含")) codes.add("coverage_limited");
        }
        JsonElement unused = null;
        if (!codes.isEmpty()) out.put("hint_codes", new ArrayList<>(codes));
    }

    private static int utf8Bytes(String s) { return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length; }
}
