package com.sodlinken.jindexer.search;

import com.sodlinken.jindexer.model.Chunk;
import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.config.Config;
import com.sodlinken.jindexer.storage.StorageService;
import com.sodlinken.jindexer.util.ProjectScope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 面向 MCP search_code 的代码检索：既扫描索引中的符号与代码块，也直接扫描工作区文本文件，
 * 支持正则/通配符/子串、路径 include/exclude、分页以及生产/测试分类标注。
 *
 * <p>三种语料（{@code source} 参数）：</p>
 * <ul>
 *   <li>{@code all}（默认）：已索引的 symbols/chunks + 工作区文本文件的逐行命中（matches）；</li>
 *   <li>{@code index}：只扫描数据库中的 symbols/chunks（2.2.0 及以前的语义，最快，结果反映索引）；</li>
 *   <li>{@code files}：只扫描工作区文本文件（不依赖索引是否建立/是否最新）。</li>
 * </ul>
 *
 * <p>工作区文本扫描的边界（结果中通过 {@code workspace_scan} 如实报告）：</p>
 * <ul>
 *   <li>直接遍历 {@code projectRoot}（不跟随符号链接）；默认排除 target、build、out、.git、node_modules、
 *       .jindexer、.idea、.gradle 目录，并服从项目内的 .gitignore（含嵌套 .gitignore、
 *       .git/info/exclude、! 反选与目录规则）以及 config.yaml 的 exclude_patterns（在遍历时整棵剪枝，
 *       优先级高于 include）。respect_gitignore: false 可关闭 .gitignore 过滤；index include_patterns
 *       不限制文本检索（仍可搜索未索引的 .xml/.md/.sql 等文本类型）。</li>
 *   <li>单文件超过 {@link #MAX_SCAN_FILE_BYTES}（2 MiB）跳过并计入 files_skipped_large；
 *       前 8 KiB 含 NUL 字节视为二进制跳过并计入 files_skipped_binary；读取失败计入 files_skipped_unreadable。</li>
 *   <li>最多扫描 {@link #MAX_SCAN_FILES} 个文件、累计读取 {@link #MAX_SCAN_TOTAL_BYTES} 字节；
 *       触达上限时停止并通过 {@code truncated=true}、{@code stop_reason}（max_files / max_total_bytes）明示。</li>
 *   <li>把整个文件按 UTF-8（非法字节以 U+FFFD 替换）解码后，用同一 Pattern 在全文上 find；
 *       每个匹配映射到起始行。同一行内只记录第一个匹配（按行去重，行号 1-based）。</li>
 *   <li>匹配可跨行（例如 regex 使用 (?s) 或含 \n），但只记录起始行；keyword 模式的 * 也是 DOTALL 的。</li>
 *   <li>matches 的 total/分页精确，但仅在未 truncated 时覆盖全部可扫描文件。</li>
 * </ul>
 *
 * <p>与 {@link StructuredSearch}（SQLite FTS5）的分工：本引擎用于需要精确总数、分页、
 * 路径过滤或正则的交互式检索，结果更可预期但大仓库下全量扫描较慢；FTS 检索仍用于
 * CLI。所有匹配都在内存中进行，不修改数据库。</p>
 *
 * <p>匹配语义：</p>
 * <ul>
 *   <li>regex=true：Java 正则，区分大小写（可用 (?i) 忽略大小写），在字段中"部分匹配"（find）。</li>
 *   <li>regex=false：不区分大小写的子串；支持 *（任意字符序列）与 ?（单个字符）通配，其他字符按字面量处理。</li>
 *   <li>代码块匹配 content、name、className、packageName、signature；符号匹配 name、qualifiedName、signature；
 *       文件行匹配整行文本（同一 Pattern）。</li>
 * </ul>
 *
 * <p>路径过滤（include/exclude，逗号/中文逗号/分号分隔，多个模式为"或"）：</p>
 * <ul>
 *   <li>不含 * ? 的模式：按相对路径子串匹配（不区分大小写）。</li>
 *   <li>含通配符但不含 / 的模式：只匹配文件名（basename），例如 {@code OrderService*.java}、{@code *.kt}。</li>
 *   <li>含 / 的模式：从项目根匹配完整相对路径；* 匹配单层内的任意字符（不跨 /），? 匹配单层内单个字符，
 *       ** 匹配任意层（{@code **}{@code /} 可匹配零层），例如 {@code src/main/**}、{@code **}{@code /OrderService.java}。</li>
 *   <li>默认排除目录（target、build、.git、node_modules、.jindexer、.idea）下的内容；默认排除优先于 include。</li>
 * </ul>
 */
public final class CodeSearchEngine {

    public static final int DEFAULT_LIMIT = 20;
    /** 单页每个列表（symbols/chunks/matches）最多返回的条数，超过时截断到此值。 */
    public static final int MAX_LIMIT = 200;

    public static final String SOURCE_ALL = "all";
    public static final String SOURCE_INDEX = "index";
    public static final String SOURCE_FILES = "files";

    /** matches[].text 的最大字符数（超出截断并追加省略号）。 */
    public static final int MAX_TEXT_LENGTH = 300;
    /** 单个工作区文件参与文本扫描的最大字节数（2 MiB）；更大的文件跳过并计入 files_skipped_large。 */
    public static final long MAX_SCAN_FILE_BYTES = 2L * 1024 * 1024;
    /** 单次请求最多扫描的工作区文件数；达到后停止并标记 truncated=true / stop_reason=max_files。 */
    public static final int MAX_SCAN_FILES = 50_000;
    /** 单次请求最多累计读取的工作区字节数（512 MiB）；达到后停止并标记 truncated=true / stop_reason=max_total_bytes。 */
    public static final long MAX_SCAN_TOTAL_BYTES = 512L * 1024 * 1024;

    public static final String STOP_NONE = "none";
    public static final String STOP_MAX_FILES = "max_files";
    public static final String STOP_MAX_TOTAL_BYTES = "max_total_bytes";
    public static final String STOP_WALK_ERROR = "walk_error";

    /** 默认排除的目录名：遍历时整棵剪枝；路径过滤中同样优先于 include。 */
    private static final List<String> DEFAULT_EXCLUDED_DIRS =
            List.of("target", "build", ".git", "node_modules", ".jindexer", ".idea");
    /** 小写形式的默认排除目录名集合（遍历剪枝用，大小写不敏感）。 */
    private static final Set<String> DEFAULT_EXCLUDED_DIR_SET = Set.copyOf(DEFAULT_EXCLUDED_DIRS);

    private static final int PATH_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final int KEYWORD_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL;

    /** 二进制探测：只检查文件开头这么多字节中是否出现 NUL。 */
    private static final int BINARY_PROBE_BYTES = 8 * 1024;

    /** 测试目录名（任意层出现即视为测试）：test/tests/__tests__/testFixtures/test-cases/androidTest 等。 */
    private static final Pattern TEST_DIR_PATTERN = Pattern.compile(
            "(^|/)(test|tests|__tests__|testfixtures|test-fixtures|testcases|test-cases|androidtest|"
                    + "integrationtest|integration-test|e2etest|e2e-test)(/|$)", Pattern.CASE_INSENSITIVE);
    /** Maven 的 src/it 集成测试目录（"it" 作为普通目录名太宽泛，仅在 src/it 下生效）。 */
    private static final Pattern IT_DIR_PATTERN = Pattern.compile("(^|/)src/it(/|$)", Pattern.CASE_INSENSITIVE);
    /** Java/Kotlin/Scala/Groovy 常见测试类后缀（大小写敏感，避免误伤 Contest/Attest/Tester 等）。 */
    private static final Pattern TEST_SUFFIX_PATTERN = Pattern.compile(
            "^.+(Test|Tests|IT|ITCase|Spec|TestSpec|TestCase)\\.(java|kt|kts|scala|groovy)$");
    /** 蛇形命名等测试文件：foo_test.java / test_foo.sh / foo_spec.scala / foo_test.go / test_app.py / foo_spec.rb。 */
    private static final Pattern TEST_STYLE_PATTERN = Pattern.compile(
            "(?i)^(test_.+|.+_test|.+_tests|.+_spec|.+_testcase)\\.(java|kt|kts|scala|groovy|sh|bash|zsh|bats|ps1|py|rb|go)$");
    /** JS/TS 生态：foo.test.ts / foo.spec.js 等。 */
    private static final Pattern TEST_JS_PATTERN = Pattern.compile(
            "(?i)^.+\\.(test|spec)\\.(js|jsx|ts|tsx|mjs|cjs)$");
    /** 测试脚本：test-xxx.sh / xxx-test.sh。 */
    private static final Pattern TEST_SCRIPT_PATTERN = Pattern.compile(
            "(?i)^(test[-_].*|.*[-_]test)\\.(sh|bash|zsh|bats|ps1)$");

    private CodeSearchEngine() {
    }

    /**
     * 检索请求。include/exclude 为原始逗号分隔字符串（可为 null/空）。
     * source 取值 {@link #SOURCE_ALL}（默认）/ {@link #SOURCE_INDEX} / {@link #SOURCE_FILES}；
     * 六参数构造器等价于 source=all，保持旧调用方兼容。
     */
    public record Request(String query, boolean regex, String include, String exclude, int offset, int limit, String source) {
        public Request(String query, boolean regex, String include, String exclude, int offset, int limit) {
            this(query, regex, include, exclude, offset, limit, SOURCE_ALL);
        }
    }

    /**
     * 工作区文本文件的逐行命中。
     *
     * @param filePath 相对项目根、以 / 分隔的路径
     * @param line     匹配起始行号（1-based）
     * @param column   匹配在起始行内的起始列（1-based，按 UTF-16 char 计数）
     * @param text     起始行原文（保留前导空白、去掉行尾空白；超过 {@link #MAX_TEXT_LENGTH} 截断并追加 …）
     */
    public record LineMatch(String filePath, int line, int column, String text) {
    }

    /**
     * 工作区文本扫描的覆盖情况。stopReason 未触达上限时为 "none"。
     * filesScanned/bytesScanned 只统计真正解码参与文本匹配的文件（含空文本文件），跳过项另外计数。
     */
    public record ScanStats(int filesScanned, int filesSkippedLarge, int filesSkippedBinary,
                            int filesSkippedUnreadable, long bytesScanned, boolean truncated, String stopReason) {
        public static ScanStats none() {
            return new ScanStats(0, 0, 0, 0, 0L, false, STOP_NONE);
        }
    }

    /**
     * 检索结果页。totalSymbols/totalChunks/totalMatches 为全部命中数（与 offset/limit 无关，精确值）；
     * productionHits/testHits 为全部命中中按路径启发式分类的数量（三组合计）。
     * offset/limit 分别作用于 symbols、chunks、matches 三个列表，因此单页最多返回 3*limit 个条目。
     * scanStats 仅统计工作区文件扫描（source=index 时为零值）。
     */
    public record Page(List<Symbol> symbols, List<Chunk> chunks, List<LineMatch> matches,
                       long totalSymbols, long totalChunks, long totalMatches,
                       long productionHits, long testHits, int offset, int limit, ScanStats scanStats) {
        public long total() {
            return totalSymbols + totalChunks + totalMatches;
        }

        public boolean hasMore() {
            long next = (long) offset + limit;
            return next < totalSymbols || next < totalChunks || next < totalMatches;
        }

        /** 下一页的 offset；没有更多结果时为 null。 */
        public Long nextOffset() {
            return hasMore() ? (long) offset + limit : null;
        }
    }

    /**
     * 仅扫描索引的旧入口（等价于 projectRoot=null）：即使 request.source 为 all/files，也不会访问文件系统。
     * MCP 使用 {@link #search(Path, StorageService, Request)}。
     */
    public static Page search(StorageService storage, Request request) throws SQLException {
        return search(null, storage, request);
    }

    /**
     * 主入口：按 request.source 决定扫描已索引的 symbols/chunks 与/或 projectRoot 下的工作区文本文件。
     * projectRoot 为 null 或 source=index 时不进行文件扫描。
     */
    public static Page search(Path projectRoot, StorageService storage, Request request) throws SQLException {
        return search(projectRoot, storage, request, null);
    }

    /**
     * 带项目配置的主入口：除 include/exclude 参数外，还服从 .gitignore 与 config.exclude_patterns。
     * config 为 null 时等价于默认配置（遵守 .gitignore、respect_gitignore=true）。
     */
    public static Page search(Path projectRoot, StorageService storage, Request request, Config config) throws SQLException {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        String query = request.query();
        if (query == null || query.isBlank()) throw new IllegalArgumentException("query 不能为空");
        if (request.offset() < 0) throw new IllegalArgumentException("offset 不能为负数");
        if (request.limit() <= 0) throw new IllegalArgumentException("limit 必须大于 0");
        int limit = Math.min(request.limit(), MAX_LIMIT);
        int offset = request.offset();
        String source = normalizeSource(request.source());

        Pattern queryPattern = compileQuery(query, request.regex());
        PathFilter filter = PathFilter.build(request.include(), request.exclude());
        ProjectScope scope = projectRoot != null ? ProjectScope.forSearch(projectRoot, config) : null;

        long totalSymbols = 0;
        long totalChunks = 0;
        long totalMatches = 0;
        long productionHits = 0;
        long testHits = 0;
        List<Symbol> symbols = new ArrayList<>();
        List<Chunk> chunks = new ArrayList<>();
        List<LineMatch> matches = new ArrayList<>();
        ScanStats scanStats = ScanStats.none();

        if (!SOURCE_FILES.equals(source)) {
            List<Symbol> allSymbols = storage.listAllSymbols(Integer.MAX_VALUE);
            for (Symbol s : allSymbols) {
                if (s == null || !filter.included(s.filePath()) || !matchesSymbol(s, queryPattern)) continue;
                if (totalSymbols >= offset && symbols.size() < limit) symbols.add(s);
                totalSymbols++;
                if (isTestPath(s.filePath())) testHits++; else productionHits++;
            }

            List<Chunk> allChunks = storage.listAllChunks(Integer.MAX_VALUE);
            for (Chunk c : allChunks) {
                if (c == null || !filter.included(c.filePath()) || !matchesChunk(c, queryPattern)) continue;
                if (totalChunks >= offset && chunks.size() < limit) chunks.add(c);
                totalChunks++;
                if (isTestPath(c.filePath())) testHits++; else productionHits++;
            }
        }

        if (!SOURCE_INDEX.equals(source) && projectRoot != null) {
            WorkspaceScan ws = scanWorkspace(projectRoot, filter, scope, queryPattern, offset, limit);
            matches.addAll(ws.matches);
            totalMatches = ws.totalMatches;
            productionHits += ws.productionHits;
            testHits += ws.testHits;
            scanStats = ws.toStats();
        }

        return new Page(List.copyOf(symbols), List.copyOf(chunks), List.copyOf(matches),
                totalSymbols, totalChunks, totalMatches, productionHits, testHits, offset, limit, scanStats);
    }

    /**
     * 仅扫描工作区文本文件、并使用自定义扫描上限的入口（包内可见，供测试验证截断行为）。
     * 校验规则与公开入口一致；返回的 Page 中 symbols/chunks 恒为空。
     */
    static Page searchWorkspaceOnly(Path projectRoot, Request request, int maxFiles, long maxTotalBytes) {
        if (request == null) throw new IllegalArgumentException("请求不能为空");
        String query = request.query();
        if (query == null || query.isBlank()) throw new IllegalArgumentException("query 不能为空");
        if (request.offset() < 0) throw new IllegalArgumentException("offset 不能为负数");
        if (request.limit() <= 0) throw new IllegalArgumentException("limit 必须大于 0");
        int limit = Math.min(request.limit(), MAX_LIMIT);
        int offset = request.offset();
        Pattern queryPattern = compileQuery(query, request.regex());
        PathFilter filter = PathFilter.build(request.include(), request.exclude());
        ProjectScope scope = ProjectScope.forSearch(projectRoot, null);
        WorkspaceScan ws = scanWorkspace(projectRoot, filter, scope, queryPattern, offset, limit, maxFiles, maxTotalBytes);
        return new Page(List.of(), List.of(), List.copyOf(ws.matches), 0, 0, ws.totalMatches,
                ws.productionHits, ws.testHits, offset, limit, ws.toStats());
    }

    /** 规范化并校验 source：null/空白视为 all；非法取值抛 IllegalArgumentException。 */
    public static String normalizeSource(String source) {
        if (source == null || source.isBlank()) return SOURCE_ALL;
        String s = source.trim().toLowerCase(Locale.ROOT);
        if (SOURCE_ALL.equals(s) || SOURCE_INDEX.equals(s) || SOURCE_FILES.equals(s)) return s;
        throw new IllegalArgumentException("source 只能是 all、index 或 files，当前为: " + source);
    }

    // ==================== workspace text scanning ====================

    private static final class WorkspaceScan {
        int filesScanned;
        int filesSkippedLarge;
        int filesSkippedBinary;
        int filesSkippedUnreadable;
        long bytesScanned;
        boolean truncated;
        String stopReason = STOP_NONE;
        long totalMatches;
        long productionHits;
        long testHits;
        final List<LineMatch> matches = new ArrayList<>();

        ScanStats toStats() {
            return new ScanStats(filesScanned, filesSkippedLarge, filesSkippedBinary, filesSkippedUnreadable,
                    bytesScanned, truncated, stopReason);
        }
    }

    private static WorkspaceScan scanWorkspace(Path projectRoot, PathFilter filter, ProjectScope scope, Pattern queryPattern,
                                               int offset, int limit) {
        return scanWorkspace(projectRoot, filter, scope, queryPattern, offset, limit, MAX_SCAN_FILES, MAX_SCAN_TOTAL_BYTES);
    }

    private static WorkspaceScan scanWorkspace(Path projectRoot, PathFilter filter, ProjectScope scope, Pattern queryPattern,
                                               int offset, int limit, int maxFiles, long maxTotalBytes) {
        WorkspaceScan ws = new WorkspaceScan();
        if (projectRoot == null || !Files.isDirectory(projectRoot)) return ws;

        List<String> candidates = new ArrayList<>();
        try {
            Files.walkFileTree(projectRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(projectRoot)) {
                        if (scope != null && scope.isExcludedDirectory(normalizePath(projectRoot.relativize(dir).toString()))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        Path name = dir.getFileName();
                        if (name != null
                                && DEFAULT_EXCLUDED_DIR_SET.contains(name.toString().toLowerCase(Locale.ROOT))) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        String rel = normalizePath(projectRoot.relativize(file).toString());
                        if (!rel.isEmpty() && filter.included(rel)
                                && (scope == null || !scope.isExcludedFile(rel))) {
                            candidates.add(rel);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    ws.filesSkippedUnreadable++;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            ws.truncated = true;
            ws.stopReason = STOP_WALK_ERROR;
            ws.filesSkippedUnreadable++;
        }

        // 固定顺序（相对路径字典序），保证 total 与分页在多次调用间稳定可复现
        candidates.sort(Comparator.naturalOrder());

        for (String rel : candidates) {
            if (ws.filesScanned >= maxFiles) {
                ws.truncated = true;
                ws.stopReason = STOP_MAX_FILES;
                break;
            }
            Path file = projectRoot.resolve(rel);
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                ws.filesSkippedUnreadable++;
                continue;
            }
            if (size > MAX_SCAN_FILE_BYTES) {
                ws.filesSkippedLarge++;
                continue;
            }
            if (ws.bytesScanned + size > maxTotalBytes) {
                ws.truncated = true;
                ws.stopReason = STOP_MAX_TOTAL_BYTES;
                break;
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException e) {
                ws.filesSkippedUnreadable++;
                continue;
            }
            if (isBinary(bytes)) {
                ws.filesSkippedBinary++;
                continue;
            }
            ws.filesScanned++;
            ws.bytesScanned += bytes.length;
            if (bytes.length == 0) continue;
            String content = new String(bytes, StandardCharsets.UTF_8);
            scanContent(rel, content, queryPattern, offset, limit, ws);
        }
        return ws;
    }

    /** 文本文件探测：文件开头（最多 8 KiB）出现 NUL 字节即视为二进制并跳过。 */
    private static boolean isBinary(byte[] bytes) {
        int n = Math.min(bytes.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < n; i++) {
            if (bytes[i] == 0) return true;
        }
        return false;
    }

    /**
     * 在单个文件全文上执行同一个 Pattern，把每个匹配映射到起始行；同一行只取第一个匹配。
     * 只把落在 [offset, offset+limit) 页内的命中物化为 LineMatch，其余仅计数。
     */
    private static void scanContent(String relPath, String content, Pattern queryPattern,
                                    int offset, int limit, WorkspaceScan ws) {
        Matcher matcher = queryPattern.matcher(content);
        int[] lineStarts = null;
        int lastLine = -1;
        while (matcher.find()) {
            if (lineStarts == null) lineStarts = lineStarts(content);
            int start = matcher.start();
            int line = lineNumberAt(lineStarts, start);
            if (line == lastLine) continue;
            lastLine = line;
            long index = ws.totalMatches;
            ws.totalMatches++;
            if (isTestPath(relPath)) ws.testHits++; else ws.productionHits++;
            if (index >= offset && ws.matches.size() < limit) {
                ws.matches.add(buildLineMatch(relPath, content, lineStarts, line, start));
            }
        }
    }

    private static LineMatch buildLineMatch(String relPath, String content, int[] lineStarts, int line, int start) {
        int lineStart = lineStarts[line - 1];
        int nextLineStart = line < lineStarts.length ? lineStarts[line] : content.length();
        int lineEnd = nextLineStart;
        if (nextLineStart < content.length()) lineEnd = nextLineStart - 1; // 去掉行尾的 '\n'
        if (lineEnd > lineStart && content.charAt(lineEnd - 1) == '\r') lineEnd--;
        String text = content.substring(lineStart, lineEnd);
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        text = text.substring(0, end);
        if (text.length() > MAX_TEXT_LENGTH) text = text.substring(0, MAX_TEXT_LENGTH) + "…";
        int column = start - lineStart + 1;
        return new LineMatch(relPath, line, column, text);
    }

    private static int[] lineStarts(String content) {
        int count = 1;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '\n') count++;
        }
        int[] starts = new int[count];
        starts[0] = 0;
        int k = 1;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '\n') starts[k++] = i + 1;
        }
        return starts;
    }

    /** 返回 offset 所在的行号（1-based）：lineStarts 中满足 lineStarts[i] <= offset 的最大 i 加一。 */
    private static int lineNumberAt(int[] lineStarts, int offset) {
        int lo = 0;
        int hi = lineStarts.length - 1;
        int ans = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lineStarts[mid] <= offset) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans + 1;
    }

    /**
     * 启发式判断文件是否属于测试代码（只按相对路径判断，不解析构建配置）：
     * 测试目录（src/test、src/it、androidTest、testFixtures、tests、__tests__ 等）或测试类命名后缀。
     */
    public static boolean isTestPath(String filePath) {
        if (filePath == null || filePath.isBlank()) return false;
        String normalized = filePath.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String fileName = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        String dirPart = slash >= 0 ? normalized.substring(0, slash) : "";
        if (!dirPart.isEmpty() && (TEST_DIR_PATTERN.matcher(dirPart).find() || IT_DIR_PATTERN.matcher(dirPart).find())) {
            return true;
        }
        return TEST_SUFFIX_PATTERN.matcher(fileName).matches()
                || TEST_STYLE_PATTERN.matcher(fileName).matches()
                || TEST_SCRIPT_PATTERN.matcher(fileName).matches()
                || TEST_JS_PATTERN.matcher(fileName).matches();
    }

    // ==================== query matching ====================

    private static Pattern compileQuery(String query, boolean regex) {
        if (regex) {
            try {
                return Pattern.compile(query);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("正则表达式无效: " + e.getDescription()
                        + "（位置 " + e.getIndex() + "）", e);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < query.length(); i++) {
            char ch = query.charAt(i);
            if (ch == '*') {
                sb.append(".*");
            } else if (ch == '?') {
                sb.append('.');
            } else {
                sb.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        return Pattern.compile(sb.toString(), KEYWORD_FLAGS);
    }

    private static boolean matchesSymbol(Symbol s, Pattern p) {
        return contains(p, s.name()) || contains(p, s.qualifiedName()) || contains(p, s.signature());
    }

    private static boolean matchesChunk(Chunk c, Pattern p) {
        return contains(p, c.content()) || contains(p, c.name()) || contains(p, c.className())
                || contains(p, c.packageName()) || contains(p, c.signature());
    }

    private static boolean contains(Pattern p, String text) {
        return text != null && !text.isEmpty() && p.matcher(text).find();
    }

    // ==================== path filtering ====================

    private static final class PathFilter {
        private final List<PathRule> includes;
        private final List<PathRule> excludes;

        private PathFilter(List<PathRule> includes, List<PathRule> excludes) {
            this.includes = includes;
            this.excludes = excludes;
        }

        static PathFilter build(String include, String exclude) {
            List<PathRule> includes = PathRule.parseList(include);
            List<PathRule> excludes = new ArrayList<>();
            for (String dir : DEFAULT_EXCLUDED_DIRS) {
                excludes.add(new PathRule(globToRegex("**/" + dir + "/**"), false, false));
            }
            excludes.addAll(PathRule.parseList(exclude));
            return new PathFilter(includes, excludes);
        }

        boolean included(String filePath) {
            if (filePath == null || filePath.isBlank()) return false;
            String path = normalizePath(filePath);
            if (path.isEmpty()) return false;
            for (PathRule rule : excludes) {
                if (rule.matches(path)) return false;
            }
            if (includes.isEmpty()) return true;
            for (PathRule rule : includes) {
                if (rule.matches(path)) return true;
            }
            return false;
        }
    }

    private record PathRule(Pattern pattern, boolean basenameOnly, boolean findSubstring) {
        static List<PathRule> parseList(String raw) {
            List<PathRule> rules = new ArrayList<>();
            if (raw == null || raw.isBlank()) return rules;
            for (String part : raw.split("[,，;\\n]")) {
                String token = normalizeToken(part);
                if (token.isEmpty()) continue;
                rules.add(fromToken(token));
            }
            return rules;
        }

        private static PathRule fromToken(String token) {
            boolean hasWildcard = token.indexOf('*') >= 0 || token.indexOf('?') >= 0;
            if (!hasWildcard) {
                // 没有通配符：按相对路径子串匹配（忽略大小写）
                return new PathRule(Pattern.compile(Pattern.quote(token), PATH_FLAGS), false, true);
            }
            if (token.indexOf('/') < 0) {
                // 通配符只出现在文件名里：匹配 basename，任意目录深度
                return new PathRule(globToRegex(token), true, false);
            }
            return new PathRule(globToRegex(token), false, false);
        }

        boolean matches(String normalizedPath) {
            String target = basenameOnly ? normalizedPath.substring(normalizedPath.lastIndexOf('/') + 1) : normalizedPath;
            return findSubstring ? pattern.matcher(target).find() : pattern.matcher(target).matches();
        }
    }

    private static String normalizePath(String filePath) {
        String p = filePath.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    private static String normalizeToken(String token) {
        if (token == null) return "";
        String t = token.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return normalizePath(t);
    }

    /** 把 glob 转为正则：* 不跨 /，? 匹配单层单个字符，** 匹配任意层，{@code **}{@code /} 可匹配零层。 */
    private static Pattern globToRegex(String glob) {
        String lower = glob.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int i = 0;
        int n = lower.length();
        while (i < n) {
            char ch = lower.charAt(i);
            if (ch == '*') {
                int j = i;
                while (j < n && lower.charAt(j) == '*') j++;
                if (j - i >= 2) {
                    if (j < n && lower.charAt(j) == '/') {
                        sb.append("(?:.*/)?");
                        j++;
                    } else {
                        sb.append(".*");
                    }
                } else {
                    sb.append("[^/]*");
                }
                i = j;
            } else if (ch == '?') {
                sb.append("[^/]");
                i++;
            } else {
                sb.append(Pattern.quote(String.valueOf(ch)));
                i++;
            }
        }
        return Pattern.compile(sb.toString(), PATH_FLAGS);
    }
}
