# Java Code Indexer

> 基于 Java AST 级别的代码索引器，使用 SQLite 存储，通过 [MCP](https://modelcontextprotocol.io/) 协议为 AI 编程助手提供服务。

[中文](README.zh-CN.md) | [English](README.md)

---

## 为什么需要它

AI 编程助手探索一个不熟悉的 Java 项目时：

| 任务 | 没有 Java Code Indexer | 有了 Java Code Indexer |
|------|----------------------|----------------------|
| 找到 `UserService` 定义位置 | `grep` 100+ 文件（~15k tokens） | `find_symbol("UserService")`（~200 tokens） |
| 查找 `saveOrder()` 的所有调用者 | 逐个文件阅读（~8k tokens） | `get_call_graph("saveOrder", "callers")`（~500 tokens） |
| 查找 YAML/properties 中的配置值 | `find` + `cat` 多个配置文件（~5k tokens） | `search_config("spring.datasource.url")`（~200 tokens） |
| 定位项目所有依赖 | 打开 pom.xml + 传递依赖（~3k tokens） | `find_dependencies("spring-boot-starter")`（~300 tokens） |
| 找到处理 `/api/users/{id}` 的 Controller | 搜索所有 Controller 文件（~5k tokens） | `find_route("GET", "/api/users/123")`（~200 tokens） |
| 理解 Bean 注入关系 | 阅读多个 `@Autowired` 字段（~3k tokens） | `get_bean_dependencies("OrderService")`（~300 tokens） |
| 查找相关测试类 | 搜索测试目录（~2k tokens） | `find_related_tests("UserService")`（~200 tokens） |

---

## 功能特性

### 多语言支持

| 语言 | 状态 | 解析器 |
|------|------|--------|
| Java | ✅ 完全支持 | JavaParser AST |
| Kotlin | ✅ 完全支持 | KotlinParserAdapter (regex) |
| Scala | ✅ 完全支持 | ScalaParserAdapter (regex) |

### 注解识别

支持 30+ 主流框架注解：

| 框架 | 注解 |
|------|------|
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

### Spring 生态支持

| 功能 | 说明 |
|------|------|
| API 路由映射 | 自动提取 `@RequestMapping`/`@GetMapping` 等，构建 URL → Controller 方法映射 |
| 类型层次结构 | 查询完整的类继承链（父类/子类关系） |
| Bean 依赖图 | 提取 `@Autowired`/`@Inject` 注入关系 |
| 测试覆盖映射 | 自动关联测试类与源类（如 `UserServiceTest` → `UserService`） |

---

## 安装

需要 **Java 21+**（JRE 或 JDK）。Docker 和 Native Image 方式已内置运行时。

**方式一：下载 JAR（推荐）**

```bash
# 从 GitHub Releases 下载（将 VERSION 替换为实际版本号，如 1.0.0）
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION.jar
```

**方式二：从源码构建**（需要 Java 21+ 和 Maven 3.8+）

```bash
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests
# 产物：target/java-code-indexer-*-shaded.jar
```

**方式三：Native Image（GraalVM）**

```bash
native-image -jar target/java-code-indexer-*-shaded.jar \
  -o jindexer --no-fallback
```

**方式四：Docker**

```bash
docker pull sodlinken/jcodeindexer:latest
```

---

## 快速开始

```bash
# 1. 索引你的 Java 项目
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project --index

# 2. 启动 MCP 服务（stdio，适用于 Claude Code / Qwen Code / Cursor）
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project
```

完成。你的 AI 助手现在可以直接查询代码库结构，而不需要逐个读取文件。

---

## CLI 参考

```
java -jar java-code-indexer-VERSION.jar [options]

Options:
  --project-root <path>   Java 项目根目录（默认：当前目录）
  --data-dir <path>       索引数据目录（默认：.jindexer）
  --init                  仅初始化数据库 schema
  --index                 运行索引器（提取符号/引用/调用关系）
  --status                显示索引统计信息
  --search <query>        直接搜索（无需启动 MCP 服务）
  --version               显示版本号
  --help, -h              显示帮助

不带参数 → 启动 MCP 服务（stdio）。
```

### 审计 CLI（audit，3.1.0；3.2.0 扩展）

`audit` 子命令离线运行静态审计，不启动 MCP stdio 服务、不依赖模型会话；它复用 MCP 工具同一服务层与现有 handler（`detect_dead_code`、`audit_config_tree`、`ReadWriteAsymmetryAnalyzer` 等）。它只读取已存在的索引数据库（`<data-dir>/index.db`），不会创建索引也不会触发任何索引构建。

```
java -jar java-code-indexer-3.2.0.jar audit <dead-code|config|half-wired|all> [选项]

选项:
  --project-root <dir>    项目根目录（默认：当前目录；必须已存在）
  --data-dir <dir>        包含 index.db 的数据目录（默认：<project>/.jindexer）
  --format <md|json|both> 报告格式。默认：all → both；其他审计类型 → json
  --out <dir>             报告输出目录（默认：<project>/.jindexer/reports）
  --include-fields        仅死代码审计：把字段也纳入候选（等价 MCP detect_dead_code include_fields=true）
  --help, -h              显示帮助
```

示例：

```powershell
# 死代码 JSON 报告，写到默认目录（<project>/.jindexer/reports/<ts>-dead-code.json）
java -jar java-code-indexer-3.2.0.jar audit dead-code --project-root D:\work\my-app

# 全部审计，同时生成 Markdown 与 JSON，指定输出目录
java -jar java-code-indexer-3.2.0.jar audit all --project-root D:\work\my-app --data-dir D:\work\my-app\.jindexer --format both --out D:\work\reports

# 配置审计，只生成 Markdown
java -jar java-code-indexer-3.2.0.jar audit config --project-root D:\work\my-app --format md
```

审计类型与 MCP 结果对应关系：`dead-code` = `dead_code`（确定为候选的条目）+ `dead_code_uncertain` + `framework_usage`（3.2.0 新增的正向框架/反射使用归类，永不作为死代码候选）；`half-wired` = `read_write_asymmetry` 组件；`config` = `config_unbound` + `config_bound_but_unread`；`all` = dead-code + half-wired + config。不确定条目总是展开（等价 `include_uncertain=true`）；死代码审计默认遵循 `detect_dead_code` 的 `include_fields=false`，可用 `--include-fields` 打开。所有列出的行（含正向的 `framework_usage`）都计入 `findings_total` 与 `by_type`，同时 `summary.framework_usage_total` 单独再给一次计数；`framework_usage` 永不属于死代码候选集合。

报告文件命名为 `<out>/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}`（本地时间戳；同时输出两种格式时共用同一前缀）。成功时 stdout 打印一行 JSON 回执 `{ok:true, exit_code:0, kind, format, report_schema_version, files:[...], findings_total, message:""}`，其中 `files` 是已写出的报告绝对路径。失败时 stderr 打印 `[audit] <原因>`（参数错误时附带用法），且非 Markdown 输出时 stdout 还会打印失败回执 `{ok:false, exit_code, error:"index_unavailable"|"audit_failed", message}`。

退出码：

| 退出码 | 含义 |
|--------|------|
| `0` | 报告生成成功 |
| `2` | 参数错误：未知/缺少审计类型、未知参数、选项缺值、非法 `--format`、`--project-root` 不存在，或配置无效（`ConfigException`） |
| `3` | 索引不可用：数据库不存在、索引为空、索引为旧格式（legacy）、AST 用法证据不完整，或无法评估索引状态。不生成报告；错误信息提示先运行 `java -jar java-code-indexer-3.2.0.jar --project-root <dir> --data-dir <dir> --index`（或通过 MCP `initialize`/`reindex`） |
| `1` | 其他运行时错误（例如写报告失败） |

报告 schema（JSON，`report_schema_version: 1`）：

- `metadata` — `tool_version`、`generated_at`（ISO-8601 UTC）、`project_root`、`data_dir`、`git {commit, dirty, dirty_digest, dirty_files}`、`index {state, detection, message, ...}`（索引健康度评估，去掉变更路径列表）。
- `summary` — `findings_total`（列出发现的总数，包含正向的 `framework_usage` 归类，它们不是死代码候选）、`by_type {dead_code, dead_code_uncertain, framework_usage, read_write_asymmetry, config_unbound, config_bound_but_unread}`（只填充本次范围内的类型），以及各审计明细：`dead_code`（MCP `detect_dead_code` 的 summary）、`framework_usage_total`（3.2.0）、`half_wired {components_total}`、`config`（MCP `audit_config_tree` 的 summary）。
- `findings[]` — `{id, type, name, qualified_name, file, line, confidence, reason, verify_commands[], evidence[], details}`；每条候选/目标一项，原始 MCP 条目完整保存在 `details` 中。
- `evidence[]` — 扁平的 `{finding_id, type, file, line, role, location}`，`location` 为 `file:line`（`role` 如 `definition`、`usage_sample`、`write_method`、`read_method`、`prod_call`、`occurrence`）。
- `verify_commands[]` — 汇总所有 finding 的核实命令，去重保序。
- `coverage` — 本次范围内各项：`dead_code {statement, include_fields, include_uncertain, usage_evidence_complete, usages_indexed, ast_usage_version, usage_status}`、`half_wired {statement}`、`config {statement}`（3.2.0 在 `dead_code`/`half_wired` 的 statement 中注明校准后的规则）。
- `limits[]` — 覆盖范围限制与注意事项（始终包含“静态候选不是证明”；索引为 stale 时给出提示）。审计是静态分析：反射、动态代理、SpEL/EL、模板、生成代码与未索引的外部调用方不在覆盖范围内，删除或修改前必须逐条核实。

Markdown 报告包含相同数据，章节为 `摘要`、`发现`、`证据表（file:line）`、`核实命令（全部去重）`、`coverage（覆盖范围）`、`limits（限制）`。stale 索引仍可审计，报告会在 `limits` 中注明状态；建议先 `reindex` 再重新生成。

---

## MCP 工具（full 档 34 个；core 档 6 个任务型 facade）

> 本中文表格为概览；最新、完整的契约与参数语义以英文 [README.md](README.md) 为准（`search_code` 的 `source`/`matches`/`workspace_scan`、索引就绪度字段、本地控制面 HTTP 等）。单项目模式 full 档注册 32 个工具（`list_projects` / `search_all_projects` 仅多项目模式）。

以 MCP 服务模式运行时，Java Code Indexer 提供以下工具：

### 核心档（core，3.0.0）：6 个 answer-first 任务型 facade

自 3.0.0 起，`tool_profile`（`config.yaml` 根级 `tool_profile` 或环境变量 `JINDEX_TOOL_PROFILE`）决定 MCP 暴露的工具面：

**3.3.0 核心 facade 的省 token 默认值（默认收紧，需要时显式放宽）：** facade 的 `limit` 默认降为 **5**（上限 200），brief 响应字节预算默认 `min(服务端 max_result_bytes, 12288)`——显式传 `max_result_bytes` 或 `detail=full`/`verbose=true` 可放宽。所有 facade 都接受 `summary_only=true`，其现行字段与计数语义见下方 **3.6.0**。brief 响应带 `verify`（最多 2 条下一步命令：`git grep -n -F '<符号>'` 与 `read <文件>:<行号>`）；`index.fresh` / `index.negative_claim_safe`（重建中或过期时为 false）用于标注否定性结论是否可靠。`full` 档既有 32/34 个工具契约保持不变。

**3.6.0 证据优先与可解释审计（向后兼容）：**
- `jcode_config` `trace`：brief 的 `evidence[]` 纳入命中的绑定，带 `file`、`line`、`field_path`、`matched_key`、`match_type`（`exact` / `parent_prefix` / `child_binding`）与可读 `note`；answer 与 `report.summary` 给出 `bindings_by_match`、`value_reads_note`，有字段绑定时 answer 直接附完整字段路径示例。`field_path` 是所属 `FIELD` 符号的完整限定名（如 `com.example.CacheProperties.redis`，不重复字段名）；`Environment` 读取点属于 `METHOD`，只给所属方法限定名，不伪造字段路径。`parent_prefix` 表示查询的是子键、绑定落在父配置对象上，**不是**该叶子键作为独立字段存在的证明。`value_reads=0` 只表示“当前静态可解析范围内未发现 `@Value` 读取点”，不等于配置无人使用或没有被读取。
- `jcode_audit`：每个候选有稳定 `reason_code` / `reason_label`、`review_priority`、`review_bucket`（高置信候选为 `likely_safe_to_delete`，删除前仍须按 verify 复核；中置信为 `needs_review`；低置信/uncertain/framework 为 `probably_still_used`）及人话 `confidence_reason`。`report.summary` / `counts` 含 dead code 与 uncertain 的原因分布、`uncertain_top_reasons`、`uncertain_top_reason_share`、实际过滤条件回显与被过滤数量。可传 `min_confidence: "medium"|"high"` 与/或 `reason: "<稳定原因码>"` 同时过滤候选和已展开的 uncertain；非法置信度返回 `invalid_min_confidence`。
- `jcode_routes`：路由证据带 `http_method`、`full_path`、`java_method`、`handler`、`controller`、`signature`、`parameters`、`return_type`；同一 Controller 的多条路由可按 handler 方法区分，不再共用请求 DTO/类名作为 `symbol`。重建索引后 `api_routes.symbol_id` 指向真正 handler 方法，查询侧仍兼容旧索引。
- 零结果 `answer` 直接写明能否作为否定证据及依据（索引 `fresh` 且 AST 用法信息完整）；索引过期或不完整时明确说明零结果不可靠，请先查 `jcode_index(status)`。
- `summary_only=true`：信封只含 `answer`、`counts`、`verify`、`next`、`index`（可选 `index_notice`）、`truncated`、`expanded:false`、`detail_omitted:true`，不返回 `evidence`、`report` 或明细列表。`counts.returned` 恒为 `0`、`expanded:false`，`has_more` 与 `total` 是“可展开匹配总数”账本，`note` 说明如何展开；`truncated`/`pagination` 不再作为“已返回行被截断”的内部计数出现。小型聚合分布和 `filters` 保留在 counts。`summary_only` 返回的 `next.cursor` 去掉 `summary_only` 后从同一 offset 展开；`summary_only`、`brief`↔`verbose` 等投影切换不使 cursor 失效，改动筛选条件仍返回明确的不匹配错误。`index_commit_line` 改用“无脏文件摘要（不适用或未知）”或“脏文件数未知/摘要 <digest>”，不再输出“? 个”。

- `full`（默认）：下表的既有工具保持不变（单项目 32 个；多项目额外有 `list_projects` / `search_all_projects`，共 34 个）。full 档调用任何 `jcode_*` 返回 `tool_not_available_in_full_profile`。
- `core`：`tools/list` 只暴露 6 个任务型 facade；调用既有工具（包括 `search_code`）返回 `tool_not_available_in_core_profile`。

| Facade | `mode` | 底层工具 |
|---|---|---|
| `jcode_impact` | `references`（默认）/ `implementations` / `overrides` / `tests` | `find_references` / `find_implementations` / `find_overrides` / `find_related_tests` |
| `jcode_routes` | 无 mode（列表/定位） | `find_api_routes` |
| `jcode_beans` | `dependencies`（默认）/ `dependents` / `conditional` / `by_annotation` | `get_bean_dependencies` / `get_bean_dependents` / `find_conditional_beans` / `find_by_annotation` |
| `jcode_config` | `trace`（默认）/ `bindings` / `audit` | `trace_config_key` / `find_config_bindings` / `audit_config_tree` |
| `jcode_audit` | `dead_code`（默认）/ `half_wired` / `all` | `detect_dead_code`（`half_wired` 额外附 `audit_config_tree` 未读字段计数） |
| `jcode_index` | `status`（默认）/ `reindex` | `index_status` / `reindex`（异步，返回 `job_id`） |

每个 facade 都接受 `limit`（默认 10）、不透明 `cursor`、`verbose`、`detail`（默认 `brief`，可选 `full`）、`max_result_bytes`、`fields` 与多项目 `project`；模式专属参数（`name`、`symbol_name`、`bean_name`、`config_key`、`http_method`、`include_uncertain`、`export` 等）与底层工具同名同义。

默认 `brief` 响应为固定信封：`answer`（一句话结论）、`evidence`（当前页最多 5 条 `{file,line,symbol,kind,note?}`）、`next`（`{"cursor":"…"}` 或 `null`）、`index`（`{state,commit,head,committed_line,refreshing?}`）、`truncated`（还有下一页或被字节预算截停时为 true）、`report`（`summary`/`total`/`pagination` 等摘要）。把 `next.cursor` 原样、配合**相同查询参数**回传即可取下一页；cursor 绑定 facade 名与规范化查询参数的哈希，换工具或改筛选条件会被拒绝。`verbose: true`（或 `detail: "full"`）在信封字段之外额外返回完整底层整形结果（列表、分页与 summary）。`jcode_audit` 的 `half_wired` 模式列出读写不对称组件，并在 `report` 附带 `config_bound_but_unread_total` 与最多 10 条样本。`jcode_index` 主要给 UI/自动化：`status` 把原始索引状态放进 `report`（同时带信封与 `index.committed_line`），`reindex` 异步返回 `job_id`。
| 工具 | 说明 |
|------|------|
| `find_symbol` | 按名称查找符号（类/方法/字段），支持 `*` 通配符 |
| `find_references` | 查找符号引用并给证据：索引格式 4 由 `symbol_usages` AST 用法在查询时解析，每条引用带 `ref_kind`、`receiver_type`、`arg_count`、`caller_symbol`、`resolution`（`exact`/`ambiguous`）、`basis` 与 `scope`（`production`/`test`）；重载按 receiver 类型与参数个数收窄。旧索引回退到名称级 `code_references`（`evidence_mode: "code_references"` + `notice`） |
| `get_call_graph` | 方法调用图 — 调用者、被调用者、或双向。支持 `filter`（all/project/jdk）和 `limit` 参数 |
| `search_code` | 搜索已索引符号/代码块 **与工作区文本文件**（默认 `source:"all"`，索引为空也能搜）：子串/通配/正则、`include`/`exclude`、`offset`/`limit` 分页、`file:line` + `column`、`scope`、`by_scope`、`sources`、`workspace_scan` 扫描统计 |
| `get_file_info` | 文件详情：符号（含 qualified_name）、代码块、调用关系 |
| `search_config` | 搜索配置文件（YAML / Properties / .env） |
| `find_dependencies` | 搜索项目依赖（Maven / Gradle） |
| `health` | 服务器健康检查，返回状态、统计信息与每个项目的索引就绪度（`state`、`indexing`、`notice`、`index_notice`），顶层含 `ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects` |
| `list_projects` | 列出项目及其就绪度字段，顶层含 `ready` / `not_ready`（仅多项目模式） |
| `search_all_projects` | 与 `search_code` 同引擎、同结果结构的跨项目检索（多项目模式）；未就绪项目在自己条目上带 `index_notice`，单项目失败进入 `errors` |
| `find_implementations` | 查找接口的所有实现类 |
| `find_overrides` | 查找方法的所有重写 |
| `find_usages` | 查找字段的所有使用位置 |
| `find_annotations` | 查找符号的所有注解 |
| `find_by_annotation` | 查找带特定注解的符号 |
| `find_api_routes` | 查找 API 路由映射（URL → Controller 方法） |
| `find_route` | 根据 HTTP 方法 + URL 路径查找 Controller 方法 |
| `get_type_hierarchy` | 获取完整的类继承层次结构 |
| `get_bean_dependencies` | 查找 Bean 的依赖（它依赖哪些 Bean） |
| `get_bean_dependents` | 查找依赖该 Bean 的其他 Bean |
| `find_related_tests` | 查找与源代码相关的测试类 |
| `reindex` | 在后台触发完整重建索引，立即返回 `status=accepted` 与 `job_id`（不会因全量索引耗时触发 MCP 超时）；任务对象的 `errors`/`warnings`/`ast_usage_pending_files` 报告 Java 解析错误、非 Java 告警与 AST 用法待重试文件 |
| `index_status` | 获取当前索引状态与统计信息；支持 `job_id`，返回新鲜度（`last_indexed_commit` / `head_commit` / `changed_files` / `state`）、AST 用法证据完整性（`ast_usage_version` / `ast_usage_expected_version` / `ast_usage_complete` / `ast_usage_pending_files` / `ast_usage_pending_sample`）与后台任务进度 |
| `search_symbols` | 高级符号搜索，支持类型/注解过滤 |
| `get_code_metrics` | 获取类的代码度量（代码行数、方法/字段数量） |
| `list_modules` | 列出自动发现的所有子模块（auto_discover 模式） |
| `find_bean_sources` | 查找 Bean 的定义位置（@Bean 方法） |
| `find_config_bindings` | 按前缀查找配置绑定：`@ConfigurationProperties` 字段、`@Value` 与 `Environment` 读取点 |
| `find_conditional_beans` | 列出带条件注解的 Bean 候选，按 `config_overrides` 静态评估 `@ConditionalOnProperty` → `present` / `absent` / `unknown`；默认把 `unknown` 折叠为计数，传 `include_unknown: true` 展开明细 |
| `trace_config_key` | 端到端追踪单个配置键：YAML/Properties/.env 定义 → 绑定字段 / `@Value` / `Environment` 读取点（`file:line`） |
| `complexity_report` | 获取代码复杂度报告（圈复杂度、认知复杂度） |
| `detect_dead_code` | 基于证据的审计报告：`dead_code[]` 只收录无正向且无歧义证据的符号；`uncertain[]`（默认折叠）收录歧义/仅测试/注解字符串/仅文本/仅自引用/索引不完整；**`framework_usage[]`（2.7.0 新增，始终返回）** 单列框架或反射使用（Logback XML setter、`@Autowired` 字段、record/Jackson/Lombok 访问器、配置绑定 setter），`category: "framework_or_reflective_usage"`、`confidence: "high"`、`reason` 为具体原因码；**`read_write_asymmetry[]`（始终返回）** 单列半接线组件。每项含 `confidence_reason`、`verify_commands` 与证据计数（`evidence.prod_refs`、`evidence.test_refs`、`evidence.last_test`）。支持 `include_uncertain`、`include_fields`、`export` 与统一输出参数 |
| `audit_config_tree` | 2.7.0 新增。配置树审计：`unbound_config_keys[]`（已定义但无任何 `@ConfigurationProperties`/`@Value`/`Environment` 消费的键）与 `bound_but_unread_fields[]`（已绑定但生产读取点为零的字段）。等价 `NoUnboundElementsBindHandler` 的静态版，限制见说明 |
| `find_circular_deps` | 检测类间的循环依赖 |

### 统一输出协议（分页、detail、字段投影）

26 个返回列表的 MCP 工具都经过同一个输出整形器（`OutputShaper`），调用方不需要为每个工具写分页逻辑。`search_code` 保留自己的 `offset`/`limit` 切片，只额外获得顶层 `pagination`；`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects` 与返回单个对象的 `find_route` 原样返回。

公共可选参数（会注入对应工具的 schema）：

| 参数 | 含义 |
|------|------|
| `offset` | 从 0 开始的起始位置，默认 `0`；非法或负数返回可读错误 `参数无效: offset …` |
| `limit` | 每页条数，按工具取默认值（多数为 20–50，`get_file_info` 200，`find_conditional_beans` 100）并钳制到 `max`；被钳制时返回 `limit_clamped: true`。`detect_dead_code` 上限为 500。非正数或非整数返回 `参数无效: limit …` |
| `detail` | `compact`（默认）把整形列表项中名为 `context`/`content` 的超长字符串截为 160 字符并标记 `context_truncated: true`，同时根据 `notice`/`coverage` 文本生成 `hint_codes`（`index_empty`、`legacy_index`、`indexing`、`coverage_limited`、`name_based_match`、`see_notice`）；`full` 返回原值且不生成 `hint_codes`。不作用于 `search_code` |
| `fields` | 字段白名单，可为字符串数组或逗号分隔字符串，如 `fields: "name,file,line,confidence"`。身份字段（`id`、`name`、`qualified_name`、`file`、`line`、`from_file`、`from_line`、`method`、`config_key`、`field_name`、`http_method`、`path`）始终保留；未知字段直接报 `invalid_fields: …` 并列出可用字段。不作用于 `search_code` |
| `max_result_bytes` | 投影后列表项的序列化 UTF-8 字节软上限；默认取 `config.yaml` 根级 `max_result_bytes`（未配置时 `32768`，加载时钳制到 `1024..524288`）。单次传参必须是 `1024..524288` 的整数，越界返回可读错误。每页每个列表至少返回一条，不会原地卡死。不作用于 `search_code` |

返回契约：

- **单列表工具**：顶层返回 `total`、`offset`、`limit`、`returned`、`has_more`、`next_offset`、`stop_reason`（被钳制时另含 `limit_clamped: true`）。`has_more` 为 `true` 时把 `next_offset` 作为下一次的 `offset`；最后一页 `has_more: false`、`next_offset: null`、`stop_reason: null`。否则 `stop_reason` 为 `limit`（按条数还有下一页）或 `byte_budget`（被 `max_result_bytes` 截停）。
- **多列表工具**：`get_call_graph`（`callers`/`callees`）、`detect_dead_code`（`dead_code`，展开时另有 `uncertain`、`framework_usage`、`read_write_asymmetry`）、`audit_config_tree`（`unbound_config_keys`/`bound_but_unread_fields`）、`trace_config_key`（`config_entries`/`bindings`）、`get_file_info`、`get_type_hierarchy` 顶层同样有上述字段；顶层 `next_offset` = `offset` + 仍有后续数据的列表中最小推进量，避免被字节预算截断的列表被跳过；顶层 `has_more` 表示任一列表还有后续，`stop_reason` 只要任一列表因预算截停即为 `byte_budget`，否则为 `limit`。此外还返回 `pagination: { <list>: { offset, limit, total, returned, has_more, next_offset, stop_reason } }`，每个 active 列表一项。
- `search_code` 的 `pagination { symbols, chunks, matches }` 含同样的分项字段，顶层另有 `has_more`、`stop_reason`、`limit_clamped`、`hint_codes`。
- `total` 保持工具原有语义：单列表为分页前完整结果条数；`get_call_graph` 为 callers + callees；`detect_dead_code` 为 `dead_code[]` 候选数（**不含** uncertain，其数量在 `summary.uncertain_total`）；其他多列表工具为 active 列表 `total` 之和。`pagination.<list>.total` 始终是该列表自身全量条数。
- `summary.returned`/`summary.truncated` 描述第一个列表（`detect_dead_code` 为 `dead_code`）的当前页：`truncated = max(0, total_candidates - offset - returned)`，即本页之外还未返回的 `dead_code[]` 候选数。`trace_config_key` 的 `config_entries_returned`/`bindings_returned` 按当前页重算。对 `detect_dead_code`，`total`、`summary.total_candidates`、`summary.returned`、`summary.truncated` 都只统计 `dead_code[]`；uncertain 使用独立的 `summary.uncertain_total`/`summary.uncertain_by_reason` 计数，展开时另有 `pagination.uncertain`。
- `detail` 与 `fields` 在分页之后生效，不改变 `total`/`returned`/`has_more`。
- `find_conditional_beans` 的 `present`/`absent`/`unknown` 名称数组按当前页 `beans[]` 重新生成；`summary.unknown_total`/`unknown_folded` 仍为全量计数。

### find_references 说明（AST 用法证据）

`find_references` 回答“这个方法、字段或类型在哪里被使用”。索引格式 4 起证据来自 `symbol_usages`：解析 Java 源码时由 `SymbolUsageExtractor` 逐文件写出的 AST 用法表；查询时由 `UsageResolver` 在内存中重算“这条用法是否指向该符号”，它不是预先固化的调用边。

- **目标选择**：传 `symbol_id` 精确定位符号（重载首选，`find_symbol` 结果中有 `id`）；或传 `symbol_name` 按简单名/全限定名的子串或 `*` 通配匹配。`symbols_matched[]` 列出所有匹配符号（`id/name/qualified_name/kind/file/line`），每条 `references[]` 带 `symbol_id` 与 `target`（目标全限定名）。一个名称命中多个重载时，每个被命中的符号分别列出其引用；歧义用法按重载分别计入。
- **引用字段**：`id`、`symbol_id`、`target`、`from_file`、`from_line`、`ref_kind`（`CALL`/`METHOD_REF`/`FIELD_ACCESS`/`NAME_USE`/`TYPE_USE`/`CTOR`/`ANNOTATION`）、`ref_name`、`qualifier`、`receiver_type`（能静态推断时的 receiver/owner 类型）、`arg_count`、`caller_symbol`（lambda 内的用法归属外层方法）、`context`、`resolution`（`exact`/`ambiguous`）、`ambiguous`、`basis`、`scope`（`production`/`test`）。
- **解析规则**：receiver 为 `this`/`super`/裸名时从外层类型及其父类/接口查找成员；类型明确的局部变量/字段/方法返回/类名 receiver 将候选收窄到该类型层次；再用参数个数区分重载。receiver 类型未知或属于索引外的外部类型时退化为“名称 + 参数个数”：唯一候选为 `exact`（`basis: "exact_by_unique_name"`），多个候选为 `ambiguous`（`basis: "same_name_multiple_candidates"`）。receiver 是项目内已知类型但其层次中不存在该成员时记为 `external`（`no_member_in_receiver_type_closure`），不制造同名歧义。
- **接口/父类分派展开（P2）**：当 receiver 解析到项目内类型且命中的是可覆盖方法时，解析器会把目标展开到所有已索引子类型（沿 `extends`/`implements` 传递，泛型父类名做归一化）中同名同参数个数的覆盖方法。展开后的这条用法对声明方法与每个覆盖方法都记为 `exact`，并在 `basis` 末尾追加 `subtype_dispatch`（如 `receiver_type+subtype_dispatch`）。正因如此，经接口类型 DI 字段或参数发出的调用（如 `Greeter greeter; greeter.greet("x")`）才能给 `GreeterImpl.greet` 提供使用证据。展开是静态启发式：子类型中同名同参数个数的方法被视作覆盖，子类型只包含索引内类型。`super` 限定调用（`super.ping()`/`super::ping`）在 receiver 解析之前单独处理，只指向父类型方法（`basis: "super_type"`），绝不会被子类覆盖方法分掉证据。未知或外部父类型被忽略而不报错。
- **顶层字段**：`symbols_matched[]`、`references[]`、`total`、`exact_count`、`ambiguous_count`、`unresolved_same_name_usages`、`usages_indexed`、`evidence_mode` 与 `notice`。格式 4 索引的 `evidence_mode` 为 `"symbol_usages"`。**`ambiguous` 不是已使用的证明**：它表示多个同名候选中至少一个可能接收该调用；只有 `exact` 是正向证据。
- **旧索引回退**：没有 `symbol_usages` 时回退到存储的名称级 `code_references`，返回 `evidence_mode: "code_references"` 与 `notice`；该模式无法区分重载，也不区分生产/测试，`symbol_name` 查询沿用其原有 `limit` 行为。
- **覆盖边界**：只覆盖已索引文件里静态可见的 Java 结构。反射、`MethodHandle`、动态代理/SpEL、字节码生成、指向外部 jar 的调用、被 gitignore/未索引路径中的用法，以及无法推断 receiver 类型的用法不可见或退化为名称级匹配（如上）。`unresolved_same_name_usages > 0` 时不能据此断言某符号未被使用。
- 分页使用下文统一输出协议的 `offset`/`limit`/`detail`/`fields`/`max_result_bytes`。

### get_call_graph 参数

```json
{
  "method_name": "com.example.Service.save",
  "direction": "both",           // "callers" | "callees" | "both"
  "filter": "project",           // "all" | "project" | "jdk"
  "limit": 50                    // 每个方向的最大返回数
}
```

### get_call_graph callee 类型推断

对于无法解析的方法调用，系统会自动推断其类型并返回 `type` 字段：

| type 值 | 说明 |
|---------|------|
| `JDK` | JDK 标准库方法 |
| `VARIABLE_METHOD` | 变量方法调用 |
| `STATIC_METHOD` | 静态方法调用 |
| `OPTIONAL` | Optional 操作 |
| `STREAM` | Stream 操作 |
| `RECORD_ACCESSOR` | Record 访问器 |
| `UNKNOWN` | 无法推断 |

### detect_dead_code 说明（摘要，完整契约见英文 README）

- 返回的是**候选清单**而非确定性结论，问题定义为“在已索引的 Java 源码里找不到任何正向使用证据的符号”。参数：`limit`（默认 50，上限 500）、`offset`、`include_fields`（默认 `false`）、`include_uncertain`（默认 `false`）、`export`（布尔，默认 `false`）、`detail`、`fields`、`max_result_bytes` 及多项目模式的 `project`。`framework_usage[]` 与 `read_write_asymmetry[]` 始终返回（随 `offset`/`limit` 分页），没有展开开关；只有 `uncertain[]` 由 `include_uncertain` 折叠。
- 两阶段：先按排除规则过滤无法由静态引用判定的符号并计入 `excluded_by`（非 Java 源码、测试源码、接口、record、enum、Lombok 类/合成访问器、`@Override`/结构 override、框架入口如 `@Bean`/`@Scheduled`/`@EventListener`/请求映射/`@KafkaListener` 等消息监听/`@Test` 与 JUnit 生命周期/AOP 等、`main`、注入/持久化/配置绑定字段、接口/枚举常量、record 组件/访问器、Lombok 字段等）；框架注解词表由 `analysis/FrameworkRules` 数据化管理（`Target` TYPE/METHOD/FIELD × `Category` FRAMEWORK/INJECTION/CONFIG_BOUND/PERSISTENCE/LOMBOK），新增框架覆盖只需加规则；类型级框架注解（`@Service`、`@Component`、`@Configuration`、`@SpringBootApplication`、`@Mapper`、`@Entity`、测试切片等）同样计入 `framework_entrypoint` 排除项。其余候选再评估四类证据来源（前三个彼此独立）：结构化引用 `code_references`、AST 用法 `symbol_usages`（查询时经 `UsageResolver` 解析：`exact` 为精确生产用法，`ambiguous` 为生产代码中的歧义用法）、旧调用边表 `calls`（仅当索引没有 `symbol_usages` 时参考）、**所有已索引 `.java` 源文件**的词法扫描：
  - **正向证据**（生产代码结构化引用，或精确解析到该符号的 AST 生产用法/精确生产调用边）→ 已使用，**直接剔除**，不进入任何列表也不计入 `excluded_by`。
  - **歧义证据**（生产代码中歧义的 AST 用法 `ambiguous_usage`，即多个同名候选可能接收或 receiver 未知且同名不唯一；仅测试引用/用法 `used_only_by_tests`；仅在注解字符串字面量中被提及的标识符 `annotation_string_mention`，如 `@Value("#{vault.refresh()}")`、`@PreAuthorize("@auth.check()")`，不做表达式求值，仅按名称匹配；仅在普通字符串字面量或文本块中被提及的标识符 `string_literal_mention`（3.2.0，如日志文本/文档字符串中的方法名；不做求值；覆盖文本块，不覆盖注释或 import）；仅词法文本提及 `text_mention_only`；仅自引用 `self_reference_only`）→ 进入独立的 `uncertain[]`，`confidence: "low"`，绝不混入 `dead_code[]`。`ambiguous_usage` 只在没有生产精确引用/用法时出现。`summary.uncertain_total`/`uncertain_by_reason` 始终为全量计数；`uncertain[]` 默认折叠不输出，`include_uncertain: true` 才展开。
  - **无任何正向/歧义证据**（无生产引用、无精确生产调用、无测试引用、无歧义调用、无文本提及）→ 才进入 `dead_code[]`。仅非 public/protected API（private/包级）且文本扫描完整时 `confidence: "high"`；public/protected 为 `medium`、`reason: "public_api_no_internal_usage"`；文本扫描缺失/不完整也降为 `medium`。不存在“确信未使用”类别。
- 文本扫描使用词法级标识符提取：先剥离注释、字符串、字符/文本块、import/package 语句与符号声明本身，剩余代码标识符只作为 `text_mention_only` 证据进入 `uncertain`，不再把候选直接排除。注解实参内的字符串字面量单独扫描并只作为更低优先级的 `annotation_string_mention` 线索（`text_occurrences` 不计数，`evidence.annotation_string_mentions` 计数）。3.2.0 起普通字符串字面量与文本块中的标识符单独扫描，只作为 `string_literal_mention` 进入 `uncertain`（`text_occurrences` 不计数）。字段默认折叠；`include_fields: true` 后才列为候选。
- 输出：`summary`（含 `total_candidates`、`uncertain_total`、`uncertain_by_reason`、`framework_usage_total`、`framework_usage_by_reason`、`read_write_asymmetry_total`、`high_confidence`、`medium_confidence`、`include_fields`、`include_uncertain`、`uncertain_expanded`、`usages_indexed`、`unresolved_usages`、`external_usages`、`usage_status`、`usage_evidence_complete`、`returned`、`truncated`、`scanned_symbols`、`java_unreferenced_symbols`）、`dead_code[]`、可选 `uncertain[]`、可选 `framework_usage[]`、可选 `read_write_asymmetry[]`、可选 `export`、`excluded_by`、`text_scan`、`coverage`、`notice`，证据不完整时另有 `warning`。`dead_code`/`uncertain`/`framework_usage` 每项含 `name`、`qualified_name`、`kind`、`file`、`line`、`reason`、`confidence`、`confidence_reason`（说明文字）、`category`、`text_occurrences`、`resolution_bases`、`verify_commands`、`evidence { exact_usages, ambiguous_usages, test_usages, prod_refs, test_refs, last_test, self_usages, annotation_string_mentions, unresolved_same_name_usages, resolution_bases, sample_locations }` 及字段候选的 `is_field: true`。`usages_indexed` 为参与判定的 AST 用法条数，`unresolved_usages` 为解析器未能解析的用法数，`external_usages` 为 receiver 属于外部/不可解析到项目代码的用法数。
- 旧索引（无 `symbol_usages`）回退到 `calls` 表与存储引用作为正向证据，`coverage`/`notice` 会说明；重建到格式 4 后才具备按 receiver 类型/参数个数精确化的证据。
- `coverage` 是说明性字符串，始终声明静态覆盖不完整：反射、动态代理、SpEL、模板引擎、生成代码、未索引模块/被 gitignore 的调用方均不可见；`summary.truncated` 是本页之外被分页截断的候选数量。删除任何代码前必须结合 `find_references`、调用图 `coverage`、包含 ignored 文件的 `git grep` 与运行态复核。
- **证据完整性门槛（2.6.3）**：判定前先检查 `usage_status`（优先级从高到低：`indexing` 后台索引进行中 / `ast_usage_missing` 缺少 `ast_usage_version` / `ast_usage_version_mismatch` 版本不符 / `ast_usage_pending_files` 存在失败的 Java 文件 / `complete`）。仅当 `usage_status: "complete"` 时才会输出 `dead_code[]` 候选；否则 `summary.usage_evidence_complete: false`、`dead_code[]` 为空，原本的候选全部进入默认折叠的 `uncertain[]`（`reason: "usage_index_incomplete"`、`confidence: "low"`），响应顶层附 `warning`，并使健康度缓存立即失效以便随后的 `index_status` 反映 stale。`summary` 新增 `usage_status`、`usage_evidence_complete`、`ast_usage_version`、`ast_usage_expected_version`、`ast_usage_pending_files`。仅 `symbol_usages` 为空不算证据缺失（健康项目可能确实没有任何用法）。
- **框架/反射使用单列 `framework_usage[]`（2.7.0，3.2.0 校准）**：被框架或反射使用的符号不再混在 `dead_code[]` 或 `uncertain[]` 里，而是进入始终返回的独立列表 `framework_usage[]`（随 `offset`/`limit` 分页，没有展开开关；全量计数在 `summary.framework_usage_total`）。每项 `category: "framework_or_reflective_usage"`、`confidence: "high"`（这是“正向的框架使用”归类，不是死代码候选），`reason` 为具体原因码：`logback_reflection_setter`（项目内 `logback*.xml` 中 `class="…"` 引用的工程类之 `setX` 方法；扫描跳过 `.git/target/build/out/dist/node_modules/.idea/.jindexer/innerdoc`，递归深度 12；**3.2.0 校准**：仅当实例化该类的 XML 元素声明了匹配的属性子元素，如 `<queue-size>` 对应 `setQueueSize`；无属性子元素的类沿用旧的按名启发式；未在 XML 配置的 `setX` 不再被排除，回落到普通证据规则）、`logback_xml_class`（3.2.0，`<appender>/<encoder>/<filter>/<layout>` 等 XML 中被引用的类自身）、`injected_field`（`@Autowired`/`@Value`/`@Resource`/`@Inject` 字段）、`record_accessor`（record 组件访问器）、`jackson_accessor`（类上带 `JACKSON_ANNOTATIONS` 中任一 Jackson 注解时的 JavaBean 访问器，如 `@JsonCreator`/`@JsonProperty`/`@JsonGetter`/`@JsonSetter`/`@JsonValue`/`@JsonAnyGetter`）、`jackson_annotated_field`（3.2.0，`include_fields=true` 时带 Jackson 注解的字段作为框架使用归类）、`lombok_generated_accessor`（`@Data`/`@Getter`/`@Setter`/`@Builder` 等 Lombok 类的 JavaBean 访问器）、`configuration_binding_accessor`（`@ConfigurationProperties` 类的 setter）、`persistence_accessor`（`@Entity`/`@Document` 等持久化类访问器）。条目与其他候选同构（同一套 evidence/verify_commands），**没有 `evidence.framework_usage_details` 字段**。
- **读写不对称报告 `read_write_asymmetry[]`（2.7.0，3.2.0 校准）**：新增 `ReadWriteAsymmetryAnalyzer`，对每个类的方法按名称与返回类型分角色：`WRITE_PREFIXES` 开头的方法（`set/with/put/add/remove/delete/save/store/cache/publish/emit/send/handle/process/update/insert/upsert/append/register/…`，完整列表见 `ReadWriteAsymmetryAnalyzer.WRITE_PREFIXES`）归为写入型；**3.2.0 校准**：不再把所有 `void` 方法视为写入型，只有以写入动词前缀开头的 void 方法才算，`render`、`run` 等非写动词 void 方法既不算写入也不算读取（避免展示型 void 方法掩盖真正的半接线写入方法）；`get*/is*/has*` 与 `find*/query*/list*/load*/read*/count*/…`（`READ_PREFIXES`）以及其他非 void 返回值方法默认归为读取型。调用数仅统计解析到该方法的 **`EXACT` 生产 `CALL` 用法**（自调用、歧义/未解析调用不计，测试文件调用单列 `test_calls`）。**3.2.0** 起 owner 类带框架注解（Lombok、Jackson、`@ConfigurationProperties`、持久化 `@Entity`/`@Document` 等）的类跳过。当类同时有两种角色、读取侧至少有 1 次生产调用、写入侧生产调用为 0 时进入 `read_write_asymmetry[]`：`class_name`、`qualified_name`、`file`、`line`、`category: "read_write_asymmetry"`、`confidence: "medium"`、`reason: "read_paths_called_but_write_paths_uncalled"`、`confidence_reason`（说明文字）、`write_prod_calls`、`read_prod_calls`、`write_test_calls`、`read_test_calls`、`write_methods`/`read_methods`（每项 `name`、`qualified_name`、`line`、`method_kind`（`WRITE`/`READ`）、`prod_calls`、`test_calls`、`prod_call_locations` 最多 5 处）、`verify_commands`。这是半接线组件的启发式线索（反射/框架回调/未索引模块不计入），必须结合 `verify_commands` 与运行态复核；始终返回在 `read_write_asymmetry[]`（随 `offset`/`limit` 分页，没有展开开关）；全量计数在 `summary.read_write_asymmetry_total`。
- **候选项直接给出生产/测试引用数（2.7.0）**：`dead_code[]`、`uncertain[]`、`framework_usage[]` 的每项在 `evidence` 内带 `prod_refs`（生产 `exact_usages + ambiguous_usages`）、`test_refs`（`test_usages`）、`last_test`（`sample_locations` 中第一条测试文件路径的 `"file:line"` 字符串，没有则为 `null`）；顶层带 `confidence_reason`（按 `reason` 映射的中文说明文字，不是枚举码）与 `verify_commands`（两条可直接执行的 `git grep -n -F '…'`，第二条限定 `'*.java'`）。`used_only_by_tests` 直接显示 `evidence.prod_refs: 0`、`evidence.test_refs: N`、`evidence.last_test: "…"`，不必再手工 `git grep`。`read_write_asymmetry[]` 用上一条列出的调用计数字段，不含 `evidence`、`prod_refs`/`test_refs`。
- **批量导出（2.7.0）**：`detect_dead_code` 新增 `export` 布尔参数（默认 `false`）。传 `true` 时把完整未截断报告（`dead_code`、`uncertain`、`framework_usage`、`read_write_asymmetry` 四个全量列表，以及 `summary`、`totals`、`excluded_by`、`usage_status`）写入项目根 `.jindexer/exports/dead-code-<yyyyMMdd-HHmmss-SSS>.json`，不受 `limit`/`include_*`/`max_result_bytes` 影响（四个列表均全量导出，不受折叠标志限制）；响应附 `export { file（绝对路径）, relative_path, bytes, lists（四个列表的全量条数）, hint }`，同时照常返回按预算整形的分页结果。导出失败时该字段为 `{ error: "export_failed: …" }`。日常仍然用 `offset`/`next_offset` 翻页。

**配置树审计 `audit_config_tree`（2.7.0）**：新增 `audit_config_tree` 工具（无额外专用参数，只用 `project` 与公共输出参数；`limit` 默认/钳制 50/200），总是计算并返回两个列表。`unbound_config_keys[]`：索引内配置源（YAML/Properties/.env）中存在、但与任何静态绑定都不匹配的键——匹配方向为“键等于已绑定键，或是某个已绑定键的前缀父容器”；绑定键来自 `@ConfigurationProperties` 前缀及其字段名（`prefix.<kebab-case field>`）、`@Value("${key}")` 与 `Environment` 字面量读取；键经 camelCase↔kebab-case 规范化（`.env` 下划线近似转点）后分组比较。每项：`key`、`normalized_key`、`value`、`config_type`（YAML/PROPERTIES/ENV）、`file`、`line`、`occurrences`、`locations`（最多 10 个 `file:line`）、`confidence: "medium"`、`reason: "no_static_binding_consumer"`、`confidence_reason`、`verify_commands`。`bound_but_unread_fields[]`：`binding_type == "ConfigurationProperties"` 的绑定字段中，生产代码零读取的项——既没有排除 getter/setter/构造器/同类访问器方法外的 `EXACT` 字段用法，也没有任何 `ref_name` 为 `getX`/`isX`/字段名的生产方法用法；每项：`config_key`、`normalized_key`、`field_name`、`binding_type`、`owner_class`、`owner_qualified_name`、`file`、`line`、`getter_names`、`field_prod_reads`、`getter_prod_calls`、`confidence: "medium"`、`reason: "bound_but_no_getter_or_field_read"`、`confidence_reason`、`verify_commands`。顶层 `summary { distinct_config_keys, bindings_total, configuration_properties_fields, unbound_config_keys_total, unbound_config_keys_returned, bound_but_unread_fields_total, bound_but_unread_fields_returned }`、`coverage`、`notice`。限制：不感知 `Binder`/整体 `Map`/`List` 绑定、`@ConfigurationPropertiesScan`/构造器绑定、第三方自动配置与常量拼接键；不覆盖反射、SpEL、模板、Lombok 生成方法体、未索引模块，`getter_prod_calls` 按方法名匹配而非接收者类型；所有结果均为 `medium` 置信候选，须用 `verify_commands` 与运行态复核。

**AST 用法版本与失败重试清单（2.6.3）**：每轮索引结束总是写入 `ast_usage_version`（期望值 `"1"`，表示已对当前全部 Java 文件**尝试**提取 AST 用法）；本轮仍解析/读取失败的 Java 文件（JSON 语法损坏、非法编码等）记入 `ast_usage_failed_files`（换行分隔相对路径）。后续增量/完整索引除哈希变化的文件外只重试该清单中的文件，不再整仓全量重解析；清单清空后恢复纯哈希增量。`IndexResult` 新增 `warnings` 与 `astUsagePendingFiles`，后台 `job` 新增 `warnings`、`ast_usage_pending_files`（`errors` 原本已有，现在包含 Java 解析器错误；非 Java 解析器错误进 `warnings`）。`index_status`/`health.project_stats[]`/`list_projects` 条目新增 `ast_usage_version`、`ast_usage_expected_version`、`ast_usage_complete`、`ast_usage_pending_files`、`ast_usage_pending_sample`；版本缺失报告 `state:"stale"`、`detection:"ast_usage_missing"`，版本不符或有待重试文件报告 `state:"stale"`、`detection:"ast_usage_incomplete"`。完整契约与插件适配指引见英文 [README.md](README.md) 与 `doc/plugin-integration-2.6.3.md`。

**索引新鲜度：提交与工作区摘要（2.7.0）**：索引完成时除 `last_indexed_commit` 外，还记录 `worktree_dirty_digest`（当前全部脏/未跟踪路径排序后的 SHA-256 前 16 位十六进制）与 `worktree_dirty_files`（脏条目数），由 `GitInfo.worktreeDirtyEntries`（`git status --porcelain=v1 --untracked-files=all`）与 `GitInfo.worktreeDigest` 计算。`index_status`/`health` 新增 `index_worktree_digest`、`current_worktree_digest`、`indexed_worktree_dirty_files`、`current_worktree_dirty_files`。记录的提交与当前 `HEAD` 不一致（切分支/合并/新提交）→ `state: "stale"`、消息说明落后于 git HEAD；同一 `HEAD` 但脏路径摘要变化 → `state: "stale"`、`detection: "worktree_changed"`。**`index_commit_line` 的返回位置**：带顶层 `project` 字段的普通查询工具结果顶层附带该行（“索引对应提交 <short> vs 当前 HEAD <short>”，`index_status` 在 git 工作区顶层也直接返回）；`health` 顶层不含这些 git 字段，它们在 `health.project_stats[]` 与 `health.index_notice` 内。状态/控制类工具（`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`）不走通用 notice 装饰；非 git 目录省略这些字段。摘要只覆盖路径名，不覆盖文件内容；非 git 项目或空索引在评估时不执行 `git status`（避免大仓库/临时目录评估卡顿）。旧索引缺少这些字段时为 `null`，重跑一次 `reindex` 后生效。

### 索引范围与 `.gitignore`

全量/增量索引、过期文件清理与 `search_code` 工作区文本扫描共用同一范围：先排除内置目录（`target`、`build`、`.git`、`node_modules`、`.jindexer`、`.idea`），再服从 `.gitignore`（根与嵌套、`!` 取反、锚定与仅目录规则、`.git/info/exclude`），随后是 2.7.0 默认解析噪声排除（`innerdoc/**`、`tmp/**`、`temp/**`、`.tmp/**`，与 `.gitignore` 层一同在 `respect_gitignore: true` 时生效，索引与 `search_code` 工作区扫描都适用），再应用 `exclude_patterns`。`include_patterns` 只限制进入索引的文件，不限制 `search_code` 文本扫描；`search_scope` 字段回显实际生效的范围。

**非 Java 源文件默认不索引（2.7.0）**：默认只索引 `.java` 源文件、配置文件（`.yml`/`.yaml`/`.properties`/`.env`）与 `pom.xml`/`build.gradle`/`build.gradle.kts`。Kotlin/Scala/Shell 脚本（例如 vendored 的 `innerdoc/**` 下 shell 脚本）不再进入索引，也不会再产生失败解析项导致 AST 证据不完整。需要时在 `config.yaml` 设置 `index_non_java_sources: true` 恢复 Kotlin/Scala/Shell 索引；已有索引需完整 `reindex` 清理已索引的非 Java 文件。`search_code` 文本扫描不受源文件类型限制。配置变更或 `.gitignore` 变化后，索引内数据才会同步；结构工具（`find_references`、`get_call_graph`、`detect_dead_code` 等）看不到未索引文件中的用法。

**构建清单解析与列表分页（2.8.0）**：`find_dependencies` 只读取项目自身 `<dependencies>` 下的直接 Maven 依赖（不再混入 `<exclusions>`、`<dependencyManagement>`、插件与 profile），子模块未声明版本时正确回退到 `<parent>` 的版本，`${project.version}` 生效，同名 `artifactId` 多次出现各有准确行号。Gradle 解析支持旧式命名参数/闭包（`group = '…' name = '…' version = '…'`，可跨行），作用域按真实语义归类（`api`→`compile`、`runtimeOnly`→`runtime`、`compileOnly`/`kapt`/`annotationProcessor`→`provided`、`test*`→`test`），版本变量支持 `gradle.properties` 的点号键（如 `${gson.version}`），注释与普通字符串不再被当作依赖。多模块发现跳过父目录/`.` 目录/重复模块及非代码的 `include` 文本；`*.gradle.kts` 不再被 Kotlin 解析器重复处理。`search_config` 与 `find_dependencies` 的 `query` 把 `%`、`_`、`\` 按字面量匹配（`find_dependencies` 的 `query="*"` 仍表示全部），校验 `limit`/`config_type`/`dep_type`，并用 `limit`/`offset`/`next_offset` 翻页、`total` 返回真实 `COUNT(*)`。旧版平铺配置别名在同一小节下可共存（嵌套写法仍优先）；YAML 布尔位写未加引号的整数 `1`/`0` 会报 `config_error`，请写 `true`/`false`。

**配置解析修复与 Ant/Ivy 依赖（2.9.0，#8/#10）**：YAML 配置条目的 `line` 改为取每个嵌套叶子键自身映射节点的行号（此前同名叶子键可能取到文件中另一处的位置）。`.properties` 解析支持空白分隔（`key value`、`key = value`）、`#`/`!` 注释、奇数个尾部反斜杠表示的逻辑行续行、`\uXXXX`/`\n`/`\t`/`\r`/`\f` 转义与 UTF-8 BOM；值后面的 `#` 属于值的一部分（Java properties 没有行内注释）。`.env` 解析剥离小写 `export ` 前缀与未加引号值里前有空白的 ` #` 行内注释，同时保留带引号值与 `https://host/#frag` 这类 URL 中的 `#`。`find_dependencies` 新增解析 `ivy.xml` 与 `build.xml` 内联 Ivy `<dependency>` 元素（`dep_type: "IVY"`，`scope` 按 `conf` 启发式推断：`compile->default(compile)`→`compile`、`test`→`test`、`provided`/`system`→`provided`、`runtime`→`runtime`）。这是静态属性解析，不执行 Ant，`fileset`/`pathelement`/`file` 依赖不计入；Ant 多模块构建不会被自动发现，仅解析扫描根目录内模块。结果带 `notice` 说明这些限制；已有数据库就地迁移（`dependencies` 的 CHECK 约束加入 `'IVY'`），默认 `include_patterns` 追加 `**/build.xml`、`**/ivy.xml`。`build.xml`/`ivy.xml` 中未写 `org` 的依赖回退 Ivy `<info organisation>`；同一依赖在 `ivy.xml` 与 `build.xml` 重复出现会各计一行。

**扫描范围指纹（2.5.0）**：索引记录生效范围的 `scope_fingerprint`（`scope-v1:…`，包含 `include_patterns`、`exclude_patterns`、`respect_gitignore` 及实际生效的 `.gitignore` / `.git/info/exclude` 内容）；`index_status` / `health` 同时返回 `current_scope_fingerprint`。二者不一致时报告 `state:"stale"`、`detection:"scope_changed"` 并提示 `reindex` 全量重建——长驻进程也会重新读取配置并检测 `.gitignore` 变化。扫描范围配置非法（如 `include_patterns` 不是字符串列表）时报告 `state:"unknown"`、`detection:"config_error"`，沿用上一次有效范围直到修正。2.5.0 的索引格式为 `3`，缺少指纹的索引会被识别为 `legacy` / `stale`；**2.6.0 起索引格式版本升至 `4`**（新增 `symbol_usages` AST 用法表，旧库升级时自动 `CREATE TABLE IF NOT EXISTS` 建空表），所有 `index_format_version < 4` 的索引都识别为 `legacy`，需完整 `reindex` 一次才能补齐指纹与 AST 用法证据（增量索引不会回填；旧格式上 `find_references`/`detect_dead_code` 保持回退兼容并在 `notice` 说明）。

**WAL 维护与存储指标（2.5.0）**：全量索引/重建完成后自动尽力执行 `PRAGMA wal_checkpoint(TRUNCATE)`，回执在 `IndexResult.maintenance` 与 `index_status.maintenance.last`；增量索引不执行阻塞式 TRUNCATE，仅依赖 `wal_autocheckpoint=1000`。`index_status` 与 `health.project_stats[]` 新增 `storage`（`dbBytes`/`walBytes`/`shmBytes`/`totalBytes`/`pageSize`/`pageCount`/`freelistPages`/`freeBytesEstimate`）和 `maintenance`（`state`/`last`）。空闲时可调用 `POST /v1/maintenance`（body `{"action":"checkpoint_truncate","project":"<可选>"}`）手动整理 WAL；忙时立即返回 `409 project_busy`，回执 `status` 为 `done`/`partial`/`failed`。完整契约见英文 [README.md](README.md) 的 *Local Index Control Plane* 与 *Maintenance and storage metrics*。

---

## 配置

在项目根目录创建 `.jindexer/config.yaml`（可选）：

```yaml
# === 项目路径 ===
# 项目根目录（CLI --project-root 会覆盖此配置）
project_root: /path/to/project

# 数据目录（存储 index.db）
data_dir: .jindexer

# === 索引设置 ===
# 索引线程数
indexing_threads: 4

# MCP 工具调用时，若索引为空/过期/旧格式则在后台自动刷新（不阻塞当次调用）
auto_refresh: true

# 最大文件大小（KB）
max_file_size_kb: 512

# 是否提取 Javadoc 注释
extract_javadoc: false

# 是否跟随符号链接
follow_symlinks: false

# 索引与工作区文本检索是否服从 .gitignore（含嵌套 .gitignore 与 .git/info/exclude）
respect_gitignore: true

# 是否同时索引 Kotlin/Scala/Shell 源文件（默认 false：只索引 Java 与配置/构建文件，避免解析噪声）
index_non_java_sources: false

# 包含的文件模式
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

# 排除的文件模式
exclude_patterns:
  - "**/target/**"
  - "**/build/**"
  - "**/.git/**"
  - "**/node_modules/**"

# === 存储设置 ===
# 数据库文件名
db_name: index.db

# === 日志设置 ===
# 日志级别：DEBUG, INFO, WARN, ERROR
log_level: INFO

# 启用详细日志
verbose: false

# === 文件监听 ===
# 启用文件变更自动重新索引
watch_enabled: true

# 监听模式: event (NIO WatchService) 或 polling (SHA-1 比对)
watch_mode: event

# 监听间隔（秒，polling 模式）
watch_interval_seconds: 5

# 去抖间隔（毫秒，event 模式）
watch_debounce_ms: 500

# 监听排除的目录
watch_exclude:
  - "**/target/**"
  - "**/build/**"
  - "**/.git/**"
  - "**/node_modules/**"

# === 多项目模式 ===
# 定义多个项目一起索引
projects:
  - name: backend
    root: /path/to/backend
  - name: frontend
    root: /path/to/frontend

# === 自动发现 ===
# 自动发现 Maven/Gradle 子模块
auto_discover: true
```

### 配置优先级

环境变量 → CLI 参数 → 配置文件 → 默认值

`auto_index_on_start` 还可用 `INDEXER_AUTO_INDEX_ON_START`（`true`/`false`/`1`/`0`/`yes`/`no`/`on`/`off`）或 CLI 参数 `--auto-index-on-start` / `--no-auto-index-on-start` 覆盖。

`auto_refresh`（3.1.0 新增，默认 `true`）可在 `config.yaml` 中设置，或用环境变量 `INDEXER_AUTO_REFRESH` 覆盖（环境变量优先）。取值严格校验：YAML 必须是真正的布尔值（`"true"`、`1` 等字符串/数字不合法）；环境变量只接受 `true`/`false`（大小写不敏感）；非法值在加载配置时抛 `ConfigException`（`config_error`），不会静默回退。没有对应的 CLI 参数。

启用后，当 MCP 查询类工具（full 档查询工具，以及 core 档业务 facade；状态/控制类工具 `health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects` 与 core 的 `jcode_index` 不触发）在调用入口发现索引为 `stale`/`empty`/`legacy` 时，当次调用基于当前索引立即返回，同时通过 `MaintenanceCoordinator`/`ReindexJob` 在后台调度刷新：**单飞**（同一项目同时只允许一个活动刷新任务，已有任务时不重复提交）、**冷却**（生产默认 15 秒/项目，从成功提交调度算起；窗口内被拒绝的尝试不重置时间戳）、**增量优先**（只有 `IndexHealthAssessor` 能给出完整变更路径的 mtime/git/worktree 型 stale 才增量），`legacy`、扫描范围变化（`scope_changed`）、空/无索引、无法确定变更集时走全量。

当次响应中：full 档查询结果的 `index` 对象为 `{state, refreshing, detection, last_indexed_commit, head_commit}`，并在顶层带 `refreshing` 布尔值；core facade 的信封 `index` 为 `{state, commit, head, committed_line, refreshing}`。刚提交自动刷新（或项目已有后台任务在运行）时 `refreshing: true`，`state` 为调用时观察到的状态（结果基于刷新前的索引）；空/过期/legacy/索引中时附带 `index_notice` 结构化提示（原有 notice 机制）。刷新完成后后续调用基于更新后的索引，恢复 fresh 后 stale/empty 提示消失。设为 `false` 只关闭入口后台调度：显式 `reindex`/`initialize` 与 HTTP 控制面仍可用，`auto_index_on_start` 保持原有启动语义。

**策略感知刷新（3.4.0）**：HTTP 控制面新增 `POST /v1/refresh`（body 可选 `{"project":"<name>"}`，空 body = 默认项目）。这是给插件/面板后台轮询用的入口，调用方不再自己判断刷新模式，由核心评估新鲜度后返回 `status`：`accepted`（已提交后台任务，含 `mode` `incremental`/`full`、`decision` `incremental_refresh`/`full_rebuild`、`changed_files`、`job_id`、`job`）、`fresh`（`decision:"noop"`，不建任务）、`already_running`（复用已有任务或索引器正在运行）、`cooldown`（含 `retry_after_ms`）、`disabled`（`auto_refresh=false` 时 `decision:"auto_refresh_disabled"`）、`manual_attention_required`（`unknown`/`error`/`config_error` 需人工处理）。已受理任务 `trigger` 固定为 `control_refresh`，与入口 `auto_refresh` 共用 single-flight、冷却与增量优先规则；不会把非 fresh 索引无条件全量重建（强制重建仍走 `POST /v1/reindex` 或 MCP `reindex`）。`auto_refresh=false` 同时关闭入口调度与该策略刷新入口，显式控制面重建/维护不受影响。插件侧应移除自己的刷新决策与 `--no-auto-index-on-start` 硬编码，只调用本接口；启动策略由核心配置（`auto_index_on_start`/`auto_refresh`/文件监听）决定。

**并发写与状态一致性（3.4.1）**：SQLite 单连接改为互斥访问——写事务全程独占连接、拒绝嵌套/重入；语句从创建到 `close()` 持有连接锁；事务遇 `SQLITE_BUSY`/`SQLITE_LOCKED` 回滚后按 100/200 ms 退避，最多尝试 3 次；后台索引任务仍遇忙锁时整体重跑至多 3 次（250/500 ms 退避，期间 `job.status` 保持 `running`），非忙锁错误不吞。状态侧，`index_status`、MCP `health`、`list_projects`、`GET /v1/status`、`GET /v1/overview` 与查询结果附带的 `index` 戳在后台索引/刷新进行中（`indexing`/`refreshing` 为 true 或 `job.status` 为 `queued`/`running`）绝不报告 `state:"fresh"`：收尾窗口（元数据已写完但任务尚未终态、此前健康度缓存为 `fresh`）统一返回 `state:"stale"`、`detection:"indexing"`，且 `indexing`/`refreshing` 与 `state` 来自同一份评估快照；任务进入 `succeeded`/`failed` 后下一次读取收敛为 `fresh` 且 `indexing:false`/`refreshing:false`（若索引确实新鲜）。调用方应以 `job.status` 终态判断任务完成，不要把 `stale` + `refreshing:true` 当作需要人工重建的信号。详见 [doc/plugin-integration-3.4.1.md](doc/plugin-integration-3.4.1.md)。

**工作区直达影响预检（3.5.0）**：多项目 `project` 支持配置别名、已配置项目根的规范化绝对路径/真实路径，以及唯一的相对路径后缀或目录名；同名目录/重复后缀/不存在仍拒绝，不回落第一个项目。`jcode_impact` 新增 `mode:"changes"`（`base` 可选，默认 `HEAD`；兼容 `since`）：读取工作区已跟踪改动与未跟踪非忽略文件，把变更源码聚焦为最多 6 个（`limit` 1–20）符号并逐个复用 precheck 摘要；最多扫描 50 个源码文件，结果附 `changes`、`impacts`、`risks`、`verify`、`next_steps`、`counts`、`index`、`truncated`（`next:null`）。仅配置/XML/SQL 改动、空 diff/空索引、未索引源码或截断都会明确写入风险和验证线索，不得视为“无影响”。详见 [doc/plugin-integration-3.5.0.md](doc/plugin-integration-3.5.0.md)。

### 完整配置项说明

| 配置项 | 类型 | 默认值 | 说明 |
|--------|------|--------|------|
| `project_root` | string | - | 项目根目录 |
| `data_dir` | string | `.jindexer` | 数据目录（存储索引数据库） |
| `indexing_threads` | int | `4` | 索引线程数 |
| `max_file_size_kb` | int | `512` | 最大文件大小（KB） |
| `extract_javadoc` | bool | `false` | 提取 Javadoc 注释 |
| `follow_symlinks` | bool | `false` | 跟随符号链接 |
| `respect_gitignore` | bool | `true` | 索引、增量索引、清理与 `search_code` 工作区扫描服从 `.gitignore`（根/嵌套、`!` 取反、`.git/info/exclude`）；设为 `false` 可纳入被忽略的路径 |
| `auto_index_on_start` | bool | `true` | MCP 启动且索引为空时是否后台自动索引；可被环境变量/CLI 参数覆盖 |
| `auto_refresh` | bool | `true` | MCP 查询工具调用入口检测到 `stale`/`empty`/`legacy` 索引时，后台调度刷新（`MaintenanceCoordinator`/`ReindexJob`：单飞、冷却、增量优先，仅 legacy/范围变化/空索引等走全量）；当次调用立即返回并带 `index.state`，刚调度或刷新进行中时 `refreshing:true`，绝不阻塞。严格校验；可用 `INDEXER_AUTO_REFRESH` 覆盖（`true`/`false`，大小写不敏感）；非法值抛 `ConfigException`；无 CLI 参数 |
| `max_result_bytes` | int | `32768` | 整形后 MCP 列表响应的默认 UTF-8 字节预算（加载时钳制到 `1024..524288`；必须为整数，否则配置校验失败）。单次调用可用 `max_result_bytes` 参数在同一范围内覆盖 |
| `index_non_java_sources` | bool | `false` | 是否额外索引 Kotlin/Scala/Shell 源文件。默认 `false` 避免解析噪声（如 `innerdoc/` 下 shell 脚本）把 AST 证据标为不完整；已有索引需完整 `reindex` 才应用变更 |
| `include_patterns` | list | `["**/*.java", "**/*.kt", "**/*.kts", "**/*.scala", "**/*.sc", "**/*.sh", "**/*.bash", "**/*.zsh", "**/*.ksh", "**/*.fish", "**/*.yml", "**/*.yaml", "**/*.properties", "**/*.env", "**/pom.xml", "**/build.gradle", "**/build.gradle.kts", "**/build.xml", "**/ivy.xml"]` | 要索引的文件模式（只限制索引；`search_code` 文本扫描不受其限制） |
| `exclude_patterns` | list | `["**/target/**", "**/build/**", "**/.git/**", "**/node_modules/**"]` | 索引与 `search_code` 工作区扫描都跳过的文件模式（在 `.gitignore` 之后生效） |
| `db_name` | string | `index.db` | 数据库文件名 |
| `log_level` | string | `INFO` | 日志级别（DEBUG/INFO/WARN/ERROR） |
| `verbose` | bool | `false` | 启用详细日志 |
| `watch_enabled` | bool | `true` | 启用文件监听 |
| `watch_mode` | string | `event` | 监听模式：`event`（NIO WatchService）或 `polling`（SHA-1 比对） |
| `watch_interval_seconds` | int | `5` | 文件监听间隔（polling 模式） |
| `watch_debounce_ms` | int | `500` | 去抖间隔毫秒（event 模式） |
| `watch_exclude` | list | `["**/target/**", ...]` | 监听排除的目录 |
| `auto_discover` | bool | `false` | 自动发现 Maven/Gradle 子模块 |
| `projects` | list | `[]` | 多项目模式配置 |
---

## AI 助手集成

### Qwen Code / Claude Desktop / Cursor

添加到你的 MCP 配置中：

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

> **注意：** `command` 必须指向 Java 21+ 运行时。如果 `JAVA_HOME` 已指向 JDK 21，可使用 `"${JAVA_HOME}/bin/java"`。

---

## 工作原理

```
┌──────────────┐     MCP (stdio)     ┌──────────────────────────────────────┐
│  AI 编程助手  │ ◄─────────────────► │  Java Code Indexer                   │
│  (Qwen/Claude)│    JSON-RPC         │                                      │
└──────────────┘                     │  阶段 A：并行解析（无锁）              │
                                     │  ┌────────────────┐                  │
                                     │  │  虚拟线程并发   │──► 解析器：       │
                                     │  │                │    JavaParser    │
                                     │  │                │    KotlinParser  │
                                     │  │                │    ScalaParser   │
                                     │  └───────┬────────┘                  │
                                     │          ▼                            │
                                     │  阶段 B：批量写入（事务保护）           │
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

### 索引策略（两阶段架构）

1. 文件系统遍历 Java/Kotlin/Scala 源文件
2. **并行 SHA-1 比对** — 预取所有文件元数据（单次 SQL），虚拟线程并发计算哈希
3. **阶段 A — 并行解析**（无 DB 锁）：虚拟线程并发解析文件，提取符号、引用、调用关系、注解和代码块。每个文件仅解析一次（AST 复用于代码切片）
4. **阶段 B — 批量写入**（每 50 文件一个事务）：所有 DB 操作批处理化 — 引用/调用使用 `executeBatch()`，过期文件通过 `IN` 子句删除，统计合并为单条 SQL
5. POM/Gradle 解析器提取依赖信息
6. 配置解析器提取 YAML/Properties/.env 条目
7. 所有数据 upsert 到嵌入式 SQLite（WAL 模式）
8. FTS5 全文搜索索引通过触发器自动同步

### 写入性能与调优（2.6.4）

- **先分清瓶颈**：每次 `Indexer.index()` 都会输出一行汇总日志 `阶段耗时(ms): 扫描=… 哈希=… 解析=… 符号写入=… 详情写入=… 收尾=… 合计=…`。解析慢还是写入慢看这一行即可，逐文件诊断日志默认不再输出。
- **引用解析走索引 + 精确匹配**：引用名先按全限定名 `findSymbolIdByQualifiedName` 查，再走 `StorageService.findSymbolIdBySimpleName`（依赖新增索引 `idx_symbols_name ON symbols(name)`；`name = ?` 精确匹配，按 `CLASS → METHOD → FIELD → 其他`、限定名排序取首个，与旧回退首个命中语义一致）。旧实现对匹配不到的引用调用 `searchSymbolsByName` 的 `LIKE '%query%'` 全表扫描并排序，是详情写入慢的根因；该搜索方法仍服务于搜索工具，但索引写入不再使用。
- **文件级缓存 + 批量写入**：`writeParsedFile` 每文件缓存 `refName → symbolId` 后经 `insertReferences(List)` 批量落库；被调方查找结果按文件缓存后经 `insertCalls(List)` 批量写入；`findSymbolsByFile` 每文件只查一次并供注解、配置绑定、路由、Bean 依赖、测试映射复用（原为每项循环各查一次）。已有数据库启动时由 `allDDL()` 自动补建 `idx_symbols_name`。
- **实测（1967 文件的 Spring 工程，单机）**：全新 data-dir 完整索引 113.4 s（扫描 7.9 s、哈希 0.6 s、解析 14.5 s、符号写入 11.2 s、详情写入 79.1 s、收尾 0.05 s，错误/告警/AST 待重试均为 0）；同库无变更增量 4.6 s（含 JVM 启动墙钟 8.7 s）。优化前带诊断运行首个 50 文件详情写入约 63 s（≈1.26 s/文件；1974 文件推算 >40 分钟，另一轮 8.5 分钟仅到 300/1974），可见瓶颈在写入而非解析。以上为单机数量级对照（前后模型仓库文件数 1974→1967 略有变化），不构成 SLA。
- 回归测试 `IndexLookupPerformanceTest` 校验索引排序优先级、精确匹配不通配、`idx_symbols_name` 存在且被查询计划采用，以及重构后引用仍正确批量落库。

### 数据库 Schema

十三张核心表：

- **`symbols`** — 类、方法、字段，含位置和签名
- **`references`** — 符号在整个代码库中的使用位置
- **`calls`** — 方法调用关系（调用者 → 被调用者）
- **`annotations`** — 符号注解及属性
- **`chunks`** — 类/方法粒度的代码切片
- **`file_meta`** — 用于增量索引的 SHA-1 哈希
- **`config_entries`** — YAML/Properties/.env 配置条目
- **`dependencies`** — Maven/Gradle 依赖声明
- **`api_routes`** — Spring Boot API 路由映射（URL → Controller）
- **`bean_dependencies`** — Spring Bean 注入关系
- **`test_mappings`** — 测试类与源类的关联映射
- **`index_metadata`** — 索引元数据（键值存储）
- **`code_metrics`** — 代码度量（代码行数、方法/字段数量、复杂度）

另外还有 FTS5 全文搜索表（`symbols_fts`、`chunks_fts`），通过触发器自动同步。

### 数据库迁移

数据库使用自动迁移机制处理 Schema 升级：

- **不丢失数据**：迁移使用 `ALTER TABLE ADD COLUMN`，保留现有数据
- **幂等性**：重复迁移安全忽略（字段已存在时忽略错误）
- **自动化**：启动时自动升级数据库 Schema

从旧版本升级时，数据库 Schema 会自动更新，无需删除数据文件。如果数据库损坏，会自动重建。

---

## 项目结构

```
src/main/java/com/sodlinken/jindexer/
├── cli/          # CLI 入口
├── mcp/          # MCP 服务 (JSON-RPC over stdio)
├── config/       # YAML 配置加载器
├── storage/      # SQLite schema 和 StorageService（含 FTS5）
├── indexer/      # 两阶段增量索引引擎（并行解析 + 批量写入）
├── parser/       # Java、POM、Gradle、Config 解析器
├── chunker/      # 代码切片（类/方法级别）
├── search/       # 结构化搜索（FTS5 全文搜索）
├── model/        # 数据模型 (Symbol, Call, Chunk 等)
└── util/         # SHA-1 哈希工具
```

---

## 发布方式

### GitHub Release

发布流程通过 GitHub Actions 自动化，产物包括：

| 产物 | 说明 |
|------|------|
| `java-code-indexer-VERSION.jar` | Fat JAR，需 Java 21+ |
| `java-code-indexer-VERSION-linux-amd64.tar.gz` | Linux amd64 Native Image |
| `java-code-indexer-VERSION-darwin-arm64.tar.gz` | macOS arm64 Native Image |
| `java-code-indexer-VERSION-windows-amd64.zip` | Windows amd64 Native Image |
| `docker-image-VERSION.tar.gz` | Docker 离线镜像 |
| `checksums-VERSION.sha256` | SHA-256 校验和 |

### 本地构建

```bash
# 构建 Fat JAR + Native Image
./script/release.sh

# 指定版本号
./script/release.sh -v 1.0.0

# 跳过 Native Image
./script/release.sh -v 1.0.0 --skip-native
```

### Fat JAR

构建产物位于 `release/<version>/java-code-indexer-<version>.jar`，需 Java 21+。

```bash
java -jar release/1.0.0/java-code-indexer-1.0.0.jar --project-root /path/to/project
```

### Native Image (GraalVM)

构建产物位于 `release/<version>/jindexer`，无需 JVM，启动即时。

```bash
./release/1.0.0/jindexer --project-root /path/to/project --index
```

### Docker

```bash
# 本地构建并运行
docker build -t java-code-indexer .
docker run --rm -v /path/to/project:/project java-code-indexer --project-root /project --index

# 推送到私有 registry
DOCKER_REGISTRY=your-registry.com ./script/release.sh --push-docker
```

---

## 开发

```bash
# 克隆并构建
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests

# 索引本项目
java -jar target/java-code-indexer-*-shaded.jar \
  --project-root . --index

# 启动 MCP 服务
java -jar target/java-code-indexer-*-shaded.jar --project-root .

# 运行全量测试（3.2.0：96 个测试类 / 723 个用例）
mvn test

# 只运行精度基准与规则回归测试
mvn test -Dtest=M3PrecisionBenchmarkTest,M3RuleCalibrationTest
```

### 精度基准（3.2.0）

`scripts/benchmark/` 包含固定的人工标注 JVM 样本与离线复现脚本：用发布 jar 在样本上建立临时索引、运行 `audit all`，并与 `ground-truth.json` 比对。它度量 high 置信度死代码候选的精确率与对 high 可标注真值的召回代理，以及 `framework_usage` 归类、`read_write_asymmetry`、配置审计的 unbound / bound_but_unread 结果；它不是对真实生产代码召回率的度量。

```powershell
# 默认使用 target\java-code-indexer-3.2.0.jar，工作目录 target\benchmark\work\3.2.0
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\benchmark\run-benchmark.ps1

# 与上一版本 jar 对比（单独工作目录）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\benchmark\run-benchmark.ps1 `
  -Jar target\java-code-indexer-3.1.0.jar -WorkDir target\benchmark\work\baseline-3.1.0
```

每次运行都会在工作目录写出 `result.json`、生成的审计报告与日志。样本口径、计数规则、结果与限制见 [doc/benchmark/3.2.0-precision.md](doc/benchmark/3.2.0-precision.md)。

### 发布流程

GitHub Actions 自动化发布流程：

1. 推送 `v*` 标签或手动触发
2. 构建 Fat JAR
3. 构建 Native Image（Linux amd64, macOS arm64）
4. 构建 Docker 镜像
5. 创建 GitHub Release 并上传产物

```bash
# 创建发布标签
git tag v1.0.0
git push origin v1.0.0
```

## 贡献

参见 [CONTRIBUTING.md](CONTRIBUTING.md)。

---

## 它不是什么

- 不是代码执行沙箱
- 不是测试运行器或 linter
- 不是 LSP/IDE 功能的替代品
- 不是 AI 生成的摘要（符号提取是确定性的）

## 许可证

[Apache License 2.0](LICENSE)
