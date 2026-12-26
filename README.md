# Java Code Indexer

[![CI](https://github.com/Lincoln-cn/JCodeIndexer/actions/workflows/ci.yml/badge.svg)](https://github.com/Lincoln-cn/JCodeIndexer/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Lincoln-cn/JCodeIndexer)](https://github.com/Lincoln-cn/JCodeIndexer/releases)
[![License](https://img.shields.io/github/license/Lincoln-cn/JCodeIndexer)](LICENSE)

> JVM AST-level code indexer (Java/Kotlin/Scala) with SQLite storage, exposed as an [MCP](https://modelcontextprotocol.io/) server for AI coding assistants.

[中文](README.zh-CN.md) | English

---

## Why

AI coding assistants exploring unfamiliar JVM projects today:

| Task | Without Java Code Indexer | With Java Code Indexer |
|------|--------------------------|----------------------|
| Find where `UserService` is defined | `grep` across 100+ files (~15k tokens) | `find_symbol("UserService")` (~200 tokens) |
| Understand all callers of `saveOrder()` | Read files one by one (~8k tokens) | `get_call_graph("saveOrder", "callers")` (~500 tokens) |
| Find a config value in YAML/properties | `find` + `cat` multiple config files (~5k tokens) | `search_config("spring.datasource.url")` (~200 tokens) |
| Locate all dependencies | Open pom.xml + transitive (~3k tokens) | `find_dependencies("spring-boot-starter")` (~300 tokens) |
| Find all `@RestController` classes | Search through entire codebase (~8k tokens) | `find_by_annotation("RestController")` (~200 tokens) |
| Understand interface implementations | Read multiple files (~5k tokens) | `find_implementations("UserService")` (~300 tokens) |
| Find which controller handles `/api/users/{id}` | Search through all controllers (~5k tokens) | `find_route("GET", "/api/users/123")` (~200 tokens) |
| Understand Bean injection relationships | Read multiple `@Autowired` fields (~3k tokens) | `get_bean_dependencies("OrderService")` (~300 tokens) |
| Find related test classes | Search test directories (~2k tokens) | `find_related_tests("UserService")` (~200 tokens) |

---

## Features

### Multi-Language Support

| Language | Status | Parser |
|----------|--------|--------|
| Java | ✅ Full support | JavaParser AST |
| Kotlin | ✅ Full support | KotlinParserAdapter (regex) |
| Scala | ✅ Full support | ScalaParserAdapter (regex) |

### Annotation Recognition

Supports 30+ annotations across major frameworks:

| Framework | Annotations |
|-----------|-------------|
| Spring Boot | `@RestController`, `@Service`, `@Repository`, `@Component` |
| Spring MVC | `@RequestMapping`, `@GetMapping`, `@PostMapping`, `@DeleteMapping` |
| JPA | `@Entity`, `@Table`, `@Column`, `@Id`, `@GeneratedValue` |
| Lombok | `@Data`, `@Builder`, `@Getter`, `@Setter`, `@NoArgsConstructor` |
| Validation | `@NotNull`, `@Size`, `@Min`, `@Max`, `@Email` |
| MyBatis | `@Mapper`, `@Select`, `@Insert`, `@Update`, `@Delete` |
| Swagger | `@Api`, `@ApiOperation`, `@ApiParam` |
| Security | `@EnableWebSecurity`, `@PreAuthorize`, `@Secured` |
| Cache | `@EnableCaching`, `@Cacheable`, `@CacheEvict`, `@CachePut` |
| Async | `@EnableAsync`, `@Async` |
| Scheduling | `@EnableScheduling`, `@Scheduled` |

### Spring Ecosystem Support

| Feature | Description |
|---------|-------------|
| API Route Mapping | Automatically extract `@RequestMapping`/`@GetMapping` etc., build URL → Controller method mapping |
| Type Hierarchy | Query complete class inheritance chains (parent/child relationships) |
| Bean Dependencies | Extract `@Autowired`/`@Inject` injection relationships |
| Test Coverage Mapping | Auto-associate test classes with source classes (e.g., `UserServiceTest` → `UserService`) |
| Conditional Bean Evaluation | `find_conditional_beans` lists conditional Bean candidates and evaluates `@ConditionalOnProperty` under an assumed config (`config_overrides`) |
| Config Key Tracing | `trace_config_key` links config definitions ↔ `@ConfigurationProperties` fields ↔ `@Value` / `Environment` reads |

---

## Installation

Requires **Java 21+** (JRE or JDK). Docker and Native Image options bundle the runtime.

**Option 1: Download from GitHub Releases (recommended)**

```bash
# Fat JAR (all platforms)
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION.jar

# Native Image (Linux)
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION-linux-amd64.tar.gz

# Native Image (macOS)
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION-darwin-arm64.tar.gz

# Native Image (Windows)
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION-windows-amd64.zip
```

**Option 2: Build from source** (requires Java 21+ and Maven 3.8+)

```bash
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd java-code-indexer
mvn package -q -DskipTests
# output: target/java-code-indexer-*-shaded.jar
```

**Option 3: Docker**

```bash
docker pull sodlinken/jcodeindexer:latest
```

---

## Quickstart

```bash
# 1. Index your JVM project (Java/Kotlin/Scala)
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/project --index

# 2. Start the MCP server (stdio, for Claude Code / Qwen Code / Cursor)
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/project
```

That's it. Your AI assistant can now query your codebase structure instead of reading files.

---

## CLI Reference

```
java -jar java-code-indexer-VERSION.jar [options]

Options:
  --project-root <path>   JVM project root directory (default: current dir)
  --data-dir <path>       Index data directory (default: .jindexer)
  --init                  Initialize database schema only
  --index                 Run indexer (extract symbols/references/calls)
  --status                Show index statistics
  --search <query>        Search directly (no MCP server needed)
  --export <file>         Export index data to JSON file
  --version               Show version number
  --help, -h              Show help

No flags → start MCP server over stdio.
```

### Audit CLI (3.1.0, extended in 3.2.0)

`audit` runs the static audits offline, without starting the MCP stdio server or depending on a model session. It reuses the same service layer and handlers as the MCP tools (`detect_dead_code`, `audit_config_tree`, `ReadWriteAsymmetryAnalyzer` via `jcode_audit`). It only reads an existing index database (`<data-dir>/index.db`) — it never creates or refreshes an index.

```
java -jar java-code-indexer-3.2.0.jar audit <dead-code|config|half-wired|all> [options]

Options:
  --project-root <dir>    Project root (default: current directory; must exist)
  --data-dir <dir>        Data directory containing index.db (default: <project>/.jindexer)
  --format <md|json|both> Report format. Default: all → both; other kinds → json
  --out <dir>             Report output directory (default: <project>/.jindexer/reports)
  --include-fields        Dead-code audit only: include field candidates (same as MCP include_fields=true)
  --help, -h              Show usage
```

Examples:

```powershell
# JSON dead-code report to the default directory (<project>/.jindexer/reports/<ts>-dead-code.json)
java -jar java-code-indexer-3.2.0.jar audit dead-code --project-root D:\work\my-app

# All three audits, Markdown + JSON, custom output directory
java -jar java-code-indexer-3.2.0.jar audit all --project-root D:\work\my-app --data-dir D:\work\my-app\.jindexer --format both --out D:\work\reports

# Configuration audit as Markdown only
java -jar java-code-indexer-3.2.0.jar audit config --project-root D:\work\my-app --format md
```

Kinds map to the MCP results as follows: `dead-code` = `dead_code` (certain candidates) + `dead_code_uncertain` + `framework_usage` (positive framework/reflective use findings, 3.2.0 — never dead-code candidates); `half-wired` = `read_write_asymmetry` components; `config` = `config_unbound` + `config_bound_but_unread`; `all` = dead-code + half-wired + config. Uncertain entries are always expanded (like `include_uncertain=true`), and the dead-code summary follows `detect_dead_code` defaults unless `--include-fields` is passed. All listed rows, including the positive `framework_usage` findings, are counted in `findings_total` and `by_type`; `framework_usage` is also counted separately in `summary.framework_usage_total` and is never part of the dead-code candidate set.

Output files are named `<out>/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}` (local timestamp; shared prefix when both formats are written). On success stdout prints one JSON receipt `{ok:true, exit_code:0, kind, format, report_schema_version, files:[...], findings_total, message:""}`, where `files` lists the absolute paths of every written report. For failures, stderr prints `[audit] <reason>` (plus usage for argument errors), and for non-Markdown output stdout also prints a failure receipt `{ok:false, exit_code, error:"index_unavailable"|"audit_failed", message}`.

Exit codes:

| Code | Meaning |
|------|---------|
| `0` | Reports generated successfully |
| `2` | Argument error — unknown/missing audit kind, unknown flag, missing option value, invalid `--format`, non-existent `--project-root`, or invalid configuration (`ConfigException`) |
| `3` | Index unavailable — database missing, index empty, legacy index format, incomplete AST usage evidence, or index state cannot be assessed. Nothing is generated; the message tells you to run `--index` first: `java -jar java-code-indexer-3.2.0.jar --project-root <dir> --data-dir <dir> --index` (or MCP `initialize`/`reindex`) |
| `1` | Other runtime error (for example a failure while writing reports) |

Report schema (`report_schema_version: 1`, JSON):

- `metadata` — `tool_version`, `generated_at` (ISO-8601 UTC), `project_root`, `data_dir`, `git {commit, dirty, dirty_digest, dirty_files}`, `index {state, detection, message, ...}` (health assessment without the changed-path list).
- `summary` — `findings_total`, `by_type {dead_code, dead_code_uncertain, framework_usage, read_write_asymmetry, config_unbound, config_bound_but_unread}` (only the types in scope are populated; `findings_total` is the number of listed findings including positive `framework_usage` findings — they are never dead-code candidates), plus per-audit details: `dead_code` (the MCP `detect_dead_code` summary), `framework_usage_total` (3.2.0), `half_wired {components_total}`, `config` (the MCP `audit_config_tree` summary).
- `findings[]` — `{id, type, name, qualified_name, file, line, confidence, reason, verify_commands[], evidence[], details}`; one entry per candidate/target, with the raw MCP item preserved under `details`.
- `evidence[]` — flattened `{finding_id, type, file, line, role, location}` with `location` formatted as `file:line` (`role` is e.g. `definition`, `usage_sample`, `write_method`, `read_method`, `prod_call`, `occurrence`).
- `verify_commands[]` — de-duplicated commands collected from all findings, in order.
- `coverage` — `dead_code {statement, include_fields, include_uncertain, usage_evidence_complete, usages_indexed, ast_usage_version, usage_status}`, `half_wired {statement}`, `config {statement}` for the audits in scope (3.2.0 adds the calibrated-rule notes to the `dead_code`/`half_wired` statements).
- `limits[]` — human-readable coverage limits and caveats (always includes a "static candidates are not proof" note; flags a stale index when applicable). Audits are static: reflection, dynamic proxies, SpEL/EL, templates, generated code and unindexed external callers are out of scope, so verify every candidate before deleting or changing code.

The Markdown report contains the same data as headings `摘要`, `发现`, `证据表（file:line）`, `核实命令（全部去重）`, `coverage（覆盖范围）` and `limits（限制）`. A stale index is still audited; `limits` then notes the state, and re-running `reindex` first is recommended.

---

## MCP Tools (34 tools in full profile; 6 task facades in core profile)

When running as an MCP server, Java Code Indexer exposes these tools:

### Core Tool Profile (3.0.0): 6 answer-first task facades

Since 3.0.0, the `tool_profile` setting (`config.yaml` root `tool_profile` or the `JINDEX_TOOL_PROFILE` environment variable) selects the MCP tool surface:

**3.3.0 token economy on the core facades (defaults tightened, opt-in to broaden):** facade `limit` now defaults to **5** (max 200), and the brief response byte budget defaults to `min(server max_result_bytes, 12288)` — pass an explicit `max_result_bytes` or `detail=full` / `verbose=true` to widen it. Every facade accepts `summary_only=true`; see **3.6.0** below for its current envelope and count semantics. Brief responses carry `verify` (up to two next-step commands: `git grep -n -F '<symbol>'` and `read <file>:<line>`), and `index.fresh` / `index.negative_claim_safe` (false while rebuilding or when stale) gate negative claims. The legacy `full` profile contract and its 32/34 tool count are unchanged.

**3.6.0 evidence-first and interpretable audits (backward-compatible):**
- `jcode_config` `trace`: brief `evidence[]` now includes matching bindings with `file`, `line`, `field_path`, `matched_key`, `match_type` (`exact`, `parent_prefix`, `child_binding`) and a readable `note`; answer/report summarize `bindings_by_match` and `value_reads_note`, and answer includes a complete field-path example when a field binding matched. `field_path` is the full qualified name of the owning `FIELD` symbol (e.g. `com.example.CacheProperties.redis`, never the field name appended twice); an `Environment` read is owned by a `METHOD`, so it carries only the owning method's qualified name and never invents a field path. `parent_prefix` means the query is a child key and the binding is on a parent configuration object; it is **not** proof that the leaf key exists as a separate field. `value_reads=0` means only “no statically resolvable `@Value` read found”, not “unused”.
- `jcode_audit`: every candidate has stable `reason_code`/`reason_label`, `review_priority`, `review_bucket` (`likely_safe_to_delete` for high-confidence candidates — still verify before deletion, `needs_review` for medium, `probably_still_used` for low/uncertain/framework items) and a human-readable `confidence_reason`. `report.summary` / `counts` include reason distributions for dead code and uncertain items, `uncertain_top_reasons`, `uncertain_top_reason_share`, filter echo, and filtered-out totals. Pass `min_confidence: "medium"|"high"` and/or `reason: "<stable_code>"` to filter both candidates and expanded uncertain items; invalid confidence returns `invalid_min_confidence`.
- `jcode_routes`: route evidence includes `http_method`, `full_path`, `java_method`, `handler`, `controller`, `signature`, `parameters` and `return_type`; same-controller routes are distinguishable by handler instead of sharing the request DTO/controller name. Index rebuild is required for old rows to store `api_routes.symbol_id` as the handler method, while reads still tolerate legacy indexes.
- Zero-result `answer` states whether the result is safe as negative evidence and why (`fresh` plus complete AST usage). Stale/incomplete indexes explicitly say the zero result is unreliable and to check `jcode_index(status)` first.
- `summary_only=true`: the envelope contains only `answer`, `counts`, `verify`, `next`, `index`, optional `index_notice`, `truncated`, `expanded:false`, `detail_omitted:true`; no `evidence`, `report` or detail list. In `counts`, `returned` is always `0`, `expanded` is `false`, `has_more` and `total` are the matched-results ledger, and a `note` explains expansion; `truncated/pagination` are not exposed as if rows had been returned. Small aggregate distributions and `filters` stay in counts. A `next.cursor` returned by `summary_only` resumes at the same offset when `summary_only` is removed, and projection flags (`brief`↔`verbose`, `summary_only`) do not invalidate a cursor; changing query filters still fails with an explicit cursor mismatch error. `index_commit_line` now says `无脏文件摘要（不适用或未知）` or `脏文件数未知/摘要 <digest>` instead of `? 个`.

- `full` (default): the legacy tools described below are unchanged (32 tools in single-project mode; `list_projects` / `search_all_projects` are added in multi-project mode, 34 total). Calling a `jcode_*` facade returns `tool_not_available_in_full_profile`.
- `core`: `tools/list` exposes exactly six task facades and the legacy tools (including `search_code`) are rejected with `tool_not_available_in_core_profile`.

| Facade | `mode` values | Underlying tool(s) |
|---|---|---|
| `jcode_impact` | `references` (default), `implementations`, `overrides`, `tests` | `find_references` / `find_implementations` / `find_overrides` / `find_related_tests` |
| `jcode_routes` | (list/lookup; no mode) | `find_api_routes` |
| `jcode_beans` | `dependencies` (default), `dependents`, `conditional`, `by_annotation` | `get_bean_dependencies` / `get_bean_dependents` / `find_conditional_beans` / `find_by_annotation` |
| `jcode_config` | `trace` (default), `bindings`, `audit` | `trace_config_key` / `find_config_bindings` / `audit_config_tree` |
| `jcode_audit` | `dead_code` (default), `half_wired`, `all` | `detect_dead_code` (plus `audit_config_tree` unread total for `half_wired`) |
| `jcode_index` | `status` (default), `reindex` | `index_status` / `reindex` (async, returns `job_id`) |

Every facade call accepts `limit` (default 10), an opaque `cursor`, `verbose`, `detail` (`brief` default / `full`), `max_result_bytes`, `fields` and (multi-project) `project`; mode-specific inputs such as `name`, `symbol_name`, `bean_name`, `config_key`, `http_method`, `include_uncertain`, `export` mirror the underlying tools.

The default `brief` response is a fixed envelope:

```json
{
  "answer": "one-line conclusion",
  "evidence": [{"file": "src/main/java/A.java", "line": 42, "symbol": "foo", "kind": "CALL", "note": "optional"}],
  "next": {"cursor": "opaque-token"} ,
  "index": {"state": "fresh", "commit": "abc1234", "head": "abc1234", "committed_line": "index commit abc1234 vs current HEAD abc1234"},
  "truncated": false,
  "report": {"summary": {}, "total": 15, "pagination": {}}
}
```

- `evidence` has at most 5 entries from the current page; `next` is `null` on the last page; `truncated` is true when more pages remain or the byte budget stopped the page.
- Pass `next.cursor` back verbatim with unchanged query arguments to fetch the next page; a cursor is bound to the facade name and a hash of the canonical query arguments, and reusing it with another tool or changed filters is rejected. Cursors are stateless (offset encoded), so results are stable as long as the index is not rebuilt between pages.
- `verbose: true` (or `detail: "full"`) returns the complete underlying shaped result (lists, pagination, summary) together with the envelope fields.
- `jcode_audit` `mode: "half_wired"` lists the read/write asymmetry report and additionally reports `config_bound_but_unread_total` / a 10-item sample in `report`; `mode: "dead_code"` or `"all"` summarizes dead-code candidates, uncertain, framework usage and read/write asymmetry in `report.summary`.
- `jcode_index` is for UI/automation: `status` returns the raw index status inside `report` (plus the envelope and `index.committed_line`); `reindex` is asynchronous and returns the `job_id`.
| Tool | Description |
|------|-------------|
| `find_symbol` | Find symbols (class/method/field) by name, `*` wildcard supported |
| `find_references` | Find references with evidence: index format 4 resolves AST usages (`symbol_usages`) at query time, so each reference carries `ref_kind`, `receiver_type`, `arg_count`, `caller_symbol`, `resolution` (`exact`/`ambiguous`), `basis` and `scope` (`production`/`test`); overloads are narrowed by receiver type and argument count. Old indexes fall back to name-level `code_references` (`evidence_mode: "code_references"` + `notice`) |
| `get_call_graph` | Method call graph — callers, callees, or both. Name-level edges for `this::method` references and calls inside lambdas, with `match_mode` / `coverage` / `notice`. Supports `filter` (all/project/jdk) and `limit` parameters |
| `search_code` | Search indexed symbols/chunks **and workspace text files** (default `source:"all"`): plain substring, `*`/`?` wildcard, or Java regex; path `include`/`exclude`, offset/limit paging, `file:line` + column for text matches, `production`/`test` labels, `by_scope`, `sources` and `workspace_scan` scan statistics |
| `get_file_info` | File details: symbols (with qualified_name), code chunks, call relationships |
| `search_config` | Search config files (YAML / Properties / .env) |
| `find_dependencies` | Search project dependencies (Maven / Gradle / Ant Ivy) |
| `health` | Server health check with status, per-project statistics + index readiness (`state`, `indexing`, `notice`, `index_notice`) and top-level `ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects` |
| `list_projects` | List projects with index readiness fields (`state`, `indexing`, `notice`, …) plus `ready` / `not_ready` counts (multi-project mode only) |
| `search_all_projects` | Same engine and result structure as `search_code`, across projects (multi-project mode; same parameters, per-project `limit` default 10); unready projects carry `index_notice`, per-project failures appear in `errors` |
| `find_implementations` | Find all classes implementing an interface |
| `find_overrides` | Find all method overrides in subclasses |
| `find_usages` | Find all usages of a field/variable |
| `find_annotations` | Find all annotations on a symbol |
| `find_by_annotation` | Find symbols with a specific annotation |
| `find_api_routes` | Find API route mappings (URL → Controller method) |
| `find_route` | Find Controller method by HTTP method + URL path |
| `get_type_hierarchy` | Get complete class inheritance hierarchy |
| `get_bean_dependencies` | Find Bean's dependencies (what it depends on) |
| `get_bean_dependents` | Find Beans that depend on this Bean |
| `find_related_tests` | Find test classes related to source code |
| `reindex` | Trigger full re-indexing in the background; returns `status=accepted` + `job_id` immediately (no MCP timeout). The finished `job` reports `errors`, `warnings` and `ast_usage_pending_files` (Java files whose AST usage extraction failed and will be retried) |
| `index_status` | Index statistics, freshness (`last_indexed_commit` vs `head_commit`, `changed_files`, `state`), AST usage evidence completeness (`ast_usage_version`, `ast_usage_expected_version`, `ast_usage_complete`, `ast_usage_pending_files`, `ast_usage_pending_sample`) and background job progress (`job.status/phase/current/total/errors/warnings/ast_usage_pending_files`) |
| `search_symbols` | Advanced symbol search with kind/annotation filters |
| `get_code_metrics` | Get code metrics (LOC, method/field count) for a class |
| `list_modules` | List auto-discovered sub-modules (auto_discover mode) |
| `find_bean_sources` | Find Bean definition sources (@Bean methods) |
| `find_config_bindings` | Find config bindings by key prefix (`config_prefix`): `@ConfigurationProperties` fields plus `@Value` and `Environment` reads |
| `find_conditional_beans` | List conditional Bean candidates (`@ConditionalOnProperty`, `@ConditionalOnMissingBean`, `@Profile`, …) and evaluate them under `config_overrides` → `present` / `absent` / `unknown`. By default `unknown` is folded to a count; pass `include_unknown: true` to expand its details |
| `trace_config_key` | Trace one config key end-to-end: YAML/Properties/.env definitions → `@ConfigurationProperties` / `@Value` / `Environment` reads, with `file:line` |
| `complexity_report` | Get cyclomatic/cognitive complexity report |
| `detect_dead_code` | Evidence-based audit report. `dead_code[]` holds only symbols with no positive or ambiguous evidence; `uncertain[]` (folded by default) holds ambiguous/test-only/annotation-string/text-only/self/incomplete-index cases; **`framework_usage[]`** (new in 2.7.0, always returned) separately lists framework or reflective usage (Logback XML setters, `@Autowired` fields, record/Jackson/Lombok accessors, config-bound setters) with `category: "framework_or_reflective_usage"`; **`read_write_asymmetry[]`** (always returned) lists half-wired components (production read/write role counts). Items carry `confidence_reason`, `verify_commands` and evidence counters (`evidence.prod_refs`, `evidence.test_refs`, `evidence.last_test`). Parameters: `include_uncertain`, `include_fields`, `export`, plus the common output parameters |
| `audit_config_tree` | New in 2.7.0. Config-tree audit: `unbound_config_keys[]` (YAML/Properties/.env keys that exist but have no `@ConfigurationProperties`/`@Value`/`Environment` consumer) and `bound_but_unread_fields[]` (bound fields with zero production getter/read sites). Static approximation of `NoUnboundElementsBindHandler`; see coverage notes |
| `find_circular_deps` | Detect circular dependencies between classes |

### Unified result protocol (pagination, detail, field projection)

The 26 list-returning MCP tools go through the same output shaper (`OutputShaper`), so callers do not need per-tool
paging code. `search_code` keeps its own `offset`/`limit` slicing and only receives an additional top-level
`pagination` block. `health`, `index_status`, `list_projects`, `list_modules`, `reindex`, `search_all_projects` and
`find_route` (a single object) are returned unchanged.

Common optional parameters (injected into the tool schemas of the shaped tools):

| Parameter | Meaning |
|-----------|---------|
| `offset` | Zero-based start of the page, default `0`; invalid or negative values return a readable `参数无效: offset …` error |
| `limit` | Page size, default per tool (most 20–50, `get_file_info` 200, `find_conditional_beans` 100) and clamped to `max`; when clamped the response carries `limit_clamped: true`. `detect_dead_code` allows up to 500. Non-positive or non-integer values return `参数无效: limit …` |
| `detail` | `compact` (default) truncates string fields named `context` or `content` inside shaped list items to 160 chars and marks the item `context_truncated: true`; it also adds `hint_codes` derived from `notice`/`coverage` text (`index_empty`, `legacy_index`, `indexing`, `coverage_limited`, `name_based_match`, `see_notice`). `full` returns original values and no `hint_codes`. Not applied to `search_code` |
| `fields` | Projection whitelist as a string array or comma-separated string, e.g. `fields: "name,file,line,confidence"`. Identity keys (`id`, `name`, `qualified_name`, `file`, `line`, `from_file`, `from_line`, `method`, `config_key`, `field_name`, `http_method`, `path`) are always kept. Unknown names fail fast with `invalid_fields: …` listing the available fields. Not applied to `search_code` |
| `max_result_bytes` | Soft byte budget for the serialized list items (after projection), default from `config.yaml`'s root `max_result_bytes` (default `32768`; the loader clamps it to `1024..524288`). A per-call value must be an integer in `1024..524288`, otherwise a readable error is returned. At least one item per list page is always returned, so a page never stalls. Not applied to `search_code` |

Response contract for shaped tools:

- **Single-list tools** expose `total`, `offset`, `limit`, `returned`, `has_more`, `next_offset`, `stop_reason`
  (and `limit_clamped: true` when clamped) at the top level. Pass `next_offset` as the next `offset` while
  `has_more` is `true`. When the page is the last one, `has_more` is `false`, `next_offset` is `null` and
  `stop_reason` is `null`. Otherwise `stop_reason` is `limit` (more pages by count) or `byte_budget` (stopped by
  `max_result_bytes`).
- **Multi-list tools** — `get_call_graph` (`callers`/`callees`), `detect_dead_code` (`dead_code` + `uncertain`
  when expanded), `trace_config_key` (`config_entries`/`bindings`), `get_file_info`, `get_type_hierarchy` — keep the
  same fields at the top level (top-level `next_offset` = `offset` + the smallest advance among lists that still
  have more, so a byte-limited list is never skipped) and additionally return
  `pagination: { <list>: { offset, limit, total, returned, has_more, next_offset, stop_reason } }` per active list.
  Top-level `has_more` is true when any list has more; top-level `stop_reason` is `byte_budget` if any list stopped
  on budget, otherwise `limit`.
- `search_code` returns `pagination { symbols, chunks, matches }` with the same per-list keys, plus top-level
  `has_more`, `stop_reason`, `limit_clamped` and `hint_codes`.
- `total` keeps the tool's count semantics: for single-list tools the length of the full result before paging; for
  `get_call_graph` callers + callees; for `detect_dead_code` the candidate count (excluding folded uncertain
  entries, whose count stays in `summary.uncertain_total`); for other multi-list tools the sum of active list
  totals. Inner `pagination.<list>.total` is always that list's own total.
- `summary.returned` / `summary.truncated` describe the current page of the first list (`dead_code` for
  `detect_dead_code`): `truncated = max(0, total_candidates - offset - returned)`, i.e. the `dead_code[]`
  candidates beyond this page. `trace_config_key`'s `config_entries_returned` / `bindings_returned` are
  recomputed per page. For `detect_dead_code`, `total`, `summary.total_candidates`, `summary.returned` and
  `summary.truncated` all refer to `dead_code[]` only; uncertain entries have their own `summary.uncertain_total` /
  `summary.uncertain_by_reason` counters and a separate `pagination.uncertain` entry when expanded.
- `detail` and `fields` are applied after pagination; they never change `total`/`returned`/`has_more`.
- For `find_conditional_beans` the `present` / `absent` / `unknown` name arrays are regenerated from the current
  page's `beans[]`; `summary.unknown_total` / `unknown_folded` keep reporting the full count.

### get_call_graph Parameters

```json
{
  "method_name": "com.example.Service.save",
  "direction": "both",           // "callers" | "callees" | "both"
  "filter": "project",           // "all" | "project" | "jdk"
  "limit": 50                    // max results per direction
}
```

### get_call_graph Callee Type Inference

For method calls that cannot be resolved, the system automatically infers the type and returns a `type` field:

| Type | Description |
|------|-------------|
| `JDK` | JDK standard library methods |
| `VARIABLE_METHOD` | Variable method calls |
| `STATIC_METHOD` | Static method calls |
| `OPTIONAL` | Optional operations |
| `STREAM` | Stream operations |
| `RECORD_ACCESSOR` | Record accessors |
| `UNKNOWN` | Cannot be inferred |

### get_call_graph Coverage and Match Modes

- **Lambdas**: calls written inside a lambda body are attributed to the enclosing method that defines the lambda
  (e.g. `run()` containing `repo.stream().forEach(v -> this.handle(v))` yields the edge `run → handle`).
  This is a static ownership edge, not a runtime call-stack claim.
- **Method references**: `this::handle` is stored as a name-level edge with `kind: "method_reference"`.
- **Same-file resolution**: bare `method()` and `this.method()` calls inside a method body are resolved to the unique
  method symbol of the same name in the same file; chain/variable calls (`repo.save(...)`) stay name-level and are never
  guessed into a declaration.
- **`match_mode`**:
  - `exact` — callers/callees were found by exact qualified name;
  - `loose_name_only` — no exact record, fell back to simple-name matching (e.g. method-reference edges). Every loose item
    carries `match: "unresolved_name_match"` and the response carries a `notice`;
  - `none` — nothing recorded. An empty result comes with a `notice` stating that it does **not** prove there is no caller
    (the index may be stale, or the edge may be dynamic/reflection-driven).
- **`coverage.complete` is always `false`**: resolution is name-based and partial. `coverage.includes` lists what is
  covered, `coverage.limitations` lists what is not (polymorphism not expanded to implementations, overloads share one
  qualified name, reflection/string-concatenated/dynamic calls produce no edges, lambda bodies are not attributed to the
  callback executor). Use grep / runtime verification for conclusions that depend on those cases.
- `callees[]` items carry `kind` (`method_call` | `method_reference`) and `resolved_file` (whether the callee file could be
  linked by the same-file resolution or a stored qualified name).

### search_code

```json
{
  "query": "createOrder",
  "regex": false,
  "include": "src/main/**,**/*Service.java",
  "exclude": "**/generated/**",
  "source": "all",              // "all" (default) | "index" | "files"
  "offset": 0,
  "limit": 20
}
```

- **Scope is no longer limited to the index.** The default `source: "all"` searches the index (symbols + code chunks)
  **and** walks the workspace, scanning the text of files by path filters. It works even when the project is unindexed
  (empty index) or when the queried text lives in a file type the indexer does not parse (`.md`, `.sql`, `.json`,
  `.txt`, `.xml`, shell scripts, …). `source: "index"` searches only the index; `source: "files"` searches only
  workspace text files. Any other value is an error (`source 只能是 all、index 或 files`).
- **What workspace text scanning covers**: all regular files under the project root accepted by `include`/`exclude`.
  By default the walk honors the repository's `.gitignore` files (root and nested `.gitignore`, negation `!`, anchored
  and directory-only rules, plus `.git/info/exclude`), always skips `.git/`, `.jindexer/` and the always-excluded
  directories below, and applies the configured `exclude_patterns`. `include_patterns` limits what the **indexer**
  stores, not what text search can read — so YAML/XML/docs/scripts still match. Set `respect_gitignore: false` in
  `config.yaml` to search ignored paths (for example `innerdoc/` or generated modules); `include`/`exclude` narrow the
  scope further. The effective rules are echoed in `search_scope`. Files larger than **2 MB**, binary files (NUL byte in the first 8 KiB)
  and unreadable files are skipped and counted in `workspace_scan`. To keep a single call bounded, scanning stops after
  **50,000 files** or **512 MB** of file content; when a limit is hit `workspace_scan.truncated` is `true` and
  `stop_reason` is `max_files` or `max_total_bytes` (an unreadable directory makes it `walk_error`; normal completion is
  `none`). These are hard limits, not an indication that no further matches exist — narrow `include`, or page through
  with `offset`.
- **Modes** (`mode` in the response): `substring` (default; case-insensitive literal text for workspace files),
  `wildcard` (`*` = any character sequence, `?` = exactly one character; every other character is literal) and `regex`
  (`regex: true`; Java regular expression, case-sensitive partial match — use `(?i)` for case-insensitivity; an invalid
  pattern is reported as an error). Index entries: chunks are matched on `content`, `name`, `className`, `packageName`
  and `signature`; symbols on `name`, `qualifiedName` and `signature`. Workspace files are matched against their raw
  UTF-8 text (a cross-line regex match is attributed to the line where the match starts).
- **Path filters** (`include` / `exclude`): comma, Chinese comma, semicolon or newline separated patterns, OR within
  each list; `exclude` wins over `include`. A pattern without `*`/`?` is a case-insensitive relative-path substring.
  A wildcard pattern without `/` matches the file name only (`*.java`, `OrderService*.java`). A pattern containing `/`
  is matched against the full relative path from the project root: `*` stays inside one path segment, `**` crosses
  directories and `**/` also matches zero directories (`src/main/**`, `**/OrderService.java`). These directories are
  always excluded, even when an `include` pattern would match them: `target`, `build`, `.git`, `node_modules`,
  `.jindexer`, `.idea`. Path filters are relative to the project root; the implicit exclusion patterns only apply to
  those directories under the root (and at any nested depth).
- **Paging**: `offset` (default 0, negative is an error) and `limit` (default 20; values above 200 are clipped to 200;
  `<= 0` is an error). The same `offset`/`limit` window applies **independently to each of the three lists**
  (`symbols`, `chunks`, `matches`), so one `source: "all"` page returns at most `3 * limit` items (`2 * limit` for
  `source: "index"`, `limit` for `source: "files"`). Use `next_offset` as the next `offset`; it is omitted when there
  are no more pages.
- **Output**:
  - `symbols[]` (`name`, `qualified_name`, `kind`, `file`, `line`, `file_line`, `scope`, `highlights`) and
    `chunks[]` (`file`, `name`, `type`, `line`, `file_line`, `scope`, `highlights`) — from the index only.
  - `matches[]` — workspace text hits: `file` (relative path), `line` (1-based), `column` (1-based), `file_line`
    (`"path:line"`), `scope` (`production` | `test`), `text` (trimmed source line, leading indentation kept, trailing
    whitespace removed, truncated to 300 chars with `…`; at most one match per line).
  - Note: `total_matches` counts **matching lines** (at most one per line), not every occurrence inside a line.
  - `total` (sum of `total_symbols` + `total_chunks` + `total_matches`, everything matched before paging),
    `total_symbols`, `total_chunks`, `total_matches`, `offset`, `limit`, `returned` (sum), `returned_symbols`,
    `returned_chunks`, `returned_matches`, `has_more`, `next_offset`, `by_scope { production, test }` (counts over
    **all** hits of all three kinds, not only the returned page), `mode`, `scan: "local_scan"`, `query_time_ms`,
    `sources` (which corpora contributed: `["index","files"]` for `all`, one of them otherwise), `source`.
  - `workspace_scan { files_scanned, files_skipped_large, files_skipped_binary, files_skipped_unreadable,
    bytes_scanned, truncated, stop_reason }`.
  - `search_scope { gitignore_applied, config_exclude_patterns, include_patterns_applied_to_text_scan, note }` —
    the effective scope used for the workspace walk (`.gitignore` on by default; `include_patterns` do not restrict
    text search).
  - `highlights` are exact character offsets only for literal substring queries and only for index entries; they are
    absent/empty for wildcard/regex queries and never present on `matches`. For text matches rely on `line`/`column`.
  - `index_notice` — attached when the index is empty/stale/legacy or a reindex job is running; it describes the
    **index**, not the workspace scan (text matches are still valid in that case). Index-derived totals may be 0 or
    incomplete while `matches` is non-empty.
- `scope` / `by_scope` are classified heuristically from the path and file name (test directories such as `test`,
  `tests`, `__tests__`, `testFixtures`, `src/it`, `androidTest`, plus names like `*Test`, `*Tests`, `*IT`, `*Spec`,
  `test_*`), not from build metadata. Text matches that belong to build metadata, generated output, or third-party
  directories outside the defaults are not classified further.
- `search_code` scans the index locally with the in-memory engine (not FTS5) so `total` and paging are exact but a
  large repository is scanned on each call. `search_all_projects` uses **the same engine and result structure** per
  project. The CLI `search` command still uses the FTS-based path.
- Workspace text scanning is a plain text search, not a semantic or binary search: it does not decode other encodings
  than UTF-8 (invalid bytes are replaced), ignores symbolic-linked directories, does not search inside archives, jars,
  compressed or binary files, and may miss matches in very large or truncated repositories. It follows `.gitignore`
  by default (`respect_gitignore: true`); gitignored or `exclude_patterns`-excluded paths are reported nowhere except
  as absent from `workspace_scan.files_scanned`, so verify with `git grep`/IDE search when the scope itself matters.
- Results describe the current state: if the response carries `index_notice` (empty/stale/legacy index or a job in
  progress), check `index_status` and reindex before trusting an empty result; if `workspace_scan.truncated` is true,
  the text result is partial.

### Async reindex and Index Freshness

`reindex` now returns immediately:

```json
{ "status": "accepted", "job_id": "3f0c…", "project": "backend", "message": "…请调用 index_status 轮询进度…", "poll_with": "index_status" }
```

Poll `index_status` (optionally with `job_id`) until `job.status` is `succeeded` or `failed`. Calling `reindex` again
while a job is active reuses the running job. Progress notifications (`notifications/progress`) are also sent when a
progress token is provided. Startup auto-index: when the MCP server starts with `auto_index_on_start: true` (default) and
the index is empty, a background index job is triggered automatically.

`index_status` reports freshness:

| Field | Meaning |
|-------|---------|
| `last_indexed_at` / `last_indexed_at_iso` | When the index was last written: raw epoch millis (`unknown` if never) and its ISO-8601 form |
| `last_indexed_commit` / `head_commit` | Indexed commit vs. current `HEAD` (read from `.git` without the git binary) |
| `index_worktree_digest` / `current_worktree_digest` | SHA-256 (first 16 hex chars) of the sorted dirty-worktree path list recorded at index time vs. now: modified, staged, deleted and untracked files (`git status --porcelain=v1 --untracked-files=all`). `null` for non-git projects or indexes without the record |
| `indexed_worktree_dirty_files` / `current_worktree_dirty_files` | Number of dirty-worktree entries when indexed vs. now (the digest covers path names only, not file contents; a clean tree has `null` digest and `0` dirty files) |
| `index_commit_line` | One-line freshness text (`索引对应提交 <short> vs 当前 HEAD <short>`, plus dirty-worktree digest wording when applicable). Attached at top level to query tool results that carry a top-level `project` field, and returned at top level by `index_status`; `health` exposes it inside `health.project_stats[]` / `health.index_notice`. Status/control tools (`health`, `index_status`, `list_projects`, `list_modules`, `reindex`, `search_all_projects`) do not go through the generic notice decorator; non-git projects omit/null the git fields |
| `changed_files` / `changed_paths_sample` | Count (and up to 10 example paths) of index-relevant files changed: `git diff --name-only` between the recorded commit and `HEAD` when they differ, plus files whose mtime is newer than `last_indexed_at`. `null` when meaningless/unavailable (e.g. `git` executable missing while commits differ, or empty index) |
| `detection` | How freshness was determined: `none` (empty index) · `legacy` (index created by an older index format) · `scope_changed` (effective scan scope differs from the indexed fingerprint) · `worktree_changed` (same `HEAD` but the dirty/untracked path digest changed: uncommitted edits, staged/deleted files, stash/pop, new untracked files) · `git_commit_and_mtime` (git project with a recorded commit; when the recorded commit differs from `HEAD` — branch switch, merge, rebase or new commits — `state` is `stale` and the message says 索引落后于 git HEAD) · `mtime` (no recorded commit; working-tree mtime only) · `unknown` (index lacks `last_indexed_at`) · `config_error` (scan-scope config is invalid; last valid scope kept) · `error` |
| `state` | `empty` (0 symbols and 0 files) · `stale` (legacy format, missing timestamp, scan scope changed, commit behind `HEAD`, dirty-worktree digest changed, or files modified after indexing) · `fresh` · `unknown` (assessment failed or scan-scope config invalid) |
| `indexing` | Whether the `Indexer` is currently writing or a background reindex/refresh job is queued or running. While true the reported `state` is never `fresh` (see the consistency note below); `refreshing` in `index_status` is the same boolean |
| `notice` | Human-readable warning when the index is empty/stale; empty results returned in that state are not evidence of “no references / no calls” |
| `job` | Latest (or requested) background job: `status`, `phase`, `current`, `total`, `error`, … |
| `scope_fingerprint` / `current_scope_fingerprint` | SHA-256 (`scope-v1:…`) of the scope the index was built with vs. the effective scope now (include_patterns, exclude_patterns, respect_gitignore, effective `.gitignore` / `.git/info/exclude` content) — `null` when never recorded |
| `storage` | Live SQLite metrics: `dbBytes`, `walBytes`, `shmBytes`, `totalBytes` (sum of the three), `pageSize`, `pageCount`, `freelistPages`, `freeBytesEstimate` |
| `maintenance` | `{state, last}` — `state` is `idle` or `checkpointing`; `last` is the most recent maintenance receipt or `null` |

Notes:

- When `HEAD` differs but the commit diff cannot be computed, `changed_files` is `null` and `state` is `stale`
  (freshness cannot be confirmed). A non-git project is judged by mtime only (`detection: "mtime"`).
- **Commit vs. worktree (2.7.0)**: every index records `last_indexed_commit`, `worktree_dirty_digest` and
  `worktree_dirty_files`. A different `HEAD` (branch switch / merge / rebase / new commit) reports `stale` and the
  `index_commit_line` is attached to query results (see the field table; `health` carries it in `project_stats[]` / `index_notice`); the same `HEAD` with a different dirty/untracked path digest
  reports `stale` with `detection: "worktree_changed"`. The digest covers path names only, not file contents; ignored
  untracked files are not reported by `git status --porcelain` and therefore do not affect it. On non-git projects or
  an empty index no `git status` runs during assessment (a clean tree records a clean-state marker so a later dirty
  tree is still detected). Legacy indexes lack the worktree fields (`null`); reindex once to start tracking them.
- Auto-index on startup only triggers for projects whose index is **empty** (0 symbols and 0 files). Stale/empty/legacy
  indexes are reported by `index_status` / tool notices and, with `auto_refresh` (default `true`, 3.1.0), MCP query
  tools schedule a non-blocking background refresh (see Configuration; incremental when possible). Explicit `reindex`
  still works as before.
- The per-project `health` object contains the same freshness fields plus `last_indexed_commit_short`,
  `head_commit_short` and `message`.
- **Legacy indexes** written by an older format (`index_format_version` missing or lower than `4`) are reported as
  `state: "stale"`, `detection: "legacy"`. An index built by 2.4.0 or earlier lacks the scan-scope fingerprint, so it
  reports `scope_fingerprint: null`; indexes from 2.2.0 and earlier also lack conditional-assembly, config-binding and
  method-reference call data. Indexes from 2.5.0 or earlier (format < 4) have no `symbol_usages` table content:
  `find_references` falls back to name-level `code_references` (`evidence_mode: "code_references"`, with a `notice`)
  and `detect_dead_code` falls back to the `calls` table + stored references (reported in its `coverage`/`notice`).
  Run a full `reindex` once: incremental indexing does not backfill them, and format 4 AST usage evidence
  (receiver-type/arity-resolved `exact`/`ambiguous` references) only becomes available after a full rebuild.
  (`INDEX_FORMAT_VERSION` is `4` in `Indexer`; `symbol_usages` is created on existing databases by a
  `CREATE TABLE IF NOT EXISTS` migration.)
- **Scan-scope changes**: changing `include_patterns`, `exclude_patterns`, `respect_gitignore`, or the effective
  `.gitignore` / `.git/info/exclude` makes `assess` report `state: "stale"`, `detection: "scope_changed"` and a
  `notice` even in a long-lived process (the scope config is re-read from the config file). A full `reindex` re-reads
  the scope and records a new fingerprint. Incremental indexing skips files outside the new scope and cleans removed
  ones, but it does not record a new fingerprint or index files newly entering the scope — run a full `reindex`. An
  invalid scan-scope config (for example a non-list `include_patterns`) gives
  `state: "unknown"`, `detection: "config_error"`, `message` explaining that the last valid config is still in use.
- Index state is cached for about 3 seconds (`IndexHealthAssessor.DEFAULT_TTL_MS`); it is invalidated when a background
  job finishes. Empty/stale/legacy notices are attached as `index_notice` to query tool results that carry `project`
  (`health`, `index_status`, `reindex`, `list_*` and `search_all_projects` are excluded; `search_all_projects` attaches
  an `index_notice` to each **unready project's own entry** instead).
- **Freshness vs. in-progress consistency (3.4.1)**: an index is never reported as `fresh` while it is being indexed or
  refreshed. `IndexHealthAssessor.assess(indexing=true)` downgrades a cached `fresh` snapshot to `state:"stale"`,
  `detection:"indexing"` for that response only (the underlying cache is not polluted), and `index_status` aligns the
  health snapshot with the selected job before answering: an active job forces `assess(true)`, while an activity flag
  that vanished before the job became terminal triggers a re-assessment. `state`, `indexing` and `refreshing` in
  `index_status`, `health.project_stats[]`, `list_projects`, `index_status.health`, and the `index` stamp attached to
  query results all come from that one assessment, so callers never see `state:"fresh"` together with
  `indexing:true`/`refreshing:true`. After the job reaches a terminal state (`job.status` is `succeeded` or `failed`),
  the next read converges to `fresh` with `indexing:false`/`refreshing:false` (when the index is actually fresh).
  Poll `job.status` for task completion rather than treating `state != "fresh"` as a manual-intervention signal.
- **Readiness aggregation for panels**: `health.project_stats[]` entries and each `list_projects.projects[]` entry carry
  `state`, `indexing`, `last_indexed_commit`, `head_commit`, `changed_files`, `detection`, `index_format_version`,
  `notice` and (when a notice is needed) `index_notice`. `health` additionally exposes top-level `ready_projects`
  (`state == "fresh"` and not indexing), `empty_projects`, `stale_projects` and `indexing_projects`; `list_projects`
  exposes `ready` / `not_ready`. A project in `empty`/`unknown`/`stale` or with an indexing job is **not** ready —
  empty structural results from it must not be read as “nothing found in the code”.
- **AST usage evidence completeness and retry (2.6.3)**: the indexer records `ast_usage_version` (expected `"1"`)
  after every run once it has *attempted* AST usage extraction for all Java files, and records Java files that
  failed extraction in `ast_usage_failed_files`. The next incremental or full index re-parses only those failed
  files in addition to changed files, so one broken Java file no longer forces every index run to re-parse the
  whole repository. When all failed files recover, the key is removed. `index_status`/`health` (including
  `health.project_stats[]` and `list_projects` entries) expose `ast_usage_version`, `ast_usage_expected_version`,
  `ast_usage_complete`, `ast_usage_pending_files` (count) and `ast_usage_pending_sample`. A missing version
  reports `state:"stale"`, `detection:"ast_usage_missing"`; a version mismatch or pending files report
  `state:"stale"`, `detection:"ast_usage_incomplete"`. An empty `symbol_usages` table on a healthy project is
  **not** treated as incomplete. Java parser read/parse errors are aggregated into `IndexResult.errors` /
  `job.errors`; non-Java parser errors go to `IndexResult.warnings` / `job.warnings`.

### Local Index Control Plane (HTTP, for editor/plugin panels)

When the MCP server starts it also opens a loopback-only HTTP control plane and writes a discovery file
`<data-dir>/control.json` (the top-level `--data-dir` / `data_dir`, default `<project-root>/.jindexer`). In
multi-project / `auto_discover` mode each project's own database lives in `<module-root>/<data-dir-name>`, but
`control.json` is in the top-level data directory. The control plane is only started in MCP mode (not in CLI
`--index` / `--status` runs), on `127.0.0.1` with an ephemeral port.

```json
{
  "service": "jcodeindex-control",
  "protocol_version": 1,
  "version": "2.5.0",
  "host": "127.0.0.1",
  "port": 51234,
  "pid": 12345,
  "token": "64-hex-chars",
  "started_at": "2026-12-19T09:30:00Z",
  "started_at_ms": 1797672600000
}
```

- `control.json` is written atomically (temp file + move) at startup and removed on a normal shutdown only if it still
  contains this process's token. `token` is a fresh 32-byte random value (64 lowercase hex) per process start and
  `port` is chosen by the OS each start: **re-read the file after every restart**, do not cache the token or port.
  If the file is missing, the MCP process is not running or was started without a data directory.
- **Every** request, including health, must send `Authorization: Bearer <token>` (constant-time comparison; no token in
  query strings or cookies). Missing/invalid token → `401 {"error":"unauthorized",...}`.
- `GET /v1/health` → `{ok:true, service:"jcodeindex-control", version, protocol_version:1, pid, started_at_ms}`.
- `GET /v1/overview` → `{service, version, pid, default_project, total, projects:[…]}`; each entry contains the same
  fields as `index_status` for that project (state, indexing, freshness, job, …) plus `name` and `root`, or `error` if
  assessing that project failed.
- `GET /v1/status?project=<name>&job_id=<id>` → the same fields as the MCP tool `index_status`. `project` may be
  omitted (default project: the project name in single-project mode, or the first configured project in multi-project
  mode); `job_id` may be omitted to get the project's latest job. An unknown `job_id` returns `job:null` plus
  `job_error`; an unknown `project` returns `400 bad_request`.
- `POST /v1/reindex` with an optional JSON body `{"project":"<name>"}` (empty body = default project) → `200`:
  the new job fields at top level with `status:"accepted"`, plus nested `job:{job_id, project, trigger:"control",
  status:"queued|running", phase, current, total, started_at, finished_at, duration_ms, files_processed,
  files_updated, symbols_count, error}`, `message`, `poll_with:"index_status"`. Top-level `status:"accepted"` only
  means the request was accepted — **poll `job.status` (or `GET /v1/status` / MCP `index_status`) until it becomes
  `succeeded` or `failed`**. It is asynchronous and never blocks for the indexing duration.
- `POST /v1/refresh` with the same optional body is the **policy-aware refresh** for the plugin/panel background loop.
  The caller does not decide why an index is stale: core evaluates freshness and answers with `status`:
  `accepted` (a background job was submitted, with `mode:"incremental"|"full"`, `decision:"incremental_refresh"|"full_rebuild"`,
  `changed_files`, `job_id` and nested `job`), `fresh` (`decision:"noop"`, no job), `already_running`
  (`decision:"already_running"`, reusing the active job or reporting the running indexer), `cooldown`
  (`decision:"cooldown"`, `retry_after_ms`), `disabled` (`decision:"auto_refresh_disabled"` when `auto_refresh=false`),
  or `manual_attention_required` for `unknown`/`error`/`config_error`. Accepted jobs use trigger `control_refresh`
  and follow the same single-flight, cooldown and incremental-first rules as entry-time `auto_refresh`. This endpoint
  never turns a non-fresh index into an unconditional full rebuild; explicit force rebuilds keep using `POST /v1/reindex`.
- `POST /v1/maintenance` with a JSON body `{"action":"checkpoint_truncate"}` (optional `"project":"<name>"`, default
  project when omitted/empty) → `200`: the receipt fields at top level plus `"project"`: `action`, `trigger:"manual"`,
  `status` (`done` | `partial` | `failed`), `busy`, `logFrames`, `checkpointedFrames`, `durationMs`,
  `before`/`after` (`{dbBytes, walBytes, totalBytes}`), `reclaimedBytes` (`before.totalBytes - after.totalBytes`),
  `finishedAt`, `message`. `checkpoint_truncate` is the only supported action; an empty body, missing/non-string
  `action`, or unsupported action gives `400 bad_request`. While the project is indexing or another maintenance action
  holds the same lock, the endpoint returns `409 {"error":"project_busy","status":"busy","message":"…"}` immediately.
  `status:"partial"` means `PRAGMA wal_checkpoint(TRUNCATE)` could not checkpoint every frame (e.g. a reader holds a
  snapshot) — the database is still valid; retry when the project is idle.
- Body limit is 256 KiB (`413 payload_too_large`); malformed JSON, a non-object body or a non-string `project` gives
  `400 bad_request`; wrong method `405 method_not_allowed` with `Allow`; unknown path `404 not_found`; unexpected
  failure `500 internal_error`. All responses are JSON (`application/json; charset=utf-8`) with
  `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`. Errors have `{"error":"<code>","message":"…"}`.
- The control plane shares the **same in-process job table and Indexer lock** as MCP `reindex` / `index_status`: a
  `POST /v1/reindex` for a project that already has an active job returns that same job instead of starting a second
  one, and `index_status`/`/v1/status`/`/v1/overview` all report it. CLI processes (`--index`) are separate processes
  and their locks do not coordinate with either the job table or MCP indexing.
- **Status consistency (3.4.1)**: `GET /v1/status`, `GET /v1/overview` and MCP `index_status`/`health`
  answer from the same aligned snapshot, so `state`, `indexing`, `refreshing` and `job.status` cannot contradict each
  other: while a refresh is still finishing (`job.status:"running"`), the project never reports `state:"fresh"`
  (a would-be `fresh` snapshot is reported as `stale` with `detection:"indexing"` and `refreshing:true`), and once
  the job reaches `succeeded` it reports `state:"fresh"` with `indexing:false`/`refreshing:false` when the index is
  actually fresh. `POST /v1/refresh` therefore answers `already_running` for a still-finishing job rather than
  duplicating it. See `doc/plugin-integration-3.4.1.md`.
- `POST /v1/maintenance` uses the same `Indexer` maintenance lock: full `index()` (CLI or background) and explicit
  maintenance exclude each other; a full index that cannot get the lock fails fast with `ProjectBusyException`
  instead of waiting, while incremental indexing (`watch` events) is skipped with a warning. An unexpected failure
  during checkpointing is reported as `status:"failed"` in the receipt and never fails an index job.
- Starting the control plane is best-effort: if it fails (e.g. no data directory), the MCP server logs a warning and
  continues; tools are unaffected.

### Maintenance and storage metrics

- **Workspace-ready impact entry (3.5.0)**: in multi-project mode `project` accepts the configured alias, a configured
  project root (normalized or real path), or a unique relative path suffix/directory name; ambiguous or unknown values
  still fail without falling back. `jcode_impact` adds `mode:"changes"` with optional `base` (default `HEAD`): it reads
  tracked working-tree changes plus untracked non-ignored files, focuses changed source symbols (default 6, max 20,
  up to 50 scanned source files) and reuses precheck summaries. The bounded result reports `changes`, `impacts`, `risks`,
  `verify`, `next_steps`, `counts`, `index`, `truncated` and `next:null`; config/XML-only changes, unindexed files, or
  empty/stale results are not proof of no impact. See `doc/plugin-integration-3.5.0.md`.
- **Project-scoped facades and pre-edit impact (3.4.2)**: in multi-project mode, business tools no longer fall back
  to the first configured project. A missing, `null` or blank `project` fails with `PROJECT_REQUIRED` and the error
  lists the available projects; explicit names still work and single-project mode stays compatible. `jcode_impact`
  accepts `mode:"precheck"` with `name` to return static `references`, `implementations` and `related_tests` summaries,
  `risks`, `verify`, `next_steps` and index/refresh metadata in one call. Compact with `summary_only:true`; precheck is
  non-paginated (`next:null`). Zero results or a stale/refreshing/unsafe index are not proof of no impact: dynamic
  proxies, reflection, runtime wiring and unindexed modules are outside static coverage. For a core-facade first
  query that triggers an incremental auto-refresh with 1–8 changed files, the core waits up to 3 seconds for that job:
  when it succeeds the same response is `fresh`, includes the newly indexed code and omits `index_notice`; on timeout,
  failure or full/large refresh it returns the non-blocking `stale`/`refreshing` view with `job_id` and a notice.
  The task is not cancelled or duplicated after a wait. See `doc/plugin-integration-3.4.2.md`.
- **SQLite write serialization and busy retry (3.4.1)**: the single SQLite connection is shared behind one
  `ReentrantLock`. Statements obtained through `DatabaseManager.getConnection()` hold the lock from creation until
  `close()`; `executeInTransaction` holds it for the whole transaction, rejects nested/re-entrant transactions, and
  retries a `SQLITE_BUSY`/`SQLITE_LOCKED` failure (error code 5/6) after rolling back, up to 3 attempts with 100 ms/
  200 ms backoff. Background reindex jobs that still fail with a busy error are re-run as a whole up to 3 times
  (250 ms/500 ms backoff) while staying `running`, so transient contention no longer fails the job outright.
  Non-busy errors are never swallowed; after retries are exhausted the job fails with the original error.
- **After a full index/reindex** the `Indexer` runs `PRAGMA wal_checkpoint(TRUNCATE)` (best effort) through
  `MaintenanceCoordinator` and returns the receipt as `IndexResult.maintenance`. The MCP `reindex` job keeps it in
  `index_status.maintenance.last` (the job object's `maintenance` field also carries the receipt after success).
- **Incremental indexing never runs a blocking TRUNCATE checkpoint**; it relies on SQLite's
  `PRAGMA wal_autocheckpoint=1000`. This keeps file-watch updates non-blocking when other connections are reading.
- Panel/plugin callers can trigger the explicit compaction via `POST /v1/maintenance` when the project is idle.
  `index_status` exposes `storage` (bytes on disk) and `maintenance` (last receipt); `health.project_stats[]` entries
  carry the same two objects. Use `maintenance.last.after.walBytes` / `reclaimedBytes` to show the result of a cleanup.
- `config.yaml` scan-scope keys are strictly typed: `include_patterns`/`exclude_patterns` must be string lists (or a
  comma/newline separated string) and `respect_gitignore` must be boolean-like (`true`/`false`/`1`/`0`/`yes`/`no`/`on`/`off`).
  Invalid values raise `ConfigException`; `index_status` reports `state:"unknown"`, `detection:"config_error"` and keeps
  the last valid scope until the config is fixed.

### find_conditional_beans (Conditional Assembly Evaluation)

```json
{
  "config_overrides": "jairouter.security.jwt.enabled=false",
  "filter": "jwt",
  "limit": 100
}
```

Output: `assumptions`, `summary {total, present, absent, unknown, returned, truncated, unknown_expanded}`, name lists
`present` / `absent`, and `beans[]` details with each condition's annotation, raw attributes, scope and evaluation reason.
`unknown` details are **folded by default** to keep responses small: `unknown: []`, `unknown_total`, `unknown_folded: true`
and a `hint`. Pass `include_unknown: true` to expand the `unknown` names and details, or provide `config_overrides`
so more `@ConditionalOnProperty` conditions resolve to `present` / `absent`.

- Only `@ConditionalOnProperty` is evaluated deterministically. It supports `prefix`, `name`/`value` (multiple names are
  ANDed), `havingValue` (case-insensitive; empty means “present and not `false`”), and `matchIfMissing`.
- `absent` = the assumed config contradicts the condition; `present` = every condition is provably satisfied under the
  assumptions; everything else is `unknown`.
- **A missing assumption value is `unknown`, even when `matchIfMissing = true`** — the static index cannot tell whether
  Spring would see the property as absent.
- `@ConditionalOnMissingBean`, `@ConditionalOnBean`, `@ConditionalOnClass`, `@ConditionalOnExpression`, `@Profile` etc.
  always yield `unknown` with a reason: they depend on runtime Bean definitions, classpath or active profiles.
- Methods inherit class-level conditions; `@Bean` methods inside a conditional class are listed too.
- Third-party jar auto-configurations and beans registered outside the indexed sources are out of scope. `unknown` never
  means “will be absent” or “will exist”; verify with Spring's conditions report or startup logs when it matters.

### trace_config_key (Config Key Tracing)

```json
{ "config_key": "jairouter.security.jwt.enabled", "limit": 50 }
```

Output:

- `config_entries[]` — definitions in YAML / Properties / `.env` with `key`, `value`, `config_type`, `file`, `line`.
- `bindings[]` — Java bindings/read sites: `@ConfigurationProperties` fields (camelCase → kebab-case), field-level
  `@Value("${key:default}")`, and `Environment`-style receivers named `*env*` calling
  `getProperty` / `getRequiredProperty` / `containsProperty` with a literal key. Items include `config_key`, `field_name`,
  `binding_type` (`ConfigurationProperties` | `Value` | `Environment`), `file`, `line`, and the owner symbol when resolved.
- Keys are compared after Spring relaxed-binding normalization (dots + kebab-case), so `tokenHeaderName` and
  `token-header-name` match. Parent/child keys match by dot prefix (`jairouter.security.jwt` lists its children).
- `.env` keys are approximated by lower-casing and replacing `_` with `.`.
- **Coverage is literal-only**: constant references in `@ConfigurationProperties(prefix = CONST)`, concatenated `@Value`
  expressions, nested placeholders, `@Value` on constructor/method parameters, `java.util.Properties` or custom wrappers,
  and third-party jars are not extracted. The response's `coverage` text says so; verify empty results with grep /
  runtime when the key is critical.

### audit_config_tree (Config Tree Audit, 2.7.0)

`trace_config_key` follows one key end-to-end; `audit_config_tree` sweeps the whole config surface for two shapes:
keys that exist but are never bound, and bound fields that are never read.

```json
{ "limit": 50, "offset": 0, "fields": "key,file,line,reason", "detail": "compact" }
```

Parameters: `project` plus the common output parameters (`limit` default/clamp 50/200, `offset`, `detail`, `fields`,
`max_result_bytes`). The audit always computes both lists and returns them as two paginated lists.

- `unbound_config_keys[]` — config keys present in the indexed `config_entries` (YAML / Properties / `.env`) that have
  **no static binding consumer**. A key is considered consumed when it equals, or is a parent container of, a
  binding key: `@ConfigurationProperties` prefix (plus `prefix.<kebab-case field>` for each declared field),
  literal `@Value("${key}")` and `Environment` literal reads. Keys are normalized (camelCase ↔ kebab-case; `.env`
  underscores are approximated as dots) and grouped before comparison. This is the static counterpart of Spring
  Boot's `NoUnboundElementsBindHandler` failure. Each item: `key`, `normalized_key`, `value`, `config_type`
  (`YAML`/`PROPERTIES`/`ENV`), `file`, `line`, `occurrences`, `locations` (up to 10 `file:line`),
  `confidence: "medium"`, `reason: "no_static_binding_consumer"`, `confidence_reason` (prose) and
  `verify_commands` (`git grep -n -F '<key>'` and the normalized key limited to `'*.java'`).
- `bound_but_unread_fields[]` — `@ConfigurationProperties`-bound fields (`binding_type == "ConfigurationProperties"`)
  with **zero production reads**: no `exact` AST field usage (outside the getter/setter/constructor and same-name
  accessor methods) and no production method usage whose `ref_name` is `getX`/`isX`/`<fieldName>`. Setter calls
  and constructor assignments are excluded. Test files are not counted. Each item: `config_key`, `normalized_key`,
  `field_name`, `binding_type`, `owner_class`, `owner_qualified_name`, `file`, `line`, `getter_names`,
  `field_prod_reads`, `getter_prod_calls`, `confidence: "medium"`,
  `reason: "bound_but_no_getter_or_field_read"`, `confidence_reason` (prose) and `verify_commands`
  (`git grep -n -w -F '<field>' -- '*.java'` and `git grep -n -E '(get|is)<Name>\s*\(' -- '*.java'`).
- Top-level `summary { distinct_config_keys, bindings_total, configuration_properties_fields,
  unbound_config_keys_total, unbound_config_keys_returned, bound_but_unread_fields_total,
  bound_but_unread_fields_returned }`, plus `coverage` and `notice`. Both lists are shaped by the common output
  protocol like any other tool (pagination, `detail: "compact"` truncation of `confidence_reason`/`coverage`,
  `fields` projection). There is no separate export flag on this tool.
- Limitations (stated in `coverage`): the unbound check does not understand `Binder`/whole-`Map`/whole-`List`
  binding, `@ConfigurationPropertiesScan`/constructor binding, third-party auto-configurations, or keys assembled
  from constants. `bound_but_unread_fields` only counts indexed production `exact` field reads and same-name getter
  method usages; reflection, SpEL, templates, Lombok-generated method bodies and unindexed modules are invisible,
  and `getter_prod_calls` is matched by name, not by receiver type. All items are `medium` confidence candidates:
  confirm with `verify_commands` and runtime behaviour.

### Audit Cheat Sheet

Always start with `index_status` (or `health`) and confirm `state` is not `empty`/`stale` and `indexing` is false.
If it is empty or stale, call `reindex` and poll. Then use the structural tools below, and cross-check the listed fallbacks.

| Audit question | Primary tool(s) | Must cross-check (grep / runtime) when… |
|----------------|-----------------|------------------------------------------|
| Where is this text/constant/config key used anywhere in the workspace (including unindexed file types)? | `search_code` (`source: "all"`; narrow with `include`/`exclude`) | `workspace_scan.truncated` is true or the match relies on encodings/archives; cross-check with `git grep` |
| Which endpoint maps to which controller? | `find_api_routes`, `find_route` | routes are composed dynamically / constants in paths |
| Which scheduled tasks exist? | `find_by_annotation` with `Scheduled` | tasks registered programmatically or via third-party jars |
| What calls this method / what does it call? | `get_call_graph` (`callers` / `callees` / `both`) | `match_mode=loose_name_only`, `notice` present, or the edge relies on polymorphism, reflection, or callback timing; `coverage.complete` is always `false` |
| Is this method/field/type used, and by which overload? | `find_references` (index format 4: `resolution` + `basis` + `scope`; use `symbol_id` for overloads) | `resolution: "ambiguous"` (it is not proof of usage), `evidence_mode: "code_references"` (legacy index), or the usage is reflection/dynamic |
| Is this class/method unused? | `detect_dead_code` (check `dead_code`, `uncertain`, `framework_usage`, `read_write_asymmetry`; read `prod_refs`/`test_refs`/`verify_commands`), `find_references`, `get_call_graph` | always for dynamic entry points; `framework_usage[]` means framework/reflective use was already seen (not dead); `usage_index_incomplete` means reindex first |
| Is this component half-wired (readers exist but writer/producer is never called)? | `detect_dead_code` → `read_write_asymmetry[]` (always returned) | roles are heuristic (name + signature); confirm call sites with `verify_commands` and runtime/reflection paths |
| Which Beans would be absent under config X? | `find_conditional_beans` with `config_overrides` | any Bean in `unknown` (especially `@ConditionalOnMissingBean`, `@Profile`, class-path checks) or outside the index (third-party auto-config) |
| Where is this config key defined, bound and read? | `trace_config_key`, `find_config_bindings`, `search_config` | `config_entries`/`bindings` are empty or `coverage` lists a non-literal/indirect read pattern |
| Which config keys are never consumed, or which bound fields are never read? | `audit_config_tree` (`unbound_config_keys`, `bound_but_unread_fields`) | constructor binding, SpEL/dynamic keys, reflective access, map/list element access, Lombok-generated callers |
| Which Bean depends on which? | `get_bean_dependencies`, `get_bean_dependents`, `find_bean_sources` | constructor injection through interfaces / `@Lookup` / programmatic `getBean` calls |
| Which tests cover this class? | `find_related_tests` | non-standard naming conventions |

Golden rule: **an empty structural result is a statement about the index, not about the code**, unless
`index_status` is fresh and the response's coverage says the construct is fully covered. When in doubt, re-run
`reindex`, then confirm with grep or a runtime check.

### Index Scope and `.gitignore`

Full indexing, incremental indexing, stale-file cleanup and `search_code` workspace text scans share one scope:
built-in excluded directories (`target`, `build`, `.git`, `node_modules`, `.jindexer`, `.idea`), then `.gitignore`
rules (root and nested `.gitignore`, `!` negations, anchored and directory-only rules, `.git/info/exclude`), then the
2.7.0 default parse-noise exclusions (`innerdoc/**`, `tmp/**`, `temp/**`, `.tmp/**`, applied together with the
`.gitignore` layer while `respect_gitignore` is true; both the indexer and `search_code` workspace scans see them),
then configured `exclude_patterns`. `include_patterns` only limits which files enter the index; it does not restrict
the `search_code` text scan. `search_code` echoes the effective scope in `search_scope`.

**Non-Java sources are opt-in (2.7.0).** By default only `.java` source files, config files (`.yml`/`.yaml`/
`.properties`/`.env`) and `pom.xml`/`build.gradle`/`build.gradle.kts` are indexed. Kotlin/Scala/Shell scripts inside a
Java repo (for example vendored shell helpers under `innerdoc/`) no longer enter the index and can no longer emit
failed parse items that mark AST evidence as incomplete. Set `index_non_java_sources: true` in `config.yaml` to
restore Kotlin/Scala/Shell indexing. Existing indexes keep previously indexed files until a full `reindex` cleans
them up. `search_code` text scanning still covers any in-scope workspace file regardless of source type.

**Build manifest parsing and list paging (2.8.0).** `find_dependencies` now reads only the project's own direct
Maven `<dependencies>` (ignoring `<exclusions>`, `<dependencyManagement>`, plugins and profiles), resolves
`${project.version}` from a parent when a module declares no version of its own, and maps repeated artifact
occurrences to their own line numbers. Gradle parsing accepts legacy named-argument/closures
(`group = '…' name = '…' version = '…'`), maps scopes to their real Gradle semantics (`api`→`compile`,
`runtimeOnly`→`runtime`, `compileOnly`/`kapt`/`annotationProcessor`→`provided`, `test*`→`test`), resolves
dot-separated `gradle.properties` keys such as `${gson.version}`, and no longer treats commented or string-literal
lines as dependencies. Maven/Gradle module discovery skips parent/dot/duplicate entries and non-code `include`
texts. `search_config` and `find_dependencies` treat `%`, `_` and `\` in `query` literally, validate
`limit`/`config_type`/`dep_type`, and page with `limit`/`offset`/`next_offset` while reporting the real
`COUNT(*)` total. Legacy flat config aliases coexist within the same section again (nested keys still win);
invalid YAML booleans such as an unquoted integer `1` are rejected with `config_error` — use `true`/`false`.

**Config parsers and Ant/Ivy dependencies (2.9.0).** YAML config entries now take their `line` from each nested
leaf key's own mapping node (previously a duplicate leaf name anywhere in the file could report the wrong line).
`.properties` parsing now supports whitespace separators (including `key value` and `key = value`), `#`/`!`
comments, logical-line continuations with an odd trailing backslash, `\uXXXX`/`\n`/`\t`/`\r`/`\f` escapes and a
UTF-8 BOM; a trailing comment after a value is part of the value (Java properties have no inline comments). `.env`
parsing strips a lower-case `export ` prefix and unquoted ` #` inline comments while preserving `#` inside quoted
values and URLs such as `https://host/#frag`. `find_dependencies` additionally parses Ant Ivy dependencies from
`ivy.xml` and inline Ivy `<dependency>` elements in `build.xml` (`dep_type: "IVY"`, `scope` inferred
heuristically from `conf`, e.g. `compile->default(compile)`→`compile`, `test`→`test`, `provided`/`system`→`provided`,
`runtime`→`runtime`). This is static attribute parsing — Ant is never executed, and `fileset`/`pathelement`/`file`
dependencies are not counted. Ant multi-module builds are not auto-discovered; only modules inside the scanned root
are parsed. The result carries a `notice` explaining these limits. Existing databases are migrated in place
(`dependencies` CHECK constraint gains `'IVY'`), and the default `include_patterns` now also contain
`**/build.xml` and `**/ivy.xml`.

- After changing `.gitignore`, run `reindex`: files that became ignored are removed from the index, and incremental
  indexing skips newly added out-of-scope files.
- `find_references`, `get_call_graph`, `detect_dead_code` and other structural tools only see files that are
  indexed. Usages inside a gitignored file are invisible to them until that path is brought into scope and the index
  is rebuilt.

### find_references (AST usage evidence)

`find_references` answers "where is this method, field or type used?". In index format 4 the evidence comes from
`symbol_usages`, a per-file AST index written by `SymbolUsageExtractor` while parsing Java sources; the query
resolves "does this usage point at this symbol?" at query time via `UsageResolver`. It is not a stored call-edge.

- **Target selection.** Pass `symbol_id` for an exact symbol (recommended for overloads — take it from `find_symbol`),
  or `symbol_name` for a substring / `*` wildcard match over simple or qualified names. `symbols_matched[]` lists every
  matched symbol; each `references[]` item carries `symbol_id` and `target` (qualified name). When one name matches
  several overloads, references to each matched symbol are listed and ambiguous uses are reported per overload.
- **Reference fields.** `id`, `symbol_id`, `target`, `from_file`, `from_line`, `ref_kind` (`CALL`, `METHOD_REF`,
  `FIELD_ACCESS`, `NAME_USE`, `TYPE_USE`, `CTOR`, `ANNOTATION`), `ref_name`, `qualifier`, `receiver_type` (statically
  inferred receiver/owner type when possible), `arg_count`, `caller_symbol` (a usage inside a lambda belongs to the
  enclosing method), `context`, `resolution` (`exact` or `ambiguous`), `ambiguous`, `basis`, and `scope`
  (`production` or `test`).
- **Resolution.** A receiver of `this`/`super`/a bare name resolves from the enclosing type and its supertypes; a typed
  local variable, field, method-return or class-name receiver narrows candidates to that type's hierarchy; the argument
  count then narrows overloads. When the receiver type is unknown or external (not in the index), the resolver falls
  back to name + arity: one candidate is `exact` (`basis: "exact_by_unique_name"`), several candidates are `ambiguous`
  (`basis: "same_name_multiple_candidates"`). A receiver that is a known project type whose hierarchy has no such
  member is treated as `external` (`no_member_in_receiver_type_closure`), not as an ambiguous match.
- **Interface/supertype dispatch (P2).** When a receiver resolves to a project type and the member matches an
  overridable method, the resolver expands the targets over all indexed subtypes (transitively across
  `extends`/`implements`, generic parent names normalized) that declare a same-name, same-arity override. The
  expanded usage is reported as `exact` for the declared method and every override, with `subtype_dispatch` appended
  to `basis` (e.g. `receiver_type+subtype_dispatch`). This is what lets a call through an interface-typed DI field or
  parameter (e.g. `Greeter greeter; greeter.greet("x")`) count as evidence for `GreeterImpl.greet`. Expansion is a
  static heuristic: a same-name, same-arity method declared in a subtype is treated as an override, and subtypes are
  only those in the index. A `super`-qualified call (`super.ping()` / `super::ping`) is handled before receiver
  resolution and resolves only to supertype methods (`basis: "super_type"`); it is never expanded to child overrides.
  Unknown or external ancestors are ignored rather than reported as errors.
- **Top level.** `symbols_matched[]`, `references[]`, `total`, `exact_count`, `ambiguous_count`,
  `unresolved_same_name_usages`, `usages_indexed`, `evidence_mode`, and a `notice`. `evidence_mode` is
  `"symbol_usages"` for format-4 indexes. **An `ambiguous` reference is not proof of usage**: it means one of several
  same-name candidates could receive the call; only `exact` references are positive evidence.
- **Legacy indexes** without `symbol_usages` fall back to stored name-level `code_references` and return
  `evidence_mode: "code_references"` with a `notice`; in that mode matches are name-level and not overload-aware.
- **Coverage limits.** Only statically visible Java constructs in indexed files are seen. Reflection, `MethodHandle`,
  dynamic proxies/SpEL, bytecode generation, calls into external jars, usages inside gitignored/unindexed paths, and
  receiver types that cannot be inferred are invisible or fall back to name-level matching as described above.
- Pagination uses the common `offset`/`limit`/`detail`/`fields`/`max_result_bytes` parameters below.

### detect_dead_code (Noise-reduced candidates)

`detect_dead_code` answers a narrower question than "is this dead?": **which symbols have no positive evidence of use
in the indexed workspace?** It never claims that a symbol is confidently unused. Parameters: `limit` (default 50,
clamped to 1–500), `offset`, `include_fields` (default `false`), `include_uncertain` (default `false`),
`export` (boolean, default `false`: write the **complete untruncated** report to
`.jindexer/exports/dead-code-<timestamp>.json`, independent of `limit`/`include_*`/`max_result_bytes`; the response
adds `export { file, relative_path, bytes, lists, hint }`), `detail`, `fields`, `max_result_bytes`, and `project` in
multi-project mode. `framework_usage[]` and `read_write_asymmetry[]` are always returned (paged by `offset`/`limit`
like `dead_code[]`); only `uncertain[]` is folded behind `include_uncertain`.

The detector runs in two phases so a flat "no structural references" query can no longer produce thousands of
candidates:

1. **Candidate generation from the index.** Java class/method/field symbols with zero structured references and zero
   exact AST usages are collected (fields are collected for analysis but hidden unless `include_fields: true`). Before evidence scoring,
   symbols that cannot be judged from static references are excluded and counted in `excluded_by`: non-Java and test
   sources, interfaces, records, enums, Lombok classes/synthetic accessors, `@Override`/interface implementations
   (including supertype implementation chains), framework entry points (`@Bean`, `@Scheduled`, `@EventListener`,
   request mappings, message listeners including `@KafkaListener`/`@RabbitListener`/`@JmsListener`/`@StreamListener`,
   `@Test` and JUnit lifecycle hooks, AOP/`@Transactional`/cache annotations, JAX-RS/WebSocket/Kafka/`@MessageMapping`
   handlers, JPA lifecycle callbacks, …), `main`, injected or persistence/configuration-bound fields, interface/enum
   constants, record components/accessors and Lombok fields. The annotation vocabulary is data-driven in
   `analysis/FrameworkRules` (`Target` TYPE/METHOD/FIELD × `Category` FRAMEWORK/INJECTION/CONFIG_BOUND/PERSISTENCE/
   LOMBOK); adding framework coverage means adding a rule, not editing the detector. Type-level framework annotations
   (`@Service`, `@Component`, `@Configuration`, `@SpringBootApplication`, `@Mapper`, `@Entity`, test slices, …) are
   counted under the same `framework_entrypoint` exclusion key.
2. **Evidence evaluation.** Each remaining candidate is checked against four evidence sources, and the first three are
   independent of each other: structured references (`code_references`), AST usages (`symbol_usages`, resolved at query
   time by `UsageResolver`: exact = production `exact` usage; ambiguous = production `ambiguous` usage), the legacy
   call-edge table (`calls` — consulted only when the index has no `symbol_usages`), and a lexical scan of **all
   indexed `.java` source files**. For the text scan, comments, string literals, imports and the symbol's own
   declaration are stripped first; any remaining code identifier occurrence counts as a mention. Evidence is
   classified as:
   - **Positive** — any structured reference from production code, or an exact usage/exact production call edge
     resolved to this symbol: the symbol is considered used and is **dropped silently** (not listed, not counted in
     `excluded_by`).
    - **Ambiguous** — a production ambiguous usage (`ambiguous_usage`: several same-name candidates could receive the
      usage, or receiver type is unknown and the name is not unique), only test-source references/usage
       (`used_only_by_tests`), only an identifier inside an annotation string literal (`annotation_string_mention`,
       e.g. `@Value("#{vault.refresh()}")`, `@PreAuthorize("@auth.check()")`; expression evaluation is not performed
       and the claim is name-level only), only an identifier inside a plain string literal or text block
       (`string_literal_mention`, 3.2.0 — e.g. a log message or documentation string naming the symbol; text blocks are
       covered, comments/imports are not), only a lexical text mention (`text_mention_only`), or only self-usage
      (`self_reference_only`): listed in `uncertain[]` with `confidence: "low"`, never in `dead_code[]`.
      `summary.uncertain_total` / `uncertain_by_reason` always report the full counts; `uncertain[]` is folded to absent
      unless `include_uncertain: true`.
   - **No positive evidence** — no production reference, no exact production call, no test reference, no ambiguous
     call and no text mention: the only kind of item that appears in `dead_code[]`. `confidence` is `high` only for
     non-public-API symbols (private/package-local) whose text scan is complete; public/protected API symbols are
     `medium` with `reason: "public_api_no_internal_usage"` (they may be used by other modules or consumers), and a
     missing or incomplete text scan also caps confidence at `medium`. There is no "confident absent" class.
   - **Evidence completeness gate (2.6.3)** — before scoring, the detector checks whether AST usage evidence is
     complete. If an index job is running for the project (`usage_status: "indexing"`), `ast_usage_version` is
     missing (`"ast_usage_missing"`) or not the expected `"1"` (`"ast_usage_version_mismatch"`), or
     `ast_usage_failed_files` is non-empty (`"ast_usage_pending_files"`), then `usage_status` is not `"complete"`,
     `summary.usage_evidence_complete` is `false`, **no item enters `dead_code[]`**, and every candidate that would
     otherwise have been reported is moved to `uncertain[]` with `reason: "usage_index_incomplete"` and
     `confidence: "low"` (folded unless `include_uncertain: true`). The response also carries a top-level
     `warning`, and `coverage` states that AST usage evidence is incomplete. When this happens the detector
     invalidates the project's health cache so an immediately following `index_status` reflects the stale state. An empty
     `symbol_usages` table alone never triggers this gate.
   - **Framework usage (2.7.0, calibrated in 3.2.0, separate list)** — evidence that a framework or the reflective
     runtime uses the symbol is reported in **`framework_usage[]`** with `category: "framework_or_reflective_usage"`
     and `confidence: "high"` (it is a positive framework-use finding, not a dead-code candidate) instead of remaining
     in `dead_code[]`/`uncertain[]`. `reason` is one of `logback_reflection_setter` (a `setX` method of a class
     referenced via `class="…"` in a `logback*.xml` under the project — excluding `.git/target/build/out/dist/
     node_modules/.idea/.jindexer/innerdoc` — **3.2.0 calibration:** only when the XML element instantiating the class
     declares a matching property child, e.g. `<queue-size>` matches `setQueueSize`/`setQueuesize`; a class element
     with no property children keeps the legacy name-only heuristic, and a non-configured `setX` now falls through to
     normal evidence rules), `logback_xml_class` (3.2.0 — the `<appender>/<encoder>/<filter>/<layout>` class itself
     referenced from `logback*.xml`), `injected_field` (`@Autowired`/`@Value`/`@Resource`/`@Inject` fields),
     `record_accessor` (record component accessors), `jackson_accessor` (JavaBean accessors of a class carrying any of
     the Jackson annotations in `DeadCodeDetector.JACKSON_ANNOTATIONS`: `@JsonCreator`, `@JsonProperty`,
     `@JsonGetter`, `@JsonSetter`, `@JsonValue`, `@JsonAnyGetter`, …), `jackson_annotated_field` (3.2.0 — with
     `include_fields=true`, candidate fields annotated with Jackson annotations are framework usage), `lombok_generated_accessor`
     (JavaBean accessors of `@Data`/`@Getter`/`@Setter`/`@Builder`-style Lombok classes), `configuration_binding_accessor`
     (setters in a `@ConfigurationProperties` class) and `persistence_accessor` (`@Entity`/`@Document`-style
     accessors). `summary.framework_usage_total` gives the full count; entries are always returned in
     `framework_usage[]` on the current page (paged by `offset`/`limit`).
   - **Read/write asymmetry (2.7.0, calibrated in 3.2.0, separate list)** — `ReadWriteAsymmetryAnalyzer` classifies the
     methods of each class by name and return type: names starting with `set/with/put/add/remove/delete/save/store/
     cache/publish/emit/send/handle/process/update/insert/upsert/append/register/…` (full list `WRITE_PREFIXES`) are
     **write-role**; **3.2.0 calibration:** a `void` method that does not start with a write verb (for example
     `render`, `run`) is no longer treated as a write path (it is neither write nor read), so a display-only void
     method no longer hides a genuinely half-wired writer. Other non-void methods (getters `get*/is*/has*`,
     `find*/query*/list*/load*/read*/count*/…` and by default other returning methods) are **read-role**. Calls are
     production `CALL` usages that resolve with `EXACT` to that method; self-calls and unresolved/ambiguous calls are
     not counted, test-file calls are counted separately (`test_calls`). **3.2.0:** classes whose owner carries a
     framework annotation (Lombok, Jackson, `@ConfigurationProperties`, persistence `@Entity`/`@Document`, injected
     fields) are skipped. Classes that have both roles, at least one production read call, and **zero** production
     write calls are listed in **`read_write_asymmetry[]`**: `class_name`, `qualified_name`, `file`,
     `line`, `category: "read_write_asymmetry"`, `confidence: "medium"`, `reason:
     "read_paths_called_but_write_paths_uncalled"`, `confidence_reason` (a prose explanation), `write_prod_calls`,
     `read_prod_calls`, `write_test_calls`, `read_test_calls`, `write_methods`/`read_methods` (each `name`,
     `qualified_name`, `line`, `method_kind` (`WRITE`/`READ`), `prod_calls`, `test_calls`, `prod_call_locations` up to
     5) and `verify_commands`. This is a heuristic triage signal for half-wired components (reflection/framework
     callbacks/unindexed modules are not counted); confirm with `verify_commands` and runtime behaviour. Entries are
     always returned in `read_write_asymmetry[]` on the current page (paged by `offset`/`limit`); full count in
     `summary.read_write_asymmetry_total`.

- **Per-item shortcuts (2.7.0).** Every `dead_code[]`, `uncertain[]` and `framework_usage[]` item carries
  `confidence_reason` (a prose explanation of why the symbol received its confidence) and `verify_commands`
  (`git grep -n -F '<Name>'` and the same limited to `'*.java'`), and its `evidence` object carries `prod_refs`
  (production `exact_usages + ambiguous_usages`), `test_refs` (`test_usages`) and `last_test` (a `"file:line"`
  string of the first test-file usage sample, or `null`), alongside `exact_usages`, `ambiguous_usages`, `test_usages`,
  `self_usages`, `annotation_string_mentions`, `unresolved_same_name_usages`, `resolution_bases` and
  `sample_locations`. `used_only_by_tests` items therefore show `evidence.prod_refs: 0`,
  `evidence.test_refs: N`, `evidence.last_test: "…"` directly — no manual `git grep` is needed to see why they are
  not in `dead_code[]`. `read_write_asymmetry[]` items carry the call-count fields listed above instead of an
  `evidence` object.
- Output: `summary { total_candidates, uncertain_total, uncertain_by_reason, framework_usage_total, framework_usage_by_reason,
  read_write_asymmetry_total, high_confidence, medium_confidence,
  scanned_symbols, java_unreferenced_symbols, include_fields, include_uncertain, uncertain_expanded, usages_indexed,
  unresolved_usages, external_usages, usage_status, usage_evidence_complete, ast_usage_version,
  ast_usage_expected_version, ast_usage_pending_files, returned, truncated }`, `dead_code[]`, optional `uncertain[]`,
  optional `framework_usage[]`, optional `read_write_asymmetry[]`, optional `export { file, relative_path, bytes,
  lists, hint }`,
  `excluded_by`, `text_scan { performed, files_scanned, files_unreadable, complete }`, `coverage`, a `notice` and
  (when evidence is incomplete) a `warning`. `usage_status` is one of `complete`, `indexing`, `ast_usage_missing`,
  `ast_usage_version_mismatch`, `ast_usage_pending_files`. Each `dead_code`/`uncertain`/`framework_usage` item carries
  `name`, `qualified_name`, `kind`, `file`, `line`, `reason`, `confidence`, `confidence_reason` (prose),
  `category`, `text_occurrences`, `verify_commands`, `resolution_bases`, and `evidence { exact_usages,
  ambiguous_usages, test_usages, prod_refs, test_refs, last_test, self_usages, annotation_string_mentions,
  unresolved_same_name_usages, resolution_bases, sample_locations }`, plus `is_field: true` for field candidates.
  `read_write_asymmetry[]` items carry the fields listed in the asymmetry bullet above instead.
  `usages_indexed` is the number of AST usages considered, `unresolved_usages` the count of usages the resolver left
  unresolved, and `external_usages` the count treated as external/unresolvable-to-project code. On an index without
  `symbol_usages` the legacy `calls` table + stored references decide the positive evidence instead, and the
  `notice`/`coverage` say so — rebuild the index to get receiver-type/arity-resolved evidence.
- `coverage` states `complete: false` and why: reflection, dynamic proxies, SpEL, XML/annotation wiring, generated
  code, template engines, callers in modules that are not indexed, and anything inside gitignored/excluded paths are
  invisible. Annotation strings are only matched by identifier name (no SpEL/EL evaluation) and count as a
  low-confidence clue, never as proof of use. When the index has `symbol_usages` but unresolved usages exist, coverage also reports that name-level
  evidence may be incomplete. The tool can only rule out usage that is visible to the index; it cannot prove a symbol
  is unused.
- Pagination and folding: `dead_code`, `uncertain`, `framework_usage` and `read_write_asymmetry` are all paged with
  the same `offset`/`limit`; `uncertain` is only expanded with `include_uncertain: true`, while `framework_usage` and
  `read_write_asymmetry` are always returned.
  `summary.returned` is the number of `dead_code[]` candidates on this page,
  `summary.truncated` counts `dead_code[]` candidates beyond this page, top-level `next_offset` is the next offset
  (per-list offsets in `pagination.<list>.next_offset`), and `total` stays the full `dead_code[]` candidate count.
  For bulk lists that would be truncated by the byte budget, pass `export: true`: the whole report (all four lists,
  every item, no byte limit) is written to `.jindexer/exports/dead-code-<timestamp>.json` under the project root, and
  the response's `export` block reports `file`, `relative_path`, `bytes`, per-list `lists` counts and a hint; the
  normal paged response is still returned alongside it. Always confirm
  a proposed deletion with `find_references`, the call graph's `coverage`, a repo-wide `git grep` (including ignored
  files) and the runtime before removing code.

---

## Configuration

Create `.jindexer/config.yaml` in your project root (optional):

```yaml
# === Project Paths ===
# Project root (CLI --project-root overrides this)
project_root: /path/to/project

# Data directory (stores index.db)
data_dir: .jindexer

# === Indexing ===
# Number of indexing threads
indexing_threads: 4

# Trigger a background index automatically on MCP startup when the index is empty
auto_index_on_start: true

# Refresh stale/empty/legacy indexes in the background when an MCP tool is called (never blocks the call)
auto_refresh: true

# Max file size to index (KB)
max_file_size_kb: 512

# Extract Javadoc comments
extract_javadoc: false

# Follow symbolic links
follow_symlinks: false

# Follow .gitignore (root/nested .gitignore + .git/info/exclude) when indexing and scanning workspace text
respect_gitignore: true

# Index Kotlin/Scala/Shell sources too (default false: Java + config/build files only, avoids parse noise)
index_non_java_sources: false

# Include patterns (files to index)
include_patterns:
  - "**/*.java"
  - "**/*.kt"
  - "**/*.kts"
  - "**/*.scala"
  - "**/*.sc"
  - "**/*.sh"
  - "**/*.bash"
  - "**/*.zsh"
  - "**/*.ksh"
  - "**/*.fish"
  - "**/*.yml"
  - "**/*.yaml"
  - "**/*.properties"
  - "**/*.env"
  - "**/pom.xml"
  - "**/build.gradle"
  - "**/build.gradle.kts"
  - "**/build.xml"
  - "**/ivy.xml"

# Exclude patterns (files to skip)
exclude_patterns:
  - "**/target/**"
  - "**/build/**"
  - "**/.git/**"
  - "**/node_modules/**"

# === Storage ===
# Database filename
db_name: index.db

# === Logging ===
# Log level: DEBUG, INFO, WARN, ERROR
log_level: INFO

# Enable verbose logging
verbose: false

# === File Watcher ===
# Enable automatic re-indexing on file changes
watch_enabled: true

# Watch mode: event (NIO WatchService) or polling (SHA-1 check)
watch_mode: event

# Watch interval in seconds (polling mode)
watch_interval_seconds: 5

# Debounce interval in ms (event mode)
watch_debounce_ms: 500

# Directories to exclude from watching
watch_exclude:
  - "**/target/**"
  - "**/build/**"
  - "**/.git/**"
  - "**/node_modules/**"

# === Multi-project Mode ===
# Define multiple projects to index together
projects:
  - name: backend
    root: /path/to/backend
  - name: frontend
    root: /path/to/frontend

# === Auto Discover ===
# Auto-discover Maven/Gradle sub-modules
auto_discover: true
```

### Configuration Priority

Environment variables → CLI flags → config file → defaults.

For `auto_index_on_start`, the environment variable `INDEXER_AUTO_INDEX_ON_START` (`true`/`false`/`1`/`0`/`yes`/`no`/`on`/`off`)
overrides the CLI flags `--auto-index-on-start true|false` and `--no-auto-index-on-start`, which override the config
file key. Unparseable values are ignored with a warning; the default is `true`. Setting it to `false` disables only
the startup index for empty projects — explicit `reindex` calls and the HTTP control plane still work.

`auto_refresh` (new in 3.1.0, default `true`) can be set in `config.yaml` or via the environment variable
`INDEXER_AUTO_REFRESH`. Values are validated strictly: the YAML value must be a real boolean (not `"true"`/`1`), and
the environment variable accepts only `true`/`false` (case-insensitive); anything else throws `ConfigException`
(`config_error`) at load time. There is no CLI flag for it.

When an MCP query tool call finds the index `stale`/`empty`/`legacy`, the response is produced from the current
index and returned immediately — the call never waits for a rebuild. Entry detection covers full-profile query
tools and the core business facades; status/control tools (`health`, `index_status`, `list_projects`,
`list_modules`, `reindex`, `search_all_projects`, and core `jcode_index`) do not trigger it. If a refresh job was
just scheduled (or another background job for the project is already running), the response carries
`refreshing: true` and the state observed at call time:

- full profile: the `index` object holds `{state, refreshing, detection, last_indexed_commit, head_commit}`, and a
  top-level `refreshing` boolean is added; `index_notice` (the existing structured notice) explains empty/stale/legacy
  or in-progress indexing. Tools in full profile that always returned `refreshing` keep that meaning: a background
  index is in progress for the project.
- core facades: the `index` envelope holds `{state, commit, head, committed_line, refreshing}` and `index_notice` is
  added when a notice message is required.

Refresh scheduling goes through `MaintenanceCoordinator`/`ReindexJob`: single-flight (one active refresh per
project; a running or already active job is never duplicated), with a 15 s per-project cooldown (production default)
measured from the moment a refresh is successfully scheduled (rejected attempts during the window do not reset it); incremental when `IndexHealthAssessor` supplies a
complete changed-path list for an mtime/git/worktree-based stale index, otherwise full — always full for
`legacy`, scope changes, an empty/missing index, or unavailable change information. When the refresh finishes, later
calls see the updated index; the stale/empty notice disappears once the index is fresh. Setting `auto_refresh` to
`false` disables entry-time and `POST /v1/refresh` policy scheduling (the latter returns `status:"disabled"`): explicit `reindex`/`initialize` and the forced HTTP control routes (`/v1/reindex`, `/v1/maintenance`) still work, and
`auto_index_on_start` keeps its own startup semantics.

### All Configuration Options

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `project_root` | string | - | Project root directory |
| `data_dir` | string | `.jindexer` | Data directory for index database |
| `indexing_threads` | int | `4` | Number of indexing threads |
| `auto_index_on_start` | bool | `true` | Start a background index job on MCP startup only when the index is empty. Overridable by `--auto-index-on-start` / `--no-auto-index-on-start` and `INDEXER_AUTO_INDEX_ON_START` |
| `auto_refresh` | bool | `true` | On MCP query tool calls, detect a `stale`/`empty`/`legacy` index and schedule a background refresh through `MaintenanceCoordinator`/`ReindexJob` (single-flight, cooldown, incremental preferred; full for legacy/scope change/empty index/no change info). The current call returns immediately from the current index with `index.state` and `refreshing: true` when a refresh just started or is in progress, never blocking. Strictly validated; also settable via `INDEXER_AUTO_REFRESH` (`true`/`false`, case-insensitive); invalid values throw `ConfigException`. No CLI flag |
| `max_result_bytes` | int | `32768` | Default UTF-8 byte budget for list items in shaped MCP tool responses (clamped on load to `1024..524288`; must be an integer, otherwise config validation fails). A single call may override it via the `max_result_bytes` argument within the same range |
| `index_non_java_sources` | bool | `false` | Index Kotlin/Scala/Shell source files in addition to Java, config files and build files. Default `false` avoids parse noise (e.g. vendored shell scripts under `innerdoc/`) marking AST evidence incomplete. Existing indexes need a full `reindex` to apply a change |
| `max_file_size_kb` | int | `512` | Max file size to index (KB) |
| `extract_javadoc` | bool | `false` | Extract Javadoc comments |
| `follow_symlinks` | bool | `false` | Follow symbolic links |
| `respect_gitignore` | bool | `true` | Honor `.gitignore` (root + nested, `!` negations, `.git/info/exclude`) for indexing, incremental indexing, cleanup and `search_code` workspace text scan. Set to `false` to include gitignored paths |
| `include_patterns` | list | `["**/*.java", "**/*.kt", "**/*.kts", "**/*.scala", "**/*.sc", "**/*.sh", "**/*.bash", "**/*.zsh", "**/*.ksh", "**/*.fish", "**/*.yml", "**/*.yaml", "**/*.properties", "**/*.env", "**/pom.xml", "**/build.gradle", "**/build.gradle.kts", "**/build.xml", "**/ivy.xml"]` | File patterns to index (limits indexing only; `search_code` text scan is not limited by them) |
| `exclude_patterns` | list | `["**/target/**", "**/build/**", "**/.git/**", "**/node_modules/**"]` | File patterns skipped by indexing and by `search_code` workspace text scan (applied after `.gitignore`) |
| `db_name` | string | `index.db` | Database filename |
| `log_level` | string | `INFO` | Log level (DEBUG/INFO/WARN/ERROR) |
| `verbose` | bool | `false` | Enable verbose logging |
| `watch_enabled` | bool | `true` | Enable file watcher |
| `watch_mode` | string | `event` | Watch mode: `event` (NIO WatchService) or `polling` (SHA-1 check) |
| `watch_interval_seconds` | int | `5` | File watcher interval (polling mode) |
| `watch_debounce_ms` | int | `500` | Debounce interval in ms (event mode) |
| `watch_exclude` | list | `["**/target/**", ...]` | Directories to exclude from watching |
| `auto_discover` | bool | `false` | Auto-discover Maven/Gradle sub-modules |
| `projects` | list | `[]` | Multi-project mode configuration |

---

## AI Assistant Integration

### Claude Code / Cursor / Qwen Code

Add to your MCP configuration:

```json
{
  "mcpServers": {
    "java-code-indexer": {
      "command": "java",
      "args": ["-jar", "/path/to/java-code-indexer-VERSION.jar", "--project-root", "/path/to/project"]
    }
  }
}
```

### Docker Integration

```json
{
  "mcpServers": {
    "java-code-indexer": {
      "command": "docker",
      "args": ["run", "--rm", "-i", "-v", "/path/to/project:/project", "sodlinken/jcodeindexer:latest", "--project-root", "/project"]
    }
  }
}
```

---

## How It Works

```
┌──────────────┐     MCP (stdio)     ┌──────────────────────────────────────┐
│  AI Assistant │ ◄─────────────────► │  Java Code Indexer                   │
│  (Qwen/Claude)│    JSON-RPC         │                                      │
└──────────────┘                     │  Phase A: Parallel Parse (no lock)   │
                                     │  ┌────────────────┐                  │
                                     │  │ Virtual Threads│──► Parsers:      │
                                     │  │  (concurrent)  │    JavaParser    │
                                     │  │                │    KotlinParser  │
                                     │  │                │    ScalaParser   │
                                     │  └───────┬────────┘                  │
                                     │          ▼                            │
                                     │  Phase B: Batch Write (transactional) │
                                     │  ┌────────────────┐                  │
                                     │  │  SQLite (WAL)  │                  │
                                     │  │  symbols       │                  │
                                     │  │  references    │                  │
                                     │  │  call_graphs   │                  │
                                     │  │  annotations   │                  │
                                     │  │  configs       │                  │
                                     │  │  dependencies  │                  │
                                     │  └────────────────┘                  │
                                     └──────────────────────────────────────┘
```

### Indexing Strategy (Two-Phase Architecture)

1. Walk JVM source files (Java/Kotlin/Scala) via filesystem traversal
2. **Parallel SHA-1 comparison** — pre-fetch all file metadata (single SQL), compute hashes concurrently via virtual threads
3. **Phase A — Parallel Parse** (no DB lock): virtual threads parse files concurrently, extracting symbols, references, call relationships, annotations, and code chunks. Each file is parsed only once (AST reused for chunking).
4. **Phase B — Batch Write** (single transaction per 50 files): all DB operations batched — references/calls use `executeBatch()`, stale files deleted via `IN` clauses, stats merged into a single SQL query.
5. POM/Gradle parsers extract dependency information
6. Config parsers extract YAML/Properties/.env entries
7. All data upserted into embedded SQLite (WAL mode)
8. FTS5 full-text search indexes auto-synced via triggers
9. At the end of a full reindex, `PRAGMA wal_checkpoint(TRUNCATE)` folds WAL frames back into `index.db` and shrinks
   the `-wal` file (best effort, via `MaintenanceCoordinator`; if another connection is reading, the checkpoint may be
   partial and the receipt says `status:"partial"`). Incremental updates rely on `wal_autocheckpoint` instead. The
   maintenance receipt is in `IndexResult.maintenance` and `index_status.maintenance.last`; explicit compaction is
   available via `POST /v1/maintenance` or `Indexer.runMaintenance("checkpoint_truncate")`

### Write-path performance (2.6.4)

- **Where the time goes**: `Indexer.index()` logs one aggregate line per run: `阶段耗时(ms): 扫描=… 哈希=… 解析=… 符号写入=… 详情写入=… 收尾=… 合计=…` (stage timings in milliseconds: scan / hash / parse / symbol write / detail write / finalize / total). Use it to tell a parse-bound run from a write-bound run before changing anything.
- **Reference lookup is indexed and exact**: resolving a reference name tries `findSymbolIdByQualifiedName`, then `StorageService.findSymbolIdBySimpleName` (`idx_symbols_name ON symbols(name)`; exact `name = ?`, ordered `CLASS → METHOD → FIELD → other`, then qualified name). The old fallback went through `searchSymbolsByName`, whose `LIKE '%query%'` full scan dominated large repositories. `searchSymbolsByName` is still used by search tools, not by indexing.
- **Per-file caches and batch inserts**: reference names are resolved once per file and inserted with `insertReferences(List)`; callee lookups are cached per file and calls inserted with `insertCalls(List)`; `findSymbolsByFile` is queried once per file and reused by annotations, config bindings, routes, bean dependencies and test mappings. `idx_symbols_name` is created automatically for existing databases on startup (`allDDL()`).
- **Measured on a 1967-file Spring project**: fresh full index 113.4 s (scan 7.9 s, hash 0.6 s, parse 14.5 s, symbol write 11.2 s, detail write 79.1 s, finalize 0.05 s); no-change incremental index 4.6 s (wall clock 8.7 s including JVM start). Before the fix, instrumented runs spent about 1.26 s per file in detail writes (first 50 files ≈ 63 s; >40 min projected for 1974 files), so parsing was never the bottleneck. These are single-machine order-of-magnitude figures, not SLA numbers.

### Database Schema

Thirteen core tables:

- **`symbols`** — classes, methods, fields with location and signatures
- **`references`** — symbol usage locations across the codebase
- **`calls`** — method call relationships (caller → callee)
- **`annotations`** — symbol annotations with attributes
- **`chunks`** — code slices at class/method granularity
- **`file_meta`** — SHA-1 hashes for incremental indexing
- **`config_entries`** — YAML/Properties/.env key-value pairs
- **`dependencies`** — Maven/Gradle dependency declarations
- **`api_routes`** — Spring Boot API route mappings (URL → Controller)
- **`bean_dependencies`** — Spring Bean injection relationships
- **`test_mappings`** — Test class to source class associations
- **`index_metadata`** — Index metadata (key-value store)
- **`code_metrics`** — Code metrics (LOC, method/field counts, complexity)

Plus FTS5 full-text search tables (`symbols_fts`, `chunks_fts`) with auto-sync triggers.

### Database Migration

The database uses automatic migration to handle schema upgrades:

- **No data loss**: Migrations use `ALTER TABLE ADD COLUMN` which preserves existing data
- **Idempotent**: Repeated migrations are safely ignored (duplicate column errors)
- **Automatic**: Database upgrades automatically on startup

When upgrading from an older version, the database schema is automatically updated without deleting data files. If the database is corrupted, it will be automatically rebuilt.

---

## Architecture

```
src/main/java/com/sodlinken/jindexer/
├── cli/          # CLI entry point
├── mcp/          # MCP server (JSON-RPC over stdio)
├── config/       # YAML config loader
├── storage/      # SQLite schema & StorageService (including FTS5)
├── indexer/      # Two-phase incremental indexing engine (parallel parse + batch write)
├── parser/       # Java, Kotlin, Scala, POM, Gradle, Config parsers
├── chunker/      # Code chunking (class/method slices)
├── search/       # Structured search (FTS5 full-text)
├── model/        # Data models (Symbol, Call, Chunk, Annotation, etc.)
└── util/         # SHA-1 hashing utility
```

---

## Distribution

### GitHub Release

Release workflow is automated via GitHub Actions:

| Artifact | Description |
|----------|-------------|
| `java-code-indexer-VERSION.jar` | Fat JAR, requires Java 21+ |
| `java-code-indexer-VERSION-linux-amd64.tar.gz` | Linux amd64 Native Image |
| `java-code-indexer-VERSION-darwin-arm64.tar.gz` | macOS arm64 Native Image |
| `java-code-indexer-VERSION-windows-amd64.zip` | Windows amd64 Native Image |
| `docker-image-VERSION.tar.gz` | Docker offline image |
| `checksums-VERSION.sha256` | SHA-256 checksums |

---

## Development

```bash
# Clone and build
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests

# Run tests
mvn test

# Index this project itself
java -jar target/java-code-indexer-*-shaded.jar --project-root . --index

# Start MCP server
java -jar target/java-code-indexer-*-shaded.jar --project-root .
```

### Release Workflow

GitHub Actions automated release process:

1. Push `v*` tag or manual trigger
2. Build Fat JAR
3. Build Native Image (Linux amd64, macOS arm64, Windows amd64)
4. Build Docker image
5. Create GitHub Release and upload artifacts

```bash
# Create release tag (replace VERSION with actual version)
git tag vVERSION
git push origin vVERSION
```

---

## Testing

```bash
# Run all tests (96 test classes / 723 tests in 3.2.0)
mvn test

# Run specific test class
mvn test -Dtest=JavaParserAdapterTest

# Run performance benchmarks
mvn test -Dtest=PerformanceBenchmarkTest

# Run the calibrated-rule regression tests (fixed hand-labeled fixture)
mvn test -Dtest=M3PrecisionBenchmarkTest,M3RuleCalibrationTest
```

---

## Precision Benchmark (3.2.0)

`scripts/benchmark/` holds a fixed, hand-labeled JVM fixture and an offline harness that builds a
temporary index with the released jar, runs the audit CLI on it, and compares the report with
`ground-truth.json`. It measures the precision of high-confidence dead-code candidates, the
recall proxy over high-eligible ground truth, framework-usage classification, read/write
asymmetry, and config audit `unbound` / `bound_but_unread` results; it does **not** measure real
production recall.

```powershell
# default: target\java-code-indexer-3.2.0.jar, work dir target\benchmark\work\3.2.0
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\benchmark\run-benchmark.ps1

# verify the regression against the previous release jar in a separate work dir
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\benchmark\run-benchmark.ps1 `
  -Jar target\java-code-indexer-3.1.0.jar -WorkDir target\benchmark\work\baseline-3.1.0
```

Each run writes `result.json`, the generated audit report and logs under the work dir. The
labeled sample, counting rules, numbers and limits are documented in
[doc/benchmark/3.2.0-precision.md](doc/benchmark/3.2.0-precision.md).

---

## What It Is NOT

- Not a code execution sandbox
- Not a test runner or linter
- Not a replacement for LSP/IDE features
- Not AI-generated summaries (symbol extraction is deterministic)

## License

[Apache License 2.0](LICENSE)
