# JCodeIndex (Java Code Indexer)

[简体中文](README.zh-CN.md) | [English](README.md)

> JCodeIndex 是面向 JVM 项目（Java / Kotlin / Scala）的结构化代码索引与影响分析引擎：深度支持 Java/Spring 的 HTTP 路由、Bean 装配与配置绑定分析，为开发者与 AI coding agent 提供带证据的结构查询与改动影响面。

JCodeIndex 不只是符号表。它基于 AST 分析、正则适配器解析与引用关系，提供 Java/Spring 语义级结构查询：HTTP 路由到 handler、Bean 依赖与条件装配、配置项到绑定字段与静态读取点、改动前的引用/实现/测试影响面，以及死代码与读写不对称的待核实候选。分析结果以 `file:line` 证据与 `verify` 复核建议呈现，并明确静态分析的置信度与覆盖边界；对外通过 [MCP](https://modelcontextprotocol.io/)（stdio）或命令行提供。

## 为什么需要它

| 任务 | 靠人工阅读与 grep | 用 JCodeIndex |
| --- | --- | --- |
| 定位类型、方法的定义与引用 | 逐文件搜索、阅读上下文 | 结构化查询符号与引用，直接给出 `file:line` |
| 改动前评估影响 | 人工追引用、猜哪些测试会受影响 | 引用、实现、重写、测试、改动预检与带证据的多跳调用链一次拿到 |
| 理解 Spring 装配 | 翻找注解、手工拼出注入与条件关系 | Bean 依赖、反向依赖与条件装配评估 |
| 配置到底生效在哪里 | 在 YAML、properties 与代码之间来回对照 | 配置项 → 绑定字段 → 静态读取点，附带匹配类型 |
| 死代码与接线隐患 | 靠记忆与 grep，容易误判 | 原因可解释、可过滤、带置信度的待核实候选 |

这些能力收敛为六个任务型 facade，默认返回 answer-first 的简洁结果与可复核的证据，不需要把整个文件读进上下文。

## 当前能力

### 六个任务型 facade

| Facade | 职责 | 常用 mode |
| --- | --- | --- |
| `jcode_index` | 索引状态、有效期与刷新 | `status`（默认）/ `reindex` |
| `jcode_impact` | 改动前影响分析：引用、实现、重写、测试、预检、工作区变更、传递影响与调用链 | `references`（默认）/ `implementations` / `overrides` / `tests` / `precheck` / `changes` / `paths` |
| `jcode_routes` | HTTP 路由（方法 + 完整路径）到 handler 方法 | — |
| `jcode_beans` | Bean 依赖、反向依赖、条件装配评估、按注解查 Bean | `dependencies`（默认）/ `dependents` / `conditional` / `by_annotation` |
| `jcode_config` | 配置键 → 绑定字段 → 静态读取点；配置树审计 | `trace`（默认）/ `bindings` / `audit` |
| `jcode_audit` | 死代码、读写不对称（半接线）与配置审计候选 | `dead_code`（默认）/ `half_wired` / `all` |

每个 facade 的参数、返回字段与 full 档旧工具清单见 [MCP 工具契约](doc/reference/mcp-tools.md)。

### answer-first 结果信封与省 token 默认值

- 默认 `brief` 信封包含：`answer`（一句话结论）、`evidence`（当前页最多 5 条 `file:line` 证据）、`next`（`cursor` 或 `null`）、`index`（`state` / `commit`）、`truncated`，以及 `counts` / `report` 摘要。
- facade 的 `limit` 默认 5、上限 200；`brief` 响应字节预算默认 `min(服务端 max_result_bytes, 12288)`。显式传 `max_result_bytes`、`detail:"full"` 或 `verbose:true` 可放宽或返回完整结果。
- 所有 facade 支持 `summary_only=true`：只返回结论、计数与 `verify`，不返回明细。`summary_only` 与 `brief`↔`verbose` 的投影切换可复用同一个 `next.cursor`；改动查询条件会明确返回不匹配错误。
- `verify` 最多给两条下一步复核命令：`git grep -n -F '<symbol>'` 与 `read <file>:<line>`。
- facade 还接受 `cursor`、`verbose`、`detail`、`max_result_bytes`、`fields`、`project` 等公共参数，具体以契约为准。

### full 档与 core 档

`tool_profile`（`config.yaml` 根级，或环境变量 `JINDEX_TOOL_PROFILE`）决定 MCP 暴露的工具面：

| 档位 | 暴露内容 |
| --- | --- |
| `core` | `tools/list` 只暴露 6 个任务型 facade；调用旧底层工具（含 `search_code`）返回 `tool_not_available_in_core_profile` |
| `full`（默认） | 保留现有底层工具（单项目 33 个；多项目 35 个，额外 `list_projects` / `search_all_projects`）；调用 `jcode_*` 返回 `tool_not_available_in_full_profile` |

两种档位基于同一份索引与服务层，可按需切换；完整旧工具清单见 [MCP 工具契约](doc/reference/mcp-tools.md)。

### 多语言与 Spring 感知

| 语言 | 索引方式 | 说明 |
| --- | --- | --- |
| Java | JavaParser AST | 默认索引；结构化程度最高 |
| Kotlin | regex 适配器 | 需开启 `index_non_java_sources: true` |
| Scala | regex 适配器 | 同上 |

`index_non_java_sources` 默认 `false`，以免非 Java 源码的解析噪声影响 AST 用法证据的完整性；开启后还会纳入 Shell 源文件，已有索引需完整 `reindex` 才应用变更。

Spring 与主流框架感知：

- **HTTP 路由**：提取 `@RequestMapping` / `@GetMapping` 等注解，建立 URL → handler 方法映射；证据带 HTTP 方法、完整路径、handler、签名、参数与返回类型。
- **Bean 装配**：`@Autowired` / `@Inject` 等注解决定的依赖、反向依赖与条件装配评估。
- **配置绑定**：YAML / properties / .env 配置项与 `@ConfigurationProperties` 字段、`@Value` 静态读取点的关联；3.9.0 起 `jcode_config(mode:"chain")` 可沿静态读取点与调用图追踪到 HTTP/MQ/调度等注解入口（见下）。
- **类型层次与测试映射**：继承/实现关系查询；测试类与源类关联（如 `UserServiceTest` → `UserService`）。
- 支持 Spring Boot、Spring MVC、JPA、Lombok、Validation、MyBatis、Swagger、Security、Cache、Async、Scheduling 等 30+ 主流框架注解。

## 安装与快速开始

**环境要求**：Java 21+（JRE 或 JDK）。从源码构建需要 Java 21+ 与 Maven 3.8+。Docker 与 Native Image 分发自带运行时。

**方式一：下载 JAR（推荐）**

```bash
# 从 GitHub Releases 下载（将 VERSION 替换为实际版本号）
curl -LO https://github.com/Lincoln-cn/JCodeIndexer/releases/latest/download/java-code-indexer-VERSION.jar
```

**方式二：从源码构建**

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
docker run --rm -v /path/to/project:/project sodlinken/jcodeindexer:latest --project-root /project --index
```

**快速开始**

```bash
# 1. 为项目建立索引
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project --index

# 2. 启动 MCP 服务（stdio，适用于 Claude Code / Qwen Code / Cursor 等）
java -jar java-code-indexer-VERSION.jar --project-root /path/to/your/java-project
```

`--status`、`--search`、`--init` 等命令行选项，以及离线审计子命令 `audit dead-code|config|half-wired|all`，见 [CLI 参考](doc/reference/cli.md)。

**在 AI 助手中接入（MCP）**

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

> `command` 必须指向 Java 21+ 运行时。若 `JAVA_HOME` 已指向 JDK 21，可使用 `"${JAVA_HOME}/bin/java"`。

## 当前版本能力亮点（3.9.1）

- **每条证据自带可复核命令（3.9.1）**：`evidence[]` 每项新增 `verify`——有 `file` 时为 `read <file>:<line>`，否则为 `git grep -n -F '<symbol>'`——AI 不必再二次 grep/read 就能核对单条证据；顶层 `verify`（≤2 条）保持不变。纯增量字段，索引格式不变。
- **配置到行为链路（`jcode_config mode="chain"`，3.9.0，[#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19)）**：给定 `config_key`（必填，兼容 `key`/`name`），沿“配置项条目 → 绑定字段 → 静态读取点 → 调用图 → 注解行为入口”输出强关联链路。`direction` 取 `callers`（默认，谁读取并一路调到哪个入口）/ `callees`（读取点调用了什么）/ `both`，`depth` 0–5（默认 3），`limit` 默认 5、上限 200，并沿用 `cursor`/`summary_only`/`verbose`/`fields`/`max_result_bytes` 等统一信封参数。`chains[]` 每项带 `binding_ref`、`confidence`（`exact` > `inferred` > `name_only`，取路径最弱边）、`entry_point`（`http_route`/`scheduled`/`event_listener`/`messaging_listener`；`callees` 起点的 `kind:"config_reader"` 不是注解入口）与逐步 `steps[]`（`from`/`to`/`kind`/`confidence`/`file`/`line`）。同时给出 `bindings[]`、`config_entries[]`、`conditional_usages[]`（`@ConditionalOnProperty` 字面量关系，`inferred`，静态不能确认是否生效）与 `gaps[]`（`no_static_reader` / `no_entry_within_depth` / `dynamic_unknown` / `binding_unresolved`）。四层严格区分：配置项存在 ≠ 绑定字段存在 ≠ 字段被静态读取 ≠ 运行时生效；`parent_prefix`/`child_binding` 只表示前缀匹配，`value_reads=0` 不等于没人用。full 档同时提供底层工具 `trace_config_chain`；索引格式与 schema 不变，无需重建。静态边界见下。

- **3.8.2 稳定性修复**（[#43](https://github.com/Lincoln-cn/JCodeIndexer/issues/43)–[#46](https://github.com/Lincoln-cn/JCodeIndexer/issues/46)）：控制面 `/v1/overview`、`/v1/status` 只读查询默认最多等待 3 秒（`-Djcodeindex.control.readTimeoutMs` 可调，超时返回 HTTP 503 `control_timeout`），索引写入期间 `/v1/overview` 对写入中项目返回内存降级快照（`degraded:true`、`degraded_reason:"indexing"`、`state:"stale"`、`refreshing:true`，附运行中 `job`）；索引记录 `snapshot_kind`（`full`/`refresh_incremental`/`watcher_incremental`），监听增量保留既有 `last_indexed_commit`，`index_status` 与信封 `index` 新增 `snapshot_kind`、`commit_verified`，`negative_claim_safe` 仅在 fresh、未刷新、AST 完整且来源可核对时为 true（git 项目 `last_indexed_commit == head_commit`，非 git 项目有 `snapshot_kind`；**旧索引请完整重建一次**）；`core` 档自动刷新在预算内等待任何 `incremental` 任务（含复用 single-flight 已在跑的任务，不再受 8 个变更文件限制），`index`/`index_notice` 新增 `waited_ms`、`stale_reason`、`refresh_blocked_reason`、`next_retry_after_ms`；工具参数错误（如多项目缺 `project` 的 `PROJECT_REQUIRED`）返回 JSON-RPC `-32602 Invalid params` 并附 `error.data`（含 `available_projects`），不再伪装成 `-32603`。
- **3.8.1 补丁修复**（[#38](https://github.com/Lincoln-cn/JCodeIndexer/issues/38)–[#42](https://github.com/Lincoln-cn/JCodeIndexer/issues/42)）：`jcode_impact` 的 `tests`/`paths` 还有下一页时 `next` 改为与其他 facade 一致的对象 `{"cursor":"…"}`（无下一页为 `null`），不再返回裸字符串；`summary_only` 的 `answer` 不再提示查看未返回的 `report`/`suggested_commands`，建议命令只给预计条数；`counts`/`report` 新增 `changes_analyzed`，`answer` 区分“命中 N 个变更符号”与“受 `max_changes` 上限仅分析前 M 个、其余未纳入本次测试选择”；改动符号本身是 JUnit 生命周期方法（`@BeforeEach`/`@AfterEach`/`@BeforeAll`/`@AfterAll`、JUnit 4 `@Before`/`@After`/`@BeforeClass`/`@AfterClass`）时，其归属测试类（含 `@Nested` 嵌套类与子类）的 `@Test` 方法计入强关联，`edges[].kind:"lifecycle"`；`@Nested` 测试的 `test`/`test_class`/`selector` 改用可运行的 JVM 二进制名（`pkg.Outer$Inner`），嵌套类中的 `this`/`this.x()` 可解析外层字段与方法。索引格式升到 5，旧索引需要完整重建一次。
- **最小测试选择（`jcode_impact mode="tests"`，3.8.0，[#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18)，原地升级且不向后兼容旧 `tests` 响应）**：输入 `name`（变更方法或类）和/或 `files[]`，或由 `base`/`head` 指定的 git diff（默认比较 `HEAD` 与工作区含未跟踪新文件；给 `head` 时比较两个提交）；`depth` 0–5（默认 3）、`max_changes` 1–50（默认 20）。方法级改动沿与 `paths` 相同的调用图倒向找测试；`tests[]` 每项为 `{test, test_class, method, file, line, selector, bucket, confidence, depth, covers[]}`，`covers[]` 带 `changed_symbol`、`bucket`（`direct` ≤1 跳 / `transitive`）、`confidence`、`depth`、`reason`（调用路径）与 `edges[]`（每跳 `from`/`to`/`kind`/`confidence`/`file:line`）。仅最低边置信度为 `exact`/`inferred` 的测试进入 `tests[]`；`name_only` 路径与测试类名推断只进入 `weak_candidates[]`（不计入强关联）。`changes[]` 标 `covered`/`weak_only`/`no_test_found`；`suggested_commands[]` 仅给出 Maven/Gradle 建议命令且 `executed:false`（强关联测试超过 50 个时不给单条命令）；从不执行测试。只识别 Java 方法上的 JUnit 4/5 注解，不推断 MockMvc 路由字符串、配置键或 Bean 名称到测试的语义关联。零强关联时明确写“未发现与这些改动关联的测试，不能据此跳过测试”。`summary_only` 不返回 `tests[]` 等明细（`counts.returned=0`）。**破坏性变更**：不再接受旧参数 `class_name`/`symbol_name`/`interface_name`/`method_name`/`symbol_id`/`direction`（明确报错），旧 `related_tests` 字段移除；底层 `find_related_tests` 工具仍在 full 档保留。静态边界见下。
- **3.7.1 补丁修复**：`jcode_impact` 的 `paths` 在 `summary_only:true` 时 `answer` 不再声称“本页返回 N 条”（该模式不返回 `paths` 明细，`counts.returned=0`，去掉 `summary_only` 或用 `next.cursor` 展开）；`precheck` 仅传 `symbol_name`/`interface_name`/`class_name` 时回退到已校验的 `name`，不再返回 `JsonNull`（[#36](https://github.com/Lincoln-cn/JCodeIndexer/issues/36)）。不改变工具参数与 schema。
- **传递影响与调用链（`jcode_impact mode="paths"`，3.7.0，[#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17)）**：有界多跳调用链。`direction` 为 `callers`（默认，谁调用它）/ `callees`（它调用了谁）/ `both`，`depth` 为 0–5（默认 3）；起点用 `name`（方法限定名、唯一后缀、简单名或类名）或 `symbol_id`。`paths[]` 每项带 `root`、`symbol`、`depth`、`confidence` 与 `edges[]`（每跳 `from`、`to`、`kind`、`confidence`、`file:line`）；`entry_points` 每项为 `{kind, node, symbol, detail, file, line}`，`kind` 取 `http_route`（命中 `api_routes`）、`scheduled`、`event_listener`、`messaging_listener`（`@KafkaListener`、`@RabbitListener` 等）或 `test`（`test_mappings` 关联测试类），仅 `callers`/`both` 返回。边类型 `direct_call` / `interface_impl` / `override`，置信度 `exact`（限定名命中）/ `inferred`（字段声明类型或上下级类型推断）/ `name_only`（简单名唯一候选）。调用环会终止并以 `{symbols, edges}` 写入 `cycles`；节点上限 200，`node_budget_hit` 报告节点预算耗尽，`depth_limited` 时顶层附 `boundary_nodes`（深度边界节点限定名列表），`truncated`/`truncated_reason` 报告截断；未解析/歧义调用单列在 `unresolved`（`{from, name, reason, candidates, file, line}`）；`summary_only`、`next.cursor` 与 `verify` 沿用统一信封。静态边界见下。
- **配置追踪证据前移（`jcode_config mode="trace"`）**：brief 的 `evidence[]` 纳入命中的绑定，带 `file`、`line`、`field_path`、`matched_key`、`match_type`（`exact` / `parent_prefix` / `child_binding`）与可读 `note`；answer 与 `report.summary` 汇总 `bindings_by_match`、`value_reads_note`。`field_path` 是所属 `FIELD` 符号的完整限定名；`Environment` 读取点属于 `METHOD`，只给方法限定名、不伪造字段路径。`parent_prefix` 表示查询的是子键而绑定落在父配置对象上，**不是**该叶子键独立存在的证明——仅由父键前缀承接时，answer 明确说明未精确命中该子键（`parent_prefix_only:true`）。`value_reads=0` 只表示“当前静态可解析的 `@Value` 读取点中未发现”，不等于配置无人使用。
- **brief 证据省略显式披露**：brief 的 `evidence[]` 保留 5 条紧凑上限；超出时返回 `evidence_truncated:true`、`evidence_total`、`evidence_omitted`、`evidence_note` 与被省略的列表名；`verbose:true` / `detail:"full"` 保留完整的配置项与绑定列表。`truncated` 只表示分页或结果字节截断，不混同紧凑展示上限。
- **可解释、可过滤的审计（`jcode_audit`）**：每个候选带稳定的 `reason_code`、`reason_label`、`review_priority`、`review_bucket`（`likely_safe_to_delete` / `needs_review` / `probably_still_used`）与人话 `confidence_reason`；`min_confidence`（`medium` / `high`）与 `reason` 同时过滤候选和已展开的 uncertain，非法置信度返回 `invalid_min_confidence`；报告含原因分布、过滤条件回显与被过滤数量。
- **`summary_only` 与分页语义**：`summary_only=true` 只返回 `answer`、`counts`、`verify`、`next`、`index`（可选 `index_notice`）、`truncated`、`expanded:false`、`detail_omitted:true`，不返回 `evidence`、`report` 或明细列表；`counts.returned` 恒为 0，`has_more` 与 `total` 是匹配账本，`note` 说明如何展开。brief / `summary_only` 的分页只描述主匹配集合：0 条匹配不返回 `next.cursor` 或 `has_more:true`；被过滤候选看 `filtered_out_candidates` / `uncertain_filtered_out`。`jcode_config(mode="trace")` 把配置项与绑定作为同一匹配集合分页。
- **路由证据元数据（`jcode_routes`）**：evidence 带 `http_method`、`full_path`、`java_method`、`handler`、`controller`、`signature`、`parameters`、`return_type`；同一 Controller 的多条路由按 handler 方法区分。重建索引后 `api_routes.symbol_id` 指向真正的 handler 方法，查询侧仍兼容旧索引。
- **零结果否定性说明**：facade 的零结果 answer 直接写明是否可作为否定证据及依据；仅当索引 `fresh` 且 AST 用法信息完整时允许，否则明确说明索引过期或不完整、零结果不可靠，请先查 `jcode_index(status)`。
- **改动预检（`jcode_impact mode="changes"`，3.5.0 起）**：`base`（默认 `HEAD`，兼容 `since`）对照工作区已跟踪改动并纳入未跟踪的非忽略文件；把变更源码聚焦为默认最多 6 个符号（`limit` 1–20 上限），逐个复用 `precheck`；返回 `changes`、`impacts`、`risks`、`verify`、`next_steps`、`counts`、`index`、`truncated`。最多扫描 50 个变更源码文件；仅配置/XML/SQL 改动、空结果、未索引源码与截断均写入风险或下一步，不能当作“无影响”的证明。
- **工作区定位**：多项目 `project` 支持配置别名、已配置项目根的规范化绝对/真实路径、唯一的相对路径后缀或目录名（如 `service`、`gamma/alpha`）；同名目录、重复后缀或歧义路径一律报错并列出候选，不猜第一个项目。

更早版本的变更见 [CHANGELOG.md](CHANGELOG.md)。

## 配置

在项目根目录创建 `.jindexer/config.yaml`（可选）；完整示例、优先级与逐项说明见 [配置参考](doc/reference/configuration.md)。

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `project_root` | - | 项目根目录（CLI `--project-root` 覆盖） |
| `data_dir` | `.jindexer` | 索引数据目录（存 `index.db`） |
| `tool_profile` | `full` | MCP 工具面：`full` 或 `core` |
| `indexing_threads` | `4` | 索引线程数 |
| `max_file_size_kb` | `512` | 最大文件大小（KB） |
| `respect_gitignore` | `true` | 索引与工作区文本检索服从 `.gitignore`（含嵌套与 `.git/info/exclude`） |
| `index_non_java_sources` | `false` | 是否额外索引 Kotlin/Scala/Shell 源文件 |
| `auto_refresh` | `true` | 查询入口发现索引过期时后台调度刷新（单飞、冷却、增量优先） |
| `auto_index_on_start` | `true` | 启动且索引为空时后台自动索引 |
| `max_result_bytes` | `32768` | MCP 列表响应默认 UTF-8 字节预算（加载时钳制到 1024–524288） |
| `watch_enabled` | `true` | 文件变更监听 |
| `auto_discover` | `false` | 自动发现 Maven/Gradle 子模块 |
| `projects` | `[]` | 多项目模式：`name` 与 `root` 列表 |

- 优先级：环境变量 → CLI 参数 → 配置文件 → 默认值。`tool_profile` 也可用环境变量 `JINDEX_TOOL_PROFILE` 设置；`auto_refresh` 可用 `INDEXER_AUTO_REFRESH` 覆盖。
- 当索引过期/为空/旧格式时，`auto_refresh` 会在后台调度刷新并立即返回当次结果（`index.refreshing:true`）；刷新完成前请以 `index.state` 为准，不要把旧结果当作最新事实。
- 插件或后台轮询可用 HTTP 控制面 `POST /v1/refresh`（body 可选 `{"project":"<name>"}`），由核心评估后决定增量、全量或无需刷新；强制重建用 `POST /v1/reindex` 或 MCP `reindex`。
- 多项目模式在 `projects` 中配置别名与根目录；省略 `project` 时不会猜测第一个项目，而是直接报错。

## 静态分析边界与隐私

- **本地优先**：索引存于本地 SQLite（WAL 模式，默认 `<project>/.jindexer/index.db`），分析在本地完成；默认不上传源码。
- **索引是快照**：查询基于已建立的索引与对应 commit。`fresh` / `stale` / `empty` / `legacy` 状态随结果返回（`index` 字段）；过期结果不能当作当前代码的事实。
- **否定性结论有条件**：零结果只有在索引 `fresh` 且 AST 用法信息完整时才是可靠的否定证据（`index.negative_claim_safe`）；否则提示先刷新或检查索引。
- **匹配类型有强弱**：`parent_prefix` 只说明查询的子键被父配置对象前缀承接，不证明叶子键存在；`value_reads=0` 只表示可静态解析的 `@Value` 读取点中未发现，不等于没有读取方。
- **审计是待核实候选**：死代码、读写不对称、配置未绑定/已绑定未读都基于静态规则；反射、动态代理、SpEL/EL、模板、生成代码与未索引的外部调用方不在覆盖范围。删除或修改前请按 `verify` 与证据逐条核实。
- **不承诺运行期与完备性**：JCodeIndex 不做运行期证明，不提供完整调用图或语义问答；`paths` 是索引内有名调用的有界子图，不保证覆盖反射/动态调用。分析结果不替代测试、代码评审或实际运行验证。
- **它不是**：代码执行沙箱、测试运行器、linter，也不是 LSP/IDE 的替代品；符号提取是确定性的，不是 AI 生成摘要。

## Roadmap

以下各项中，C1 已在 3.7.0 实现、C2 已在 3.8.0 实现、C3 已在 3.9.0 实现（见上文）；其余为**计划中**或**探索中**的能力，**不是当前已实现的能力**。版本号与优先级只是建议节奏，不构成交付承诺。每项能力的问题、最小形态与验收问题见对应 issue。

| 编号 | 能力 | 状态 | 建议目标版本 | Issue |
| --- | --- | --- | --- | --- |
| C1 | 传递影响与调用链（Transitive Impact & Call Chains） | Implemented（3.7.0） | 3.7.0 已交付 | [#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17) |
| C2 | 最小测试选择（Impacted Test Selection） | Implemented（3.8.0） | 3.8.0 已交付 | [#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18) |
| C3 | 配置到行为链路（Config-to-Behavior Trace） | Implemented（3.9.0） | 3.9.0 已交付 | [#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19) |
| C4 | 变更风险摘要（Change Risk Summary） | Planned | 3.10.0（聚合 C1–C3） | [#20](https://github.com/Lincoln-cn/JCodeIndexer/issues/20) |
| C5 | 跨层契约图（Cross-Layer Contract Map） | Planned | P1 排期 | [#21](https://github.com/Lincoln-cn/JCodeIndexer/issues/21) |
| C6 | 一致性守卫（Consistency Guards） | Planned | P1 排期 | [#22](https://github.com/Lincoln-cn/JCodeIndexer/issues/22) |
| C7 | 语义 / 混合检索（Hybrid Semantic Search） | Planned | P1 排期 | [#23](https://github.com/Lincoln-cn/JCodeIndexer/issues/23) |
| C8 | 跨语言与跨文件类型覆盖（Cross-Language Coverage） | Planned | P1 排期 | [#24](https://github.com/Lincoln-cn/JCodeIndexer/issues/24) |
| C9 | 运行时数据融合（Runtime Data Fusion） | Exploratory | 探索 | [#25](https://github.com/Lincoln-cn/JCodeIndexer/issues/25) |
| C10 | 文档漂移检查（Documentation Drift Check） | Planned | P2 排期 | [#26](https://github.com/Lincoln-cn/JCodeIndexer/issues/26) |
| C11 | Issue / PR 工作流集成（Issue & PR Workflow Integration） | Planned | P2 排期 | [#27](https://github.com/Lincoln-cn/JCodeIndexer/issues/27) |
| C12 | 图查询与路径解释（Graph Queries & Path Explanation） | Exploratory | 探索 | [#28](https://github.com/Lincoln-cn/JCodeIndexer/issues/28) |

- 完整说明见 [能力路线图](doc/design/2026-12-26-capability-roadmap.md) 与 [跟踪 issue #32](https://github.com/Lincoln-cn/JCodeIndexer/issues/32)。
- 已实现能力请以上文“当前能力”与 [MCP 工具契约](doc/reference/mcp-tools.md) 为准。

## 开发

```bash
# 克隆并构建
git clone https://github.com/Lincoln-cn/JCodeIndexer.git
cd JCodeIndexer
mvn package -q -DskipTests

# 索引本项目
java -jar target/java-code-indexer-*-shaded.jar --project-root . --index

# 运行全量测试（3.9.0：793 tests，JDK 21 离线 mvn -o test）
mvn test
```

- 精度基准：`scripts/benchmark/` 包含固定的人工标注 JVM 样本与离线复现脚本，结果口径见 [doc/benchmark/3.2.0-precision.md](doc/benchmark/3.2.0-precision.md)。它不是对真实生产代码召回率的度量。
- 项目结构（`src/main/java/com/sodlinken/jindexer/`）：

| 目录 | 内容 |
| --- | --- |
| `cli/` | CLI 入口 |
| `mcp/` | MCP 服务（JSON-RPC over stdio）与 facade |
| `config/` | YAML 配置加载器 |
| `storage/` | SQLite schema 与 `StorageService`（含 FTS5） |
| `indexer/` | 两阶段增量索引引擎（并行解析 + 批量写入） |
| `parser/` | Java、POM、Gradle、Config 解析器 |
| `chunker/` | 类/方法粒度代码切片 |
| `search/` | 结构化搜索（FTS5 全文搜索） |
| `model/` | 数据模型（Symbol、Call、Chunk 等） |
| `util/` | SHA-1 哈希等工具 |

- 贡献与发布流程见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 更多文档

- [MCP 工具契约](doc/reference/mcp-tools.md) — facade 与 full 档工具的参数、返回字段与边界
- [CLI 参考](doc/reference/cli.md) — 命令行选项与 `audit` 离线审计子命令
- [配置参考](doc/reference/configuration.md) — 完整配置示例、优先级与逐项说明
- [能力路线图](doc/design/2026-12-26-capability-roadmap.md) — C1–C12 与版本节奏
- [CHANGELOG.md](CHANGELOG.md) — 逐版本变更

## 许可证

[Apache License 2.0](LICENSE)
