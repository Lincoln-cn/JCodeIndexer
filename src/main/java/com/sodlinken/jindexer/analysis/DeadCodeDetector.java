package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Annotation;
import com.sodlinken.jindexer.model.Call;
import com.sodlinken.jindexer.model.Reference;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.SymbolUsage;
import com.sodlinken.jindexer.indexer.Indexer;
import com.sodlinken.jindexer.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 死代码候选检测器（证据驱动版，P0）。
 *
 * <p>旧实现只把“结构化引用为空”的符号当候选，再用全仓原始标识符出现次数做排除：
 * 一方面注释/字符串/同名符号出现就让候选消失（漏报），另一方面没有利用 calls 表、
 * 对 @Component 等类一刀切排除全部方法、对父类/接口覆盖只看 @Override 注解（误报/噪声）。
 * 本版本按“证据 → 判定”重构：</p>
 * <ol>
 *   <li>批量加载引用、调用边与文本词法统计，去掉逐符号查询；</li>
 *   <li>方法优先使用 calls 表：能确定落到该符号的算 exact；同名多候选/无法定位 receiver 的算 ambiguous，
 *       不直接当作已使用，而是进入 uncertain；测试源码中的调用单独计为 test_usages；</li>
 *   <li>结构 override：与已索引的父类/接口存在同名同参数个数的方法即排除（不依赖是否写了 @Override）；</li>
 *   <li>只排除真正的入口/回调/注入/生成面，不再因为类上有 @Component/@Service 就排除其中所有方法；</li>
 *   <li>Java 词法扫描剥离注释、字符串、字符、文本块、import/package 与符号声明；剩下的代码标识符只作为
 *       “文本提及”证据进入 uncertain，不再直接把候选排除；</li>
 *   <li>置信度按可见性与证据完整性定义：high 只给非 public/protected 且文本扫描完整、零证据的候选；
 *       public/protected 候选最高为 medium（可能是对外 API / 外部调用方）。</li>
 * </ol>
 *
 * <p>未做的部分（P1/P2）：没有真正的符号级重复解析（receiver 类型链条、重载参数类型），没有数据流、
 * 反射/SpEL/代理/跨未索引模块分析，也不覆盖 Kotlin/Scala 的 override 关系。结果始终是候选而非证明。</p>
 */
public class DeadCodeDetector {

    private static final Logger log = LoggerFactory.getLogger(DeadCodeDetector.class);

    public static final String CONFIDENCE_HIGH = "high";
    public static final String CONFIDENCE_MEDIUM = "medium";
    public static final String CONFIDENCE_LOW = "low";

    public static final String CATEGORY_CANDIDATE = "candidate";
    public static final String CATEGORY_UNCERTAIN = "uncertain";
    /** 2.7.0：由框架/反射/注解处理在运行时使用的入口（不再混入普通候选或 medium 置信度）。 */
    public static final String CATEGORY_FRAMEWORK = "framework_or_reflective_usage";

    /**
     * 归类为“框架或反射使用”的原因码：这些成员在生产代码里没有任何精确用法，
     * 但会被 Logback/Jackson/Spring/Lombok/持久化层的反射或注解处理调用，不能作为死代码候选。
     */
    public static final Set<String> FRAMEWORK_USAGE_REASONS = Set.of(
            "injected_field", "record_accessor", "lombok_generated_accessor",
            "configuration_binding_accessor", "persistence_accessor",
            "logback_reflection_setter", "jackson_accessor");

    /** Jackson 注解（owner 类上出现任意一个时，其 JavaBean 访问器视为 Jackson 可能通过反射调用的方法）。 */
    private static final Set<String> JACKSON_ANNOTATIONS = Set.of(
            "JsonCreator", "JsonProperty", "JsonIgnore", "JsonInclude", "JsonFormat", "JsonValue",
            "JsonAnyGetter", "JsonAnySetter", "JsonSetter", "JsonGetter", "JsonDeserialize", "JsonSerialize",
            "JsonTypeInfo", "JsonSubTypes", "JsonUnwrapped", "JsonAlias", "JsonView", "JsonNaming",
            "JsonRootName", "JsonManagedReference", "JsonBackReference", "JsonIdentityInfo", "JsonTypeName");

    private Set<String> logbackClasses = Set.of();

    // P2：Lombok / 框架入口 / 注入 / 配置绑定 / 持久化 规则集中声明在 FrameworkRules（数据驱动），
    // 本类只按规则类别判定，不再内嵌注解名单。

    private final StorageService storage;
    private final Path projectRoot;

    public DeadCodeDetector(StorageService storage) {
        this(storage, null);
    }

    /**
     * @param projectRoot 项目根目录；提供时会读取索引内的 Java 源码做词法级文本提及统计。
     *                    为 null 时不做文本统计，候选置信度降为 medium。
     */
    public DeadCodeDetector(StorageService storage, Path projectRoot) {
        this.storage = storage;
        this.projectRoot = projectRoot;
    }

    /** 返回默认的未使用候选（不含 uncertain，按 file,line 排序）。保留旧签名便于调用方兼容。 */
    public List<DeadCodeInfo> detect() throws SQLException {
        return analyze(false).candidates();
    }

    /** 兼容旧调用：默认不输出字段。 */
    public Report analyze() throws SQLException {
        return analyze(false);
    }

    /**
     * @param includeFields 是否把字段也列入候选（默认 false：字段受序列化/注入/反射影响最大）
     */
    public Report analyze(boolean includeFields) throws SQLException {
        return analyze(includeFields, false);
    }

    /**
     * @param includeFields 是否把字段也列入候选（默认 false：字段受序列化/注入/反射影响最大）
     * @param indexing      项目当前是否有后台索引任务进行中；为 true 时 AST 用法数据可能处于中间状态，
     *                      证据视为不完整，原本的 dead_code 候选一律降级为 uncertain。
     */
    public Report analyze(boolean includeFields, boolean indexing) throws SQLException {
        this.logbackClasses = findLogbackXmlClasses();
        List<Symbol> allSymbols = storage.listAllSymbols(Integer.MAX_VALUE);
        Map<Long, Set<String>> annotationsBySymbol = new HashMap<>();
        // 框架注解 + Jackson 注解都需要加载：后者不是框架入口规则，但决定 class 内访问器是否属于 Jackson 反射面
        Set<String> annotationNamesToLoad = new HashSet<>(FrameworkRules.allAnnotations());
        annotationNamesToLoad.addAll(JACKSON_ANNOTATIONS);
        for (Annotation a : storage.findAnnotationsByNames(annotationNamesToLoad)) {
            annotationsBySymbol.computeIfAbsent(a.symbolId(), k -> new HashSet<>()).add(a.name());
        }

        // ---- 一次性加载：引用、调用边、词法文本统计（不再逐符号查询） ----
        Map<Long, List<Reference>> refsBySymbol = new HashMap<>();
        for (Reference r : storage.findAllReferences()) {
            refsBySymbol.computeIfAbsent(r.symbolId(), k -> new ArrayList<>()).add(r);
        }
        // ---- P1：索引格式 4 的 AST 用法（symbol_usages）在查询时由 UsageResolver 重算目标 ----
        List<SymbolUsage> allUsages = storage.findAllSymbolUsages();
        boolean usagesAvailable = !allUsages.isEmpty();
        // ---- P2（2.6.3）：AST 用法证据完整性判定。证据未回填/部分文件失败/索引进行中时，
        // 不能再把“没有查到使用”当成 high/medium 的 dead_code 结论，必须降级为 uncertain。----
        String astUsageVersion = trimToNull(storage.getIndexMetadata(Indexer.META_AST_USAGE_VERSION).orElse(null));
        List<String> astUsagePending = parsePendingFiles(
            storage.getIndexMetadata(Indexer.META_AST_USAGE_FAILED_FILES).orElse(null));
        // 注意：不能以“symbol_usages 为空”判定证据缺失——健康的项目可能确实没有任何用法记录
        // （例如全是未被调用的私有/公开方法）。是否完成回填以 ast_usage_version + 待重试文件为准。
        String usageStatus;
        if (indexing) {
            usageStatus = "indexing";
        } else if (astUsageVersion == null) {
            usageStatus = "ast_usage_missing";
        } else if (!Indexer.AST_USAGE_VERSION.equals(astUsageVersion)) {
            usageStatus = "ast_usage_version_mismatch";
        } else if (!astUsagePending.isEmpty()) {
            usageStatus = "ast_usage_pending_files";
        } else {
            usageStatus = "complete";
        }
        boolean usageEvidenceComplete = "complete".equals(usageStatus);
        UsageResolver.Result usageResult = new UsageResolver(allSymbols, allUsages).resolveAll();
        Map<String, Integer> unresolvedByName = new HashMap<>();
        if (usagesAvailable) {
            for (UsageResolver.Resolved res : usageResult.resolutions()) {
                if (res.kind() == UsageResolver.ResolutionKind.UNRESOLVED && res.usage().refName() != null) {
                    unresolvedByName.merge(res.usage().refName(), 1, Integer::sum);
                }
            }
        }
        // 旧索引（无 usages）才回退到名称级 calls 表；格式 4 一律以解析后的用法为准
        Map<String, List<Call>> callsByCalleeSimpleName = new HashMap<>();
        if (!usagesAvailable) {
            for (Call c : storage.findAllCalls()) {
                String simple = simpleCalleeName(c.calleeMethod());
                if (simple != null) callsByCalleeSimpleName.computeIfAbsent(simple, k -> new ArrayList<>()).add(c);
            }
        }
        TextScan textScan = TextScan.run(storage, allSymbols, projectRoot);
        boolean structureComplete = !usagesAvailable || usageResult.unresolvedCount() == 0;

        // ---- 类型索引 ----
        Map<String, List<Symbol>> classesBySimpleName = new HashMap<>();
        for (Symbol s : allSymbols) {
            if (s.kind() == Symbol.SymbolKind.CLASS) {
                classesBySimpleName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
            }
        }
        Map<String, List<Symbol>> methodsBySimpleName = new HashMap<>();
        Map<Long, List<Symbol>> methodsByOwner = new HashMap<>();
        for (Symbol s : allSymbols) {
            if (s.kind() == Symbol.SymbolKind.METHOD) {
                methodsBySimpleName.computeIfAbsent(s.name(), k -> new ArrayList<>()).add(s);
                Symbol owner = findOwner(s, classesBySimpleName);
                if (owner != null) methodsByOwner.computeIfAbsent(owner.id(), k -> new ArrayList<>()).add(s);
            }
        }
        Map<Long, Set<String>> fieldNamesByOwner = new HashMap<>();
        for (Symbol s : allSymbols) {
            if (s.kind() == Symbol.SymbolKind.FIELD && s.parentClass() != null) {
                Symbol owner = findOwner(s, classesBySimpleName);
                if (owner != null) fieldNamesByOwner.computeIfAbsent(owner.id(), k -> new HashSet<>()).add(s.name());
            }
        }
        Set<Long> structurallyOverridden = computeStructuralOverrides(allSymbols, classesBySimpleName, methodsByOwner);

        Map<String, Integer> excludedBy = new LinkedHashMap<>();
        List<DeadCodeInfo> candidates = new ArrayList<>();
        List<DeadCodeInfo> uncertain = new ArrayList<>();
        List<DeadCodeInfo> frameworkUsage = new ArrayList<>();
        Map<String, Integer> uncertainByReason = new LinkedHashMap<>();
        int scannedSymbols = 0;
        int javaUnreferenced = 0;

        for (Symbol sym : allSymbols) {
            if (sym == null) continue;
            scannedSymbols++;
            String filePath = normalize(sym.filePath());

            // 语言/测试范围
            if (!filePath.endsWith(".java")) {
                count(excludedBy, "non_java_source");
                continue;
            }
            if (isTestSource(filePath)) {
                count(excludedBy, "test_source");
                continue;
            }

            // ---- 1. 收集结构化证据 ----
            List<Reference> refs = refsBySymbol.getOrDefault(sym.id(), List.of());
            int productionRefs = 0;
            int testRefs = 0;
            List<String> evidenceSamples = new ArrayList<>();
            for (Reference r : refs) {
                String from = normalize(r.fromFile());
                if (isTestSource(from)) {
                    testRefs++;
                    addSample(evidenceSamples, from + ":" + r.fromLine());
                } else {
                    productionRefs++;
                }
            }
            // ---- 1b. P1：usages 可用时用 UsageResolver 的精确/歧义/测试/自引用证据；旧索引回退 calls 表 ----
            CallEvidence calls = CallEvidence.EMPTY;
            int prodExact = 0;
            int prodAmbiguous = 0;
            int testUsageCount = 0;
            int selfUsages = 0;
            List<String> resolutionBases = new ArrayList<>();
            if (usagesAvailable) {
                for (UsageResolver.Resolved res : usageResult.forSymbol(sym.id())) {
                    SymbolUsage u = res.usage();
                    String from = normalize(u.fromFile());
                    if (isSelfUsage(sym, u)) {
                        selfUsages++;
                        addSample(evidenceSamples, from + ":" + u.fromLine());
                        continue;
                    }
                    if (isTestSource(from)) {
                        testUsageCount++;
                        addSample(evidenceSamples, from + ":" + u.fromLine());
                        continue;
                    }
                    if (res.kind() == UsageResolver.ResolutionKind.EXACT) {
                        prodExact++;
                        if (!resolutionBases.contains(res.basis())) resolutionBases.add(res.basis());
                    } else if (res.kind() == UsageResolver.ResolutionKind.AMBIGUOUS) {
                        prodAmbiguous++;
                        addSample(evidenceSamples, from + ":" + u.fromLine());
                        if (!resolutionBases.contains(res.basis())) resolutionBases.add(res.basis());
                    }
                }
            } else if (sym.kind() == Symbol.SymbolKind.METHOD) {
                calls = collectCallEvidence(sym, callsByCalleeSimpleName.getOrDefault(sym.name(), List.of()),
                        methodsBySimpleName, evidenceSamples);
            }
            int totalExact = prodExact + calls.productionExact;
            int totalAmbiguous = prodAmbiguous + calls.ambiguous;
            int totalTest = testRefs + testUsageCount + calls.testExact;
            int totalSelf = selfUsages + calls.selfCalls;
            int unresolvedSameName = usagesAvailable ? unresolvedByName.getOrDefault(sym.name(), 0) : 0;

            // 已确证的生产使用（结构化引用 / 精确用法）不进候选也不计入排除
            if (productionRefs > 0 || totalExact > 0) continue;
            // 有测试或歧义证据的，不再计入 javaUnreferencedSymbols
            if (totalTest == 0 && totalAmbiguous == 0) {
                javaUnreferenced++;
            }

            // ---- 2. 排除规则（框架入口/生成面/结构 override 等） ----
            Set<String> anns = annotationsBySymbol.getOrDefault(sym.id(), Set.of());
            Symbol owner = sym.kind() == Symbol.SymbolKind.CLASS ? null : findOwner(sym, classesBySimpleName);
            Set<String> ownerAnns = owner == null ? Set.of() : annotationsBySymbol.getOrDefault(owner.id(), Set.of());
            String ownerSource = owner == null ? textScan.sources.get(filePath) : textScan.sources.get(normalize(owner.filePath()));
            String exclusion = classifyExcluded(sym, owner, anns, ownerAnns, ownerSource, includeFields,
                    fieldNamesByOwner.getOrDefault(owner == null ? -1L : owner.id(), Set.of()),
                    structurallyOverridden.contains(sym.id()));
            if (exclusion != null) {
                if (FRAMEWORK_USAGE_REASONS.contains(exclusion)) {
                    frameworkUsage.add(new DeadCodeInfo(sym.name(), sym.qualifiedName(), sym.kind().name(), sym.filePath(), sym.startLine(),
                            exclusion, CONFIDENCE_HIGH, sym.kind() == Symbol.SymbolKind.FIELD,
                            textScan.counts.getOrDefault(sym.name(), 0),
                            CATEGORY_FRAMEWORK, totalExact, totalAmbiguous, totalTest,
                            List.copyOf(limit(evidenceSamples, 5)), totalSelf, unresolvedSameName,
                            List.copyOf(limit(resolutionBases, 6)), 0));
                } else {
                    count(excludedBy, exclusion);
                }
                continue;
            }

            // ---- 3. 文本提及（词法级，已剥离注释/字符串/import/声明）----
            int mentions = textScan.counts.getOrDefault(sym.name(), 0);
            List<String> textSamples = mentions > 0 ? textScan.samples.getOrDefault(sym.name(), List.of()) : List.of();
            // P2：注解字符串（SpEL/EL/类名等）里的同名标识符线索，只作为低置信线索
            int annotationStringMentions = textScan.annotationStringCounts.getOrDefault(sym.name(), 0);
            List<String> annotationStringSamples = annotationStringMentions > 0
                    ? textScan.annotationStringSamples.getOrDefault(sym.name(), List.of()) : List.of();

            // ---- 4. 判定：候选 / uncertain ----
            DeadCodeInfo info;
            if (totalAmbiguous > 0) {
                info = uncertainInfo(sym, "ambiguous_usage", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else if (totalTest > 0) {
                info = uncertainInfo(sym, "used_only_by_tests", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else if (annotationStringMentions > 0) {
                addTextSamples(evidenceSamples, annotationStringSamples);
                info = uncertainInfo(sym, "annotation_string_mention", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else if (mentions > 0) {
                addTextSamples(evidenceSamples, textSamples);
                info = uncertainInfo(sym, "text_mention_only", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else if (totalSelf > 0) {
                info = uncertainInfo(sym, "self_reference_only", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else if (!usageEvidenceComplete) {
                // 证据未回填/不完整：不给 high/medium 结论，降级为低置信不确定项
                info = uncertainInfo(sym, "usage_index_incomplete", mentions, totalExact, totalAmbiguous, totalTest,
                        totalSelf, unresolvedSameName, resolutionBases, evidenceSamples, annotationStringMentions);
            } else {
                boolean apiSurface = isApiSurface(sym);
                boolean scanComplete = textScan.complete() && structureComplete;
                String confidence = apiSurface ? CONFIDENCE_MEDIUM : (scanComplete ? CONFIDENCE_HIGH : CONFIDENCE_MEDIUM);
                String reason = apiSurface ? "public_api_no_internal_usage" : "no_usage_evidence";
                info = new DeadCodeInfo(sym.name(), sym.qualifiedName(), sym.kind().name(), sym.filePath(), sym.startLine(),
                        reason, confidence, sym.kind() == Symbol.SymbolKind.FIELD, mentions,
                        CATEGORY_CANDIDATE, totalExact, totalAmbiguous, totalTest,
                        List.copyOf(limit(evidenceSamples, 5)), totalSelf, unresolvedSameName,
                        List.copyOf(limit(resolutionBases, 6)), annotationStringMentions);
                candidates.add(info);
            }
            if (CATEGORY_UNCERTAIN.equals(info.category())) {
                uncertain.add(info);
                count(uncertainByReason, info.reason());
            }
        }

        Comparator<DeadCodeInfo> order = Comparator.comparing(DeadCodeInfo::filePath, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(DeadCodeInfo::startLine)
                .thenComparing(DeadCodeInfo::qualifiedName, Comparator.nullsLast(Comparator.naturalOrder()));
        candidates.sort(order);
        uncertain.sort(order);
        frameworkUsage.sort(order);

        String coverage = buildCoverage(textScan, includeFields, usagesAvailable, allUsages.size(),
                usageResult.unresolvedCount(), usageResult.externalCount(),
                usageStatus, astUsageVersion, astUsagePending.size());
        TextScanInfo textScanInfo = new TextScanInfo(textScan.performed, textScan.filesScanned, textScan.filesUnreadable, textScan.complete());
        return new Report(List.copyOf(candidates), Map.copyOf(excludedBy), scannedSymbols, javaUnreferenced,
                candidates.size(), textScanInfo, coverage, List.copyOf(uncertain), Map.copyOf(uncertainByReason), uncertain.size(),
                allUsages.size(), usageResult.unresolvedCount(), usageResult.externalCount(),
                usageStatus, astUsageVersion, astUsagePending.size(), usageEvidenceComplete,
                List.copyOf(frameworkUsage), frameworkUsage.size());
    }

    /**
     * 扫描项目里的 logback*.xml（以及 logback-test.xml 等），取出 class="..." 属性里的类名。
     * 这些类会被 Logback 以反射方式调用 setter，因此其 set* 方法属于框架使用。
     */
    private Set<String> findLogbackXmlClasses() {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) return Set.of();
        Set<String> classes = new HashSet<>();
        Pattern classAttr = Pattern.compile("class\\s*=\\s*[\"']([A-Za-z_$][\\w.$]*)[\"']");
        try (Stream<Path> stream = Files.walk(projectRoot, 12)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return lower.startsWith("logback") && lower.endsWith(".xml");
                    })
                    .filter(p -> {
                        String rel = normalize(projectRoot.relativize(p).toString());
                        for (String seg : rel.split("/")) {
                            String l = seg.toLowerCase(Locale.ROOT);
                            if (l.equals(".git") || l.equals("target") || l.equals("build") || l.equals("out")
                                    || l.equals("dist") || l.equals("node_modules") || l.equals(".idea")
                                    || l.equals(".jindexer") || l.equals("innerdoc")) return false;
                        }
                        return true;
                    })
                    .forEach(p -> {
                        try {
                            Matcher m = classAttr.matcher(Files.readString(p));
                            while (m.find()) classes.add(m.group(1));
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
        return classes;
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static List<String> parsePendingFiles(String stored) {
        List<String> out = new ArrayList<>();
        if (stored == null || stored.isBlank()) return out;
        for (String part : stored.split("\n")) {
            String p = part.trim();
            if (!p.isEmpty() && !out.contains(p)) out.add(p);
        }
        return out;
    }

    private static boolean isSelfUsage(Symbol sym, SymbolUsage u) {
        if (sym.kind() == Symbol.SymbolKind.METHOD) {
            return sym.qualifiedName() != null && sym.qualifiedName().equals(u.callerSymbol());
        }
        if (sym.kind() == Symbol.SymbolKind.FIELD) {
            return normalize(sym.filePath()).equals(normalize(u.fromFile())) && u.fromLine() == sym.startLine();
        }
        return false;
    }

    private static DeadCodeInfo uncertainInfo(Symbol sym, String reason, int mentions, int exactUsages, int ambiguousUsages,
                                              int testUsages, int selfUsages, int unresolvedSameName,
                                              List<String> resolutionBases, List<String> samples,
                                              int annotationStringMentions) {
        return new DeadCodeInfo(sym.name(), sym.qualifiedName(), sym.kind().name(), sym.filePath(), sym.startLine(),
                reason, CONFIDENCE_LOW, sym.kind() == Symbol.SymbolKind.FIELD, mentions,
                CATEGORY_UNCERTAIN, exactUsages, ambiguousUsages, testUsages,
                List.copyOf(limit(samples, 5)), selfUsages, unresolvedSameName,
                List.copyOf(limit(resolutionBases, 6)), annotationStringMentions);
    }

    private static void addTextSamples(List<String> samples, List<String> textSamples) {
        for (String s : textSamples) addSample(samples, s);
    }

    private static void addSample(List<String> samples, String s) {
        if (s != null && !samples.contains(s) && samples.size() < 12) samples.add(s);
    }

    private static <T> List<T> limit(List<T> list, int max) {
        return list.size() <= max ? list : list.subList(0, max);
    }

    private static String normalize(String path) {
        return path == null ? "" : path.replace('\\', '/');
    }

    /** 提取 callee 的简单方法名：支持 shortName、this.foo、var.foo、FQN.foo、Scope::foo。 */
    static String simpleCalleeName(String callee) {
        if (callee == null) return null;
        String s = callee.trim();
        if (s.isEmpty()) return null;
        int idx = s.lastIndexOf("::");
        if (idx >= 0) return s.substring(idx + 2);
        idx = s.lastIndexOf('.');
        return idx >= 0 ? s.substring(idx + 1) : s;
    }

    // ==================== 调用证据 ====================

    private static final class CallEvidence {
        static final CallEvidence EMPTY = new CallEvidence(0, 0, 0, 0);
        final int productionExact;
        final int ambiguous;
        final int testExact;
        final int selfCalls;

        CallEvidence(int productionExact, int ambiguous, int testExact, int selfCalls) {
            this.productionExact = productionExact;
            this.ambiguous = ambiguous;
            this.testExact = testExact;
            this.selfCalls = selfCalls;
        }
    }

    private static CallEvidence collectCallEvidence(Symbol sym, List<Call> calleeCalls,
                                                    Map<String, List<Symbol>> methodsBySimpleName,
                                                    List<String> samples) {
        if (calleeCalls.isEmpty()) return CallEvidence.EMPTY;
        int productionExact = 0;
        int ambiguous = 0;
        int testExact = 0;
        int selfCalls = 0;
        boolean uniqueBySimpleName = methodsBySimpleName.getOrDefault(sym.name(), List.of()).size() == 1;
        for (Call call : calleeCalls) {
            String callerFile = normalize(call.callerFile());
            boolean testCaller = isTestSource(callerFile);
            boolean self = !testCaller && sym.qualifiedName() != null && sym.qualifiedName().equals(call.callerMethod());
            Match match = matchCall(sym, call, uniqueBySimpleName);
            if (match == Match.NOT_OURS) continue;
            if (match == Match.AMBIGUOUS) {
                if (testCaller) {
                    testExact++; // 测试里的同名调用也只是测试证据；归入 test 证据避免污染生产 uncertain 计数
                } else {
                    ambiguous++;
                    addSample(samples, callerFile + ":" + call.callerLine());
                }
            } else { // EXACT
                if (self) {
                    selfCalls++;
                } else if (testCaller) {
                    testExact++;
                    addSample(samples, callerFile + ":" + call.callerLine());
                } else {
                    productionExact++;
                }
            }
        }
        return new CallEvidence(productionExact, ambiguous, testExact, selfCalls);
    }

    private enum Match { EXACT, AMBIGUOUS, NOT_OURS }

    /**
     * 判定一条 call 边是否指向 sym：
     * EXACT：callee_file 指向符号所在文件且 callee_method 等于其限定名；或 callee_method 直接等于限定名；
     *        无 receiver 的 this/同简单名调用且 caller 属于同一 owner 类；或全项目同名方法唯一（唯一名称回退）。
     * AMBIGUOUS：receiver 未解析、同名候选多个。
     * NOT_OURS：已解析到其他文件或明确属于其他限定名。
     */
    private static Match matchCall(Symbol sym, Call call, boolean uniqueBySimpleName) {
        String callee = call.calleeMethod();
        if (callee == null) return Match.NOT_OURS;
        String calleeFile = normalize(call.calleeFile());
        String symFile = normalize(sym.filePath());
        String qn = sym.qualifiedName();
        if (qn == null) return Match.AMBIGUOUS;
        if (!calleeFile.isEmpty()) {
            if (!calleeFile.equals(symFile)) return Match.NOT_OURS;
            if (callee.equals(qn)) return Match.EXACT;
            return Match.NOT_OURS;
        }
        if (callee.equals(qn)) return Match.EXACT;
        // 仅含简单名 / this.name：如果 caller 属于同一 owner 类，视为同类调用
        boolean bareOrThis = callee.equals(sym.name()) || callee.equals("this." + sym.name());
        if (bareOrThis && call.callerMethod() != null) {
            String ownerQn = qn.contains(".") ? qn.substring(0, qn.lastIndexOf('.')) : qn;
            int lastDot = call.callerMethod().lastIndexOf('.');
            String callerOwner = lastDot > 0 ? call.callerMethod().substring(0, lastDot) : call.callerMethod();
            if (ownerQn.equals(callerOwner)) return Match.EXACT;
        }
        if (uniqueBySimpleName) return Match.EXACT; // exact_by_unique_name
        return Match.AMBIGUOUS;
    }

    // ==================== 结构 override ====================

    private static Set<Long> computeStructuralOverrides(List<Symbol> allSymbols,
                                                        Map<String, List<Symbol>> classesBySimpleName,
                                                        Map<Long, List<Symbol>> methodsByOwner) {
        Set<Long> result = new HashSet<>();
        for (Symbol cls : allSymbols) {
            if (cls.kind() != Symbol.SymbolKind.CLASS) continue;
            List<Symbol> ownMethods = methodsByOwner.get(cls.id());
            if (ownMethods == null || ownMethods.isEmpty()) continue;
            Set<String> superKeys = new HashSet<>();
            Set<Long> visited = new HashSet<>();
            collectSuperMethodKeys(cls, classesBySimpleName, methodsByOwner, superKeys, visited);
            if (superKeys.isEmpty()) continue;
            for (Symbol m : ownMethods) {
                int arity = arityOf(m.signature());
                if (arity >= 0 && superKeys.contains(m.name() + "#" + arity)) result.add(m.id());
            }
        }
        return result;
    }

    private static void collectSuperMethodKeys(Symbol cls, Map<String, List<Symbol>> classesBySimpleName,
                                               Map<Long, List<Symbol>> methodsByOwner,
                                               Set<String> keys, Set<Long> visited) {
        List<String> supers = new ArrayList<>();
        if (cls.superClass() != null && !cls.superClass().isBlank()) supers.add(cls.superClass());
        if (cls.interfaces() != null) {
            for (String i : cls.interfaces()) if (i != null && !i.isBlank()) supers.add(i);
        }
        for (String raw : supers) {
            String simple = raw;
            int generic = simple.indexOf('<');
            if (generic >= 0) simple = simple.substring(0, generic);
            int dot = simple.lastIndexOf('.');
            simple = simple.substring(dot + 1).trim();
            List<Symbol> candidates = classesBySimpleName.get(simple);
            if (candidates == null) continue;
            for (Symbol sup : candidates) {
                if (!visited.add(sup.id())) continue;
                List<Symbol> supMethods = methodsByOwner.get(sup.id());
                if (supMethods != null) {
                    for (Symbol m : supMethods) {
                        int arity = arityOf(m.signature());
                        if (arity >= 0) keys.add(m.name() + "#" + arity);
                    }
                }
                collectSuperMethodKeys(sup, classesBySimpleName, methodsByOwner, keys, visited);
            }
        }
    }

    /** 从方法签名（形如 "int foo(Type a, Type b)"）提取参数个数；无法解析返回 -1。 */
    static int arityOf(String signature) {
        if (signature == null) return -1;
        int open = signature.indexOf('(');
        int close = signature.lastIndexOf(')');
        if (open < 0 || close < open) return -1;
        String params = signature.substring(open + 1, close).trim();
        if (params.isEmpty()) return 0;
        int count = 1;
        int angle = 0;
        int paren = 0;
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            if (c == '<') angle++;
            else if (c == '>') angle = Math.max(0, angle - 1);
            else if (c == '(') paren++;
            else if (c == ')') paren = Math.max(0, paren - 1);
            else if (c == ',' && angle == 0 && paren == 0) count++;
        }
        return count;
    }

    // ==================== 排除规则 ====================

    private String classifyExcluded(Symbol sym, Symbol owner, Set<String> anns, Set<String> ownerAnns,
                                    String ownerSource, boolean includeFields, Set<String> ownerFieldNames,
                                    boolean structuralOverride) {
        String ownerSimple = owner == null ? null : owner.name();
        boolean ownerIsRecord = ownerSimple != null && declaresType(ownerSource, "record", ownerSimple);
        boolean ownerIsInterface = ownerSimple != null && declaresType(ownerSource, "interface", ownerSimple);
        boolean ownerIsEnum = ownerSimple != null && declaresType(ownerSource, "enum", ownerSimple);
        boolean lombokOwner = FrameworkRules.matches(ownerAnns, FrameworkRules.Target.TYPE, FrameworkRules.Category.LOMBOK);
        boolean configBoundOwner = FrameworkRules.matches(ownerAnns, FrameworkRules.Target.TYPE, FrameworkRules.Category.CONFIG_BOUND);
        boolean persistenceOwner = FrameworkRules.matches(ownerAnns, FrameworkRules.Target.TYPE, FrameworkRules.Category.PERSISTENCE);
        String ownerQualified = owner == null ? null : (owner.qualifiedName() != null ? owner.qualifiedName() : owner.name());
        boolean logbackOwner = owner != null && ownerQualified != null && logbackClasses.contains(ownerQualified);
        boolean jacksonOwner = ownerAnnotationsContainAny(ownerAnns, JACKSON_ANNOTATIONS);

        if (sym.kind() == Symbol.SymbolKind.CLASS) {
            if (ownerSource != null && (declaresType(ownerSource, "interface", sym.name())
                    || ownerSource.matches("(?s).*@interface\\s+" + java.util.regex.Pattern.quote(sym.name()) + "\\b.*"))) {
                return "interface_type";
            }
            if (ownerSource != null && declaresType(ownerSource, "record", sym.name())) return "record_dto";
            if (ownerSource != null && declaresType(ownerSource, "enum", sym.name())) return "enum_type";
            if (FrameworkRules.matches(anns, FrameworkRules.Target.TYPE, FrameworkRules.Category.LOMBOK)) return "lombok_dto";
            if (FrameworkRules.matches(anns, FrameworkRules.Target.TYPE, FrameworkRules.Category.FRAMEWORK)) return "framework_entrypoint";
            return null;
        }

        if (sym.kind() == Symbol.SymbolKind.FIELD) {
            if (!includeFields) return "field_excluded_by_default";
            if (ownerIsRecord) return "record_component";
            if (lombokOwner) return "lombok_dto_field";
            if (FrameworkRules.matches(anns, FrameworkRules.Target.FIELD, FrameworkRules.Category.INJECTION)) return "injected_field";
            if (ownerIsInterface) return "interface_constant";
            if (ownerIsEnum) return "enum_field";
            if (configBoundOwner) return "configuration_property_field";
            if (persistenceOwner) return "persistence_field";
            return null;
        }

        // METHOD
        if ("main".equals(sym.name())) return "main_method";
        if (anns.contains("Override")) return "override_method";
        if (structuralOverride) return "override_supertype";
        if (FrameworkRules.matches(anns, FrameworkRules.Target.METHOD, FrameworkRules.Category.FRAMEWORK)) return "framework_entrypoint";
        // 2.7.0：Logback XML 反射 setter 与 Jackson 访问器属于框架/反射使用，而不是候选或普通排除
        if (logbackOwner && sym.name() != null && sym.name().startsWith("set") && sym.name().length() > 3) {
            return "logback_reflection_setter";
        }
        if (jacksonOwner && looksLikeBeanAccessor(sym)) return "jackson_accessor";
        if (ownerIsRecord) {
            if (ownerFieldNames.contains(sym.name())) return "record_accessor";
            return "record_method";
        }
        if (ownerIsInterface) return "interface_method";
        if (ownerIsEnum) return "enum_method";
        if (lombokOwner) {
            if (looksLikeBeanAccessor(sym)) return "lombok_generated_accessor";
            return "lombok_class_method";
        }
        if (configBoundOwner) {
            if (looksLikeBeanAccessor(sym)) return "configuration_binding_accessor";
            return "configuration_bound_class_method";
        }
        if (persistenceOwner && looksLikeBeanAccessor(sym)) return "persistence_accessor";
        return null;
    }

    /** getX()/isX() 0 参或 setX(v) 1 参的 JavaBean 访问器形态。参数个数无法解析时按名称判断并放行。 */
    private static boolean looksLikeBeanAccessor(Symbol sym) {
        String name = sym.name();
        if (name == null) return false;
        int arity = arityOf(sym.signature());
        boolean getterName = (name.startsWith("get") || name.startsWith("is")) && name.length() > 3;
        boolean setterName = name.startsWith("set") && name.length() > 3;
        if (getterName && arity == 0) return true;
        if (setterName && arity == 1) return true;
        return arity < 0 && (getterName || setterName);
    }

    private static boolean ownerAnnotationsContainAny(Set<String> ownerAnns, Set<String> names) {
        for (String n : ownerAnns) if (names.contains(n)) return true;
        return false;
    }

    private static boolean declaresType(String source, String keyword, String name) {
        if (source == null || name == null) return false;
        return java.util.regex.Pattern.compile("\\b" + keyword + "\\s+" + java.util.regex.Pattern.quote(name) + "\\b").matcher(source).find();
    }

    /** 判断测试源码：路径段包含 test/tests（如 src/test/java）或以 Test/Tests/IT 结尾的类名。 */
    static boolean isTestSource(String filePath) {
        String p = normalize(filePath);
        if (p.isEmpty()) return false;
        for (String seg : p.split("/")) {
            String lower = seg.toLowerCase(Locale.ROOT);
            if (lower.equals("test") || lower.equals("tests") || lower.equals("testfixtures")) return true;
        }
        String name = p.substring(p.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return name.endsWith("test.java") || name.endsWith("tests.java") || name.endsWith("it.java");
    }

    private static Symbol findOwner(Symbol sym, Map<String, List<Symbol>> classesBySimpleName) {
        if (sym.parentClass() == null) return null;
        List<Symbol> classes = classesBySimpleName.get(sym.parentClass());
        if (classes == null || classes.isEmpty()) return null;
        if (classes.size() == 1) return classes.get(0);
        String qn = sym.qualifiedName();
        if (qn != null) {
            for (Symbol c : classes) {
                if (c.qualifiedName() != null && qn.startsWith(c.qualifiedName() + ".")) return c;
            }
        }
        return classes.get(0);
    }

    private static void count(Map<String, Integer> map, String key) {
        map.merge(key, 1, Integer::sum);
    }

    /** API 面：public/protected 成员或 public/protected 类型。这类符号可能被索引外调用方使用，最高只给 medium。 */
    private static boolean isApiSurface(Symbol sym) {
        int mod = sym.modifiers();
        return (mod & 0x0001) != 0 || (mod & 0x0004) != 0;
    }

    private static String buildCoverage(TextScan textScan, boolean includeFields, boolean usagesAvailable,
                                        int usagesIndexed, int unresolvedUsages, int externalUsages,
                                        String usageStatus, String astUsageVersion, int astUsagePendingFiles) {
        StringBuilder sb = new StringBuilder();
        sb.append("死代码是“证据驱动”的疑似未使用候选清单，不是证明：");
        if (!"complete".equals(usageStatus)) {
            sb.append("⚠ AST 用法证据不完整（usage_status=").append(usageStatus)
                    .append("，ast_usage_version=").append(astUsageVersion == null ? "缺失" : astUsageVersion)
                    .append("，期望 ").append(Indexer.AST_USAGE_VERSION);
            if (astUsagePendingFiles > 0) sb.append("，待重试 Java 文件 ").append(astUsagePendingFiles).append(" 个");
            sb.append("）：没有 AST 用法证据不等于没有使用，原本会列为 dead_code 的符号已全部降级为 uncertain")
                    .append("（reason=usage_index_incomplete, confidence=low），本结果不给出确定性未使用结论。")
                    .append("请先查看 index_status 并调用 reindex 完成 AST 用法回填/修复解析错误后重试；");
        }
        if (usagesAvailable) {
            sb.append("方法/字段/类型证据来自 symbol_usages（共 ").append(usagesIndexed)
                    .append(" 条 AST 用法，查询时按 receiver 类型与原参数个数解析为 exact/ambiguous）；unresolved=")
                    .append(unresolvedUsages).append("（同名候选无法匹配，不计入任何符号），external=").append(externalUsages)
                    .append("（项目内无同名候选或明确指向外部类型）；仍保留 stored references 作为交叉证据；");
        } else {
            sb.append("当前索引没有 symbol_usages（旧索引格式），方法证据回退到 calls 表的名称级调用与 stored references，建议完整 reindex 升级到索引格式 4；");
        }
        sb.append("注解字符串线索：仅统计注解实参内字符串字面量（SpEL/EL/类名等）中出现的标识符，例如 @Value(\"#{helper.notify()}\")、@PreAuthorize(\"@auth.check()\")；它只是低置信线索（uncertain 原因 annotation_string_mention），不做表达式求值，也不计入文本提及次数；")
                .append("文本提及来自剥离注释、字符串、import/package 与声明之后的 Java 代码标识符，只进入 uncertain 不直接排除候选；")
                .append(includeFields ? "已包含字段（字段受序列化/注入/反射影响大，务必复核）。" : "默认不列字段（include_fields=true 可展开）。");
        if (!textScan.performed) {
            sb.append("未执行文本提及扫描（projectRoot 不可用或没有可读的索引内 Java 文件），候选置信度最高为 medium。");
        } else if (!textScan.complete()) {
            sb.append("文本提及扫描不完整：已扫描 ").append(textScan.filesScanned).append(" 个 .java 文件，")
                    .append(textScan.filesUnreadable).append(" 个不可读；所有候选降级为 medium。");
        } else {
            sb.append("已对索引内 ").append(textScan.filesScanned).append(" 个 .java 文件做词法文本提及统计。");
        }
        if (usagesAvailable && unresolvedUsages > 0) {
            sb.append(" 存在 ").append(unresolvedUsages).append(" 条 unresolved 用法（同名候选无法按 receiver/参数个数匹配），")
                    .append("候选置信度最高为 medium。");
        }
        sb.append(" 局限：不做数据流/反射求值/动态代理/跨未索引模块/Lombok 生成方法分析；注解字符串只按字面量里的标识符做名称级匹配；Type-2/Type-3 动态类型与外部库父类继承链无法解析，")
                .append("同名候选按参数个数无法收窄时进入 uncertain；public/protected 候选最高 medium；空结果不等于已证明没有死代码，删除前请结合 grep、调用图与运行态验证。");
        return sb.toString();
    }

    // ==================== 文本统计（词法级） ====================

    private static final class TextScan {
        final Map<String, String> sources = new HashMap<>();
        final Map<String, Integer> counts = new HashMap<>();
        final Map<String, List<String>> samples = new HashMap<>();
        /** P2：注解实参里的字符串字面量（SpEL/EL/类名等动态引用线索）中出现的标识符 → 次数/来源。 */
        final Map<String, Integer> annotationStringCounts = new HashMap<>();
        final Map<String, List<String>> annotationStringSamples = new HashMap<>();
        final boolean performed;
        int filesScanned;
        int filesUnreadable;

        private TextScan(boolean performed) {
            this.performed = performed;
        }

        boolean complete() {
            return performed && filesScanned > 0 && filesUnreadable == 0;
        }

        static TextScan run(StorageService storage, List<Symbol> allSymbols, Path projectRoot) {
            if (projectRoot == null) return new TextScan(false);
            Set<String> javaFiles = new LinkedHashSet<>();
            Set<String> declarations = new HashSet<>();
            for (Symbol s : allSymbols) {
                String p = normalize(s.filePath());
                if (p.endsWith(".java")) {
                    javaFiles.add(p);
                    if (s.name() != null) declarations.add(p + ":" + s.startLine() + ":" + s.name());
                }
            }
            if (javaFiles.isEmpty()) return new TextScan(false);
            TextScan scan = new TextScan(true);
            Path root = projectRoot.toAbsolutePath().normalize();
            for (String rel : javaFiles) {
                try {
                    Path file = root.resolve(rel).normalize();
                    if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                        scan.filesUnreadable++;
                        continue;
                    }
                    String content = Files.readString(file, StandardCharsets.UTF_8);
                    scan.sources.put(rel, content);
                    scan.filesScanned++;
                    lexIdentifiers(content, rel, declarations, scan.counts, scan.samples);
                    lexAnnotationStringIdentifiers(content, rel, scan.annotationStringCounts, scan.annotationStringSamples);
                } catch (IOException | RuntimeException e) {
                    scan.filesUnreadable++;
                    log.debug("读取 Java 源码失败（文本提及降级）: {} - {}", rel, e.getMessage());
                }
            }
            return scan;
        }
    }

    private enum LexState { CODE, LINE_COMMENT, BLOCK_COMMENT, STRING, CHAR, TEXT_BLOCK }

    /** SpEL/EL 关键字与字面量，不作为“被引用的符号名”计数。 */
    private static final Set<String> EXPRESSION_KEYWORDS = Set.of(
            "T", "new", "true", "false", "null", "and", "or", "not", "eq", "ne", "lt", "gt", "le", "ge",
            "matches", "div", "mod", "instanceof", "this", "empty", "of", "in", "is", "if", "else");

    /**
     * P2 注解字符串线索：扫描源码中的注解（{@code @Name(...)}），取出实参中字符串字面量内的标识符。
     *
     * <p>目的：{@code @Value("#{helper.notify()}")}、{@code @PreAuthorize("@auth.check(#id)")}、
     * {@code @Cacheable(key="@cache.key()")}、{@code @Value("#{T(com.example.Helper).util()}")} 这类
     * 运行期通过 SpEL/EL/反射字符串触达的方法或类型，普通词法扫描会把字符串整体剥离，从而被误判为
     * 零证据。这里只把它们记为 <b>低置信线索</b>（进入 uncertain，原因 annotation_string_mention），
     * 不当作已确证使用；字符串内出现的任意标识符都只按名字计数，不做表达式语义解析。</p>
     */
    static void lexAnnotationStringIdentifiers(String content, String rel,
                                               Map<String, Integer> counts, Map<String, List<String>> samples) {
        int n = content.length();
        int i = 0;
        int line = 1;
        while (i < n) {
            char c = content.charAt(i);
            if (c == '\n') {
                line++;
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && content.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && content.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && content.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(content.charAt(i) == '*' && content.charAt(i + 1) == '/')) {
                    if (content.charAt(i) == '\n') line++;
                    i++;
                }
                i = Math.min(n, i + 2);
                continue;
            }
            if (c == '"') {
                if (i + 2 < n && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
                    i += 3;
                    while (i + 2 < n && !(content.charAt(i) == '"' && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"')) {
                        if (content.charAt(i) == '\\' && i + 1 < n) {
                            if (content.charAt(i + 1) == '\n') line++;
                            i += 2;
                        } else {
                            if (content.charAt(i) == '\n') line++;
                            i++;
                        }
                    }
                    i = Math.min(n, i + 3);
                } else {
                    i++;
                    while (i < n && content.charAt(i) != '"' && content.charAt(i) != '\n') {
                        if (content.charAt(i) == '\\' && i + 1 < n) i += 2;
                        else i++;
                    }
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < n && content.charAt(i) != '\'' && content.charAt(i) != '\n') {
                    if (content.charAt(i) == '\\' && i + 1 < n) i += 2;
                    else i++;
                }
                i++;
                continue;
            }
            if (c == '@') {
                int j = i + 1;
                while (j < n && (Character.isJavaIdentifierPart(content.charAt(j)) || content.charAt(j) == '.')) j++;
                int k = j;
                while (k < n && Character.isWhitespace(content.charAt(k))) k++;
                if (k < n && content.charAt(k) == '(') {
                    int close = matchingParen(content, k);
                    if (close > k) {
                        collectAnnotationStrings(content, k + 1, close, rel + ":" + line, counts, samples);
                        // 跳过整个注解实参（其中换行计入行号）
                        for (int x = k; x <= close; x++) if (content.charAt(x) == '\n') line++;
                        i = close + 1;
                        continue;
                    }
                }
                i = j;
                continue;
            }
            i++;
        }
    }

    /** 找到与 open 处 '(' 匹配的 ')'（跳过字符串/字符/注释；找不到返回 -1）。 */
    private static int matchingParen(String content, int open) {
        int n = content.length();
        int depth = 0;
        int i = open;
        while (i < n) {
            char c = content.charAt(i);
            if (c == '/' && i + 1 < n && content.charAt(i + 1) == '/') {
                i += 2;
                while (i < n && content.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && content.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(content.charAt(i) == '*' && content.charAt(i + 1) == '/')) i++;
                i = Math.min(n, i + 2);
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                if (quote == '"' && i + 2 < n && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
                    i += 3;
                    while (i + 2 < n && !(content.charAt(i) == '"' && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"')) {
                        i += content.charAt(i) == '\\' ? 2 : 1;
                    }
                    i = Math.min(n, i + 3);
                } else {
                    i++;
                    while (i < n && content.charAt(i) != quote) {
                        i += content.charAt(i) == '\\' ? 2 : 1;
                    }
                    i++;
                }
                continue;
            }
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
            i++;
        }
        return -1;
    }

    /** 从注解实参区间 [from, to) 的字符串字面量中提取标识符并计数。 */
    private static void collectAnnotationStrings(String content, int from, int to, String sample,
                                                  Map<String, Integer> counts, Map<String, List<String>> samples) {
        int i = from;
        while (i < to) {
            char c = content.charAt(i);
            if (c == '/' && i + 1 < to && content.charAt(i + 1) == '/') {
                i += 2;
                while (i < to && content.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < to && content.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < to && !(content.charAt(i) == '*' && content.charAt(i + 1) == '/')) i++;
                i = Math.min(to, i + 2);
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < to && content.charAt(i) != '\'') i += content.charAt(i) == '\\' ? 2 : 1;
                i++;
                continue;
            }
            if (c == '"') {
                int j = i + 1;
                StringBuilder literal = new StringBuilder();
                while (j < to && content.charAt(j) != '"') {
                    if (content.charAt(j) == '\\' && j + 1 < to) {
                        literal.append(content.charAt(j + 1));
                        j += 2;
                    } else {
                        literal.append(content.charAt(j));
                        j++;
                    }
                }
                countExpressionIdentifiers(literal.toString(), sample, counts, samples);
                i = j + 1;
                continue;
            }
            i++;
        }
    }

    /** 对一段表达式/字符串文本（SpEL、EL、消息键、类全限定名等）里的标识符计数。 */
    private static void countExpressionIdentifiers(String text, String sample,
                                                   Map<String, Integer> counts, Map<String, List<String>> samples) {
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (Character.isJavaIdentifierStart(c)) {
                int start = i;
                while (i < n && Character.isJavaIdentifierPart(text.charAt(i))) i++;
                String token = text.substring(start, i);
                if (token.length() >= 2 && !EXPRESSION_KEYWORDS.contains(token)) {
                    counts.merge(token, 1, Integer::sum);
                    List<String> list = samples.computeIfAbsent(token, k -> new ArrayList<>());
                    if (list.size() < 10 && !list.contains(sample)) list.add(sample);
                }
            } else {
                i++;
            }
        }
    }

    /**
     * 轻量 Java 词法：提取代码标识符，跳过行/块注释、字符串、字符、文本块、import/package 语句以及符号声明位置。
     * 不是完整 Java 词法器，但足以避免把注释/字符串/声明当成使用证据。
     */
    static void lexIdentifiers(String content, String rel, Set<String> declarations,
                               Map<String, Integer> counts, Map<String, List<String>> samples) {
        int n = content.length();
        int i = 0;
        int line = 1;
        LexState state = LexState.CODE;
        boolean skipStatement = false;
        boolean atLineStart = true;
        while (i < n) {
            char c = content.charAt(i);
            switch (state) {
                case CODE -> {
                    if (c == '\n') {
                        line++;
                        atLineStart = true;
                        i++;
                        continue;
                    }
                    if (c == '\r' || c == ' ' || c == '\t' || c == '\f') {
                        i++;
                        continue;
                    }
                    if (c == '/' && i + 1 < n && content.charAt(i + 1) == '/') {
                        state = LexState.LINE_COMMENT;
                        i += 2;
                        atLineStart = false;
                        continue;
                    }
                    if (c == '/' && i + 1 < n && content.charAt(i + 1) == '*') {
                        state = LexState.BLOCK_COMMENT;
                        i += 2;
                        atLineStart = false;
                        continue;
                    }
                    if (c == '"' && i + 2 < n && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
                        state = LexState.TEXT_BLOCK;
                        i += 3;
                        atLineStart = false;
                        continue;
                    }
                    if (c == '"') {
                        state = LexState.STRING;
                        i++;
                        atLineStart = false;
                        continue;
                    }
                    if (c == '\'') {
                        state = LexState.CHAR;
                        i++;
                        atLineStart = false;
                        continue;
                    }
                    if (c == ';') {
                        skipStatement = false;
                        atLineStart = false;
                        i++;
                        continue;
                    }
                    if (Character.isJavaIdentifierStart(c)) {
                        int start = i;
                        while (i < n && Character.isJavaIdentifierPart(content.charAt(i))) i++;
                        String token = content.substring(start, i);
                        boolean lineStart = atLineStart;
                        atLineStart = false;
                        if (!skipStatement && lineStart && (token.equals("import") || token.equals("package"))) {
                            skipStatement = true;
                            continue;
                        }
                        if (skipStatement) continue;
                        if (declarations.contains(rel + ":" + line + ":" + token)) continue;
                        counts.merge(token, 1, Integer::sum);
                        List<String> list = samples.computeIfAbsent(token, k -> new ArrayList<>());
                        if (list.size() < 10) list.add(rel + ":" + line);
                        continue;
                    }
                    atLineStart = false;
                    i++;
                }
                case LINE_COMMENT -> {
                    if (c == '\n') {
                        state = LexState.CODE;
                        line++;
                        atLineStart = true;
                    }
                    i++;
                }
                case BLOCK_COMMENT -> {
                    if (c == '\n') line++;
                    if (c == '*' && i + 1 < n && content.charAt(i + 1) == '/') {
                        state = LexState.CODE;
                        i += 2;
                        atLineStart = false;
                    } else {
                        i++;
                    }
                }
                case TEXT_BLOCK -> {
                    if (c == '\\') {
                        if (i + 1 < n && content.charAt(i + 1) == '\n') line++;
                        i += 2;
                    } else if (c == '"' && i + 2 < n && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
                        state = LexState.CODE;
                        i += 3;
                        atLineStart = false;
                    } else {
                        if (c == '\n') line++;
                        i++;
                    }
                }
                case STRING, CHAR -> {
                    char quote = state == LexState.STRING ? '"' : '\'';
                    if (c == '\\') {
                        if (i + 1 < n && content.charAt(i + 1) == '\n') line++;
                        i += 2;
                    } else if (c == quote) {
                        state = LexState.CODE;
                        i++;
                        atLineStart = false;
                    } else {
                        if (c == '\n') line++;
                        i++;
                    }
                }
            }
        }
    }

    // ==================== 结果记录 ====================

    /**
     * @param reason         短原因码（no_usage_evidence / public_api_no_internal_usage / ambiguous_usage /
     *                       used_only_by_tests / annotation_string_mention / text_mention_only / self_reference_only）
     * @param confidence     high / medium（候选），low（uncertain）
     * @param textOccurrences 代码文本提及次数（已剥离注释/字符串/import/声明）
     * @param category       candidate / uncertain
     * @param exactUsages    生产代码中确定指向该方法的调用边数量
     * @param ambiguousUsages 名称级歧义调用边数量
     * @param testUsages      测试源码中的引用/调用次数
     * @param sampleLocations 证据采样位置（最多 5 个）
     * @param annotationStringMentions 注解字符串字面量（SpEL/EL/类名等）中出现同名标识符的次数（低置信线索）
     */
    public record DeadCodeInfo(
            String name,
            String qualifiedName,
            String kind,
            String filePath,
            int startLine,
            String reason,
            String confidence,
            boolean isField,
            int textOccurrences,
            String category,
            int exactUsages,
            int ambiguousUsages,
            int testUsages,
            List<String> sampleLocations,
            int selfUsages,
            int unresolvedSameNameUsages,
            List<String> resolutionBases,
            int annotationStringMentions
    ) {}

    public record TextScanInfo(boolean performed, int filesScanned, int filesUnreadable, boolean complete) {}

    public record Report(
            List<DeadCodeInfo> candidates,
            Map<String, Integer> excludedBy,
            int scannedSymbols,
            int javaUnreferencedSymbols,
            int candidateCount,
            TextScanInfo textScan,
            String coverage,
            List<DeadCodeInfo> uncertain,
            Map<String, Integer> uncertainByReason,
            int uncertainCount,
            int usagesIndexed,
            int unresolvedUsages,
            int externalUsages,
            String usageStatus,
            String astUsageVersion,
            int astUsagePendingFiles,
            boolean usageEvidenceComplete,
            List<DeadCodeInfo> frameworkUsage,
            int frameworkUsageCount
    ) {}
}
