package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import com.sodlinken.jindexer.model.ApiRoute;
import com.sodlinken.jindexer.model.Call;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.TestMapping;
import com.sodlinken.jindexer.storage.StorageService;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * C1（3.7.0）传递影响与调用链分析：沿 calls 表与接口/重写虚派发推断边做多跳 BFS，
 * 输出带每跳 kind/confidence/file:line 的最短路径、未解析/歧义边、环、边界截断与入口归类。
 *
 * 纯静态、只读分析：不改索引 schema、不改 get_call_graph（单跳），也不依赖 MCP 层。
 * 置信度只有三档：exact（符号解析器给出的限定名直接匹配）、inferred（接口实现/重写虚派发推断）、
 * name_only（callee 按简单名唯一匹配到索引内唯一候选，可能误连同名不同类的方法）。
 */
public class ImpactPathsAnalyzer {

    public static final int MAX_NODES = 200;
    public static final int MAX_DEPTH = 5;
    public static final int MAX_CYCLES = 50;
    public static final int MAX_UNRESOLVED = 50;
    public static final int MAX_ENTRY_POINTS = 200;

    private static final int MOD_PRIVATE = 0x0002;
    private static final int MOD_STATIC = 0x0008;

    private static final Set<String> SCHEDULED = Set.of("Scheduled", "Schedules");
    private static final Set<String> EVENT_LISTENERS = Set.of("EventListener", "TransactionalEventListener");
    private static final Set<String> MESSAGING_LISTENERS = Set.of(
        "KafkaListener", "RabbitListener", "JmsListener", "StreamListener", "ServiceActivator",
        "MessageMapping", "SubscribeMapping");

    public record Edge(String from, String to, String kind, String confidence, String file, int line) {}

    public record PathNode(String root, String symbol, int depth, String confidence, List<Edge> edges) {}

    public record EntryPoint(String kind, String node, String symbol, String detail, String file, int line) {}

    public record Cycle(List<Edge> edges) {}

    public record Unresolved(String from, String name, String reason, String file, int line, List<String> candidates) {}

    /** 分析结果（不含分页与字节预算，分页由 facade 负责）。 */
    public static final class Result {
        public final String direction;
        public final int depth;
        public final List<String> roots = new ArrayList<>();
        public final List<PathNode> paths = new ArrayList<>();
        public final List<EntryPoint> entryPoints = new ArrayList<>();
        public int entryPointsTotal;
        public final List<Cycle> cycles = new ArrayList<>();
        public int cyclesTotal;
        public final List<Unresolved> unresolved = new ArrayList<>();
        public int unresolvedTotal;
        public final List<String> boundaryNodes = new ArrayList<>();
        public final List<String> notes = new ArrayList<>();
        public boolean depthLimited;
        public boolean nodeBudgetHit;
        public int skippedCalls;
        public int externalCalls;

        Result(String direction, int depth) {
            this.direction = direction;
            this.depth = depth;
        }
    }

    // ------------------------------------------------------------------ 内部结构

    static final class Dangling {
        final String from;
        final String name;
        final String reason;
        final String file;
        final int line;
        final List<String> candidates;

        Dangling(String from, String name, String reason, String file, int line, List<String> candidates) {
            this.from = from;
            this.name = name;
            this.reason = reason;
            this.file = file;
            this.line = line;
            this.candidates = candidates;
        }
    }

    static final class Graph {
        final Map<String, List<Symbol>> methodsByQual = new LinkedHashMap<>();
        final Map<String, List<Symbol>> methodsByName = new LinkedHashMap<>();
        /** owner 限定名 → (字段名 → 字段声明类型)；用于解析 scope 为字段接收者的名称级调用。 */
        final Map<String, Map<String, String>> fieldsByOwner = new LinkedHashMap<>();
        final Map<String, List<Edge>> outgoing = new HashMap<>();
        final Map<String, List<Edge>> incoming = new HashMap<>();
        final List<Dangling> dangling = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        private final Set<String> noteSet = new HashSet<>();
        private final Set<String> edgeKeys = new HashSet<>();
        int skippedCalls;
        int externalCalls;
        boolean signatureParseFailed;

        void addNote(String note) {
            if (note != null && noteSet.add(note)) notes.add(note);
        }

        void addEdge(Edge e) {
            String key = e.from() + "\u0000" + e.to() + "\u0000" + e.kind() + "\u0000" + e.confidence()
                + "\u0000" + (e.file() == null ? "" : e.file()) + "\u0000" + e.line();
            if (!edgeKeys.add(key)) return;
            outgoing.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e);
            incoming.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e);
        }
    }

    static final class CInfo {
        final String qualifiedName;
        final String simpleName;
        final String superClass;
        final List<String> interfaces;
        final List<Symbol> methods = new ArrayList<>();

        CInfo(Symbol s) {
            this.qualifiedName = s.qualifiedName();
            this.simpleName = s.name();
            this.superClass = s.superClass();
            this.interfaces = s.interfaces() == null ? List.of() : s.interfaces();
        }
    }

    static final class Node {
        final String symbol;
        final Node parent;
        final Edge treeEdge;
        final int depth;
        final String root;
        final String confidence;
        final List<Edge> edges;

        Node(String symbol, Node parent, Edge treeEdge, int depth, String root, String confidence, List<Edge> edges) {
            this.symbol = symbol;
            this.parent = parent;
            this.treeEdge = treeEdge;
            this.depth = depth;
            this.root = root;
            this.confidence = confidence;
            this.edges = edges;
        }
    }

    static final class BfsRun {
        final LinkedHashMap<String, Node> visited = new LinkedHashMap<>();
        final List<Cycle> cycles = new ArrayList<>();
        final List<String> boundary = new ArrayList<>();
        boolean nodeBudgetHit;
        boolean depthLimited;
    }

    static final Comparator<Edge> EDGE_ORDER = Comparator
        .comparing(Edge::from, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Edge::to, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Edge::kind, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Edge::confidence, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Edge::file, Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparingInt(Edge::line);

    // ------------------------------------------------------------------ 入口

    /**
     * @param name      方法名 / 方法限定名 / 类名（可为 null 当 symbolId 给出时）
     * @param symbolId  METHOD 符号 id（可为 null）
     * @param direction callers | callees | both
     * @param depth     0..5（超过 5 截到 5）
     */
    public Result analyze(StorageService storage, String name, Long symbolId, String direction, int depth) throws SQLException {
        String dir = direction == null || direction.isBlank() ? "callers" : direction.trim().toLowerCase(Locale.ROOT);
        if (!dir.equals("callers") && !dir.equals("callees") && !dir.equals("both")) {
            throw new IllegalArgumentException("jcode_impact paths 的 direction 仅支持 callers|callees|both");
        }
        if (depth < 0) {
            throw new IllegalArgumentException("depth 需在 0–5（收到 " + depth + "）");
        }
        int maxDepth = Math.min(depth, MAX_DEPTH);
        Result result = new Result(dir, maxDepth);

        List<Symbol> methodSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.METHOD);
        List<Symbol> classSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.CLASS);

        Graph g = new Graph();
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
        // 字段符号（索引中的 FIELD 包含类字段、record 组件与 record 紧凑构造器参数）。
        // 名称级调用边（如 "greeter.greet"）只有 scope 是变量名，无法靠名称定位；
        // 当该变量是当前类的字段时，按字段声明类型缩小候选，弥补未启用符号求解器的限制。
        for (Symbol f : storage.findSymbolsByKind(Symbol.SymbolKind.FIELD)) {
            if (f.qualifiedName() == null || f.name() == null || f.returnType() == null) continue;
            String owner = ownerQualified(f.qualifiedName());
            if (owner == null || owner.isEmpty()) continue;
            g.fieldsByOwner.computeIfAbsent(owner, k -> new LinkedHashMap<>()).putIfAbsent(f.name(), f.returnType());
        }

        List<Symbol> roots = resolveRoots(name, symbolId, storage, classByQual, classesBySimple, g);
        if (roots.isEmpty()) {
            return result;
        }
        LinkedHashSet<String> rootSet = new LinkedHashSet<>();
        for (Symbol r : roots) rootSet.add(r.qualifiedName());
        result.roots.addAll(rootSet);

        buildCallEdges(storage, g);
        buildDispatchEdges(methodSymbols, classSymbols, classByQual, classesBySimple, g);

        for (List<Edge> l : g.outgoing.values()) l.sort(EDGE_ORDER);
        for (List<Edge> l : g.incoming.values()) l.sort(EDGE_ORDER);

        boolean doCallers = !"callees".equals(dir);
        boolean doCallees = !"callers".equals(dir);
        BfsRun callersRun = doCallers ? runBfs(true, new ArrayList<>(rootSet), maxDepth, g) : null;
        BfsRun calleesRun = doCallees ? runBfs(false, new ArrayList<>(rootSet), maxDepth, g) : null;

        LinkedHashMap<String, PathNode> merged = new LinkedHashMap<>();
        for (String r : rootSet) {
            merged.put(r + "\u0000" + r, new PathNode(r, r, 0, "exact", List.of()));
        }
        if (callersRun != null) {
            for (Node n : callersRun.visited.values()) {
                merged.putIfAbsent(n.root + "\u0000" + n.symbol, new PathNode(n.root, n.symbol, n.depth, n.confidence, n.edges));
            }
        }
        if (calleesRun != null) {
            for (Node n : calleesRun.visited.values()) {
                if (n.depth == 0) continue; // 多源根（callers 已覆盖；callees 单独时也不重复计入）
                merged.putIfAbsent(n.root + "\u0000" + n.symbol, new PathNode(n.root, n.symbol, n.depth, n.confidence, n.edges));
            }
        }
        result.paths.addAll(merged.values());

        // 合并 flags / cycles / boundary
        LinkedHashMap<String, Cycle> allCycles = new LinkedHashMap<>();
        LinkedHashSet<String> boundarySet = new LinkedHashSet<>();
        for (BfsRun run : new BfsRun[]{callersRun, calleesRun}) {
            if (run == null) continue;
            result.nodeBudgetHit |= run.nodeBudgetHit;
            result.depthLimited |= run.depthLimited;
            boundarySet.addAll(run.boundary);
            for (Cycle c : run.cycles) {
                String sig = cycleSignature(c);
                allCycles.putIfAbsent(sig, c);
            }
        }
        result.cyclesTotal = allCycles.size();
        int cc = 0;
        for (Cycle c : allCycles.values()) {
            if (cc++ >= MAX_CYCLES) break;
            result.cycles.add(c);
        }
        result.boundaryNodes.addAll(boundarySet);

        // 未解析/歧义边（按方向筛选相关性）
        LinkedHashMap<String, Unresolved> unresolvedMap = new LinkedHashMap<>();
        if (callersRun != null) collectUnresolved(true, callersRun.visited.values(), g, unresolvedMap);
        if (calleesRun != null) collectUnresolved(false, calleesRun.visited.values(), g, unresolvedMap);
        result.unresolvedTotal = unresolvedMap.size();
        int uc = 0;
        for (Unresolved u : unresolvedMap.values()) {
            if (uc++ >= MAX_UNRESOLVED) break;
            result.unresolved.add(u);
        }

        // 入口归类（只对 callers / both 有意义：入口是“谁在调用它”）
        if (doCallers) {
            collectEntryPoints(storage, result, g);
        }

        result.skippedCalls = g.skippedCalls;
        result.externalCalls = g.externalCalls;
        result.notes.addAll(g.notes);
        return result;
    }

    // ------------------------------------------------------------------ 根解析

    List<Symbol> resolveRoots(String name, Long symbolId, StorageService storage,
                                      Map<String, Symbol> classByQual, Map<String, List<Symbol>> classesBySimple,
                                      Graph g) throws SQLException {
        LinkedHashMap<String, Symbol> found = new LinkedHashMap<>();
        if (symbolId != null) {
            Symbol s = storage.findSymbolById(symbolId).orElse(null);
            if (s != null && s.kind() == Symbol.SymbolKind.METHOD && s.qualifiedName() != null) {
                found.put(s.qualifiedName(), s);
            }
            return new ArrayList<>(found.values());
        }
        String q = name == null ? "" : name.trim();
        if (q.isEmpty()) return List.of();

        // 1) 方法限定名精确匹配
        addSymbols(found, g.methodsByQual.get(q));
        if (!found.isEmpty()) return new ArrayList<>(found.values());

        // 2) 类限定名精确匹配 → 该类的全部方法
        Symbol cls = classByQual.get(q);
        if (cls != null) {
            addMethodsOfClass(found, g, q);
            if (!found.isEmpty()) return new ArrayList<>(found.values());
        }

        // 3) 方法限定名以 ".<name>" 结尾（如 OrderService.place 或 place）
        for (Map.Entry<String, List<Symbol>> e : g.methodsByQual.entrySet()) {
            if (e.getKey().endsWith("." + q)) addSymbols(found, e.getValue());
        }
        if (!found.isEmpty()) return new ArrayList<>(found.values());

        // 4) 方法简单名精确匹配
        addSymbols(found, g.methodsByName.get(q));
        if (!found.isEmpty()) return new ArrayList<>(found.values());

        // 5) 类简单名精确匹配 → 该类所有方法
        List<Symbol> clsBySimple = classesBySimple.get(q);
        if (clsBySimple != null) {
            for (Symbol c : clsBySimple) addMethodsOfClass(found, g, c.qualifiedName());
        }
        return new ArrayList<>(found.values());
    }

    private static void addSymbols(Map<String, Symbol> found, List<Symbol> list) {
        if (list == null) return;
        for (Symbol s : list) {
            if (s.qualifiedName() != null) found.putIfAbsent(s.qualifiedName(), s);
        }
    }

    private static void addMethodsOfClass(Map<String, Symbol> found, Graph g, String classQualified) {
        for (Map.Entry<String, List<Symbol>> e : g.methodsByQual.entrySet()) {
            if (classQualified.equals(ownerQualified(e.getKey()))) addSymbols(found, e.getValue());
        }
    }

    // ------------------------------------------------------------------ 调用边

    void buildCallEdges(StorageService storage, Graph g) throws SQLException {
        for (Call c : storage.findAllCalls()) {
            String from = c.callerMethod();
            String callee = c.calleeMethod();
            if (from == null || callee == null) continue;
            if (!g.methodsByQual.containsKey(from)) {
                g.skippedCalls++;
                continue;
            }
            if (g.methodsByQual.containsKey(callee)) {
                g.addEdge(new Edge(from, callee, "direct_call", "exact", c.callerFile(), c.callerLine()));
                continue;
            }
            classifyCall(g, from, callee, c.callerFile(), c.callerLine());
        }
    }

    private void classifyCall(Graph g, String from, String callee, String file, int line) {
        String methodName;
        String scope = null;
        boolean typeRef = false;
        if (callee.contains("::")) {
            int idx = callee.lastIndexOf("::");
            scope = callee.substring(0, idx).trim();
            methodName = callee.substring(idx + 2).trim();
            if (methodName.isEmpty() || methodName.equals("new")) return;
            String simpleScope = lastSegment(scope);
            char ch = simpleScope.isEmpty() ? ' ' : simpleScope.charAt(0);
            if (Character.isUpperCase(ch)) typeRef = true;
        } else {
            int dot = callee.lastIndexOf('.');
            if (dot >= 0) {
                scope = callee.substring(0, dot).trim();
                methodName = callee.substring(dot + 1).trim();
            } else {
                methodName = callee.trim();
            }
        }
        if (scope != null && scope.startsWith("this.")) {
            scope = scope.substring(5).trim();
        }
        if (methodName.isEmpty()) return;
        List<Symbol> all = g.methodsByName.getOrDefault(methodName, List.of());
        if (all.isEmpty()) {
            if (isExternalQualified(callee, scope, typeRef)) {
                g.externalCalls++;
                return;
            }
            g.dangling.add(new Dangling(from, callee, "unresolved", file, line, List.of()));
            return;
        }
        List<Symbol> candidates = all;
        boolean inferredByField = false;
        if (scope != null && !scope.isEmpty()) {
            String scopeSimple = lastSegment(scope);
            if ("this".equals(scopeSimple)) {
                candidates = filterOwnerChain(all, ownerQualified(from));
            } else if ("super".equals(scopeSimple)) {
                // 无法在不建类图时精确判定祖先：保守地按简单名全局候选处理
                candidates = all;
            } else if (typeRef || Character.isUpperCase(scopeSimple.charAt(0))) {
                candidates = filterByType(all, scope, scopeSimple);
                if (candidates.isEmpty()) {
                    // 类型名不在本地索引：视为已解析的外部调用（例如 java.util.List.of）
                    if (isExternalQualified(callee, scope, typeRef)) { g.externalCalls++; return; }
                }
            } else if (scope.contains(".")) {
                // 形如 com.example.Foo.method（符号解析器给出的外部限定名）且方法名候选存在同名
                candidates = filterOwner(all, scope);
                if (candidates.isEmpty()) { g.externalCalls++; return; }
            } else {
                // 简单变量作用域：若它是当前类的字段，按字段声明类型缩小候选（推断置信度）
                String fieldType = fieldTypeOf(g, from, scopeSimple);
                if (fieldType != null) {
                    String typeSimple = simpleTypeName(fieldType);
                    if (!typeSimple.isEmpty()) {
                        List<Symbol> byFieldType = filterByType(all, typeSimple, typeSimple);
                        if (!byFieldType.isEmpty()) {
                            candidates = byFieldType;
                            inferredByField = true;
                        }
                    }
                }
            }
        }
        LinkedHashMap<String, Symbol> byQual = new LinkedHashMap<>();
        for (Symbol s : candidates) byQual.putIfAbsent(s.qualifiedName(), s);
        if (byQual.size() == 1) {
            Symbol target = byQual.values().iterator().next();
            g.addEdge(new Edge(from, target.qualifiedName(), "direct_call",
                inferredByField ? "inferred" : "name_only", file, line));
        } else if (byQual.size() > 1) {
            g.dangling.add(new Dangling(from, callee, "ambiguous", file, line, new ArrayList<>(byQual.keySet())));
        } else {
            g.dangling.add(new Dangling(from, callee, "unresolved", file, line, List.of()));
        }
    }

    /** from 所属类上名为 fieldName 的字段声明类型；没有该字段返回 null。 */
    private String fieldTypeOf(Graph g, String from, String fieldName) {
        // 嵌套类（pkg.Outer$Inner）可直接访问外层类的字段：沿 enclosing class 链逐级查找。
        String owner = ownerQualified(from);
        while (owner != null && !owner.isEmpty()) {
            Map<String, String> fields = g.fieldsByOwner.get(owner);
            if (fields != null) {
                String type = fields.get(fieldName);
                if (type != null) return type;
            }
            int dollar = owner.lastIndexOf('$');
            if (dollar < 0) break;
            owner = owner.substring(0, dollar);
        }
        return null;
    }

    /** 把字段类型文本规范为简单类型名（去掉泛型参数、数组与包前缀）。 */
    private static String simpleTypeName(String type) {
        if (type == null) return "";
        String t = type.trim();
        int lt = t.indexOf('<');
        if (lt >= 0) t = t.substring(0, lt);
        t = t.replace("[]", "").replace("...", "").trim();
        int dot = t.lastIndexOf('.');
        if (dot >= 0) t = t.substring(dot + 1).trim();
        if (t.isEmpty()) return "";
        char ch = t.charAt(0);
        if (Character.isLowerCase(ch)) return ""; // 基本类型 / var / 通配符等非类类型
        return t;
    }

    private static boolean isExternalQualified(String callee, String scope, boolean typeRef) {
        if (scope == null) return false;
        if (typeRef) return true;
        String simpleScope = lastSegment(scope);
        if (!simpleScope.isEmpty() && Character.isUpperCase(simpleScope.charAt(0))) return true;
        return scope.contains(".") && !scope.isEmpty() && Character.isLowerCase(scope.charAt(0));
    }

    private static List<Symbol> filterOwner(List<Symbol> all, String owner) {
        List<Symbol> out = new ArrayList<>();
        for (Symbol s : all) {
            if (owner.equals(ownerQualified(s.qualifiedName()))) out.add(s);
        }
        return out;
    }

    /** 先在本类找，再沿 enclosing class 链向外层类找（嵌套类里的 this.xxx() 可调用外层方法）。 */
    private static List<Symbol> filterOwnerChain(List<Symbol> all, String owner) {
        String cur = owner;
        while (cur != null && !cur.isEmpty()) {
            List<Symbol> out = filterOwner(all, cur);
            if (!out.isEmpty()) return out;
            int dollar = cur.lastIndexOf('$');
            if (dollar < 0) break;
            cur = cur.substring(0, dollar);
        }
        return List.of();
    }

    private static List<Symbol> filterByType(List<Symbol> all, String scope, String scopeSimple) {
        List<Symbol> out = new ArrayList<>();
        boolean qualifiedScope = scope.contains(".") && Character.isLowerCase(scope.charAt(0));
        for (Symbol s : all) {
            String owner = ownerQualified(s.qualifiedName());
            if (qualifiedScope) {
                if (scope.equals(owner)) out.add(s);
            } else if (scopeSimple.equals(lastSegment(owner))) {
                out.add(s);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 虚派发推断边

    void buildDispatchEdges(List<Symbol> methodSymbols, List<Symbol> classSymbols,
                                    Map<String, Symbol> classByQual, Map<String, List<Symbol>> classesBySimple,
                                    Graph g) {
        if (classSymbols.isEmpty()) return;
        Map<String, CInfo> infos = new LinkedHashMap<>();
        Map<String, List<CInfo>> bySimple = new LinkedHashMap<>();
        for (Symbol c : classSymbols) {
            if (c.qualifiedName() == null) continue;
            if (infos.containsKey(c.qualifiedName())) continue;
            CInfo info = new CInfo(c);
            infos.put(c.qualifiedName(), info);
            bySimple.computeIfAbsent(c.name(), k -> new ArrayList<>()).add(info);
        }
        for (Symbol m : methodSymbols) {
            if (m.qualifiedName() == null || m.name() == null) continue;
            CInfo owner = infos.get(ownerQualified(m.qualifiedName()));
            if (owner != null) owner.methods.add(m);
        }

        for (CInfo c : infos.values()) {
            if (c.methods.isEmpty()) continue;
            // 祖先 → 关系 kind（override / interface_impl）
            LinkedHashMap<String, String> ancestorKind = new LinkedHashMap<>();
            ArrayDeque<CInfo> queue = new ArrayDeque<>();
            CInfo sup = resolveType(c.superClass, c.qualifiedName, infos, bySimple, g);
            if (sup != null && !sup.qualifiedName.equals(c.qualifiedName)) {
                ancestorKind.put(sup.qualifiedName, "override");
                queue.add(sup);
            }
            for (String itf : c.interfaces) {
                CInfo i = resolveType(itf, c.qualifiedName, infos, bySimple, g);
                if (i != null && !i.qualifiedName.equals(c.qualifiedName) && !ancestorKind.containsKey(i.qualifiedName)) {
                    ancestorKind.put(i.qualifiedName, "interface_impl");
                    queue.add(i);
                }
            }
            while (!queue.isEmpty()) {
                CInfo cur = queue.poll();
                String kind = ancestorKind.get(cur.qualifiedName);
                CInfo s2 = resolveType(cur.superClass, cur.qualifiedName, infos, bySimple, g);
                if (s2 != null && !s2.qualifiedName.equals(c.qualifiedName) && !ancestorKind.containsKey(s2.qualifiedName)) {
                    ancestorKind.put(s2.qualifiedName, kind);
                    queue.add(s2);
                }
                for (String itf : cur.interfaces) {
                    CInfo i2 = resolveType(itf, cur.qualifiedName, infos, bySimple, g);
                    if (i2 != null && !i2.qualifiedName.equals(c.qualifiedName) && !ancestorKind.containsKey(i2.qualifiedName)) {
                        ancestorKind.put(i2.qualifiedName, kind);
                        queue.add(i2);
                    }
                }
            }
            for (Map.Entry<String, String> ae : ancestorKind.entrySet()) {
                CInfo anc = infos.get(ae.getKey());
                if (anc == null) continue;
                String kind = ae.getValue();
                for (Symbol m : c.methods) {
                    if (skipDispatchMethod(m, c)) continue;
                    for (Symbol s : anc.methods) {
                        if (skipDispatchMethod(s, anc)) continue;
                        if (!m.name().equals(s.name())) continue;
                        if (m.qualifiedName().equals(s.qualifiedName())) continue;
                        List<String> mp = paramTypes(m.signature());
                        List<String> sp = paramTypes(s.signature());
                        if (mp == null || sp == null) { g.signatureParseFailed = true; continue; }
                        if (!mp.equals(sp)) continue;
                        g.addEdge(new Edge(s.qualifiedName(), m.qualifiedName(), kind, "inferred", m.filePath(), m.startLine()));
                    }
                }
            }
        }
        if (g.signatureParseFailed) {
            g.addNote("部分方法签名无法解析，已跳过其 interface_impl/override 推断边（见 methods 参数签名）");
        }
    }

    private static boolean skipDispatchMethod(Symbol m, CInfo owner) {
        if (m.name() == null) return true;
        if (m.name().equals(owner.simpleName)) return true; // 构造器
        int mod = m.modifiers();
        if ((mod & MOD_PRIVATE) != 0 || (mod & MOD_STATIC) != 0) return true;
        return m.signature() == null || m.signature().isBlank();
    }

    private CInfo resolveType(String simpleName, String contextOwnerQual, Map<String, CInfo> infos,
                              Map<String, List<CInfo>> bySimple, Graph g) {
        if (simpleName == null) return null;
        String s = simpleName.trim();
        if (s.isEmpty()) return null;
        if (s.contains("<")) s = s.substring(0, s.indexOf('<')).trim();
        if (s.contains(".")) {
            CInfo c = infos.get(s);
            if (c != null) return c;
            String tail = lastSegment(s);
            List<CInfo> list = bySimple.get(tail);
            if (list != null && list.size() == 1) return list.get(0);
            return null;
        }
        String pkg = pkgOf(contextOwnerQual);
        CInfo c = infos.get(pkg.isEmpty() ? s : pkg + "." + s);
        if (c != null) return c;
        List<CInfo> list = bySimple.get(s);
        if (list == null || list.isEmpty()) return null;
        if (list.size() == 1) return list.get(0);
        g.addNote("类型 " + s + " 在索引内有多个同名类，无法静态确定其继承关系（已跳过相关推断边）");
        return null;
    }

    /** 解析方法签名里的参数类型列表（简单名、去泛型、varargs→[]）；无法解析返回 null。 */
    static List<String> paramTypes(String signature) {
        if (signature == null) return null;
        int open = signature.indexOf('(');
        int close = signature.lastIndexOf(')');
        if (open < 0 || close <= open) return null;
        String inside = signature.substring(open + 1, close).trim();
        if (inside.isEmpty()) return List.of();
        List<String> parts = splitTopLevel(inside);
        List<String> types = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            while (t.startsWith("@")) {
                int sp = t.indexOf(' ');
                if (sp < 0) break;
                t = t.substring(sp + 1).trim();
            }
            while (t.startsWith("final ")) t = t.substring(6).trim();
            int sp = t.lastIndexOf(' ');
            String type = sp >= 0 ? t.substring(sp + 1) : t;
            types.add(simpleType(type));
        }
        return types;
    }

    private static List<String> splitTopLevel(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '<' || ch == '(' || ch == '[') depth++;
            else if (ch == '>' || ch == ')' || ch == ']') { if (depth > 0) depth--; }
            else if (ch == ',' && depth == 0) {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(s.substring(start));
        return parts;
    }

    private static String simpleType(String type) {
        String t = type.replace("...", "[]");
        // 去掉泛型实参：List<String> → List
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '<') { depth++; continue; }
            if (ch == '>') { if (depth > 0) depth--; continue; }
            if (depth == 0) sb.append(ch);
        }
        t = sb.toString().replaceAll("\\s+", "");
        int dot = t.lastIndexOf('.');
        if (dot >= 0) t = t.substring(dot + 1);
        return t;
    }

    // ------------------------------------------------------------------ BFS

    BfsRun runBfs(boolean callersMode, List<String> roots, int maxDepth, Graph g) {
        BfsRun run = new BfsRun();
        ArrayDeque<Node> queue = new ArrayDeque<>();
        for (String r : roots) {
            if (run.visited.containsKey(r)) continue;
            Node root = new Node(r, null, null, 0, r, "exact", List.of());
            run.visited.put(r, root);
            queue.add(root);
        }
        boolean hitBudget = false;
        while (!queue.isEmpty() && !hitBudget) {
            Node cur = queue.poll();
            if (cur.depth >= maxDepth) continue;
            List<Edge> adj = callersMode
                ? g.incoming.getOrDefault(cur.symbol, List.of())
                : g.outgoing.getOrDefault(cur.symbol, List.of());
            for (Edge e : adj) {
                String nb = callersMode ? e.from() : e.to();
                if (nb == null) continue;
                Node existing = run.visited.get(nb);
                if (existing != null) {
                    if (isAncestor(existing, cur)) {
                        List<Edge> cyc = callersMode ? cycleCallers(e, cur, existing) : cycleCallees(e, cur, existing);
                        if (cyc != null) run.cycles.add(new Cycle(List.copyOf(cyc)));
                    }
                    continue;
                }
                if (run.visited.size() >= MAX_NODES) { hitBudget = true; break; }
                String conf = weaker(cur.confidence, e.confidence());
                List<Edge> edges;
                if (callersMode) {
                    List<Edge> l = new ArrayList<>(cur.edges.size() + 1);
                    l.add(e);
                    l.addAll(cur.edges);
                    edges = List.copyOf(l);
                } else {
                    List<Edge> l = new ArrayList<>(cur.edges.size() + 1);
                    l.addAll(cur.edges);
                    l.add(e);
                    edges = List.copyOf(l);
                }
                Node n = new Node(nb, cur, e, cur.depth + 1, cur.root, conf, edges);
                run.visited.put(nb, n);
                queue.add(n);
            }
        }
        run.nodeBudgetHit = hitBudget;
        // depth 截断边界：depth==maxDepth 且还有未访问邻居
        for (Node n : run.visited.values()) {
            if (n.depth != maxDepth) continue;
            List<Edge> adj = callersMode
                ? g.incoming.getOrDefault(n.symbol, List.of())
                : g.outgoing.getOrDefault(n.symbol, List.of());
            for (Edge e : adj) {
                String nb = callersMode ? e.from() : e.to();
                if (nb != null && !run.visited.containsKey(nb)) {
                    run.boundary.add(n.symbol);
                    run.depthLimited = true;
                    break;
                }
            }
        }
        return run;
    }

    private static boolean isAncestor(Node candidateAncestor, Node node) {
        Node p = node;
        while (p != null) {
            if (p == candidateAncestor) return true;
            p = p.parent;
        }
        return false;
    }

    private static List<Edge> cycleCallers(Edge e, Node cur, Node ancestor) {
        List<Edge> edges = new ArrayList<>();
        edges.add(e);
        Node n = cur;
        while (n != null && n != ancestor) {
            if (n.treeEdge != null) edges.add(n.treeEdge);
            n = n.parent;
        }
        return n == ancestor ? edges : null;
    }

    private static List<Edge> cycleCallees(Edge e, Node cur, Node ancestor) {
        LinkedList<Edge> chain = new LinkedList<>();
        Node n = cur;
        while (n != null && n != ancestor) {
            if (n.treeEdge != null) chain.addFirst(n.treeEdge);
            n = n.parent;
        }
        if (n != ancestor) return null;
        chain.addLast(e);
        return new ArrayList<>(chain);
    }

    private static String weaker(String a, String b) {
        int ra = rank(a);
        int rb = rank(b);
        return ra >= rb ? a : b;
    }

    private static int rank(String confidence) {
        if (confidence == null) return 2;
        return switch (confidence) {
            case "exact" -> 0;
            case "inferred" -> 1;
            default -> 2; // name_only
        };
    }

    private static String cycleSignature(Cycle c) {
        StringBuilder sb = new StringBuilder();
        for (Edge e : c.edges()) {
            sb.append(e.from()).append("->").append(e.to()).append('@').append(e.file()).append(':').append(e.line()).append(';');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 未解析/歧义

    private void collectUnresolved(boolean callersMode, Collection<Node> nodes, Graph g,
                                   Map<String, Unresolved> out) {
        Set<String> visitedSymbols = new HashSet<>();
        Set<String> visitedSimple = new HashSet<>();
        for (Node n : nodes) {
            visitedSymbols.add(n.symbol);
            visitedSimple.add(lastSegment(n.symbol));
        }
        for (Dangling d : g.dangling) {
            boolean relevant;
            if (callersMode) {
                if (d.candidates != null && !d.candidates.isEmpty()) {
                    relevant = false;
                    for (String cand : d.candidates) {
                        if (visitedSymbols.contains(cand)) { relevant = true; break; }
                    }
                } else {
                    relevant = visitedSimple.contains(simpleMethodName(d.name));
                }
            } else {
                relevant = visitedSymbols.contains(d.from);
            }
            if (!relevant) continue;
            String key = d.from + "|" + d.name + "|" + d.reason + "|" + d.file + "|" + d.line;
            out.putIfAbsent(key, new Unresolved(d.from, d.name, d.reason, d.file, d.line, d.candidates));
        }
    }

    // ------------------------------------------------------------------ 入口归类

    private void collectEntryPoints(StorageService storage, Result result, Graph g) throws SQLException {
        LinkedHashMap<String, EntryPoint> entries = new LinkedHashMap<>();
        LinkedHashSet<String> nodeOrder = new LinkedHashSet<>();
        for (PathNode p : result.paths) nodeOrder.add(p.symbol());
        for (String node : nodeOrder) {
            List<Symbol> syms = g.methodsByQual.get(node);
            if (syms == null) continue;
            LinkedHashSet<String> testSources = new LinkedHashSet<>();
            for (Symbol sym : syms) {
                if (sym.id() > 0) {
                    for (ApiRoute r : storage.findApiRoutesBySymbolId(sym.id())) {
                        String detail = ((r.httpMethod() == null ? "" : r.httpMethod()) + " " + (r.path() == null ? "" : r.path())).trim();
                        putEntry(entries, new EntryPoint("http_route", node, node, detail, r.filePath(), r.startLine()));
                    }
                    for (Annotation a : storage.findAnnotationsBySymbol(sym.id())) {
                        String simple = lastSegment(a.name());
                        String kind = kindOfAnnotation(simple);
                        if (kind != null) {
                            putEntry(entries, new EntryPoint(kind, node, node, "@" + simple, sym.filePath(), sym.startLine()));
                        }
                    }
                }
                if (sym.parentClass() != null && !sym.parentClass().isBlank()) testSources.add(sym.parentClass());
                testSources.add(lastSegment(ownerQualified(node)));
                testSources.add(ownerQualified(node));
            }
            for (String src : testSources) {
                if (src == null || src.isBlank()) continue;
                for (TestMapping m : storage.findTestMappingsBySource(src, 200)) {
                    String testName = m.testClassName() == null ? "" : m.testClassName();
                    String detail = "test_mappings:" + (m.mappingType() == null ? "" : m.mappingType());
                    putEntry(entries, new EntryPoint("test", node, testName, detail, m.filePath(), 0));
                }
            }
        }
        result.entryPointsTotal = entries.size();
        int i = 0;
        for (EntryPoint ep : entries.values()) {
            if (i++ >= MAX_ENTRY_POINTS) break;
            result.entryPoints.add(ep);
        }
    }

    private static void putEntry(Map<String, EntryPoint> entries, EntryPoint ep) {
        String key = ep.kind() + "|" + ep.node() + "|" + ep.symbol() + "|" + ep.detail() + "|" + ep.file() + "|" + ep.line();
        entries.putIfAbsent(key, ep);
    }

    private static String kindOfAnnotation(String simple) {
        if (simple == null) return null;
        if (SCHEDULED.contains(simple)) return "scheduled";
        if (EVENT_LISTENERS.contains(simple)) return "event_listener";
        if (MESSAGING_LISTENERS.contains(simple)) return "messaging_listener";
        return null;
    }

    // ------------------------------------------------------------------ 字符串工具

    static String ownerQualified(String methodQualified) {
        if (methodQualified == null) return "";
        int dot = methodQualified.lastIndexOf('.');
        return dot < 0 ? "" : methodQualified.substring(0, dot);
    }

    static String pkgOf(String qualified) {
        if (qualified == null) return "";
        int dot = qualified.lastIndexOf('.');
        return dot < 0 ? "" : qualified.substring(0, dot);
    }

    static String lastSegment(String s) {
        if (s == null) return "";
        int i = Math.max(s.lastIndexOf('.'), s.lastIndexOf('$'));
        return i < 0 ? s : s.substring(i + 1);
    }

    public static String simpleMethodName(String qualified) {
        if (qualified == null) return "";
        int i = Math.max(Math.max(qualified.lastIndexOf('.'), qualified.lastIndexOf('#')), qualified.lastIndexOf(':'));
        return i < 0 ? qualified : qualified.substring(i + 1);
    }
}
