package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.SymbolUsage;
import com.sodlinken.jindexer.parser.SymbolUsageExtractor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 查询时轻量用法解析器（不引入 JavaSymbolSolver / 完整 classpath 模型）。
 *
 * <p>解析等级（内部 basis，对外通过 resolution 字段简化展示）：</p>
 * <ul>
 *   <li><b>exact</b>：receiver_type 可定位到项目类型（含父类/接口闭包）且按名字+参数个数收窄后唯一；
 *       或 this/无限定在调用方类型闭包内唯一；或项目内同名候选唯一（{@code exact_by_unique_name}）；</li>
 *   <li><b>ambiguous</b>：同名候选（按参数个数收窄后）仍有多个且接收者类型未知/收窄失败 → 所有候选都算 possible usage；</li>
 *   <li><b>unresolved</b>：有同名候选但没有任何候选能匹配（典型为参数个数不匹配、被收窄掉的第三方链式调用）；只计数；</li>
 *   <li><b>external</b>：项目内根本没有同名候选，或接收者明确是外部/项目内其它类型 → 不计入任何符号，也不污染 unresolved 统计。</li>
 * </ul>
 *
 * <p>解析结果不落库，跨文件修改后下一次查询自动按最新符号表重算。</p>
 */
public final class UsageResolver {

    public enum ResolutionKind { EXACT, AMBIGUOUS, UNRESOLVED, EXTERNAL }

    /**
     * 单条用法的解析结果。
     *
     * @param resolution 对外简化等级：exact / ambiguous / unresolved / external
     */
    public record Resolved(SymbolUsage usage, ResolutionKind kind, List<Symbol> targets, String basis) {
        public String resolution() {
            return switch (kind) {
                case EXACT -> "exact";
                case AMBIGUOUS -> "ambiguous";
                case UNRESOLVED -> "unresolved";
                case EXTERNAL -> "external";
            };
        }

        public boolean ambiguous() {
            return kind == ResolutionKind.AMBIGUOUS;
        }
    }

    public static final class Result {
        private final List<Resolved> resolutions;
        private final Map<Long, List<Resolved>> bySymbol;
        private final int unresolvedCount;
        private final int externalCount;

        Result(List<Resolved> resolutions, Map<Long, List<Resolved>> bySymbol, int unresolvedCount, int externalCount) {
            this.resolutions = resolutions;
            this.bySymbol = bySymbol;
            this.unresolvedCount = unresolvedCount;
            this.externalCount = externalCount;
        }

        /** 全部用法（含 external/unresolved），顺序与输入一致。 */
        public List<Resolved> resolutions() {
            return resolutions;
        }

        /** 指向某符号的 exact + ambiguous 用法（按 fromFile/fromLine 排序）。 */
        public List<Resolved> forSymbol(long symbolId) {
            return bySymbol.getOrDefault(symbolId, List.of());
        }

        public Map<Long, List<Resolved>> bySymbol() {
            return bySymbol;
        }

        public int unresolvedCount() {
            return unresolvedCount;
        }

        public int externalCount() {
            return externalCount;
        }
    }

    private final List<Symbol> symbols;
    private final List<SymbolUsage> usages;
    private final Map<String, List<Symbol>> methodsByName = new LinkedHashMap<>();
    private final Map<String, List<Symbol>> fieldsByName = new LinkedHashMap<>();
    private final Map<String, List<Symbol>> typesByName = new LinkedHashMap<>();
    private final Map<String, Symbol> typeBySimple = new LinkedHashMap<>();
    private final Set<String> knownTypes = new LinkedHashSet<>();
    /** P2：父类型（简单名）→ 已索引直接子类型（简单名），用于接口/父类方法分派展开。 */
    private final Map<String, Set<String>> subtypesBySuper = new LinkedHashMap<>();
    /** 分派展开缓存：targetSymbolId|argCount → 目标方法 + 子类型中同名同参数个数的覆盖方法。 */
    private final Map<String, List<Symbol>> overrideCache = new HashMap<>();

    public UsageResolver(List<Symbol> symbols, List<SymbolUsage> usages) {
        this.symbols = symbols == null ? List.of() : symbols;
        this.usages = usages == null ? List.of() : usages;
        for (Symbol s : this.symbols) {
            if (s.kind() == Symbol.SymbolKind.CLASS) {
                typesByName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
                typeBySimple.putIfAbsent(s.name(), s);
                knownTypes.add(s.name());
            } else if (s.kind() == Symbol.SymbolKind.METHOD) {
                methodsByName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
            } else if (s.kind() == Symbol.SymbolKind.FIELD) {
                fieldsByName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
            }
        }
        // P2：构建子类型关系（DI 场景下字段/参数声明为接口或父类，调用经接口进入，实现类方法需要分派展开）。
        for (Symbol s : this.symbols) {
            if (s.kind() != Symbol.SymbolKind.CLASS || s.name() == null) continue;
            String sup = normalize(s.superClass());
            if (sup != null && !sup.isEmpty()) {
                subtypesBySuper.computeIfAbsent(sup, k -> new LinkedHashSet<>()).add(s.name());
            }
            if (s.interfaces() != null) {
                for (String itf : s.interfaces()) {
                    String n = normalize(itf);
                    if (n != null && !n.isEmpty()) {
                        subtypesBySuper.computeIfAbsent(n, k -> new LinkedHashSet<>()).add(s.name());
                    }
                }
            }
        }
    }

    public Result resolveAll() {
        Map<Long, List<Resolved>> bySymbol = new LinkedHashMap<>();
        List<Resolved> out = new ArrayList<>(usages.size());
        int unresolved = 0;
        int external = 0;
        for (SymbolUsage u : usages) {
            Resolved r = resolveOne(u);
            out.add(r);
            switch (r.kind()) {
                case UNRESOLVED -> unresolved++;
                case EXTERNAL -> external++;
                case EXACT, AMBIGUOUS -> {
                    for (Symbol t : r.targets()) {
                        bySymbol.computeIfAbsent(t.id(), k -> new ArrayList<>()).add(r);
                    }
                }
            }
        }
        return new Result(out, bySymbol, unresolved, external);
    }

    private Resolved resolveOne(SymbolUsage u) {
        String kind = u.refKind();
        if (SymbolUsage.CALL.equals(kind) || SymbolUsage.METHOD_REF.equals(kind)) {
            return resolveMethod(u);
        }
        if (SymbolUsage.FIELD_ACCESS.equals(kind) || SymbolUsage.NAME_USE.equals(kind)) {
            return resolveField(u);
        }
        if (u.isTypeUsage()) {
            return resolveType(u);
        }
        return new Resolved(u, ResolutionKind.EXTERNAL, List.of(), "unknown_usage_kind");
    }

    // ==================== methods ====================

    private Resolved resolveMethod(SymbolUsage u) {
        List<Symbol> all = methodsByName.get(u.refName());
        if (all == null || all.isEmpty()) {
            return external(u, "no_project_method_with_name");
        }
        // P2：super 限定调用（super.foo() / super::foo）必须优先于 receiver_type 分支处理。
        // SymbolUsageExtractor 会把 super 的 receiverType 推断为父类名（如 "Base"），若先走
        // receiver 分支，exact 结果会被 methodOutcome 的分派展开把子类覆盖方法也算进来（错误证据）；
        // super 调用在语义上只指向父类型的方法，不参与子类型分派。
        String qualifier = u.qualifier();
        if ("super".equals(qualifier)) {
            String callerOwner = callerOwnerSimple(u);
            if (callerOwner != null) {
                Set<String> superClosure = closure(callerOwner);
                superClosure.remove(callerOwner);
                List<Symbol> narrowed = filterArity(ownerIn(all, superClosure), u.argCount());
                if (narrowed.size() == 1) return exact(u, narrowed, "super_type");
                if (narrowed.size() > 1) return ambiguous(u, narrowed, "super_type_overload_ambiguous");
            }
        }
        String recv = normalize(u.receiverType());
        if (recv != null && knownTypes.contains(recv)) {
            Set<String> closure = closure(recv);
            List<Symbol> narrowed = filterArity(ownerIn(all, closure), u.argCount());
            if (narrowed.isEmpty()) {
                // 接收者类型是项目内类型，但该类型闭包（含已索引父类/接口）里没有匹配成员：
                // 该方法更可能继承自项目外父类/接口（如 toString/hashCode）或真实不存在，不制造同名歧义
                return external(u, "no_member_in_receiver_type_closure");
            }
            return pickM(u, narrowed, "receiver_type");
        }
        // receiver type unknown，或类型来自未索引的外部/动态类型：不能据 receiver 收窄，
        // 退化到名称级解析（qualifier/owner → 唯一同名+参数个数 → 同名多候选 ambiguous）。
        // 这保证外部类型变量上的调用不会被误判成“项目内同名方法无人使用”。
        boolean unqualified = qualifier == null || qualifier.isEmpty() || "this".equals(qualifier);
        if (unqualified) {
            String callerOwner = callerOwnerSimple(u);
            if (callerOwner != null && typeBySimple.containsKey(callerOwner)) {
                Set<String> ownClosure = closure(callerOwner);
                List<Symbol> inOwn = filterArity(ownerIn(all, ownClosure), u.argCount());
                if (inOwn.size() == 1) return methodOutcome(u, ResolutionKind.EXACT, inOwn, "this_or_owner_type");
                if (inOwn.size() > 1) return methodOutcome(u, ResolutionKind.AMBIGUOUS, inOwn, "this_or_owner_overload_ambiguous");
            }
        }
        List<Symbol> byArity = filterArity(all, u.argCount());
        if (byArity.isEmpty()) {
            return new Resolved(u, ResolutionKind.UNRESOLVED, List.of(), "no_overload_with_arity_" + u.argCount());
        }
        if (byArity.size() == 1) {
            return methodOutcome(u, ResolutionKind.EXACT, byArity, "exact_by_unique_name");
        }
        return methodOutcome(u, ResolutionKind.AMBIGUOUS, byArity, "same_name_multiple_candidates");
    }

    private Resolved resolveField(SymbolUsage u) {
        List<Symbol> all = fieldsByName.get(u.refName());
        if (all == null || all.isEmpty()) {
            return external(u, "no_project_field_with_name");
        }
        String recv = normalize(u.receiverType());
        if (recv != null && typeBySimple.containsKey(recv)) {
            Set<String> closure = closure(recv);
            List<Symbol> inClosure = ownerIn(all, closure);
            if (inClosure.size() == 1) return exact(u, inClosure, "receiver_type");
            if (inClosure.size() > 1) return ambiguous(u, inClosure, "receiver_type_multiple_fields");
            // 项目内类型闭包里没有同名字段（含枚举常量/外部父类字段）→ 外部，不制造歧义
            return external(u, "no_field_in_receiver_type_closure");
        }
        // 外部/未知 receiver 类型：退化为名称级解析（见 resolveMethod 注释）
        String qualifier = u.qualifier();
        String callerOwner = callerOwnerSimple(u);
        if (callerOwner != null && typeBySimple.containsKey(callerOwner)) {
            Set<String> closure = closure(callerOwner);
            if ("super".equals(qualifier)) closure.remove(callerOwner);
            List<Symbol> inOwn = ownerIn(all, closure);
            if (SymbolUsage.NAME_USE.equals(u.refKind())) {
                // 裸名且词法上不是局部变量/参数：优先归到自身类型闭包内的字段
                if (inOwn.size() == 1) return exact(u, inOwn, "unqualified_field_in_owner");
                if (inOwn.size() > 1) return ambiguous(u, inOwn, "unqualified_field_shadow_ambiguous");
            } else if ("this".equals(qualifier) || "super".equals(qualifier)) {
                if (inOwn.size() == 1) return exact(u, inOwn, "qualified_this_or_super");
                if (inOwn.size() > 1) return ambiguous(u, inOwn, "qualified_this_multiple_fields");
            }
        }
        if (all.size() == 1) {
            return exact(u, all, "exact_by_unique_name");
        }
        return ambiguous(u, all, "same_name_multiple_field_candidates");
    }

    // ==================== types ====================

    private Resolved resolveType(SymbolUsage u) {
        List<Symbol> all = typesByName.get(u.refName());
        if (all == null || all.isEmpty()) {
            return external(u, "no_project_type_with_name");
        }
        String qualifier = u.qualifier();
        if (qualifier != null && qualifier.contains(".")) {
            String q = qualifier.replace('$', '.');
            List<Symbol> qualified = new ArrayList<>();
            for (Symbol s : all) {
                if (s.qualifiedName().equals(q) || q.endsWith("." + s.qualifiedName())
                    || s.qualifiedName().endsWith("." + q)) {
                    qualified.add(s);
                }
            }
            if (qualified.size() == 1) return exact(u, qualified, "qualified_type_name");
            if (qualified.size() > 1) return ambiguous(u, qualified, "qualified_type_name_ambiguous");
        }
        if (all.size() == 1) {
            return exact(u, all, "exact_by_unique_type_name");
        }
        return ambiguous(u, all, "same_simple_type_name_multiple_packages");
    }

    // ==================== helpers ====================

    private static Resolved external(SymbolUsage u, String basis) {
        return new Resolved(u, ResolutionKind.EXTERNAL, List.of(), basis);
    }

    private static Resolved exact(SymbolUsage u, List<Symbol> targets, String basis) {
        return new Resolved(u, ResolutionKind.EXACT, List.copyOf(targets), basis);
    }

    private static Resolved ambiguous(SymbolUsage u, List<Symbol> targets, String basis) {
        return new Resolved(u, ResolutionKind.AMBIGUOUS, List.copyOf(targets), basis);
    }

    /** 方法解析专用：在原始解析结果上做 P2 子类型分派展开（接口/父类调用 → 实现/覆盖方法）。 */
    private Resolved pickM(SymbolUsage u, List<Symbol> narrowed, String basis) {
        if (narrowed.isEmpty()) {
            return new Resolved(u, ResolutionKind.UNRESOLVED, List.of(), basis + "_no_member_match");
        }
        if (narrowed.size() == 1) return methodOutcome(u, ResolutionKind.EXACT, narrowed, basis);
        return methodOutcome(u, ResolutionKind.AMBIGUOUS, narrowed, basis + "_overload_or_shadow_ambiguous");
    }

    /**
     * 构造方法解析结果并叠加子类型分派：若命中的方法所属类型在索引内有子类型覆盖同名同参数个数的方法，
     * 这些覆盖方法也视为被此次调用触及（basis 追加 {@code +subtype_dispatch}）。
     * 仅用于 CALL / METHOD_REF 且非 {@code super} 限定调用；字段/类型不展开。
     */
    private Resolved methodOutcome(SymbolUsage u, ResolutionKind kind, List<Symbol> targets, String basis) {
        List<Symbol> expanded = expandOverrides(targets, u.argCount());
        String b = expanded.size() > targets.size() ? basis + "+subtype_dispatch" : basis;
        return new Resolved(u, kind, List.copyOf(expanded), b);
    }

    private List<Symbol> expandOverrides(List<Symbol> targets, int argCount) {
        List<List<Symbol>> extra = null;
        for (Symbol t : targets) {
            List<Symbol> o = overridesOf(t, argCount);
            if (!o.isEmpty()) {
                if (extra == null) extra = new ArrayList<>();
                extra.add(o);
            }
        }
        if (extra == null) return targets;
        List<Symbol> out = new ArrayList<>(targets);
        Set<Long> seen = new HashSet<>();
        for (Symbol t : targets) seen.add(t.id());
        for (List<Symbol> list : extra) {
            for (Symbol o : list) {
                if (seen.add(o.id())) out.add(o);
            }
        }
        return out;
    }

    /** 目标方法在其类型的已索引子类型中的同名同参数个数覆盖方法（缓存；不做参数类型匹配，属近似分派）。 */
    private List<Symbol> overridesOf(Symbol target, int argCount) {
        String key = target.id() + "|" + argCount;
        List<Symbol> cached = overrideCache.get(key);
        if (cached != null) return cached;
        String owner = ownerSimple(target);
        List<Symbol> out = new ArrayList<>();
        if (owner == null || target.name() == null) {
            overrideCache.put(key, out);
            return out;
        }
        Set<String> subtypes = subtypeClosure(owner);
        if (subtypes.isEmpty()) {
            overrideCache.put(key, out);
            return out;
        }
        List<Symbol> sameName = methodsByName.getOrDefault(target.name(), List.of());
        for (Symbol m : sameName) {
            if (m.id() == target.id()) continue;
            String mo = ownerSimple(m);
            if (mo != null && subtypes.contains(mo) && arityMatches(m.signature(), argCount)) out.add(m);
        }
        overrideCache.put(key, out);
        return out;
    }

    /** owner 类型自身之下的全部已索引子类型（不含 owner 本身，按简单名 BFS，带环保护）。 */
    private Set<String> subtypeClosure(String owner) {
        Set<String> visited = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        Set<String> direct = subtypesBySuper.get(owner);
        if (direct != null) queue.addAll(direct);
        while (!queue.isEmpty()) {
            String cur = queue.remove(0);
            if (cur == null || cur.equals(owner) || !visited.add(cur)) continue;
            Set<String> next = subtypesBySuper.get(cur);
            if (next != null) {
                for (String n : next) {
                    if (n != null && !visited.contains(n)) queue.add(n);
                }
            }
        }
        return visited;
    }

    private static List<Symbol> ownerIn(List<Symbol> candidates, Set<String> owners) {
        List<Symbol> out = new ArrayList<>();
        for (Symbol s : candidates) {
            String owner = ownerSimple(s);
            if (owner != null && owners.contains(owner)) out.add(s);
        }
        return out;
    }

    private static List<Symbol> filterArity(List<Symbol> candidates, int argCount) {
        if (argCount < 0) return candidates;
        List<Symbol> out = new ArrayList<>();
        for (Symbol s : candidates) {
            if (arityMatches(s.signature(), argCount)) out.add(s);
        }
        return out;
    }

    static boolean arityMatches(String signature, int argCount) {
        Arity a = parseArity(signature);
        if (a == null) return true; // 非 Java 风格签名：无法收窄，不排除
        if (a.varargs) return argCount >= a.fixed - 1 || argCount == a.fixed;
        return argCount == a.fixed;
    }

    private record Arity(int fixed, boolean varargs) {
    }

    private static Arity parseArity(String signature) {
        if (signature == null) return null;
        int open = signature.indexOf('(');
        if (open < 0) return null;
        int close = matchingParen(signature, open);
        if (close < 0) return null;
        String params = signature.substring(open + 1, close).trim();
        boolean varargs = params.contains("...");
        if (params.isEmpty()) return new Arity(0, false);
        int depthAngle = 0;
        int depthParen = 0;
        int count = 1;
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            if (c == '<') depthAngle++;
            else if (c == '>') depthAngle = Math.max(0, depthAngle - 1);
            else if (c == '(') depthParen++;
            else if (c == ')') depthParen = Math.max(0, depthParen - 1);
            else if (c == ',' && depthAngle == 0 && depthParen == 0) count++;
        }
        return new Arity(count, varargs);
    }

    private static int matchingParen(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static String ownerSimple(Symbol s) {
        if (s.kind() == Symbol.SymbolKind.CLASS) return s.name();
        if (s.parentClass() != null && !s.parentClass().isEmpty()) return normalize(s.parentClass());
        String qn = s.qualifiedName();
        String suffix = "." + s.name();
        if (qn != null && qn.endsWith(suffix)) {
            String ownerQn = qn.substring(0, qn.length() - suffix.length());
            int dot = ownerQn.lastIndexOf('.');
            return dot >= 0 ? ownerQn.substring(dot + 1) : ownerQn;
        }
        return null;
    }

    private static String callerOwnerSimple(SymbolUsage u) {
        String caller = u.callerSymbol();
        if (caller == null || caller.isEmpty()) return null;
        int dot = caller.lastIndexOf('.');
        if (dot <= 0) return null;
        String ownerQn = caller.substring(0, dot);
        int d2 = ownerQn.lastIndexOf('.');
        return d2 >= 0 ? ownerQn.substring(d2 + 1) : ownerQn;
    }

    /** 类型自身 + 父类/接口闭包（按简单名在索引内可达）。 */
    private Set<String> closure(String simpleType) {
        Set<String> visited = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(simpleType);
        while (!queue.isEmpty()) {
            String cur = queue.remove(0);
            if (cur == null || !visited.add(cur)) continue;
            Symbol t = typeBySimple.get(cur);
            if (t == null) continue;
            String sup = normalize(t.superClass());
            if (sup != null && !visited.contains(sup)) queue.add(sup);
            if (t.interfaces() != null) {
                for (String itf : t.interfaces()) {
                    String n = normalize(itf);
                    if (n != null && !visited.contains(n)) queue.add(n);
                }
            }
        }
        return visited;
    }

    private static String normalize(String raw) {
        return SymbolUsageExtractor.normalizeTypeName(raw);
    }
}
