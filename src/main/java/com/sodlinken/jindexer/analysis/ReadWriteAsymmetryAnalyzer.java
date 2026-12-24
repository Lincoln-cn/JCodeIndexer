package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.SymbolUsage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 读写不对称 / 半接线组件报告（2.7.0）。
 *
 * <p>动机：死代码审计中价值最高的缺陷往往不是“完全没人用”，而是组件的一部分被接线（读路径被生产代码调用），
 * 而负责写入/更新/发布的那一半没有任何生产调用方。这类组件不会出现在“零引用”候选里，却会表现为
 * “能设置、能回显、但从不生效”。本分析器按方法名与返回类型把类的方法粗略分为写入型与读取型，
 * 再统计两类方法的生产调用数（只计 AST 能精确解析到该方法的调用），报告
 * “有读取型方法被生产调用，但所有写入型方法生产调用为 0”的类。</p>
 *
 * <p>这是启发式分诊：分类只依据方法名/返回类型，不分析数据流；“写入型方法为 0 次调用”只说明已索引源码里
 * 没有精确调用点，反射、框架回调、跨模块调用方仍需人工核实。</p>
 */
public final class ReadWriteAsymmetryAnalyzer {

    private static final String[] WRITE_PREFIXES = {
            "set", "with", "put", "add", "remove", "delete", "save", "store", "cache", "publish", "emit",
            "send", "handle", "process", "update", "insert", "upsert", "append", "register", "unregister",
            "bind", "apply", "convert", "write", "upload", "download", "start", "stop", "close", "shutdown",
            "init", "refresh", "reset", "clear", "flush", "persist", "mark", "record", "increment", "decrement",
            "sync", "evict", "invalidate", "notify", "enable", "disable", "open", "lock", "unlock", "schedule",
            "submit", "dispatch", "push", "pop", "offer", "merge", "copy", "fill", "load"
    };
    private static final String[] READ_PREFIXES = {
            "get", "find", "query", "list", "load", "read", "count", "exists", "has", "contains", "is",
            "check", "validate", "resolve", "parse", "format", "map", "compute", "render", "build",
            "status", "health", "ping", "to", "of", "from", "new", "view", "peek", "describe", "inspect",
            "collect", "fetch", "obtain", "show", "print", "encode", "decode", "serialize", "calculate"
    };

    private ReadWriteAsymmetryAnalyzer() {
    }

    /** 单个方法的读写分类与调用统计。 */
    public record MethodStat(
            String name,
            String qualifiedName,
            int line,
            String methodKind,
            int prodCalls,
            int testCalls,
            List<String> prodLocations
    ) {
    }

    /**
     * 半接线候选：组件有写入型方法也有读取型方法；读取型方法存在生产调用，写入型方法生产调用为 0。
     */
    public record Component(
            String className,
            String qualifiedName,
            String filePath,
            int startLine,
            List<MethodStat> writeMethods,
            List<MethodStat> readMethods,
            int writeProdCalls,
            int readProdCalls,
            int writeTestCalls,
            int readTestCalls,
            String confidence,
            String reason,
            String note
    ) {
    }

    public static List<Component> analyze(List<Symbol> allSymbols, UsageResolver.Result usageResult) {
        return analyze(allSymbols, usageResult, Set.of());
    }

    /**
     * 3.2.0：skipOwnerNames 中的类型（按 qualifiedName 或简单名匹配）不参与半接线候选，用于跳过
     * Lombok / Jackson / @ConfigurationProperties（含嵌套配置类）等由框架反射消费写入路径的类型。
     */
    public static List<Component> analyze(List<Symbol> allSymbols, UsageResolver.Result usageResult, Set<String> skipOwnerNames) {
        List<Component> out = new ArrayList<>();
        if (allSymbols == null || usageResult == null) return out;
        Set<String> skip = skipOwnerNames == null ? Set.of() : skipOwnerNames;

        Map<String, List<Symbol>> methodsByFile = new LinkedHashMap<>();
        for (Symbol s : allSymbols) {
            if (s.kind() != Symbol.SymbolKind.METHOD) continue;
            methodsByFile.computeIfAbsent(normalize(s.filePath()), k -> new ArrayList<>()).add(s);
        }

        for (Symbol cls : allSymbols) {
            if (cls.kind() != Symbol.SymbolKind.CLASS) continue;
            String clsQn = cls.qualifiedName() != null ? cls.qualifiedName() : cls.name();
            if (skip.contains(clsQn) || skip.contains(cls.name())) continue;
            List<Symbol> methods = new ArrayList<>();
            for (Symbol m : methodsByFile.getOrDefault(normalize(cls.filePath()), List.of())) {
                if (isOwnedBy(m, cls)) methods.add(m);
            }
            if (methods.isEmpty()) continue;

            List<MethodStat> writes = new ArrayList<>();
            List<MethodStat> reads = new ArrayList<>();
            int writeProd = 0, writeTest = 0, readProd = 0, readTest = 0;
            for (Symbol m : methods) {
                String kind = classify(m, cls);
                if (!"WRITE".equals(kind) && !"READ".equals(kind)) continue;
                int p = 0, t = 0;
                List<String> locations = new ArrayList<>();
                for (UsageResolver.Resolved res : usageResult.forSymbol(m.id())) {
                    if (res.kind() != UsageResolver.ResolutionKind.EXACT) continue;
                    SymbolUsage u = res.usage();
                    if (!u.isMethodUsage()) continue;
                    if (isSelfCall(u, m)) continue;
                    String fromFile = normalize(u.fromFile());
                    if (isTestPath(fromFile)) {
                        t++;
                    } else {
                        p++;
                        if (locations.size() < 5) locations.add(fromFile + ":" + u.fromLine());
                    }
                }
                MethodStat stat = new MethodStat(m.name(), m.qualifiedName(), m.startLine(), kind, p, t, List.copyOf(locations));
                if ("WRITE".equals(kind)) {
                    writes.add(stat);
                    writeProd += p;
                    writeTest += t;
                } else {
                    reads.add(stat);
                    readProd += p;
                    readTest += t;
                }
            }
            if (writes.isEmpty() || reads.isEmpty()) continue;
            if (writeProd != 0 || readProd == 0) continue;

            writes.sort(Comparator.comparing(MethodStat::line));
            reads.sort(Comparator.comparing(MethodStat::line));
            out.add(new Component(
                    cls.name(),
                    cls.qualifiedName() != null ? cls.qualifiedName() : cls.name(),
                    normalize(cls.filePath()),
                    cls.startLine(),
                    List.copyOf(writes),
                    List.copyOf(reads),
                    writeProd,
                    readProd,
                    writeTest,
                    readTest,
                    "medium",
                    "read_paths_called_but_write_paths_uncalled",
                    "读取型方法有 " + readProd + " 处生产精确调用，但写入型方法（setter/record/save/publish 等）生产精确调用为 0：组件可能只接线了读取侧，写入侧从未被触发。分类基于方法名/返回类型的启发式；反射、框架回调或未索引模块的写入调用需人工核实。"));
        }
        out.sort(Comparator.comparing(Component::readProdCalls).reversed().thenComparing(Component::qualifiedName));
        return out;
    }

    private static boolean isOwnedBy(Symbol method, Symbol cls) {
        String parent = method.parentClass();
        if (parent == null || parent.isBlank()) return false;
        String qn = cls.qualifiedName() != null ? cls.qualifiedName() : cls.name();
        if (parent.equals(qn) || parent.equals(cls.name())) return true;
        return qn.endsWith("." + parent) || parent.endsWith("." + cls.name());
    }

    private static String classify(Symbol m, Symbol cls) {
        String name = m.name();
        if (name == null || name.isBlank()) return "OTHER";
        if (name.equals(cls.name())) return "OTHER";
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("lambda$") || lower.startsWith("access$")) return "OTHER";

        // record 访问器：方法名与类中某个字段同名、无参 → 读取型（即使返回 void 不会发生）
        boolean isRecordAccessor = false;
        // 构造器/静态初始化
        if (lower.equals("<init>") || lower.equals("<clinit>")) return "OTHER";

        // 3.2.0：void 不再一律视为写入型——void render()/void validate() 等是读取/处理方法；
        // 只有命中写入动词前缀的 void 方法（如 setState）才归 WRITE，否则按读取/处理方法归类，避免半接线误报。
        for (String p : WRITE_PREFIXES) {
            if (startsWithWord(name, p)) return "WRITE";
        }
        if (isRecordAccessor) return "READ";
        if (lower.startsWith("get") || lower.startsWith("is") || lower.startsWith("has")
                || lower.startsWith("find") || lower.startsWith("query") || lower.startsWith("list")
                || lower.startsWith("count")) return "READ";
        for (String p : READ_PREFIXES) {
            if (startsWithWord(name, p)) return "READ";
        }
        // 其余非 void 方法（服务方法、工厂方法等）默认视为读取型，但排除 static 工具/入口
        return "READ";
    }

    /**
     * 3.2.0：按原始驼峰方法名判断词首前缀——"setValue" 命中 "set"，"settings"/"settle" 不命中；
     * 全小写的 "setvalue" 等无法区分边界的名字按保守原则不命中。
     */
    private static boolean startsWithWord(String name, String prefix) {
        if (name == null || !name.startsWith(prefix)) return false;
        if (name.length() == prefix.length()) return true;
        char c = name.charAt(prefix.length());
        return !(c >= 'a' && c <= 'z');
    }

    private static String returnTypeFromSignature(String signature) {
        if (signature == null) return "";
        String s = signature.trim();
        int close = s.lastIndexOf(')');
        if (close < 0 || close + 1 >= s.length()) return "";
        String ret = s.substring(close + 1).trim();
        int space = ret.indexOf(' ');
        return space > 0 ? ret.substring(0, space) : ret;
    }

    private static boolean isSelfCall(SymbolUsage u, Symbol m) {
        String caller = u.callerSymbol();
        if (caller == null) return false;
        String mName = m.name();
        String mQn = m.qualifiedName();
        if (caller.equals(mQn)) return true;
        if (!caller.equals(mName)) return false;
        // 同名调用来自方法自身所在文件且名字相同：保守视为自调用/递归，避免把递归算成外部使用
        return normalize(u.fromFile()).equals(normalize(m.filePath()));
    }

    public static boolean isTestPath(String file) {
        if (file == null) return false;
        String f = normalize(file).toLowerCase(Locale.ROOT);
        if (f.contains("/src/test/") || f.contains("/test/java/") || f.contains("/tests/") || f.contains("/test/")) return true;
        String name = f.substring(f.lastIndexOf('/') + 1);
        return name.endsWith("test.java") || name.endsWith("tests.java") || name.endsWith("it.java")
                || name.endsWith("test.kt") || name.endsWith("test.scala");
    }

    private static String normalize(String s) {
        return s == null ? "" : s.replace('\\', '/');
    }
}
