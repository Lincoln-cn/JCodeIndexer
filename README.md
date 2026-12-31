# JCodeIndex (Java Code Indexer)

[简体中文](README.zh-CN.md) | [English](README.md)

> JCodeIndex is a structured code index and impact-analysis engine for JVM projects (Java / Kotlin / Scala), with deep Java/Spring awareness of HTTP routes, Bean wiring, and configuration bindings — built for developers and AI coding agents that need evidence-backed structural queries and change impact.

JCodeIndex is more than a symbol table. Built on AST analysis, adapter-based parsers, and reference graphs, it provides Java/Spring-aware structural queries: HTTP routes to handlers, Bean dependencies and conditional wiring, configuration entries to binding fields and static read sites, pre-change impact across references, implementations, and tests, and evidence-backed candidates for dead code and read/write asymmetry. Findings are presented with `file:line` evidence and `verify` guidance, with explicit confidence and coverage boundaries for static analysis; it is available via [MCP](https://modelcontextprotocol.io/) (stdio) or the command line.

## Why JCodeIndex

| Task | Reading and grep by hand | With JCodeIndex |
| --- | --- | --- |
| Locate a type or method and its references | Search file by file and read surrounding context | Structured queries over symbols and references, returning `file:line` directly |
| Assess impact before a change | Manually follow references and guess which tests are affected | References, implementations, overrides, tests, a change precheck, and evidence-backed multi-hop call chains in one place |
| Understand Spring wiring | Dig through annotations and reconstruct injection and conditional relationships | Bean dependencies, reverse dependents, and conditional-wiring evaluation |
| Find out where configuration takes effect | Cross-check YAML, properties, and code by hand | Config entry → binding field → static read site, with match type |
| Spot dead code and wiring hazards | Memory and grep, easy to misjudge | Explainable, filterable candidates with confidence and review buckets |

These capabilities converge into six task facades that return concise answer-first results with verifiable evidence, without reading whole files into context.

## What works today

### Six task facades

| Facade | Responsibility | Common modes |
| --- | --- | --- |
| `jcode_index` | Index status, freshness, and refresh | `status` (default) / `reindex` |
| `jcode_impact` | Pre-change impact analysis: references, implementations, overrides, tests, precheck, working-tree changes, transitive impact and call chains | `references` (default) / `implementations` / `overrides` / `tests` / `precheck` / `changes` / `paths` |
| `jcode_routes` | HTTP routes (method + full path) to handler methods | — |
| `jcode_beans` | Bean dependencies, reverse dependencies, conditional-wiring evaluation, beans by annotation | `dependencies` (default) / `dependents` / `conditional` / `by_annotation` |
| `jcode_config` | Config key → binding field → static read site; config tree audit | `trace` (default) / `bindings` / `audit` |
| `jcode_audit` | Candidates for dead code, read/write asymmetry (half-wired), and config audit | `dead_code` (default) / `half_wired` / `all` |

See the [MCP tool contract](doc/reference/mcp-tools.md) for every facade's parameters and returned fields, and for the full list of legacy tools in the `full` profile.

### Answer-first envelopes and token defaults

- The default `brief` envelope carries `answer` (a one-line conclusion), `evidence` (up to 5 `file:line` items for the current page), `next` (`cursor` or `null`), `index` (`state` / `commit`), `truncated`, and `counts` / `report` summaries.
- Facade `limit` defaults to 5 (max 200); the `brief` response byte budget defaults to `min(server max_result_bytes, 12288)`. Pass `max_result_bytes`, `detail:"full"`, or `verbose:true` explicitly to widen it or get the full result.
- Every facade supports `summary_only=true`: only the conclusion, counts, and `verify` are returned, with no detail rows. Switching between `summary_only` and `brief`↔`verbose` projections reuses the same `next.cursor`; changing query conditions returns an explicit cursor-mismatch error.
- `verify` offers at most two next-step commands: `git grep -n -F '<symbol>'` and `read <file>:<line>`.
- Facades also accept common parameters such as `cursor`, `verbose`, `detail`, `max_result_bytes`, `fields`, and `project`; see the contract for exact availability.

### `full` vs `core` profile

`tool_profile` (root-level `tool_profile` in `config.yaml`, or the `JINDEX_TOOL_PROFILE` environment variable) selects the MCP tool surface:

| Profile | What is exposed |
| --- | --- |
| `core` | `tools/list` exposes exactly the six task facades; calling legacy tools (including `search_code`) returns `tool_not_available_in_core_profile` |
| `full` (default) | Keeps the legacy tools (33 in single-project mode; 35 in multi-project mode, adding `list_projects` / `search_all_projects`); calling `jcode_*` returns `tool_not_available_in_full_profile` |

Both profiles use the same index and service layer and can be switched as needed; for the full legacy tool list see the [MCP tool contract](doc/reference/mcp-tools.md).

### Languages and Spring awareness

| Language | Indexing | Notes |
| --- | --- | --- |
| Java | JavaParser AST | Indexed by default; highest structural fidelity |
| Kotlin | regex adapter | Requires `index_non_java_sources: true` |
| Scala | regex adapter | Same as above |

`index_non_java_sources` defaults to `false` so parsing noise from non-Java sources does not make AST usage evidence incomplete; when enabled it also includes Shell sources, and an existing index needs a full `reindex` to apply the change.

Spring and framework awareness:

- **HTTP routes**: extracts `@RequestMapping` / `@GetMapping` and related annotations, building URL → handler method mappings; evidence carries HTTP method, full path, handler, signature, parameters, and return type.
- **Bean wiring**: dependencies, reverse dependents, and conditional-wiring evaluation driven by annotations such as `@Autowired` / `@Inject`.
- **Configuration binding**: links YAML / properties / .env entries to `@ConfigurationProperties` fields and `@Value` static read sites. Since 3.9.0, `jcode_config(mode:"chain")` follows static read sites and the call graph to annotated entry points (see below).
- **Type hierarchy and test mapping**: inheritance/implementation queries; test classes linked to source classes (e.g. `UserServiceTest` → `UserService`).
- Supports 30+ mainstream framework annotations across Spring Boot, Spring MVC, JPA, Lombok, Validation, MyBatis, Swagger, Security, Cache, Async, Scheduling, etc.

## Install & Quick start

**Requirements**: Java 21+ (JRE or JDK). Building from source needs Java 21+ and Maven 3.8+. Docker and Native Image distributions bundle their own runtime.

**Option 1: Download the JAR (recommended)**

```bash
# Download from GitHub Releases (replace VERSION with the actual release version)
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION.jar
```

**Option 2: Build from source**

```bash
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests
# Output: target/java-code-indexer-*-shaded.jar
```

**Option 3: Native Image (GraalVM)**

```bash
native-image -jar target/java-code-indexer-*-shaded.jar \
  -o jindexer --no-fallback
```

**Option 4: Docker**

```bash
docker pull sodlinken/jcodeindexer:latest
docker run --rm -v /path/to/project:/project sodlinken/jcodeindexer:latest --project-root /project --index
```

**Quick start**

```bash
# 1. Index your project
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project --index

# 2. Start the MCP server (stdio; works with Claude Code / Qwen Code / Cursor, etc.)
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project
```

CLI options such as `--status`, `--search`, `--init`, and the offline audit subcommand `audit dead-code|config|half-wired|all` are documented in the [CLI reference](doc/reference/cli.md).

**Use from your AI assistant (MCP)**

```json
{
  "mcpServers": {
    "java-code-indexer": {
      "command": "/path/to/jdk-21/bin/java",
      "args": ["-jar", "/path/to/java-code-indexer-VERSION.jar", "--project-root", "/path/to/project"]
    }
  }
}
```

> `command` must point to a Java 21+ runtime. If `JAVA_HOME` already points to JDK 21, you can use `"${JAVA_HOME}/bin/java"`.

## Highlights in the current version (3.9.1)

- **Per-evidence verification command (3.9.1)**: every `evidence[]` item now carries `verify` — `read <file>:<line>` when a file is known, otherwise `git grep -n -F '<symbol>'` — so each citation can be re-checked directly without a second grep/read; the top-level `verify` (≤2 commands) is unchanged. Additive field only; no schema change.
- **Config-to-behavior chains (`jcode_config mode="chain"`, 3.9.0, [#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19))**: given `config_key` (required; `key`/`name` accepted as aliases), follows config entries → binding fields → static read sites → the bounded call graph → annotated behavior entry points. `direction` is `callers` (default: who reads it and which entry point it reaches) / `callees` / `both`, `depth` is 0–5 (default 3), `limit` defaults to 5 (max 200), and `cursor`/`summary_only`/`verbose`/`fields`/`max_result_bytes` follow the shared envelope. Each `chains[]` item carries `binding_ref`, `confidence` (weakest edge on the path, `exact` > `inferred` > `name_only`), `entry_point` (`http_route` / `scheduled` / `event_listener` / `messaging_listener`; in `callees` a `kind:"config_reader"` entry is only the reader method, not an annotated entry) and ordered `steps[]` (`from`/`to`/`kind`/`confidence`/`file`/`line`). The response also includes `bindings[]`, `config_entries[]`, `conditional_usages[]` (`@ConditionalOnProperty` literal relationships, `inferred`, never a runtime verdict) and `gaps[]` (`no_static_reader` / `no_entry_within_depth` / `dynamic_unknown` / `binding_unresolved`). Four layers stay distinct: the entry exists ≠ the binding exists ≠ the field is statically read ≠ the behavior takes effect at runtime; `parent_prefix`/`child_binding` only describe prefix coverage and `value_reads=0` does not mean unused. The `full` profile adds the underlying `trace_config_chain` tool. Index format and schema are unchanged — no rebuild needed. Static boundaries apply — see below.
- **Stability fixes in 3.8.2** ([#43](https://github.com/Lincoln-cn/JCodeIndexer/issues/43)–[#46](https://github.com/Lincoln-cn/JCodeIndexer/issues/46)): control-plane read-only queries on `/v1/overview` and `/v1/status` wait at most 3 s by default (`-Djcodeindex.control.readTimeoutMs`, HTTP 503 `control_timeout` on timeout), and while an indexing job is running `/v1/overview` serves an in-memory degraded view of the indexing project (`degraded:true`, `degraded_reason:"indexing"`, `state:"stale"`, `refreshing:true`, with the running `job`); indexes record `snapshot_kind` (`full`/`refresh_incremental`/`watcher_incremental`), watcher incrementals keep the previous `last_indexed_commit`, and `index_status` plus the envelope `index` add `snapshot_kind` and `commit_verified`; `negative_claim_safe` is true only when the index is fresh, not refreshing, AST usage is complete and the provenance is verifiable (git: `last_indexed_commit == head_commit`; non-git: `snapshot_kind` is present) — **existing indexes need one full rebuild**; core-profile auto refresh waits within budget for any incremental job, including a re-used single-flight job and regardless of the former 8-changed-files limit, and `index`/`index_notice` expose `waited_ms`, `stale_reason`, `refresh_blocked_reason` and `next_retry_after_ms`; tool argument errors (e.g. missing `project` in multi-project mode → `PROJECT_REQUIRED`) return JSON-RPC `-32602 Invalid params` with `error.data` (incl. `available_projects`) instead of `-32603`.
- **Patch fixes in 3.8.1** ([#38](https://github.com/Lincoln-cn/JCodeIndexer/issues/38)–[#42](https://github.com/Lincoln-cn/JCodeIndexer/issues/42)): `jcode_impact` `tests`/`paths` now return `next` as `{"cursor":"…"}` (or `null`) like the other facades; `summary_only` answers no longer point to `report`/`suggested_commands` that are not returned; `counts`/`report` add `changes_analyzed`, and the `answer` separates discovered changes (`changes_total`) from the `max_changes` analysis cutoff (the rest are not analysed); changing a JUnit lifecycle method (`@BeforeEach`/`@AfterEach`/`@BeforeAll`/`@AfterAll`, JUnit 4 `@Before`/`@After`/`@BeforeClass`/`@AfterClass`) is strongly covered by the `@Test` methods of its class (including `@Nested` classes and subclasses), with `edges[].kind:"lifecycle"`; `@Nested` tests use runnable binary names (`pkg.Outer$Inner`) for `test`/`test_class`/`selector`, and `this`/`this.x()` in nested classes resolve outer fields and methods; existing index databases need one full rebuild (index format 5).
- **Impacted test selection (`jcode_impact mode="tests"`, 3.8.0, [#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18), in-place upgrade that does not keep the old `tests` response shape)**: inputs are `name` (changed method or class) and/or `files[]`, or a git diff given by `base`/`head` (default compares `HEAD` with the working tree including untracked new files; passing `head` compares two commits); `depth` is 0–5 (default 3) and `max_changes` 1–50 (default 20). Method-level changes walk the same call graph as `paths` backwards to test methods. Each `tests[]` item is `{test, test_class, method, file, line, selector, bucket, confidence, depth, covers[]}`; `covers[]` carries `changed_symbol`, `bucket` (`direct` ≤1 hop / `transitive`), `confidence`, `depth`, `reason` (call path) and `edges[]` (each hop has `from`/`to`/`kind`/`confidence`/`file:line`). Only tests whose weakest edge is `exact` or `inferred` enter `tests[]`; `name_only` paths and class-name inference go only to `weak_candidates[]` and never count as strong links. `changes[]` marks `covered`/`weak_only`/`no_test_found`; `suggested_commands[]` only offers Maven/Gradle commands with `executed:false` (no single command above 50 strong tests) and tests are never executed. Only JUnit 4/5 annotations on Java methods are recognized; MockMvc route strings, config keys and bean names are not semantically linked to tests. Zero strong matches is stated explicitly: no related tests were found and tests must not be skipped on that basis. `summary_only` omits `tests[]` and other details (`counts.returned=0`). **Breaking changes**: legacy parameters `class_name`/`symbol_name`/`interface_name`/`method_name`/`symbol_id`/`direction` are rejected with an explicit error, and the old `related_tests` field is removed; the underlying `find_related_tests` tool remains in the full profile. Static boundaries apply — see below.
- **Patch fixes in 3.7.1**: `jcode_impact` `paths` with `summary_only:true` no longer claims “returned N on this page” (that mode returns no `paths` details and `counts.returned=0`; drop `summary_only` or use `next.cursor` to expand), and `precheck` falls back to the validated `name` when only `symbol_name`/`interface_name`/`class_name` is passed instead of returning `JsonNull` ([#36](https://github.com/Lincoln-cn/JCodeIndexer/issues/36)). No tool parameter or schema change.
- **Transitive impact & call chains (`jcode_impact mode="paths"`, 3.7.0, [#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17))**: bounded multi-hop call chains. `direction` is `callers` (default — who calls it) / `callees` (what it calls) / `both`, and `depth` is 0–5 (default 3); start from `name` (qualified method name, unique suffix, simple name, or class name) or `symbol_id`. Each `paths[]` item carries `root`, `symbol`, `depth`, `confidence`, and `edges[]` (each hop has `from`, `to`, `kind`, `confidence`, `file:line`); each `entry_points` item is `{kind, node, symbol, detail, file, line}` with `kind` in `http_route` (matched via `api_routes`), `scheduled`, `event_listener`, `messaging_listener` (e.g. `@KafkaListener`, `@RabbitListener`), or `test` (`test_mappings`-linked test classes), only for `callers`/`both`. Edge kinds are `direct_call` / `interface_impl` / `override`; confidence is `exact` (qualified-name hit) / `inferred` (field declared type, or subtype/supertype inference) / `name_only` (single simple-name candidate). Call cycles terminate and are reported in `cycles` as `{symbols, edges}`; the node budget is 200 (`node_budget_hit`), `depth_limited` adds top-level `boundary_nodes` (depth-boundary node qualified names), and `truncated`/`truncated_reason` report truncation; unresolved/ambiguous calls are listed in `unresolved` as `{from, name, reason, candidates, file, line}`; `summary_only`, `next.cursor`, and `verify` follow the shared envelope. Static boundaries apply — see below.
- **Config-trace evidence up front (`jcode_config mode="trace"`)**: `evidence[]` in brief results now includes matching bindings with `file`, `line`, `field_path`, `matched_key`, `match_type` (`exact` / `parent_prefix` / `child_binding`), and a readable `note`; the answer and `report.summary` summarize `bindings_by_match` and `value_reads_note`. `field_path` is the fully qualified name of the owning `FIELD`; an `Environment` read is owned by a `METHOD`, so it carries only the owning method's qualified name and never invents a field path. `parent_prefix` means the query is a child key and the binding is on a parent configuration object — it is **not** proof that the leaf key exists as a separate field; when only a parent-prefix binding matches, the answer states that the requested child key was not precisely matched (`parent_prefix_only:true`). `value_reads=0` means only "no statically resolvable `@Value` read found", not that the config is unused.
- **Explicit disclosure of omitted brief evidence**: the brief `evidence[]` keeps its 5-item budget; when it omits matches it returns `evidence_truncated:true`, `evidence_total`, `evidence_omitted`, `evidence_note`, and the names of the omitted lists. `verbose:true` / `detail:"full"` returns the complete config-entry and binding lists. `truncated` refers only to page/result-byte truncation, not to this compact display cap.
- **Explainable, filterable audits (`jcode_audit`)**: every candidate has stable `reason_code`, `reason_label`, `review_priority`, `review_bucket` (`likely_safe_to_delete` / `needs_review` / `probably_still_used`), and a human-readable `confidence_reason`; `min_confidence` (`medium` / `high`) and `reason` filter both candidates and expanded uncertain items, and an invalid confidence returns `invalid_min_confidence`; reports include reason distributions, filter echo, and filtered-out totals.
- **`summary_only` and pagination semantics**: `summary_only=true` returns only `answer`, `counts`, `verify`, `next`, `index` (plus optional `index_notice`), `truncated`, `expanded:false`, and `detail_omitted:true` — no `evidence`, `report`, or detail lists; `counts.returned` is always 0, `has_more` and `total` are the matched-results ledger, and a `note` explains how to expand. brief / `summary_only` pagination describes only the primary matched collection: zero matches yield no `next.cursor` and no `has_more:true`; filtered-out candidates are visible via `filtered_out_candidates` / `uncertain_filtered_out`. `jcode_config(mode="trace")` pages config entries and bindings as one matched collection.
- **Route evidence metadata (`jcode_routes`)**: evidence carries `http_method`, `full_path`, `java_method`, `handler`, `controller`, `signature`, `parameters`, and `return_type`; multiple routes in the same controller are distinguishable by handler method. After an index rebuild `api_routes.symbol_id` points to the real handler method, while reads remain compatible with old indexes.
- **Zero-result negative-claim guidance**: a facade's zero-result answer states whether it is safe as negative evidence and why; this is allowed only when the index is `fresh` and AST usage information is complete. Otherwise the answer says the index is stale or incomplete, that the zero result is unreliable, and to check `jcode_index(status)` first.
- **Change precheck (`jcode_impact mode="changes"`, since 3.5.0)**: `base` (default `HEAD`; `since` is accepted as an alias) compares tracked working-tree changes and includes untracked non-ignored files; changed source files are focused into up to 6 symbols by default (`limit` 1–20) and each reuses `precheck`; returns `changes`, `impacts`, `risks`, `verify`, `next_steps`, `counts`, `index`, and `truncated`. At most 50 changed source files are scanned; config/XML/SQL-only changes, empty results, unindexed sources, and truncation are all reported as risks or next steps and must not be read as "no impact".
- **Workspace targeting**: in multi-project mode, `project` accepts a configured alias, the normalized absolute/real path of a configured project root, or a unique relative-path suffix or directory name (e.g. `service`, `gamma/alpha`); duplicate directories, repeated suffixes, or ambiguous paths fail with a candidate list instead of silently picking the first project.

See [CHANGELOG.md](CHANGELOG.md) for changes in earlier versions.

## Configuration

Create `.jindexer/config.yaml` in the project root (optional); see the [configuration reference](doc/reference/configuration.md) for the full example, precedence, and per-key descriptions.

| Key | Default | Description |
| --- | --- | --- |
| `project_root` | - | Project root (CLI `--project-root` overrides it) |
| `data_dir` | `.jindexer` | Index data directory (holds `index.db`) |
| `tool_profile` | `full` | MCP tool surface: `full` or `core` |
| `indexing_threads` | `4` | Indexing threads |
| `max_file_size_kb` | `512` | Maximum file size (KB) |
| `respect_gitignore` | `true` | Indexing and workspace text search honor `.gitignore` (including nested files and `.git/info/exclude`) |
| `index_non_java_sources` | `false` | Also index Kotlin/Scala/Shell sources |
| `auto_refresh` | `true` | Query entry points schedule a background refresh when the index is stale (single-flight, cooldown, incremental first) |
| `auto_index_on_start` | `true` | Index in the background when starting with an empty index |
| `max_result_bytes` | `32768` | Default UTF-8 byte budget for MCP list responses (clamped to 1024–524288 at load) |
| `watch_enabled` | `true` | File-change watching |
| `auto_discover` | `false` | Auto-discover Maven/Gradle submodules |
| `projects` | `[]` | Multi-project mode: list of `name` and `root` entries |

- Precedence: environment variables → CLI arguments → config file → defaults. `tool_profile` can also be set via the `JINDEX_TOOL_PROFILE` environment variable; `auto_refresh` can be overridden with `INDEXER_AUTO_REFRESH`.
- When the index is stale/empty/legacy, `auto_refresh` schedules a background refresh and immediately returns the current result (`index.refreshing:true`); until the refresh completes, trust `index.state` and do not treat old results as current facts.
- Plugins or background pollers can use the HTTP control plane `POST /v1/refresh` (optional body `{"project":"<name>"}`), where the core decides between incremental, full, or no refresh; for a forced rebuild use `POST /v1/reindex` or the MCP `reindex`.
- Multi-project mode configures aliases and roots in `projects`; omitting `project` never guesses the first project and fails instead.

## Static-analysis boundaries and privacy

- **Local first**: the index lives in a local SQLite database (WAL mode, by default `<project>/.jindexer/index.db`) and analysis runs locally; source code is not uploaded by default.
- **The index is a snapshot**: queries run against the built index and its commit. `fresh` / `stale` / `empty` / `legacy` state is returned with results (the `index` field); stale results must not be taken as current code facts.
- **Negative conclusions are conditional**: a zero result is reliable negative evidence only when the index is `fresh` and AST usage information is complete (`index.negative_claim_safe`); otherwise refresh or inspect the index first.
- **Match types differ in strength**: `parent_prefix` only says the queried child key is covered by a parent configuration object's prefix — it does not prove the leaf exists; `value_reads=0` only says no statically resolvable `@Value` read site was found, not that nobody reads it.
- **Audits are candidates for review**: dead-code, read/write asymmetry, and unbound/bound-but-unread config findings come from static rules; reflection, dynamic proxies, SpEL/EL, templates, generated code, and unindexed external callers are outside coverage. Before deleting or changing anything, verify item by item with `verify` and the evidence.
- **No runtime guarantees or completeness promises**: JCodeIndex does not do runtime proofs and does not provide a complete call graph or semantic Q&A; `paths` is a bounded subgraph of named calls in the index and does not promise reflection/dynamic-call coverage. Findings do not replace tests, code review, or actual execution.
- **It is not**: a code execution sandbox, a test runner, a linter, or a replacement for LSP/IDE features; symbol extraction is deterministic, not AI-generated summary.

## Roadmap

Among the items below, C1 is implemented in 3.7.0, C2 in 3.8.0 and C3 in 3.9.0 (see above); the rest are **planned** or **exploratory** — **not implemented capabilities**. Versions and priorities are only a proposed cadence and do not constitute a commitment. See each issue for the problem, the minimal shape, and acceptance questions.

| ID | Capability | Status | Proposed target | Issue |
| --- | --- | --- | --- | --- |
| C1 | 传递影响与调用链（Transitive Impact & Call Chains） | Implemented (3.7.0) | shipped in 3.7.0 | [#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17) |
| C2 | 最小测试选择（Impacted Test Selection） | Implemented (3.8.0) | shipped in 3.8.0 | [#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18) |
| C3 | 配置到行为链路（Config-to-Behavior Trace） | Implemented (3.9.0) | shipped in 3.9.0 | [#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19) |
| C4 | 变更风险摘要（Change Risk Summary） | Planned | 3.10.0 (aggregates C1–C3) | [#20](https://github.com/Lincoln-cn/JCodeIndexer/issues/20) |
| C5 | 跨层契约图（Cross-Layer Contract Map） | Planned | P1 queue | [#21](https://github.com/Lincoln-cn/JCodeIndexer/issues/21) |
| C6 | 一致性守卫（Consistency Guards） | Planned | P1 queue | [#22](https://github.com/Lincoln-cn/JCodeIndexer/issues/22) |
| C7 | 语义 / 混合检索（Hybrid Semantic Search） | Planned | P1 queue | [#23](https://github.com/Lincoln-cn/JCodeIndexer/issues/23) |
| C8 | 跨语言与跨文件类型覆盖（Cross-Language Coverage） | Planned | P1 queue | [#24](https://github.com/Lincoln-cn/JCodeIndexer/issues/24) |
| C9 | 运行时数据融合（Runtime Data Fusion） | Exploratory | explore | [#25](https://github.com/Lincoln-cn/JCodeIndexer/issues/25) |
| C10 | 文档漂移检查（Documentation Drift Check） | Planned | P2 queue | [#26](https://github.com/Lincoln-cn/JCodeIndexer/issues/26) |
| C11 | Issue / PR 工作流集成（Issue & PR Workflow Integration） | Planned | P2 queue | [#27](https://github.com/Lincoln-cn/JCodeIndexer/issues/27) |
| C12 | 图查询与路径解释（Graph Queries & Path Explanation） | Exploratory | explore | [#28](https://github.com/Lincoln-cn/JCodeIndexer/issues/28) |

- Full details: [capability roadmap](doc/design/2026-12-26-capability-roadmap.md) and [tracking issue #32](https://github.com/Lincoln-cn/JCodeIndexer/issues/32).
- For implemented capabilities, rely on "What works today" above and the [MCP tool contract](doc/reference/mcp-tools.md).

## Development

```bash
# Clone and build
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests

# Index this project
java -jar target/java-code-indexer-*-shaded.jar --project-root . --index

# Run the full test suite (3.9.0: 793 tests, JDK 21, offline mvn -o test)
mvn test
```

- Precision benchmark: `scripts/benchmark/` contains a fixed, manually annotated JVM sample plus an offline reproduction script; the scoring method is in [doc/benchmark/3.2.0-precision.md](doc/benchmark/3.2.0-precision.md). It is not a measure of recall on real production code.
- Project layout (`src/main/java/com/sodlinken/jindexer/`):

| Directory | Contents |
| --- | --- |
| `cli/` | CLI entry point |
| `mcp/` | MCP server (JSON-RPC over stdio) and facades |
| `config/` | YAML configuration loader |
| `storage/` | SQLite schema and `StorageService` (including FTS5) |
| `indexer/` | Two-phase incremental indexing engine (parallel parsing + batch writes) |
| `parser/` | Java, POM, Gradle, and config parsers |
| `chunker/` | Class/method-level code chunks |
| `search/` | Structured search (FTS5 full-text search) |
| `model/` | Data models (Symbol, Call, Chunk, etc.) |
| `util/` | Utilities such as SHA-1 hashing |

- Contributing and release flow: see [CONTRIBUTING.md](CONTRIBUTING.md).

## More docs

- [MCP tool contract](doc/reference/mcp-tools.md) — parameters, returned fields, and boundaries for facades and `full`-profile tools
- [CLI reference](doc/reference/cli.md) — command-line options and the `audit` offline auditing subcommand
- [Configuration reference](doc/reference/configuration.md) — full example config, precedence, and per-key descriptions
- [Capability roadmap](doc/design/2026-12-26-capability-roadmap.md) — C1–C12 and the version cadence
- [CHANGELOG.md](CHANGELOG.md) — change history by version

## License

[Apache License 2.0](LICENSE)
