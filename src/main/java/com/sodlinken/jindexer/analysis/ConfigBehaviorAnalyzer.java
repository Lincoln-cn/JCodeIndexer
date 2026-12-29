package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import com.sodlinken.jindexer.model.ApiRoute;
import com.sodlinken.jindexer.model.ConfigBinding;
import com.sodlinken.jindexer.model.ConfigEntry;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.SymbolUsage;
import com.sodlinken.jindexer.parser.ConfigBindingExtractor;
import com.sodlinken.jindexer.storage.StorageService;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * C3（3.9.0）配置到行为链路分析：配置项 → 绑定字段 → 静态读取点 → 调用图 → 行为入口。
 *
 * <p>纯静态、只读：不改索引 schema，不经过 MCP 层。四层语义严格区分：</p>
 * <ol>
 *   <li>配置项存在（{@code config_entries}，YAML/Properties/.env 条目）；</li>
 *   <li>绑定字段存在（{@code bindings}，@ConfigurationProperties / @Value / Environment 读取）；</li>
 *   <li>字段被静态读取（getter 调用 / 字段直读 / Environment 读取）；</li>
 *   <li>调用图可达的行为入口（http_route / scheduled / event_listener / messaging_listener）。</li>
 * </ol>
 *
 * <p>任何一层都不等价于“运行时生效”。parent_prefix / child_binding 只表示前缀/子项匹配；
 * SpEL、反射、动态代理、框架隐式调用不在静态覆盖范围；@ConditionalOnProperty 只给出被条件控制的
 * Bean/类（关系 inferred，评估结果通常 unknown）。</p>
 *
 * <p>置信度沿用 ImpactPathsAnalyzer 三档：exact &gt; inferred &gt; name_only；record 隐式访问器不在
 * 索引方法表中，其 getter 调用按名称与接收者类型推断，标 inferred。</p>
 */
public final class ConfigBehaviorAnalyzer {

    public static final int DEFAULT_DEPTH = 3;
    public static final int MAX_DEPTH = 5;
    public static final int DEFAULT_LIMIT = 5;
    public static final int MAX_LIMIT = 200;
    /** 单次分析最多保留的 chain 条数（超出只计数并标 chains_truncated）。 */
    public static final int MAX_CHAINS = 500;

    private static final Set<String> SCHEDULED = Set.of("Scheduled", "Schedules");
    private static final Set<String> EVENT_LISTENERS = Set.of("EventListener", "TransactionalEventListener");
    private static final Set<String> MESSAGING_LISTENERS = Set.of(
        "KafkaListener", "RabbitListener", "JmsListener", "StreamListener", "ServiceActivator",
        "MessageMapping", "SubscribeMapping");

    public static final String COVERAGE =
        "静态分析覆盖：配置项条目、@ConfigurationProperties/@Value/Environment 绑定、字段读取（getter 调用/字段直读/Environment 读取）与调用图可达的注解行为入口（http_route/scheduled/event_listener/messaging_listener）。"
            + "四层语义不同：配置项存在 ≠ 绑定字段存在 ≠ 字段被静态读取 ≠ 运行时生效；parent_prefix/child_binding 只表示前缀/子项匹配，不证明叶子键存在。"
            + "调用图不覆盖 SpEL、反射、动态代理、自定义封装读取（Properties/Binder/条件表达式）与框架隐式调用；value_reads=0 不等于运行时未使用。"
            + "字段访问未区分读写：已排除配置类 setter（setXxx）与构造器内的赋值，其他方法中的字段写入仍可能被计入 field_reads。"
            + "direction=callees 时列出读取点下游可达方法，entry_point.kind=config_reader 表示链路起点是配置读取方法本身（非注解行为入口）；callers 方向的 entry_point 均为注解行为入口。"
            + "条件装配关系（conditional_usages）来自 @ConditionalOnProperty 注解字面量，置信度 inferred，运行时是否生效无法静态确认（未提供假设值→unknown）。";

    private static final String CALLEES_READER_DETAIL = "配置读取方法（callees 方向起点，非注解行为入口）";

    private ConfigBehaviorAnalyzer() {}

    /** 分析结果（不包含分页与字节预算，由 MCP facade/OutputShaper 负责）。 */
    public static final class Result {
        public final String rawKey;
        public final String normalizedKey;
        public final String direction;
        public final int depth;

        public final List<Map<String, Object>> entries = new ArrayList<>();
        public final List<Map<String, Object>> bindings = new ArrayList<>();
        public final List<Map<String, Object>> chains = new ArrayList<>();
        public final List<Map<String, Object>> conditionalUsages = new ArrayList<>();
        public final List<Map<String, Object>> gaps = new ArrayList<>();
        public final List<String> notes = new ArrayList<>();
        final Set<String> chainKeys = new LinkedHashSet<>();
        final Set<String> conditionalDedupe = new LinkedHashSet<>();

        /** 去重后的全部 chain 数量（可能大于 chains.size()，后者上限为 MAX_CHAINS）。 */
        public int chainsDiscovered;
        public int callersChains;
        public int calleesChains;
        public boolean chainsTruncated;
        public boolean depthLimited;
        public boolean nodeBudgetHit;

        public int bindingsTotal;
        public int bindingsWithReaders;
        public int bindingsWithoutReaders;
        public int valueReads;
        public int getterRefs;
        public int fieldReads;
        public int environmentReads;

        Result(String rawKey, String normalizedKey, String direction, int depth) {
            this.rawKey = rawKey;
            this.normalizedKey = normalizedKey;
            this.direction = direction;
            this.depth = depth;
        }
    }

    private static final class Reader {
        final String kind;
        final String method;
        final String accessor;
        final String to;
        final String siteFile;
        final int siteLine;
        final String confidence;
        final String basis;

        Reader(String kind, String method, String accessor, String to, String siteFile, int siteLine,
               String confidence, String basis) {
            this.kind = kind;
            this.method = method;
            this.accessor = accessor;
            this.to = to;
            this.siteFile = siteFile;
            this.siteLine = siteLine;
            this.confidence = confidence;
            this.basis = basis;
        }

        String key() {
            return kind + "|" + method + "|" + (accessor == null ? "" : accessor);
        }
    }

    // ================================================================== 入口

    /**
     * @param storage   已打开的项目索引存储
     * @param rawKey    配置键（camelCase / kebab-case / snake_case 均可，按 Spring relaxed binding 规范化）
     * @param direction callers（默认，读取点→调用方→行为入口）| callees（读取点调用了什么）| both
     * @param depth     调用图展开深度 0..5（默认 3；超过 5 截到 5）
     */
    public static Result analyze(StorageService storage, String rawKey, String direction, int depth) throws SQLException {
        if (storage == null) throw new IllegalArgumentException("缺少项目索引存储");
        String dir = direction == null || direction.isBlank() ? "callers" : direction.trim().toLowerCase(Locale.ROOT);
        if (!dir.equals("callers") && !dir.equals("callees") && !dir.equals("both")) {
            throw new IllegalArgumentException("jcode_config chain 的 direction 仅支持 callers|callees|both");
        }
        if (depth < 0) {
            throw new IllegalArgumentException("jcode_config chain 的 depth 需在 0–5（收到 " + depth + "）");
        }
        int maxDepth = Math.min(depth, MAX_DEPTH);
        String trimmed = rawKey == null ? "" : rawKey.trim();
        String q = ConfigBindingExtractor.canonicalPropertyName(trimmed);
        if (q.isEmpty()) {
            throw new IllegalArgumentException("jcode_config chain 缺少必填参数 config_key（配置键不能为空）");
        }
        Result res = new Result(trimmed, q, dir, maxDepth);

        // ---------------------------------------------------------- 建图（复用 C1 的 Graph 与虚派发推断）
        List<Symbol> methodSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.METHOD);
        List<Symbol> classSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.CLASS);
        List<Symbol> fieldSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.FIELD);

        ImpactPathsAnalyzer ipa = new ImpactPathsAnalyzer();
        ImpactPathsAnalyzer.Graph g = new ImpactPathsAnalyzer.Graph();
        for (Symbol s : methodSymbols) {
            if (s.qualifiedName() == null) continue;
            g.methodsByQual.computeIfAbsent(s.qualifiedName(), k -> new ArrayList<>()).add(s);
        }
        for (Symbol s : methodSymbols) {
            if (s.qualifiedName() == null || s.name() == null) continue;
            List<Symbol> list = g.methodsByName.computeIfAbsent(s.name(), k -> new ArrayList<>());
            boolean exists = false;
            for (Symbol x : list) {
                if (s.qualifiedName().equals(x.qualifiedName())) { exists = true; break; }
            }
            if (!exists) list.add(s);
        }
        Map<String, Symbol> classByQual = new LinkedHashMap<>();
        Map<String, List<Symbol>> classesBySimple = new LinkedHashMap<>();
        for (Symbol c : classSymbols) {
            if (c.qualifiedName() != null) classByQual.putIfAbsent(c.qualifiedName(), c);
            if (c.name() != null) classesBySimple.computeIfAbsent(c.name(), k -> new ArrayList<>()).add(c);
        }
        for (Symbol f : fieldSymbols) {
            if (f.qualifiedName() == null || f.name() == null || f.returnType() == null) continue;
            String owner = ImpactPathsAnalyzer.ownerQualified(f.qualifiedName());
            if (owner == null || owner.isEmpty()) continue;
            g.fieldsByOwner.computeIfAbsent(owner, k -> new LinkedHashMap<>()).putIfAbsent(f.name(), f.returnType());
        }
        ipa.buildCallEdges(storage, g);
        ipa.buildDispatchEdges(methodSymbols, classSymbols, classByQual, classesBySimple, g);
        for (List<ImpactPathsAnalyzer.Edge> l : g.outgoing.values()) l.sort(ImpactPathsAnalyzer.EDGE_ORDER);
        for (List<ImpactPathsAnalyzer.Edge> l : g.incoming.values()) l.sort(ImpactPathsAnalyzer.EDGE_ORDER);

        // 用法解析（字段读取 + getter 调用 + 接口/重写派发展开）
        List<Symbol> allSymbols = new ArrayList<>(methodSymbols.size() + fieldSymbols.size() + classSymbols.size());
        allSymbols.addAll(methodSymbols);
        allSymbols.addAll(fieldSymbols);
        allSymbols.addAll(classSymbols);
        UsageResolver.Result resolved = new UsageResolver(allSymbols, storage.findAllSymbolUsages()).resolveAll();

        // 未解析用法按 refName 建索引（用于 record 隐式访问器推断与 dynamic_unknown 统计）
        Map<String, List<SymbolUsage>> unresolvedByName = new HashMap<>();
        for (UsageResolver.Resolved ru : resolved.resolutions()) {
            if (ru.kind() != UsageResolver.ResolutionKind.UNRESOLVED) continue;
            SymbolUsage u = ru.usage();
            if (u == null || u.refName() == null) continue;
            unresolvedByName.computeIfAbsent(u.refName(), k -> new ArrayList<>()).add(u);
        }

        // ---------------------------------------------------------- 1) 配置项条目
        for (ConfigEntry e : storage.findAllConfigEntries()) {
            if (e == null || e.key() == null) continue;
            String ek = e.key().trim();
            String nk = ConfigBindingExtractor.canonicalPropertyName(ek);
            if (nk.isEmpty()) continue;
            String matchType;
            if (nk.equals(q)) matchType = "exact";
            else if (nk.startsWith(q + ".")) matchType = "parent_entry";
            else if (q.startsWith(nk + ".")) matchType = "child_entry";
            else continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", ek);
            m.put("normalized_key", nk);
            m.put("match_type", matchType);
            m.put("value", e.value());
            m.put("config_type", e.configType() == null ? null : e.configType().name());
            m.put("file", e.filePath());
            m.put("line", e.line());
            res.entries.add(m);
        }

        // ---------------------------------------------------------- 2) 绑定 + 3) 静态读取点 + 4) 调用图链路
        boolean doCallers = !"callees".equals(dir);
        boolean doCallees = !"callers".equals(dir);
        boolean recordNoteAdded = false;
        boolean budgetNoteAdded = false;
        boolean depthNoteAdded = false;
        boolean chainsNoteAdded = false;

        for (ConfigBinding b : storage.findAllConfigBindings()) {
            if (b == null || b.configKey() == null) continue;
            String bk = b.configKey().trim();
            String nb = ConfigBindingExtractor.canonicalPropertyName(bk);
            if (nb.isEmpty()) continue;
            String matchType;
            if (nb.equals(q)) matchType = "exact";
            else if (nb.startsWith(q + ".")) matchType = "child_binding";
            else if (q.startsWith(nb + ".")) matchType = "parent_prefix";
            else continue;

            res.bindingsTotal++;
            String bindingRef = "b" + b.id();
            String btype = b.bindingType() == null ? "" : b.bindingType();
            boolean envBinding = "Environment".equals(btype);
            String fieldName = b.fieldName() == null ? "" : b.fieldName().trim();
            Optional<Symbol> symOpt = b.symbolId() > 0 ? storage.findSymbolById(b.symbolId()) : Optional.empty();
            Symbol sym = symOpt != null ? symOpt.orElse(null) : null;

            String ownerQual = "";
            String ownerSimple = "";
            String fieldQual = "";
            Symbol ownerSym = null;
            if (sym != null && sym.qualifiedName() != null) {
                ownerQual = ImpactPathsAnalyzer.ownerQualified(sym.qualifiedName());
                ownerSym = classByQual.get(ownerQual);
                ownerSimple = ownerSym != null && ownerSym.name() != null
                    ? ownerSym.name() : ImpactPathsAnalyzer.lastSegment(ownerQual);
                if (!envBinding) fieldQual = sym.qualifiedName();
            }
            boolean isRecord = ownerSym != null && ownerSym.signature() != null
                && ownerSym.signature().trim().startsWith("record ");

            LinkedHashMap<String, Reader> readerMap = new LinkedHashMap<>();
            LinkedHashSet<String> accessorQuals = new LinkedHashSet<>();
            int ambiguous = 0;

            // 配置键匹配类型下 field_path（查询键之下的相对路径）
            String fieldPath = matchType.equals("child_binding") && nb.startsWith(q + ".")
                ? nb.substring(q.length() + 1) : null;

            if (sym != null) {
                if (envBinding) {
                    // Environment.getProperty(...) 等直接读取：读取点所在方法即 root
                    String method = sym.qualifiedName();
                    String rawMethodName = b.fieldName() == null || b.fieldName().isBlank() ? "getProperty" : b.fieldName().trim();
                    Reader r = new Reader("environment_read", method, null,
                        "org.springframework.core.env.Environment." + rawMethodName,
                        b.filePath(), b.startLine(), "exact", "environment_read");
                    readerMap.put(r.key(), r);
                } else {
                    String cap = fieldName.isEmpty() ? ""
                        : Character.toUpperCase(fieldName.charAt(0)) + fieldName.substring(1);
                    List<String> candidateNames = new ArrayList<>();
                    if (!fieldName.isEmpty()) {
                        candidateNames.add("get" + cap);
                        candidateNames.add("is" + cap);
                        if (!candidateNames.contains(fieldName)) candidateNames.add(fieldName);
                    }
                    for (String cname : candidateNames) {
                        String qual = ownerQual.isEmpty() ? cname : ownerQual + "." + cname;
                        List<Symbol> gms = g.methodsByQual.get(qual);
                        boolean explicit = gms != null && !gms.isEmpty();
                        if (explicit) {
                            for (Symbol m : gms) {
                                if (!isZeroArgMethod(m)) continue;
                                accessorQuals.add(qual);
                                for (UsageResolver.Resolved ru : resolved.forSymbol(m.id())) {
                                    if (ru.kind() == UsageResolver.ResolutionKind.AMBIGUOUS) { ambiguous++; continue; }
                                    if (ru.kind() != UsageResolver.ResolutionKind.EXACT) continue;
                                    SymbolUsage u = ru.usage();
                                    if (u == null || !u.isMethodUsage()) continue;
                                    String caller = u.callerSymbol();
                                    if (caller == null || caller.isBlank() || caller.equals(qual)) continue;
                                    if (ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                                    Reader r = new Reader("getter_call", caller, qual, qual,
                                        u.fromFile(), u.fromLine(), "exact", "getter");
                                    readerMap.putIfAbsent(r.key(), r);
                                }
                            }
                        } else if (isRecord && cname.equals(fieldName)) {
                            // record 组件的隐式同名访问器：不在方法表中，按名称 + 接收者类型/所属类推断
                            String accessor = qual;
                            accessorQuals.add(accessor);
                            for (SymbolUsage u : unresolvedByName.getOrDefault(cname, List.of())) {
                                if (!u.isMethodUsage()) continue;
                                if (ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                                String caller = u.callerSymbol();
                                if (caller == null || caller.isBlank()) continue;
                                if (!receiverMatches(u, ownerSimple, ownerQual)) continue;
                                Reader r = new Reader("getter_call", caller, accessor, accessor,
                                    u.fromFile(), u.fromLine(), "inferred", "record_accessor_name");
                                readerMap.putIfAbsent(r.key(), r);
                                if (!recordNoteAdded) {
                                    recordNoteAdded = true;
                                    res.notes.add("record 组件的隐式访问器（同名无参方法）不在索引方法表中，getter 调用按名称与接收者类型推断，confidence=inferred（basis=record_accessor_name）。");
                                }
                            }
                        }
                    }

                    // 字段直读（getter 方法体内的字段读取归入 getter_call 链路，不另作 field_read 根）
                    for (UsageResolver.Resolved ru : resolved.forSymbol(sym.id())) {
                        if (ru.kind() == UsageResolver.ResolutionKind.AMBIGUOUS) { ambiguous++; continue; }
                        if (ru.kind() != UsageResolver.ResolutionKind.EXACT) continue;
                        SymbolUsage u = ru.usage();
                        if (u == null || !u.isFieldUsage()) continue;
                        String caller = u.callerSymbol();
                        if (caller == null || caller.isBlank()) continue;
                        if (ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                        if (accessorQuals.contains(caller)) continue;
                        if (isWriteLikeFieldAccess(caller, ownerQual, ownerSimple, cap)) continue;
                        Reader r = new Reader("field_read", caller, null, fieldQual,
                            u.fromFile(), u.fromLine(), "exact", "direct_field_read");
                        readerMap.putIfAbsent(r.key(), r);
                    }

                    // 未解析但接收者指向本类（按简单名/所属类）的候选用法 → dynamic_unknown
                    int unresolvedDynamic = 0;
                    for (String cname : candidateNames) {
                        for (SymbolUsage u : unresolvedByName.getOrDefault(cname, List.of())) {
                            if (!u.isMethodUsage()) continue;
                            if (isRecord && cname.equals(fieldName)) continue; // 已按隐式访问器推断或无法匹配接收者
                            if (ReadWriteAsymmetryAnalyzer.isTestPath(u.fromFile())) continue;
                            if (receiverMatches(u, ownerSimple, ownerQual)) unresolvedDynamic++;
                        }
                    }
                    if (unresolvedDynamic > 0 || ambiguous > 0) {
                        Map<String, Object> gap = new LinkedHashMap<>();
                        gap.put("kind", "dynamic_unknown");
                        gap.put("binding_ref", bindingRef);
                        gap.put("config_key", bk);
                        gap.put("ambiguous", ambiguous);
                        gap.put("unresolved", unresolvedDynamic);
                        gap.put("detail", "存在未能精确解析的读取用法（ambiguous " + ambiguous
                            + " 条 / unresolved " + unresolvedDynamic
                            + " 条），可能来自接口/父类派发、反射或动态调用，未计入强链路；可人工复核或用 jcode_impact 继续排查。");
                        res.gaps.add(gap);
                    }
                }
            }

            List<Reader> readers = new ArrayList<>(readerMap.values());
            int getterRefs = 0;
            int fieldReadsCount = 0;
            int envReads = 0;
            for (Reader r : readers) {
                if ("getter_call".equals(r.kind)) getterRefs++;
                else if ("field_read".equals(r.kind)) fieldReadsCount++;
                else if ("environment_read".equals(r.kind)) envReads++;
            }
            res.valueReads += readers.size();
            res.getterRefs += getterRefs;
            res.fieldReads += fieldReadsCount;
            res.environmentReads += envReads;
            if (!readers.isEmpty()) res.bindingsWithReaders++;
            else res.bindingsWithoutReaders++;

            if (sym == null) {
                Map<String, Object> gap = new LinkedHashMap<>();
                gap.put("kind", "binding_unresolved");
                gap.put("binding_ref", bindingRef);
                gap.put("config_key", bk);
                gap.put("detail", "该绑定记录没有解析到符号（symbolId=" + b.symbolId()
                    + "），可能索引不完整或为旧索引；无法追踪读取点，建议先确认索引 fresh 后重试。");
                res.gaps.add(gap);
            } else if (readers.isEmpty()) {
                Map<String, Object> gap = new LinkedHashMap<>();
                gap.put("kind", "no_static_reader");
                gap.put("binding_ref", bindingRef);
                gap.put("config_key", bk);
                gap.put("detail", "未找到该绑定的静态读取点（getter 调用 / 字段直读 / Environment 读取均未命中）；"
                    + "0 个静态读取点不等于运行时未使用：可能由反射、SpEL、Lombok 生成的访问器、"
                    + "框架隐式绑定（Binder/自动配置）或索引外代码读取。");
                res.gaps.add(gap);
            }

            // 每个读取点生成链路
            for (Reader r : readers) {
                if (doCallers) {
                    ImpactPathsAnalyzer.BfsRun run = ipa.runBfs(true, List.of(r.method), maxDepth, g);
                    if (run.depthLimited && !depthNoteAdded) {
                        depthNoteAdded = true;
                        res.notes.add("存在深度截断（depth " + maxDepth + "）：边界节点仍有未展开的调用方向，可提高 depth（上限 " + MAX_DEPTH + "）继续追踪。");
                    }
                    if (run.nodeBudgetHit && !budgetNoteAdded) {
                        budgetNoteAdded = true;
                        res.notes.add("调用图遍历命中节点预算（" + ImpactPathsAnalyzer.MAX_NODES + "），超出部分未展开，可能遗漏入口。");
                    }
                    res.depthLimited |= run.depthLimited;
                    res.nodeBudgetHit |= run.nodeBudgetHit;
                    boolean foundEntry = false;
                    for (ImpactPathsAnalyzer.Node n : run.visited.values()) {
                        for (Map<String, Object> ep : entryPointsOf(n.symbol, g, storage)) {
                            foundEntry = true;
                            res.callersChains++;
                            addChain(res, bindingRef, "callers", n.depth, weaker(r.confidence, n.confidence), ep, r,
                                chainSteps(r, n, true), n.symbol);
                        }
                    }
                    if (!foundEntry) {
                        Map<String, Object> gap = new LinkedHashMap<>();
                        gap.put("kind", "no_entry_within_depth");
                        gap.put("binding_ref", bindingRef);
                        gap.put("config_key", bk);
                        gap.put("reader_kind", r.kind);
                        gap.put("reader_method", r.method);
                        gap.put("reader_file", r.siteFile);
                        gap.put("reader_line", r.siteLine);
                        gap.put("direction", "callers");
                        gap.put("depth", maxDepth);
                        gap.put("detail", "该读取点在 depth=" + maxDepth + " 的调用者方向上未到达注解行为入口"
                            + "（http_route/scheduled/event_listener/messaging_listener）；可能只被测试/任务调度器/反射调用、"
                            + "到达边界或需要更大 depth（上限 " + MAX_DEPTH + "）。未到达入口不等于运行时无行为。");
                        res.gaps.add(gap);
                    }
                }
                if (doCallees) {
                    ImpactPathsAnalyzer.BfsRun run = ipa.runBfs(false, List.of(r.method), maxDepth, g);
                    if (run.depthLimited && !depthNoteAdded) {
                        depthNoteAdded = true;
                        res.notes.add("存在深度截断（depth " + maxDepth + "）：边界节点仍有未展开的被调用方，可提高 depth（上限 " + MAX_DEPTH + "）继续追踪。");
                    }
                    if (run.nodeBudgetHit && !budgetNoteAdded) {
                        budgetNoteAdded = true;
                        res.notes.add("调用图遍历命中节点预算（" + ImpactPathsAnalyzer.MAX_NODES + "），超出部分未展开，可能遗漏下游行为。");
                    }
                    res.depthLimited |= run.depthLimited;
                    res.nodeBudgetHit |= run.nodeBudgetHit;
                    List<Map<String, Object>> rootEps = entryPointsOf(r.method, g, storage);
                    Map<String, Object> ep;
                    if (!rootEps.isEmpty()) {
                        ep = rootEps.get(0);
                    } else {
                        Symbol rootSym = firstMethodSymbol(g, r.method);
                        ep = entryPoint("config_reader", CALLEES_READER_DETAIL, r.method,
                            rootSym != null ? rootSym.filePath() : null, rootSym != null ? rootSym.startLine() : 0);
                    }
                    for (ImpactPathsAnalyzer.Node n : run.visited.values()) {
                        if (n.depth == 0) continue;
                        res.calleesChains++;
                        addChain(res, bindingRef, "callees", n.depth, weaker(r.confidence, n.confidence), ep, r,
                            chainSteps(r, n, false), n.symbol);
                    }
                }
            }

            Map<String, Object> bm = new LinkedHashMap<>();
            bm.put("binding_ref", bindingRef);
            bm.put("config_key", bk);
            bm.put("normalized_key", nb);
            bm.put("match_type", matchType);
            bm.put("binding_type", btype);
            bm.put("field_name", fieldName);
            bm.put("field_path", fieldPath);
            bm.put("owner_qualified_name", ownerQual);
            bm.put("symbol", sym == null ? null : sym.qualifiedName());
            bm.put("file", b.filePath());
            bm.put("line", b.startLine());
            bm.put("getter_refs", getterRefs);
            bm.put("field_reads", fieldReadsCount);
            bm.put("environment_reads", envReads);
            bm.put("value_reads", readers.size());
            bm.put("accessors", new ArrayList<>(accessorQuals));
            String note;
            if (sym == null) {
                note = "绑定未解析到符号，无法追踪读取点（见 gaps.binding_unresolved）";
            } else if (envBinding) {
                note = "Environment 读取点（" + (b.fieldName() == null ? "getProperty" : b.fieldName())
                    + "）：只统计字面量键；常量拼接/变量键不在覆盖范围；value_reads=" + readers.size() + "。";
            } else if (readers.isEmpty()) {
                note = "未找到静态读取点；0 不等于运行时未使用（反射/SpEL/Lombok/框架隐式绑定可能绕过静态分析）";
            } else {
                note = "静态读取点 " + readers.size() + " 个（getter 调用 " + getterRefs + "、字段直读 "
                    + fieldReadsCount + "、Environment 读取 " + envReads + "）；读取不等于运行时生效。";
            }
            bm.put("note", note);
            res.bindings.add(bm);
        }

        // ---------------------------------------------------------- 条件装配（@ConditionalOnProperty）
        collectConditionalUsages(storage, q, res);

        if (res.chainsTruncated && !chainsNoteAdded) {
            res.notes.add("强关联链路去重后共 " + res.chainsDiscovered + " 条，超过上限 " + MAX_CHAINS
                + "，仅保留前 " + res.chains.size() + " 条（chains_truncated）；可按绑定/读取点缩小查询范围或提高 depth 复核。");
        }
        if (!res.notes.isEmpty() && g.notes.size() > 0) {
            res.notes.addAll(g.notes);
        }
        return res;
    }

    // ================================================================== 内部工具

    private static boolean isZeroArgMethod(Symbol m) {
        if (m == null || m.signature() == null) return false;
        String sig = m.signature().replace(" ", "");
        return sig.contains("()");
    }

    private static Symbol firstMethodSymbol(ImpactPathsAnalyzer.Graph g, String qualified) {
        List<Symbol> l = g.methodsByQual.get(qualified);
        return l == null || l.isEmpty() ? null : l.get(0);
    }

    private static boolean receiverMatches(SymbolUsage u, String ownerSimple, String ownerQual) {
        String rt = u.receiverType();
        if (rt != null && !rt.isBlank()) {
            String t = rt.trim();
            int lt = t.indexOf('<');
            if (lt >= 0) t = t.substring(0, lt).trim();
            if (t.equals(ownerSimple) || t.equals(ownerQual)) return true;
            return ImpactPathsAnalyzer.lastSegment(t).equals(ownerSimple);
        }
        String caller = u.callerSymbol();
        return caller != null && !ownerQual.isEmpty() && caller.startsWith(ownerQual + ".");
    }

    /** AST 用法未区分读写：排除配置类同名字段的 setter 与构造器中的赋值（getter 已在 accessorQuals 中排除）。 */
    private static boolean isWriteLikeFieldAccess(String caller, String ownerQual, String ownerSimple, String cap) {
        if (caller == null || caller.isBlank()) return false;
        String setter = "set" + cap;
        return caller.equals(ownerQual + "." + setter) || caller.equals(ownerQual + ".<init>")
            || caller.equals(ownerSimple + "." + setter) || caller.equals(ownerSimple + ".<init>");
    }

    private static int rank(String confidence) {
        if (confidence == null) return 2;
        return switch (confidence) {
            case "exact" -> 0;
            case "inferred" -> 1;
            default -> 2;
        };
    }

    private static String weaker(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static Map<String, Object> entryPoint(String kind, String detail, String symbol, String file, int line) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("detail", detail);
        m.put("symbol", symbol);
        if (file != null) m.put("file", file);
        m.put("line", line);
        return m;
    }

    private static Map<String, Object> step(String from, String to, String kind, String confidence, String file, int line) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from);
        m.put("to", to);
        m.put("kind", kind);
        m.put("confidence", confidence);
        if (file != null) m.put("file", file);
        m.put("line", line);
        return m;
    }

    private static String kindOfAnnotation(String simple) {
        if (simple == null) return null;
        if (SCHEDULED.contains(simple)) return "scheduled";
        if (EVENT_LISTENERS.contains(simple)) return "event_listener";
        if (MESSAGING_LISTENERS.contains(simple)) return "messaging_listener";
        return null;
    }

    /** 注解行为入口（不把 test 映射当行为入口）；结果为空表示该图节点不是注解入口。 */
    private static List<Map<String, Object>> entryPointsOf(String node, ImpactPathsAnalyzer.Graph g, StorageService storage)
        throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Symbol> syms = g.methodsByQual.get(node);
        if (syms == null || syms.isEmpty()) return out;
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (Symbol sym : syms) {
            if (sym == null || sym.id() <= 0) continue;
            for (ApiRoute r : storage.findApiRoutesBySymbolId(sym.id())) {
                String detail = ((r.httpMethod() == null ? "" : r.httpMethod()) + " "
                    + (r.path() == null ? "" : r.path())).trim();
                String k = "http_route|" + detail + "|" + r.filePath() + "|" + r.startLine();
                if (seen.add(k)) out.add(entryPoint("http_route", detail, node, r.filePath(), r.startLine()));
            }
            for (Annotation a : storage.findAnnotationsBySymbol(sym.id())) {
                String simple = ImpactPathsAnalyzer.lastSegment(a.name());
                String kind = kindOfAnnotation(simple);
                if (kind == null) continue;
                String detail = "@" + simple;
                String k = kind + "|" + detail + "|" + sym.filePath() + "|" + sym.startLine();
                if (seen.add(k)) out.add(entryPoint(kind, detail, node, sym.filePath(), sym.startLine()));
            }
        }
        return out;
    }

    private static List<Map<String, Object>> chainSteps(Reader r, ImpactPathsAnalyzer.Node n, boolean callersDirection) {
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(step(r.method, r.to, r.kind, r.confidence, r.siteFile, r.siteLine));
        List<ImpactPathsAnalyzer.Edge> edges = n.edges == null ? List.of() : n.edges;
        if (callersDirection) {
            // callers 的 n.edges 是「外层入口 → … → root」顺序，反转成从读取点向外展开
            for (int i = edges.size() - 1; i >= 0; i--) {
                ImpactPathsAnalyzer.Edge e = edges.get(i);
                steps.add(step(e.from(), e.to(), e.kind(), e.confidence(), e.file(), e.line()));
            }
        } else {
            // callees 的 n.edges 已是「root → … → 下游」顺序
            for (ImpactPathsAnalyzer.Edge e : edges) {
                steps.add(step(e.from(), e.to(), e.kind(), e.confidence(), e.file(), e.line()));
            }
        }
        return steps;
    }

    private static void addChain(Result res, String bindingRef, String direction, int depth, String confidence,
                                 Map<String, Object> entryPoint, Reader r, List<Map<String, Object>> steps,
                                 String nodeSymbol) {
        String entryKey = direction.equals("callers")
            ? entryPoint.get("kind") + "|" + entryPoint.get("detail") + "|" + entryPoint.get("symbol")
                + "|" + entryPoint.get("file") + "|" + entryPoint.get("line")
            : "callees";
        String key = bindingRef + "|" + direction + "|" + r.key() + "|" + entryKey + "|" + depth + "|" + nodeSymbol;
        if (!res.chainKeys.add(key)) return;
        res.chainsDiscovered++;
        if (res.chains.size() >= MAX_CHAINS) {
            res.chainsTruncated = true;
            return;
        }
        Map<String, Object> reader = new LinkedHashMap<>();
        reader.put("kind", r.kind);
        reader.put("method", r.method);
        if (r.accessor != null) reader.put("accessor", r.accessor);
        if (r.siteFile != null) reader.put("file", r.siteFile);
        reader.put("line", r.siteLine);
        reader.put("basis", r.basis);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("binding_ref", bindingRef);
        c.put("direction", direction);
        c.put("depth", depth);
        c.put("confidence", confidence);
        c.put("entry_point", entryPoint);
        c.put("reader", reader);
        c.put("steps", steps);
        res.chains.add(c);
    }

    // ================================================================== 条件装配

    private static void collectConditionalUsages(StorageService storage, String q, Result res) throws SQLException {
        List<String> lookupNames = new ArrayList<>(ConditionalBeanEvaluator.CONDITIONAL_ANNOTATIONS);
        lookupNames.add("Bean");
        List<Annotation> all = storage.findAnnotationsByNames(lookupNames);
        Map<Long, List<Annotation>> bySymbol = new LinkedHashMap<>();
        for (Annotation a : all) {
            if (a == null) continue;
            bySymbol.computeIfAbsent(a.symbolId(), k -> new ArrayList<>()).add(a);
        }
        Map<Long, Symbol> symCache = new HashMap<>();
        for (Long id : bySymbol.keySet()) {
            Optional<Symbol> s = storage.findSymbolById(id);
            s.ifPresent(sym -> symCache.put(id, sym));
        }
        Map<String, List<Symbol>> fileCache = new HashMap<>();
        for (var e : bySymbol.entrySet()) {
            Symbol sym = symCache.get(e.getKey());
            if (sym == null) continue;
            List<Annotation> anns = e.getValue();
            boolean beanMethod = false;
            for (Annotation a : anns) if ("Bean".equals(a.name())) { beanMethod = true; break; }
            for (Annotation a : anns) {
                if (!"ConditionalOnProperty".equals(a.name())) continue;
                addConditionalUsage(sym, a, "self", sym.kind() == Symbol.SymbolKind.CLASS ? "class"
                    : beanMethod ? "bean_method" : "method", q, res);
            }
            // @Bean 方法继承所在类的类级 @ConditionalOnProperty
            if (sym.kind() == Symbol.SymbolKind.METHOD && beanMethod
                && sym.parentClass() != null && !sym.parentClass().isEmpty()) {
                List<Symbol> fileSymbols = fileCache.computeIfAbsent(sym.filePath(), fp -> {
                    try {
                        return storage.findSymbolsByFile(fp);
                    } catch (Exception ex) {
                        return List.of();
                    }
                });
                for (Symbol cls : fileSymbols) {
                    if (cls.kind() != Symbol.SymbolKind.CLASS || !cls.name().equals(sym.parentClass())) continue;
                    for (Annotation a : bySymbol.getOrDefault(cls.id(), List.of())) {
                        if ("ConditionalOnProperty".equals(a.name())) {
                            addConditionalUsage(sym, a, "class_inherited", "bean_method", q, res);
                        }
                    }
                    break;
                }
            }
        }
    }

    private static void addConditionalUsage(Symbol sym, Annotation a, String scope, String targetKind, String q, Result res) {
        Map<String, String> attrs = a.attributes() != null ? a.attributes() : Map.of();
        String prefix = "";
        try {
            if (attrs.containsKey("prefix")) {
                List<String> parsed = ConditionalBeanEvaluator.parseLiteralStringOrArray(attrs.get("prefix"));
                if (parsed == null || parsed.isEmpty()) return;
                prefix = parsed.get(0);
            }
            List<String> names = new ArrayList<>();
            for (String attrName : new String[]{"name", "value"}) {
                if (!attrs.containsKey(attrName)) continue;
                List<String> parsed = ConditionalBeanEvaluator.parseLiteralStringOrArray(attrs.get(attrName));
                if (parsed == null) return; // 非字面量（常量/表达式）无法静态确定键
                names.addAll(parsed);
            }
            if (names.isEmpty()) return;
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            for (String n : names) {
                String key = n == null ? "" : n.trim();
                if (!prefix.isEmpty()) {
                    if (key.isEmpty()) key = prefix;
                    else if (!key.startsWith(prefix + ".")) key = prefix + "." + key;
                }
                if (!key.isEmpty()) keys.add(key);
            }
            ConditionalBeanEvaluator.ConditionEvaluation eval = ConditionalBeanEvaluator.evaluate(a, Map.of());
            List<String> attrTexts = new ArrayList<>();
            for (var e : attrs.entrySet()) attrTexts.add(e.getKey() + "=" + e.getValue());
            String condition = String.join(", ", attrTexts);
            for (String key : keys) {
                String ck = ConfigBindingExtractor.canonicalPropertyName(key);
                if (ck.isEmpty()) continue;
                String matchType;
                if (ck.equals(q)) matchType = "exact";
                else if (ck.startsWith(q + ".")) matchType = "child_condition";
                else if (q.startsWith(ck + ".")) matchType = "parent_condition";
                else continue;
                String dedupe = (sym.qualifiedName() == null ? "" : sym.qualifiedName()) + "|" + ck + "|" + scope;
                if (!res.conditionalDedupe.add(dedupe)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", key);
                m.put("normalized_key", ck);
                m.put("match_type", matchType);
                m.put("annotation", "@ConditionalOnProperty");
                m.put("condition", condition);
                m.put("target", sym.qualifiedName());
                m.put("target_kind", targetKind);
                m.put("scope", scope);
                m.put("file", sym.filePath());
                m.put("line", sym.startLine());
                m.put("evaluation", eval.evaluation());
                m.put("reason", eval.reason());
                m.put("relation", "conditional_gate");
                m.put("confidence", "inferred");
                m.put("note", "关系来自 @ConditionalOnProperty 注解字面量；运行时是否生效取决于条件评估"
                    + "（未提供假设配置→unknown）与 Bean 注册/条件装配，不等同于运行时生效。");
                res.conditionalUsages.add(m);
            }
        } catch (RuntimeException ignored) {
            // 注解字面量解析失败（常量/表达式）→ 不属于可静态确定的键，跳过
        }
    }

    // ================================================================== 底层工具 raw（OutputShaper 整形前）

    /** `trace_config_chain`（full 档/legacy）底层工具的原始返回；chains 分页与字节预算由 OutputShaper 负责。 */
    public static Map<String, Object> toRawMap(Result res) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("config_key", res.rawKey);
        raw.put("normalized_key", res.normalizedKey);
        raw.put("direction", res.direction);
        raw.put("depth", res.depth);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("chains_discovered", res.chainsDiscovered);
        summary.put("chains_listed", res.chains.size());
        summary.put("chains_truncated", res.chainsTruncated);
        summary.put("bindings_total", res.bindingsTotal);
        summary.put("bindings_with_readers", res.bindingsWithReaders);
        summary.put("bindings_without_readers", res.bindingsWithoutReaders);
        summary.put("value_reads", res.valueReads);
        summary.put("getter_refs", res.getterRefs);
        summary.put("field_reads", res.fieldReads);
        summary.put("environment_reads", res.environmentReads);
        summary.put("chains_callers", res.callersChains);
        summary.put("chains_callees", res.calleesChains);
        summary.put("gaps_total", res.gaps.size());
        summary.put("conditional_usages_total", res.conditionalUsages.size());
        summary.put("depth_limited", res.depthLimited);
        summary.put("node_budget_hit", res.nodeBudgetHit);
        raw.put("summary", summary);
        raw.put("config_entries", res.entries);
        raw.put("bindings", res.bindings);
        raw.put("chains", res.chains);
        raw.put("conditional_usages", res.conditionalUsages);
        raw.put("gaps", res.gaps);
        raw.put("coverage", COVERAGE);
        if (!res.notes.isEmpty()) raw.put("notes", res.notes);
        return raw;
    }
}
