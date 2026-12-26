package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.TestMapping;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.GitInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * C2 最小测试选择：给定改动符号 / 改动文件 / git diff，基于已有调用图（与
 * {@link ImpactPathsAnalyzer} 相同的边与置信度语义）找出受影响的测试方法。
 *
 * <p>强关联测试只来自调用图可达且最低边置信度为 exact / inferred 的测试方法；
 * name_only 路径与测试类名推断（NAME_PATTERN）只进入 weak_candidates，不计入 tests[]。
 * 这里只做静态分析，不运行任何测试命令。</p>
 */
public class ImpactTestsAnalyzer {

    public static final int MAX_DEPTH = ImpactPathsAnalyzer.MAX_DEPTH;
    public static final int MAX_CHANGES = 50;
    public static final int MAX_WEAK_CANDIDATES = 200;
    public static final int MAX_COMMAND_TESTS = 50;
    /** 只识别 Java 方法上的 JUnit 测试注解（简单的、按注解简单名存储的名称）。 */
    private static final Set<String> TEST_ANNOTATIONS = Set.of(
        "Test", "ParameterizedTest", "RepeatedTest", "TestFactory", "TestTemplate");
    /** JUnit 4/5 生命周期注解（简单名，与测试注解一样按注解名索引）。 */
    private static final Set<String> LIFECYCLE_ANNOTATIONS = Set.of(
        "BeforeEach", "AfterEach", "BeforeAll", "AfterAll",
        "Before", "After", "BeforeClass", "AfterClass");
    private static final String WEAK_NAME_PATTERN = "NAME_PATTERN";

    /** 被测变更符号到某个测试方法的调用路径证据。 */
    public record Cover(String changedSymbol, String bucket, String confidence, int depth, String reason,
                        List<ImpactPathsAnalyzer.Edge> edges) {
    }

    public record TestPath(String test, String testClass, String method, String file, int line,
                           String selector, String bucket, String confidence, int depth, List<Cover> covers) {
    }

    /** 一条变更符号。status: covered | weak_only | no_test_found。 */
    public static final class Change {
        public final String symbol;
        public final String kind;
        public final String file;
        public final int line;
        public final String ownerClass;
        public String status = "no_test_found";
        public int coveredByTests;

        Change(String symbol, String kind, String file, int line, String ownerClass) {
            this.symbol = symbol;
            this.kind = kind;
            this.file = file;
            this.line = line;
            this.ownerClass = ownerClass;
        }
    }

    public static final class Result {
        public String name;
        public String base;
        public String head;
        public boolean diffRequested;
        public int depth;
        public List<String> notes = new ArrayList<>();
        public List<Change> changes = new ArrayList<>();
        public int changesTotal;
        public boolean changesTruncated;
        public List<TestPath> tests = new ArrayList<>();
        public int directTests;
        public int transitiveTests;
        public List<Map<String, Object>> weakCandidates = new ArrayList<>();
        public int weakCandidatesTotal;
        public boolean depthLimited;
        public boolean nodeBudgetHit;
        public List<String> boundaryNodes = new ArrayList<>();
        public String buildTool;
        public List<Map<String, Object>> suggestedCommands = new ArrayList<>();
        public int coveredChanges;
        public int weakOnlyChanges;
        public int uncoveredChanges;
    }

    /**
     * @param name      变更符号名（方法 / 类，语义同 jcode_impact paths），可为 null
     * @param files     明确改动的文件（相对项目根，或项目内绝对路径），可为空
     * @param base      git diff 基准 ref；为空时默认 HEAD
     * @param head      可选，比较 base..head 两个提交；为空时比较 base 与工作区（含未跟踪新文件）
     * @param depth     调用链探索深度 0..5（超过 5 截到 5，负数按 0）
     * @param maxChanges 最多分析的变更符号数 1..50
     */
    public Result analyze(StorageService storage, Path projectRoot, String name, List<String> files,
                          String base, String head, int depth, int maxChanges) throws SQLException {
        Result result = new Result();
        result.name = name == null ? null : name.trim();
        result.depth = Math.max(0, Math.min(depth, MAX_DEPTH));
        int changeCap = Math.max(1, Math.min(maxChanges, MAX_CHANGES));

        List<Symbol> methodSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.METHOD);
        List<Symbol> classSymbols = storage.findSymbolsByKind(Symbol.SymbolKind.CLASS);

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
        for (Symbol f : storage.findSymbolsByKind(Symbol.SymbolKind.FIELD)) {
            if (f.qualifiedName() == null || f.name() == null || f.returnType() == null) continue;
            String owner = ImpactPathsAnalyzer.ownerQualified(f.qualifiedName());
            if (owner == null || owner.isEmpty()) continue;
            g.fieldsByOwner.computeIfAbsent(owner, k -> new LinkedHashMap<>()).putIfAbsent(f.name(), f.returnType());
        }

        ImpactPathsAnalyzer paths = new ImpactPathsAnalyzer();
        LinkedHashMap<String, Change> changeMap = new LinkedHashMap<>();

        if (result.name != null && !result.name.isBlank()) {
            List<Symbol> roots = paths.resolveRoots(result.name, null, storage, classByQual, classesBySimple, g);
            if (roots.isEmpty()) {
                result.notes.add("name 未匹配到索引中的方法或类：" + result.name);
            }
            for (Symbol s : roots) {
                if (s.qualifiedName() == null) continue;
                putChange(changeMap, new Change(s.qualifiedName(), "method", s.filePath(), s.startLine(),
                    ImpactPathsAnalyzer.ownerQualified(s.qualifiedName())));
            }
        }

        List<String> normalizedFiles = new ArrayList<>();
        if (files != null) {
            for (String f : files) {
                if (f == null || f.isBlank()) continue;
                String norm = normalizePath(projectRoot, f);
                if (!normalizedFiles.contains(norm)) normalizedFiles.add(norm);
            }
        }
        for (String rel : normalizedFiles) {
            List<Symbol> syms = storage.findSymbolsByFile(rel);
            List<Change> whole = wholeFileChanges(syms);
            if (whole.isEmpty()) {
                result.notes.add("files[] 中的 " + rel + " 在索引内没有可映射符号（可能不是已索引源文件，或索引过期）");
            }
            for (Change c : whole) putChange(changeMap, c);
        }

        boolean diffExplicit = (base != null && !base.isBlank()) || (head != null && !head.isBlank());
        boolean noInputs = (result.name == null || result.name.isBlank()) && normalizedFiles.isEmpty();
        boolean diffRequested = diffExplicit || noInputs;
        result.diffRequested = diffRequested;
        if (diffRequested) {
            String baseRef = base == null || base.isBlank() ? "HEAD" : base.trim();
            String headRef = head == null || head.isBlank() ? null : head.trim();
            result.base = baseRef;
            result.head = headRef;
            String diff;
            try {
                diff = GitInfo.diffHunksAgainst(projectRoot, baseRef, headRef);
            } catch (Exception e) {
                diff = null;
            }
            if (diff == null) {
                throw new IllegalArgumentException("无法计算 git diff（base=" + baseRef
                    + (headRef != null ? "，head=" + headRef : "")
                    + "）：请确认项目是 git 仓库、git 可用且 ref 有效");
            }
            applyDiff(result, storage, changeMap, diff);
            if (headRef == null) {
                List<String> untracked = GitInfo.untrackedPaths(projectRoot);
                if (untracked != null) {
                    for (String rel : untracked) {
                        List<Symbol> syms = storage.findSymbolsByFile(rel);
                        for (Change c : wholeFileChanges(syms)) putChange(changeMap, c);
                    }
                }
            }
        }

        List<Change> all = new ArrayList<>(changeMap.values());
        all.sort(Comparator.comparing((Change c) -> c.file == null ? "" : c.file)
            .thenComparingInt(c -> c.line)
            .thenComparing(c -> c.kind)
            .thenComparing(c -> c.symbol));
        result.changesTotal = all.size();
        if (all.size() > changeCap) {
            all = new ArrayList<>(all.subList(0, changeCap));
            result.changesTruncated = true;
            result.notes.add("变更符号共 " + result.changesTotal + " 个，超过 max_changes=" + changeCap
                + "，仅分析前 " + changeCap + " 个（按文件/行号排序）");
        }
        result.changes = all;

        List<Change> methodChanges = new ArrayList<>();
        for (Change c : all) if ("method".equals(c.kind)) methodChanges.add(c);

        Set<Long> testSymbolIds = new HashSet<>();
        for (Annotation a : storage.findAnnotationsByNames(TEST_ANNOTATIONS)) {
            testSymbolIds.add(a.symbolId());
        }

        LinkedHashMap<String, Map<String, Object>> weakMap = new LinkedHashMap<>();
        LinkedHashMap<String, TestAgg> testAggs = new LinkedHashMap<>();
        Set<String> coveredRoots = new HashSet<>();
        Set<String> weakOnlyRoots = new HashSet<>();

        if (!methodChanges.isEmpty()) {
            paths.buildCallEdges(storage, g);
            paths.buildDispatchEdges(methodSymbols, classSymbols, classByQual, classesBySimple, g);
            for (List<ImpactPathsAnalyzer.Edge> l : g.outgoing.values()) l.sort(ImpactPathsAnalyzer.EDGE_ORDER);
            for (List<ImpactPathsAnalyzer.Edge> l : g.incoming.values()) l.sort(ImpactPathsAnalyzer.EDGE_ORDER);

            LinkedHashSet<String> boundary = new LinkedHashSet<>();
            for (Change c : methodChanges) {
                ImpactPathsAnalyzer.BfsRun run = paths.runBfs(true, List.of(c.symbol), result.depth, g);
                result.nodeBudgetHit |= run.nodeBudgetHit;
                result.depthLimited |= run.depthLimited;
                boundary.addAll(run.boundary);
                for (ImpactPathsAnalyzer.Node n : run.visited.values()) {
                    Symbol ts = testSymbol(g, testSymbolIds, n.symbol);
                    if (ts == null) continue;
                    String bucket = n.depth <= 1 ? "direct" : "transitive";
                    if ("name_only".equals(n.confidence)) {
                        Map<String, Object> w = weakPathEntry(n, ts, c.symbol);
                        weakMap.putIfAbsent("name_only|" + c.symbol + "|" + n.symbol, w);
                        weakOnlyRoots.add(c.symbol);
                        continue;
                    }
                    TestAgg agg = testAggs.computeIfAbsent(n.symbol, k -> new TestAgg(ts));
                    agg.covers.add(new Cover(c.symbol, bucket, n.confidence, n.depth, pathString(n), n.edges));
                    coveredRoots.add(c.symbol);
                }
            }
            result.boundaryNodes.addAll(boundary);
        }

        // 生命周期方法（@BeforeEach/@AfterEach/@BeforeAll/@AfterAll/@Before/@After/@BeforeClass/@AfterClass）：
        // 改动会影响所属测试类（含外层类、@Nested 嵌套类、子类）中识别到的 @Test 方法，作为强关联语义边。
        Map<Long, List<String>> lifecycleAnnotations = new HashMap<>();
        Map<Long, Symbol> methodById = new HashMap<>();
        for (Symbol s : methodSymbols) methodById.put(s.id(), s);
        for (Annotation a : storage.findAnnotationsByNames(LIFECYCLE_ANNOTATIONS)) {
            Symbol m = methodById.get(a.symbolId());
            if (m == null || m.qualifiedName() == null) continue;
            lifecycleAnnotations.computeIfAbsent(m.id(), k -> new ArrayList<>()).add(a.name());
        }
        if (!lifecycleAnnotations.isEmpty() && !methodChanges.isEmpty()) {
            Map<String, List<Symbol>> testsByOwner = new LinkedHashMap<>();
            for (Symbol s : methodSymbols) {
                if (s.qualifiedName() == null || !testSymbolIds.contains(s.id())) continue;
                testsByOwner.computeIfAbsent(ImpactPathsAnalyzer.ownerQualified(s.qualifiedName()),
                    k -> new ArrayList<>()).add(s);
            }
            Map<String, Symbol> classByQual0 = new HashMap<>();
            for (Symbol c : classSymbols) {
                if (c.qualifiedName() != null) classByQual0.putIfAbsent(c.qualifiedName(), c);
            }
            for (Change c : methodChanges) {
                List<Symbol> cand = g.methodsByQual.get(c.symbol);
                if (cand == null) continue;
                Symbol lc = null;
                List<String> anns = null;
                for (Symbol s : cand) {
                    List<String> l = lifecycleAnnotations.get(s.id());
                    if (l != null && !l.isEmpty()) { lc = s; anns = l; break; }
                }
                if (lc == null) continue;
                // 生命周期方法所在（测试）类才是归属：它覆盖本类的 @Test、其 @Nested 后代类，以及继承它的子类
                String owner = ImpactPathsAnalyzer.ownerQualified(lc.qualifiedName());
                if (owner == null || owner.isEmpty()) continue;
                int hits = 0;
                for (Map.Entry<String, List<Symbol>> e : testsByOwner.entrySet()) {
                    String testClass = e.getKey();
                    boolean applies = testClass.equals(owner)
                        || testClass.startsWith(owner + "$")
                        || isSubclassOf(classByQual0.get(testClass), owner, classByQual0, classesBySimple);
                    if (!applies) continue;
                    for (Symbol ts : e.getValue()) {
                        if (ts.qualifiedName() == null) continue;
                        String ann = anns.get(0);
                        TestAgg agg = testAggs.computeIfAbsent(ts.qualifiedName(), k -> new TestAgg(ts));
                        String reason = "lifecycle:@" + ann + " " + lc.qualifiedName()
                            + " (" + lc.filePath() + ":" + lc.startLine() + ") → test "
                            + ts.qualifiedName() + " (" + ts.filePath() + ":" + ts.startLine() + ")";
                        agg.covers.add(new Cover(c.symbol, "direct", "exact", 0, reason,
                            List.of(new ImpactPathsAnalyzer.Edge(ts.qualifiedName(), c.symbol,
                                "lifecycle", "exact", lc.filePath(), lc.startLine()))));
                        hits++;
                    }
                }
                if (hits > 0) coveredRoots.add(c.symbol);
            }
        }

        List<TestPath> tests = buildTestPaths(testAggs);
        result.tests = tests;
        for (TestPath t : tests) {
            if ("direct".equals(t.bucket())) result.directTests++; else result.transitiveTests++;
        }

        // 弱候选：测试类名推断（NAME_PATTERN）不验证调用关系，只做提示。
        Map<String, List<TestMapping>> mappingCache = new HashMap<>();
        Set<String> namePatternOwnerSimples = new HashSet<>();
        Set<String> weakKeys = new HashSet<>(weakMap.keySet());
        for (Change c : all) {
            String ownerSimple = ImpactPathsAnalyzer.lastSegment(c.ownerClass == null ? "" : c.ownerClass);
            if (ownerSimple.isEmpty()) continue;
            List<TestMapping> ms;
            if (mappingCache.containsKey(ownerSimple)) {
                ms = mappingCache.get(ownerSimple);
            } else {
                ms = storage.findTestMappingsBySource(ownerSimple, MAX_WEAK_CANDIDATES);
                mappingCache.put(ownerSimple, ms);
            }
            if (ms == null) continue;
            for (TestMapping m : ms) {
                if (!WEAK_NAME_PATTERN.equals(m.mappingType())) continue;
                namePatternOwnerSimples.add(ownerSimple);
                String key = "name_pattern|" + ownerSimple + "|" + m.testClassName() + "|" + m.filePath();
                if (weakKeys.add(key)) {
                    Map<String, Object> w = new LinkedHashMap<>();
                    w.put("bucket", "name_pattern");
                    w.put("test_class", m.testClassName());
                    w.put("source_class", m.sourceClassName());
                    w.put("mapping_type", m.mappingType());
                    w.put("file", m.filePath());
                    weakMap.put(key, w);
                }
            }
        }
        result.weakCandidatesTotal = weakMap.size();
        int wc = 0;
        for (Map<String, Object> w : weakMap.values()) {
            if (wc++ >= MAX_WEAK_CANDIDATES) break;
            result.weakCandidates.add(w);
        }

        Map<String, Integer> coverCount = new HashMap<>();
        for (TestAgg agg : testAggs.values()) {
            for (Cover cv : agg.covers) coverCount.merge(cv.changedSymbol(), 1, Integer::sum);
        }
        for (Change c : all) {
            if ("method".equals(c.kind)) {
                if (coveredRoots.contains(c.symbol)) {
                    c.status = "covered";
                    c.coveredByTests = coverCount.getOrDefault(c.symbol, 0);
                } else if (weakOnlyRoots.contains(c.symbol)
                    || namePatternOwnerSimples.contains(ImpactPathsAnalyzer.lastSegment(c.ownerClass))) {
                    c.status = "weak_only";
                } else {
                    c.status = "no_test_found";
                }
            } else if (namePatternOwnerSimples.contains(ImpactPathsAnalyzer.lastSegment(c.ownerClass))) {
                c.status = "weak_only";
            }
            switch (c.status) {
                case "covered" -> result.coveredChanges++;
                case "weak_only" -> result.weakOnlyChanges++;
                default -> result.uncoveredChanges++;
            }
        }

        result.buildTool = detectBuildTool(projectRoot);
        buildCommands(result, tests, projectRoot);
        return result;
    }

    // ------------------------------------------------------------------ 变更收集

    private static void putChange(Map<String, Change> map, Change c) {
        if (c.symbol == null) return;
        map.putIfAbsent(c.kind + "|" + c.symbol, c);
    }

    private static Change toChange(Symbol s, String kind) {
        String qn = s.qualifiedName();
        String owner = "class".equals(kind) ? qn : ImpactPathsAnalyzer.ownerQualified(qn);
        return new Change(qn, kind, s.filePath(), s.startLine(), owner);
    }

    private static List<Change> wholeFileChanges(List<Symbol> syms) {
        List<Change> out = new ArrayList<>();
        if (syms == null) return out;
        List<Symbol> methods = new ArrayList<>(), fields = new ArrayList<>(), classes = new ArrayList<>();
        for (Symbol s : syms) {
            if (s.qualifiedName() == null) continue;
            switch (s.kind()) {
                case METHOD -> methods.add(s);
                case FIELD -> fields.add(s);
                default -> classes.add(s);
            }
        }
        for (Symbol s : methods) out.add(toChange(s, "method"));
        for (Symbol s : fields) out.add(toChange(s, "field"));
        if (methods.isEmpty() && fields.isEmpty()) {
            for (Symbol s : classes) out.add(toChange(s, "class"));
        }
        return out;
    }

    private static List<Change> boundedChanges(List<Symbol> syms, List<int[]> ranges) {
        List<Symbol> methods = new ArrayList<>(), fields = new ArrayList<>(), classes = new ArrayList<>();
        for (Symbol s : syms) {
            if (s.qualifiedName() == null) continue;
            switch (s.kind()) {
                case METHOD -> methods.add(s);
                case FIELD -> fields.add(s);
                default -> classes.add(s);
            }
        }
        List<Change> out = new ArrayList<>();
        Set<String> leafOwners = new HashSet<>();
        for (Symbol m : methods) {
            if (!overlaps(m, ranges)) continue;
            out.add(toChange(m, "method"));
            leafOwners.add(ImpactPathsAnalyzer.ownerQualified(m.qualifiedName()));
        }
        for (Symbol f : fields) {
            if (!overlaps(f, ranges)) continue;
            out.add(toChange(f, "field"));
            leafOwners.add(ImpactPathsAnalyzer.ownerQualified(f.qualifiedName()));
        }
        for (Symbol c : classes) {
            if (!overlaps(c, ranges)) continue;
            if (leafOwners.contains(c.qualifiedName())) continue;
            out.add(toChange(c, "class"));
        }
        return out;
    }

    private static boolean overlaps(Symbol s, List<int[]> ranges) {
        for (int[] r : ranges) {
            if (r[0] <= s.endLine() && r[1] >= s.startLine()) return true;
        }
        return false;
    }

    private static String normalizePath(Path projectRoot, String f) {
        String p = f.trim().replace('\\', '/');
        if (p.startsWith("./")) p = p.substring(2);
        Path root = projectRoot.toAbsolutePath().normalize();
        Path fp = Paths.get(p);
        Path rel;
        if (fp.isAbsolute()) {
            Path abs = fp.normalize();
            if (!abs.startsWith(root)) {
                throw new IllegalArgumentException("files[] 中的绝对路径不在项目根目录内：" + f);
            }
            rel = root.relativize(abs);
        } else {
            Path norm = root.resolve(fp).normalize();
            if (!norm.startsWith(root)) {
                throw new IllegalArgumentException("files[] 中的路径越出项目根目录：" + f);
            }
            rel = root.relativize(norm);
        }
        String out = rel.toString().replace('\\', '/');
        if (out.isEmpty()) throw new IllegalArgumentException("files[] 中有空路径");
        return out;
    }

    private void applyDiff(Result result, StorageService storage, Map<String, Change> changeMap,
                           String diff) throws SQLException {
        List<DiffFile> files = parseUnifiedZero(diff);
        int unmappedFiles = 0;
        for (DiffFile df : files) {
            if (df.deleted) {
                result.notes.add("检测到已删除文件 " + df.path + "（索引中已无符号，未纳入分析）");
                continue;
            }
            if (df.path == null || df.path.isEmpty()) continue;
            List<Symbol> syms = storage.findSymbolsByFile(df.path);
            if (df.deletionOnly) {
                List<Change> whole = wholeFileChanges(syms);
                if (whole.isEmpty()) {
                    unmappedFiles++;
                } else {
                    result.notes.add("文件 " + df.path + " 含纯删除 hunk，无法精确定位到新文件符号，已保守按整文件变更处理");
                    for (Change c : whole) putChange(changeMap, c);
                }
                continue;
            }
            if (df.ranges.isEmpty()) continue;
            List<Change> changes = syms == null ? List.of() : boundedChanges(syms, df.ranges);
            if (changes.isEmpty()) {
                unmappedFiles++;
            } else {
                for (Change c : changes) putChange(changeMap, c);
            }
        }
        if (unmappedFiles > 0) {
            result.notes.add("git diff 中有 " + unmappedFiles + " 个变更文件在索引内没有可映射符号（非源码或尚未索引）");
        }
    }

    private static final class DiffFile {
        String oldPath;
        String newPath;
        String path;
        boolean deleted;
        boolean deletionOnly;
        final List<int[]> ranges = new ArrayList<>();
    }

    private static List<DiffFile> parseUnifiedZero(String diff) {
        List<DiffFile> out = new ArrayList<>();
        DiffFile cur = null;
        boolean inHunk = false;
        for (String raw : diff.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.startsWith("diff --git ")) {
                if (cur != null) {
                    finalizeDiffFile(cur);
                    out.add(cur);
                }
                cur = new DiffFile();
                inHunk = false;
                continue;
            }
            if (cur == null) continue;
            if (!inHunk && line.startsWith("--- ")) {
                String p = line.substring(4);
                if (p.startsWith("a/")) p = p.substring(2);
                if (!"/dev/null".equals(p)) cur.oldPath = p;
                continue;
            }
            if (!inHunk && line.startsWith("+++ ")) {
                String p = line.substring(4);
                if (p.startsWith("b/")) p = p.substring(2);
                if ("/dev/null".equals(p)) cur.deleted = true; else cur.newPath = p;
                continue;
            }
            if (line.startsWith("@@ ")) {
                inHunk = true;
                int end = line.indexOf(" @@", 3);
                String range = end > 0 ? line.substring(3, end) : line.substring(3);
                String[] parts = range.split(" ");
                if (parts.length < 2) continue;
                String plus = parts[1].startsWith("+") ? parts[1].substring(1) : parts[1];
                String[] nums = plus.split(",");
                try {
                    int start = Integer.parseInt(nums[0]);
                    int count = nums.length > 1 ? Integer.parseInt(nums[1]) : 1;
                    if (count == 0) {
                        cur.deletionOnly = true;
                    } else if (start > 0) {
                        cur.ranges.add(new int[]{start, start + count - 1});
                    }
                } catch (NumberFormatException ignored) {
                    cur.deletionOnly = true;
                }
            }
        }
        if (cur != null) {
            finalizeDiffFile(cur);
            out.add(cur);
        }
        return out;
    }

    private static void finalizeDiffFile(DiffFile f) {
        f.path = f.newPath != null ? f.newPath : f.oldPath;
        if (f.path == null) f.path = "";
    }

    // ------------------------------------------------------------------ 测试路径

    private static final class TestAgg {
        final Symbol symbol;
        final List<Cover> covers = new ArrayList<>();

        TestAgg(Symbol symbol) {
            this.symbol = symbol;
        }
    }

    private static Symbol testSymbol(ImpactPathsAnalyzer.Graph g, Set<Long> testSymbolIds, String symbol) {
        List<Symbol> list = g.methodsByQual.get(symbol);
        if (list == null) return null;
        for (Symbol s : list) {
            if (testSymbolIds.contains(s.id())) return s;
        }
        return null;
    }

    /** testClass 是否沿 superclass 链继承自 ancestor（父类测试夹具里的生命周期方法覆盖子类测试）。 */
    private static boolean isSubclassOf(Symbol testClass, String ancestor,
                                        Map<String, Symbol> classByQual, Map<String, List<Symbol>> classesBySimple) {
        if (testClass == null || ancestor == null) return false;
        Set<String> seen = new HashSet<>();
        Symbol cur = testClass;
        for (int guard = 0; cur != null && guard < 64; guard++) {
            if (ancestor.equals(cur.qualifiedName())) return true;
            String sup = cur.superClass();
            if (sup == null || sup.isBlank()) return false;
            String supSimple = ImpactPathsAnalyzer.lastSegment(sup.trim());
            if (supSimple.isEmpty()) return false;
            List<Symbol> cands = classesBySimple.get(supSimple);
            if (cands == null || cands.isEmpty()) return false;
            Symbol next = null;
            for (Symbol x : cands) {
                if (ImpactPathsAnalyzer.pkgOf(cur.qualifiedName()).equals(ImpactPathsAnalyzer.pkgOf(x.qualifiedName()))) {
                    next = x;
                    break;
                }
            }
            if (next == null) next = cands.get(0);
            if (next.qualifiedName() == null || !seen.add(next.qualifiedName())) return false;
            cur = next;
        }
        return false;
    }

    private static List<TestPath> buildTestPaths(Map<String, TestAgg> aggs) {
        List<TestPath> out = new ArrayList<>();
        for (TestAgg agg : aggs.values()) {
            LinkedHashMap<String, Cover> uniq = new LinkedHashMap<>();
            for (Cover cv : agg.covers) {
                uniq.putIfAbsent(cv.changedSymbol() + "|" + cv.bucket() + "|" + cv.confidence()
                    + "|" + cv.depth() + "|" + cv.reason(), cv);
            }
            List<Cover> covers = new ArrayList<>(uniq.values());
            covers.sort(Comparator.comparingInt((Cover cv) -> "direct".equals(cv.bucket()) ? 0 : 1)
                .thenComparingInt(cv -> confRank(cv.confidence()))
                .thenComparingInt(Cover::depth)
                .thenComparing(Cover::changedSymbol));
            Cover best = covers.get(0);
            String test = agg.symbol.qualifiedName();
            String testClass = ImpactPathsAnalyzer.ownerQualified(test);
            String method = ImpactPathsAnalyzer.simpleMethodName(test);
            out.add(new TestPath(test, testClass, method, agg.symbol.filePath(), agg.symbol.startLine(),
                testClass + "#" + method, best.bucket(), best.confidence(), best.depth(), List.copyOf(covers)));
        }
        out.sort(Comparator.comparingInt((TestPath t) -> "direct".equals(t.bucket()) ? 0 : 1)
            .thenComparingInt(t -> confRank(t.confidence()))
            .thenComparingInt(TestPath::depth)
            .thenComparing(TestPath::test));
        return out;
    }

    private static int confRank(String confidence) {
        if ("exact".equals(confidence)) return 0;
        if ("inferred".equals(confidence)) return 1;
        return 2;
    }

    private static String pathString(ImpactPathsAnalyzer.Node n) {
        if (n.edges == null || n.edges.isEmpty()) return n.symbol;
        StringBuilder sb = new StringBuilder();
        sb.append(n.edges.get(0).from());
        for (ImpactPathsAnalyzer.Edge e : n.edges) sb.append(" → ").append(e.to());
        return sb.toString();
    }

    private static Map<String, Object> weakPathEntry(ImpactPathsAnalyzer.Node n, Symbol ts, String changedSymbol) {
        Map<String, Object> m = new LinkedHashMap<>();
        String test = ts.qualifiedName();
        m.put("bucket", "name_only_path");
        m.put("test", test);
        m.put("test_class", ImpactPathsAnalyzer.ownerQualified(test));
        m.put("method", ImpactPathsAnalyzer.simpleMethodName(test));
        m.put("file", ts.filePath());
        m.put("line", ts.startLine());
        m.put("changed_symbol", changedSymbol);
        m.put("confidence", "name_only");
        m.put("depth", n.depth);
        m.put("reason", pathString(n));
        m.put("edges", n.edges);
        return m;
    }

    // ------------------------------------------------------------------ 构建命令建议

    private static String detectBuildTool(Path root) {
        if (root == null) return null;
        if (Files.isRegularFile(root.resolve("pom.xml"))) return "maven";
        if (Files.isRegularFile(root.resolve("build.gradle"))
            || Files.isRegularFile(root.resolve("build.gradle.kts"))
            || Files.isRegularFile(root.resolve("gradlew"))
            || Files.isRegularFile(root.resolve("gradlew.bat"))) {
            return "gradle";
        }
        return null;
    }

    private static String buildExecutable(Path root, String tool) {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if ("maven".equals(tool)) {
            if (win) {
                if (Files.isRegularFile(root.resolve("mvnw.cmd"))) return "mvnw.cmd";
                if (Files.isRegularFile(root.resolve("mvnw"))) return "./mvnw";
                return "mvn";
            }
            return Files.isRegularFile(root.resolve("mvnw")) ? "./mvnw" : "mvn";
        }
        if (win) {
            if (Files.isRegularFile(root.resolve("gradlew.bat"))) return "gradlew.bat";
            if (Files.isRegularFile(root.resolve("gradlew"))) return "./gradlew";
            return "gradle";
        }
        return Files.isRegularFile(root.resolve("gradlew")) ? "./gradlew" : "gradle";
    }

    private static void buildCommands(Result result, List<TestPath> tests, Path projectRoot) {
        if (tests.isEmpty()) return;
        String tool = result.buildTool;
        if (tool == null) {
            result.notes.add("未识别构建方式（没有 pom.xml / build.gradle），未生成建议测试命令；请按 tests[].selector 手动运行测试");
            return;
        }
        if (tests.size() > MAX_COMMAND_TESTS) {
            result.notes.add("强关联测试共 " + tests.size() + " 个，超过单条建议命令上限 " + MAX_COMMAND_TESTS
                + "；未生成单条命令，请按 tests[].selector 分批运行（每次 ≤" + MAX_COMMAND_TESTS + " 个）");
            return;
        }
        String exe = buildExecutable(projectRoot, tool);
        if ("maven".equals(tool)) {
            LinkedHashMap<String, LinkedHashSet<String>> byClass = new LinkedHashMap<>();
            for (TestPath t : tests) {
                byClass.computeIfAbsent(t.testClass(), k -> new LinkedHashSet<>()).add(t.method());
            }
            List<String> tokens = new ArrayList<>();
            for (Map.Entry<String, LinkedHashSet<String>> e : byClass.entrySet()) {
                tokens.add(e.getKey() + "#" + String.join("+", e.getValue()));
            }
            String command = exe + " -Dtest=" + String.join(",", tokens) + " test";
            result.suggestedCommands.add(commandEntry("maven", command, tests.size()));
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(exe).append(" test");
            for (TestPath t : tests) {
                sb.append(" --tests \"").append(t.testClass()).append('.').append(t.method()).append('"');
            }
            result.suggestedCommands.add(commandEntry("gradle", sb.toString(), tests.size()));
        }
    }

    private static Map<String, Object> commandEntry(String tool, String command, int covers) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tool", tool);
        m.put("command", command);
        m.put("executed", false);
        m.put("covers_tests", covers);
        return m;
    }
}
