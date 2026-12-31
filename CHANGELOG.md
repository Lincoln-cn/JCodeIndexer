# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [3.9.1] - 2027-01-01

### Added
- **证据级可复核命令（B2，信任度）**：facade 的 `evidence[]` 每项在既有 `{file,line,symbol,kind,note?}` 之外新增 `verify` 字段——有 `file` 时为 `read <file>:<line>`（与顶层 `verify` 同一格式，`line` 为证据自身的 `line`）；无 `file` 但有 `symbol` 时为 `git grep -n -F '<symbol>'`（符号去换行/截 120 字符、含空格时不生成）；两者皆无则不带该字段。顶层 `verify`（≤2 条：`git grep -n -F '<symbol>'` 与首条证据的 `read <file>:<line>`）保持不变。纯增量字段，不改索引 schema、分页与既有字段语义。

### Tests
- `CoreFacadeProfileTest.impactBriefEnvelopeAndCursorPaginationHaveNoDuplicatesOrGaps` 增加断言：首条证据的 `verify` 等于 `read <file>:<line>`。相关测试：`CoreFacadeProfileTest` 16/16；全量 `mvn -o test`：**793** tests，0 failures / 0 errors / 0 skipped，BUILD SUCCESS（JDK 21）。

## [3.9.0] - 2026-12-30

### Added
- **配置到行为链路（C3，[#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19)）**：`jcode_config` 新增 `mode:"chain"`（`trace`/`bindings`/`audit` 输出不变），`full` 档同步注册底层工具 `trace_config_chain`（单项目工具数 32 → 33，全量 34 → 35）。输入 `config_key`（必填，兼容 `key`/`name`）；`direction` = `callers`（默认，读取点 → 调用方 → 行为入口）/ `callees`（读取点下游可达方法）/ `both`；`depth` 0–5（默认 3，超过截到 5，负数报错）；`limit` 1–200（默认 5；底层工具默认 50）；`summary_only`、`cursor`、`verbose`、`detail`、`max_result_bytes`、`fields`、`project` 沿用统一信封。
  - 输出 `chains[]`（`binding_ref`、`direction`、`depth`、`confidence`、`entry_point`、`reader`、`steps[]`）、`bindings[]`、`config_entries[]`、`conditional_usages[]`、`gaps[]`、`coverage`、`answer`、`evidence[]`（≤5，超出带 `evidence_truncated`/`evidence_total`/`evidence_omitted`/`evidence_note`）、`counts`、`verify`（≤2）、`next`、`index`、`truncated`/`truncated_reason` 与非摘要时的 `report`。
  - 四层语义严格区分：配置项存在（`config_entries[].match_type` = `exact`/`parent_entry`/`child_entry`）≠ 绑定字段存在（`bindings[].match_type` = `exact`/`parent_prefix`/`child_binding`）≠ 字段被静态读取（`value_reads = getter_refs + field_reads + environment_reads`）≠ 运行时生效；`parent_prefix`/`child_binding` 不证明叶子键存在，`value_reads=0` 不等于运行时未使用。
  - `chains[]` 首步为读取步（`getter_call`：读取方法 → getter；`field_read`：读取方法 → 字段；`environment_read`：读取方法 → `org.springframework.core.env.Environment.<方法>`），其后为 `direct_call`/`interface_impl`/`override` 调用图边（每步 `from`/`to`/`kind`/`confidence`/`file`/`line`）；`confidence` 取路径最弱边（`exact` > `inferred` > `name_only`）；`depth` 为读取点之后的图跳数。`callers`/`both` 只归类到注解行为入口 `http_route`/`scheduled`/`event_listener`/`messaging_listener`（不含 `test`）；`callees` 方向起点无注解入口时为 `{kind:"config_reader", detail:"配置读取方法（callees 方向起点，非注解行为入口）"}`；`both` 两种都返回。`steps` 在 `callers` 方向按读取点向外展开，`callees` 从读取方法向下游展开。
  - 读取点：`@ConfigurationProperties` 字段的 getter 调用（显式 `getX`/`isX`/同名字段方法；record 隐式访问器按名称与接收者类型推断为 `inferred`）、字段直读（排除 getter、配置类 setter 与构造器内的赋值；AST 字段访问不区分读写，其他写入仍可能计入 `field_reads`）、`Environment.getProperty`/`getRequiredProperty`/`containsProperty` 字面量键（绑定符号为所在方法）。方法无静态读取点时记 `gaps[].kind:"no_static_reader"`。
  - `conditional_usages[]`：`@ConditionalOnProperty` 字面量与查询键相关时列出，`relation:"conditional_gate"`、`confidence:"inferred"`，含 `key`/`normalized_key`/`match_type`（`exact`/`child_condition`/`parent_condition`）/`condition`/`target`/`target_kind`（`class`/`bean_method`/`method`）/`scope`（`self`/`class_inherited`）/`file`/`line`/`evaluation`/`reason`/`note`；`@Bean` 方法继承所在类的类级条件；不提供假设配置时 `evaluation` 为 `unknown`，静态结果不判定运行时是否生效。
  - `gaps[]`：`binding_unresolved`（绑定未解析到符号）、`no_static_reader`（无静态读取点）、`no_entry_within_depth`（附 `reader_kind`/`reader_method`/`reader_file`/`reader_line`/`direction`/`depth`）、`dynamic_unknown`（存在歧义或未解析读取用法）；均附 `binding_ref`、`config_key`、`detail`。`notes[]` 与 `counts.depth_limited`、`counts.node_budget_hit` 报告截断。
  - 每次分析最多保留 500 条 chain（超出 `chains_truncated:true`）；节点预算 200；`truncated` 为 true 当任一：字节预算减页、还有下一页、`chains_truncated`、`node_budget_hit`、`depth_limited`；`truncated_reason` 优先级 `byte_budget` > `limit` > `chains_truncated` > `node_budget` > `depth_limit` > 空串。brief 字节预算默认 `min(服务端 max_result_bytes, 12288)`，`summary_only=true` 不返回 `chains`/`evidence`/`bindings`/`config_entries`/`conditional_usages`/`gaps`/`report`，`next.cursor` 去掉 `summary_only` 后从当前 offset 展开同页。
  - 实现：新增 `analysis/ConfigBehaviorAnalyzer`（复用 `ConfigBindingExtractor`、`UsageResolver`、`ImpactPathsAnalyzer` 的图构建与 BFS、`StorageService`），`McpServer` 新增 `buildConfigChain`/`callTraceConfigChain`，`OutputShaper` 注册 `trace_config_chain`（单列表 `chains` 分页）。索引格式与 schema 不变，无需重建。

### Fixed
- **索引写入争用期间 `/v1/overview` 仍可能整包 503 超时（#43 后续补丁）**：3.8.2 的索引期降级只检查本进程的 `isProjectIndexing(name, ctx)`（`ctx.indexer().isIndexing()` 或本进程 `activeJobsByProject`）。控制器进程与索引写入不在同一进程/会话（或多个会话共用项目的 `.jindexer`）时不会命中该判断；同时 `overview` 原先逐个项目同步执行 `callIndexStatus`（含 `getDetailedStats`、健康度评估与 git 读取），任一项目在 `DatabaseManager.accessLock` 或 SQLite 写锁上被拖住，后续项目就没有机会执行，直到 3 秒只读硬超时整包返回 `control_timeout`；且 `future.cancel(true)` 打断不了 JDBC/锁等待。现在控制面为 `overview` 使用内部总览预算（默认 `readTimeoutMs - min(250, readTimeoutMs/4)`，即 3000ms → 2750ms；`-Djcodeindex.control.overviewBudgetMs` 可覆盖，0 关闭），**每个项目独立有界等待（剩余时间按剩余项目均分）**：超时或异常的项目单独按内存快照降级（`state:"stale"`、`fresh:false`、`degraded:true`、`degraded_reason:"indexing"|"overview_timeout"`、`detection` 同值、`negative_claim_safe:false`，保留上次成功快照的统计字段如 `symbols`；`indexing` 仍取本进程真实状态），不影响其它项目；没有历史快照时只返回最小降级字段，不伪造 `fresh` 或负向证据。超时任务不再 `cancel(true)`，只放弃结果且不写回 `lastOverviewSnapshots`，失败项也不覆盖旧快照。顶层 `degraded_reason` 在混合原因时返回 `"mixed"` 并附 `degraded_reasons` 数组。只读硬超时的 503 `control_timeout` 响应新增 `retryable:true` 与 `retry_after_ms:500`（其余字段与错误映射不变）。

### Tests
- 新增 `ConfigChainFacadeTest`（12 个用例）：覆盖记录类 + getter + Controller 路由的完整链路、字段直读、`Environment` 读取、`callees`/`both` 方向、`@ConditionalOnProperty` 条件关系、`inferred` 置信度叠加、无入口 gap、摘要与游标分页、`fields` 投影与字节预算、参数校验、无匹配/动态未解析 gap；`CoreFacadeProfileTest` 同步 full 档工具数断言（32 → 33，含 `trace_config_chain`）。相关测试类通过：`ConfigChainFacadeTest` 12/12、`CoreFacadeProfileTest` 16/16。
- 新增 `OverviewBudgetMcpTest`（3 个用例）：单项目在未置位 indexing 标志、只持有同一连接 `accessLock` 的写者存在时，`controlOverview()` 在预算内返回 200 级降级快照（`state=stale`、`negative_claim_safe=false`、保留 `symbols`），锁释放后恢复 `fresh`；多项目时仅慢项目降级、健康项目仍实时 `fresh`；真实 HTTP 控制面下 `GET /v1/overview` 返回 200 降级、`GET /v1/status` 返回 503 `control_timeout` 且 `retryable=true`、`retry_after_ms>0`。相关测试类通过：`OverviewBudgetMcpTest` 3/3、`AutoRefreshMcpTest` 18/18、`IndexControlServerTest` 7/7、`McpControlPlaneTest` 5/5；全量 `mvn -o test`：**793** tests，0 failures / 0 errors / 0 skipped，BUILD SUCCESS（JDK 21）。

## [3.8.2] - 2026-12-28

### Fixed
- **控制面只读查询超时与索引写入期降级（[#43](https://github.com/Lincoln-cn/JCodeIndexer/issues/43)）**：`/v1/overview` 与 `/v1/status` 的只读查询默认最多等待 3 秒（`-Djcodeindex.control.readTimeoutMs` 可调），超时返回 HTTP 503 `{"error":"control_timeout","timeout_ms":N,"message":"…"}`，不再让插件的 HTTP 客户端等到 4 秒超时；查询被取消或中断同样快速失败。索引任务运行（`project.indexing=true`）期间，`/v1/overview` 对写入中项目不读 SQLite，返回最近一次成功快照的内存降级视图：项目项 `state:"stale"`、`detection:"indexing"`、`indexing:true`、`refreshing:true`、`fresh:false`、`degraded:true`、`degraded_reason:"indexing"`（附运行中 `job`）；顶层同时给 `degraded:true`、`degraded_reason:"indexing"`、`degraded_message`。其它错误映射保持 400/404/405/409/413/500 不变。
- **索引快照来源可核对与 `negative_claim_safe` 收紧（[#44](https://github.com/Lincoln-cn/JCodeIndexer/issues/44)）**：索引元数据新增 `snapshot_kind`——全量索引写 `full`；刷新触发的增量（同步就绪元数据）写 `refresh_incremental` 并按当前 HEAD 重写 `last_indexed_commit`；监听器增量写 `watcher_incremental`，保留既有 `last_indexed_commit` 而不再清空，同时更新 dirty digest/脏文件数。`index_status` 与所有 facade 的信封 `index`（stamp）新增 `snapshot_kind`、`commit_verified`，并把 `negative_claim_safe` 收紧为：`fresh` 且未在刷新、AST 用法完整、来源可核对（git 项目 `last_indexed_commit == head_commit`；非 git 项目 `snapshot_kind` 非空）三者同时成立。`fresh` 但 `commit_verified=false` 时 `answer` 明写“索引来源不可核对”，零结果只能视为未命中。**升级旧库后首次读取请完整重建一次以写入 `snapshot_kind`**。
- **增量刷新等待不再受变更文件数限制，并给出 stale 原因与重试时机（[#45](https://github.com/Lincoln-cn/JCodeIndexer/issues/45)）**：`core` 档 facade 入口检测到 stale 时触发的自动刷新，只要调度到（或复用 single-flight 已在跑的）任务是 `incremental`，就在 `core_incremental_wait_ms`（默认 3000 ms）预算内等待其终态（不再因变更文件超过 8 个而跳过等待），等待成功立即按新索引评估；预算耗尽仍返回非阻塞的 refreshing 信息。`index`（以及 `index_notice`）新增 `waited_ms`、`stale_reason`（`refreshing`/`cooldown`/`empty`/`behind_head`/`worktree_changed`/`mtime_changed`/…）、`refresh_blocked_reason`（`refreshing`/`cooldown`/`auto_refresh_disabled`）与 `next_retry_after_ms`（刷新中 1000，冷却中为剩余毫秒，fresh 为 null）；非 fresh 的 facade `answer` 末尾附 `stale_reason`、已等待毫秒与建议重试时间。全量/空索引刷新保持原有非阻塞语义。
- **参数错误不再伪装成 JSON-RPC `-32603` 内部错误（[#46](https://github.com/Lincoln-cn/JCodeIndexer/issues/46)）**：`tools/call` 中 `IllegalArgumentException`（多项目缺 `project` 的 `PROJECT_REQUIRED`、项目不存在、不支持的模式/参数、参数类型错误等）返回 `-32602`、`Invalid params: <原始消息>`；`PROJECT_REQUIRED` 另附 `error.data = {"code":"PROJECT_REQUIRED","available_projects":[…],"hint":"…"}`，其它参数错误 `error.data.code` 为 `"INVALID_PARAMS"`。未预期异常仍为 `-32603 Tool execution failed`。

### Tests
- `AutoRefreshMcpTest` 新增 `controlOverviewDegradesToInMemorySnapshotWhileIndexing`、`indexStatusReportsProvenanceAndRefusesNegativeClaimWithoutSnapshotKind`（共 18 个用例）；`McpProjectRequiredTest` 新增 `missingProjectIsInvalidParamsErrorNotInternalFailure`（共 5 个用例），断言缺 `project` 返回 `-32602` + `PROJECT_REQUIRED` + `available_projects`；全量 **778** 个测试通过（JDK 21，离线 `mvn -o test`）。

## [3.8.1] - 2026-12-26

### Fixed
- **`jcode_impact` 的 `next` 改为统一对象（[#38](https://github.com/Lincoln-cn/JCodeIndexer/issues/38)）**：`tests` / `paths` 还有下一页时返回 `{"cursor":"…"}`、无下一页为 `null`，与其他 facade 及文档一致（3.8.0 曾返回裸字符串）；cursor 编码与查询哈希不变。
- **`tests` / `paths` 摘要模式文案不再指向未返回字段（[#42](https://github.com/Lincoln-cn/JCodeIndexer/issues/42)）**：`summary_only:true` 时 `answer` 不再提示“请查看 report / suggested_commands”；建议命令写作“预计建议命令 N 条（摘要模式不返回，去掉 summary_only 后查看 suggested_commands；仅建议，未执行）”，截断时提示“请查看 risks；去掉 summary_only 后可查看 report 与 tests 明细”；`paths` 摘要引用 `unresolved` 时同样提示去掉 `summary_only` 后查看；弱候选只说明数量，不再指向未返回的 `weak_candidates`。
- **`max_changes` 截断计数与文案拆分（[#40](https://github.com/Lincoln-cn/JCodeIndexer/issues/40)）**：`answer` 区分“命中 N 个变更符号”与“受 `max_changes=M` 上限仅分析前 M 个（方法…、字段…、类…），其余 N-M 个未纳入本次测试选择（提高 max_changes，上限 50，可纳入剩余变更）”；`counts` 与 `report` 新增 `changes_analyzed`（实际分析数，等于 `changes[]` 条数，≤`max_changes`）；`covered_changes + weak_only_changes + uncovered_changes == changes_analyzed`，截断时状态统计标注“已分析集合的变更状态”；`max_changes` 参数说明明确其为分析截止范围而非仅显示上限。
- **生命周期方法变更映射到归属类强关联测试（[#41](https://github.com/Lincoln-cn/JCodeIndexer/issues/41)）**：改动符号本身是 `@BeforeEach`/`@AfterEach`/`@BeforeAll`/`@AfterAll`（JUnit 4 `@Before`/`@After`/`@BeforeClass`/`@AfterClass`）时，其归属测试类（同一个类、`owner$` 前缀的 `@Nested` 后代类，或继承该类的子类）内识别到的 `@Test` 方法计入 `tests[]`：`bucket:"direct"`、`confidence:"exact"`、`depth:0`，`covers[].reason` 形如 `lifecycle:@BeforeEach <生命周期方法限定名> (<file>:<line>) → test <测试方法限定名> (<file>:<line>)`，`edges[]` 为单条 `{from: 测试方法限定名, to: 改动符号, kind:"lifecycle", confidence:"exact", file, line}`（`file`/`line` 为生命周期方法声明位置）；`changes[].status` 为 `covered` 并正常给出 `suggested_commands[]`。字段/类级改动仍不进调用图。
- **`@Nested` 测试命名与外层字段解析（[#39](https://github.com/Lincoln-cn/JCodeIndexer/issues/39)）**：成员嵌套类型改用 JVM 二进制名 `pkg.Outer$Inner`（局部类等无稳定二进制名者保持旧形式），`@Nested` 测试的 `test`/`test_class`/`selector` 可直接作为 Maven/Surefire/Gradle 选择器；嵌套类中的 `this`/`this.x()` 及外层字段访问沿 enclosing class 链解析字段类型，得到 `inferred` 强关联边而不再退化为 `name_only`；`this.foo()` 同类补全也沿外层类链查找。索引格式 `INDEX_FORMAT_VERSION` 由 `4` 升为 `5`，旧索引需要完整重建一次。

### Tests
- 新增 `ImpactTestsFacadeTest` 用例 `nestedTestsUseRunnableBinaryNamesAndResolveEnclosingFields`、`lifecycleMethodsCoverTheirTestClassesAsStrongCoverage`；更新 `next.cursor` 对象与 `changes_analyzed` 相关断言；全量 **772** 个测试通过（JDK 21，离线 `mvn -o test`）。

## [3.8.0] - 2026-12-26

### Added
- **`jcode_impact` `mode:"tests"` 升级为最小测试选择（C2，[#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18)）**
  - 输入：`name`（变更方法或类，语义同 `paths`）；`files[]`（改动文件，相对项目根或项目内绝对路径，按整文件变更处理）；`base` / `head`（git diff 范围：只给 `base` 时比较 `base` 与工作区含未跟踪新文件，给 `head` 时比较 `base..head` 两个提交；都不传且未给 `name`/`files` 时按 `base=HEAD` 的工作区 diff 自动定位改动）；`depth` 0–5（默认 3，超过 5 截断到 5，负数报错）；`max_changes` 1–50（默认 20，超过 50 截断到 50）；`limit` 默认 5、上限 200（每页强关联测试数）；`cursor`、`offset`、`summary_only`、`verbose`、`detail`、`max_result_bytes`、`fields`、`project` 沿用统一信封语义。
  - 方法级改动沿与 `paths` 相同的调用图（节点预算 200、深度上限 5）做倒向 BFS 到测试方法；字段/类级改动只在 `changes[]` 列出并标注状态，不进入调用图。测试识别仅覆盖 Java 方法上的 JUnit 4/5 注解 `@Test`、`@ParameterizedTest`、`@RepeatedTest`、`@TestFactory`、`@TestTemplate`。
  - `tests[]`：`{test, test_class, method, file, line, selector, bucket, confidence, depth, covers[]}`。`test` 为测试方法限定名，`selector` 为 `类限定名#方法名`，`bucket` 为 `direct`（≤1 跳）或 `transitive`；`confidence`/`depth` 取最佳覆盖路径；`covers[]` 每项 `{changed_symbol, bucket, confidence, depth, reason, edges[]}`，`reason` 为 `调用者 → … → 被调用者` 路径串，`edges[]` 每跳 `{from, to, kind, confidence, file, line}`。只有最低边置信度为 `exact` 或 `inferred` 的路径进入 `tests[]`；`tests[]` 按 `bucket`、置信度、`depth`、`test` 排序。
  - `changes[]`：`{symbol, kind, file, line, status, covered_by_tests?}`，`kind` 为 `method`/`field`/`class`，`status` 为 `covered`/`weak_only`/`no_test_found`（`covered_by_tests` 仅方法级）。
  - `weak_candidates[]`（最多 200 条，不计入 `tests[]`）：`name_only_path`（最低边为 `name_only` 的可达测试，含 `bucket`、`test`、`test_class`、`method`、`file`、`line`、`changed_symbol`、`confidence:"name_only"`、`depth`、`reason`、`edges[]`）与 `name_pattern`（`test_mappings` 的测试类名推断，含 `bucket`、`test_class`、`source_class`、`mapping_type:"NAME_PATTERN"`、`file`）。
  - `suggested_commands[]`：`{tool, command, executed:false, covers_tests}`，仅当强关联测试 ≤50 且识别到构建方式（`pom.xml` → Maven；`build.gradle`/`build.gradle.kts`/`gradlew` → Gradle）时给出一条建议命令（Maven `-Dtest=类#方法+方法,…`；Gradle `--tests "类.方法"`），**从不执行**；测试超过 50 个时不生成单条命令并在 `risks` 说明。
  - 信封：`answer`、`evidence`（本页每个强关联测试一条最靠近改动符号的调用点，最多 5 条，带 `evidence_truncated`/`evidence_total`/`evidence_omitted`/`evidence_note`）、`counts`、`tests[]`、`changes[]`、`weak_candidates[]`、`suggested_commands[]`、`risks[]`、`verify`（最多 2 条：首个改动方法简单名的 `git grep -n -F '<simpleName>'` 与首个 `read <file>:<line>`）、`next.cursor`、`index`（可选 `index_notice`）、`truncated`/`truncated_reason`、`report`、`boundary_nodes`（仅 `depth_limited` 时）。
  - `counts`：`total`、`returned`、`has_more`、`tests_total`、`tests_returned`、`direct`、`transitive`、`weak_candidates_total`、`weak_candidates_returned`、`changes_total`、`changes_listed`、`changes_truncated`、`covered_changes`、`weak_only_changes`、`uncovered_changes`、`depth_limited`、`node_budget`（200）、`node_budget_hit`、`boundary_nodes`。`report`：`offset`、`limit`、`returned`、`total`、`has_more`、`next_offset`、`stop_reason`、`truncated_reason`、`node_budget_hit`、`depth_limited`、`changes_total`、`changes_listed`、`changes_truncated`、`weak_candidates_total`、`suggested_commands_count`。
  - 截断：`truncated_reason` 取 `byte_budget`（brief 字节预算减页）/ `limit`（有下一页）/ `changes_truncated`（变更符号超过 `max_changes`）/ `node_budget` / `depth_limit` / `weak_candidates_truncated` 或空串。无强关联测试时 `answer` 明确写“未发现与这些改动关联的测试，不能据此跳过测试”，且索引非 fresh 时不作为确定性结论。
  - `summary_only=true` 只返回摘要信封（`answer`、`counts`、`risks`、`verify`、`next`、`index`、`truncated`、`truncated_reason`、`expanded:false`、`detail_omitted:true`，不返回 `tests[]`/`changes[]`/`weak_candidates[]`/`suggested_commands[]`/`report`/`evidence`）；`counts.returned`/`tests_returned`/`weak_candidates_returned` 为 0，`answer` 不声称“本页返回 N 条”；去掉 `summary_only` 后用同一参数或 `next.cursor` 展开同页。
  - 边界：与 `paths` 相同——基于索引内 `calls` 表名称级边、字段声明类型推断与接口/重写虚派发，**不启用**符号求解器；参数/局部变量/链式/表达式接收者不做类型解析；反射、动态代理、字符串/SpEL/配置驱动调用与容器事件总线不产生边；重载共用同一方法限定名节点；跨模块或未索引源码不在图内。不推断 MockMvc 路由字符串、配置键、Bean 名称与测试的语义关联；本模式是静态选择，不是测试执行器。
- **破坏性变更（`jcode_impact mode:"tests"` 契约）**：`tests` 不再是 `find_related_tests` 的薄封装。旧参数 `class_name`、`symbol_name`、`interface_name`、`method_name`、`symbol_id`、`direction` 传入 `tests` 模式时明确报错并给出替换方式（不再静默忽略）；旧响应中的 `related_tests` 字段移除，测试改为一等 `tests[]` / `changes[]` / `weak_candidates[]` / `suggested_commands[]`。底层工具 `find_related_tests` 仍在 full 档保留。
- 新增 `analysis/ImpactTestsAnalyzer`（改动解析、有界调用图测试搜索、弱候选与建议命令）、`util/GitInfo.diffHunksAgainst(Path, String, String)` 与 `GitInfo.resolveCommit(Path, String)`（行级 diff 定位改动；复用既有 `untrackedPaths`）；新增 `mcp/ImpactTestsFacadeTest`（5 个用例）。

### Compatibility
- 仅 `jcode_impact` 的 `tests` 模式契约升级（见上）；`paths`/`references`/`implementations`/`overrides`/`precheck`/`changes` 语义不变；full 档 32/34 工具（含 `find_related_tests`）、配置键、索引格式/数据库 schema 与 `/v1/refresh` 不变，无迁移。

### Tests
- 全量离线 `mvn -o test`（JDK 21）：770 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS；其中 `ImpactTestsFacadeTest` 5 个用例全部通过（多跳强关联分层与路径证据、接口虚派发 inferred 传递、弱候选隔离、git diff 行级定位与整文件语义、`summary_only`/分页/参数校验）。

## [3.7.1] - 2026-12-26

### Fixed
- **`jcode_impact` `mode:"paths"` 的 `summary_only` 回答与计数一致（[#35](https://github.com/Lincoln-cn/JCodeIndexer/issues/35)）**
  - `summary_only=true` 时不返回 `paths` 明细、`counts.returned/paths_returned` 为 0；`answer` 不再声称“本页返回 N 条”，改为说明摘要模式并提示去掉 `summary_only` 后用同一参数或 `next.cursor` 展开。非摘要模式保留“本页返回 N 条”。分页游标与展开行为不变。
- **`jcode_impact` `mode:"precheck"` 仅传模式专属寻址别名时不再返回 `JsonNull`（[#36](https://github.com/Lincoln-cn/JCodeIndexer/issues/36)）**
  - 只传 `symbol_name` / `interface_name` / `class_name`（不传 `name`）时，三个子查询缺失的寻址值回退到入口已校验的 `name`，行为与直接传 `name` 等价；修复既有版本中 `-32603 Tool execution failed: JsonNull` 的存量缺口。

### Tests
- 全量离线 `mvn -o test`（JDK 21）：765 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS。`ImpactPathsFacadeTest` 增加 `summary_only` 小页时 answer/counts 一致性断言；`ImpactPrecheckFacadeTest` 增加 `name` / `symbol_name` / `interface_name` / `class_name` 四种寻址方式的等价性用例。

## [3.7.0] - 2026-12-26

### Added
- **`jcode_impact` 新增 `mode:"paths"`：传递影响与调用链（C1，[#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17)）**
  - 参数：`name`（方法限定名、唯一后缀、简单名或类名）或 `symbol_id`；`direction` = `callers`（默认，谁调用它）/ `callees`（它调用了谁）/ `both`；`depth` 0–5（默认 3，超过 5 截断到 5）；沿用 `limit`（默认 5，上限 200）、`cursor`、`summary_only`、`verbose`、`detail`、`max_result_bytes`、`fields` 与 `project`。
  - 返回：`paths[]` 每项 `{root, symbol, depth, confidence, edges:[{from, to, kind, confidence, file, line}]}`；`counts`（`paths_total/paths_returned/roots_count/edges/exact_edges/inferred_edges/name_only_edges/unresolved/cycles/entry_points/boundary_nodes/node_budget_hit/depth_limited` 等）；`entry_points[]` 每项 `{kind, node, symbol, detail, file, line}`，`kind` 为 `http_route`（命中 `api_routes.symbol_id`）、`scheduled`、`event_listener`、`messaging_listener`（`@KafkaListener`/`@RabbitListener`/`@JmsListener`/`@StreamListener`/`@ServiceActivator`/`@MessageMapping`/`@SubscribeMapping`）或 `test`（`test_mappings` 关联测试类），仅在 `callers`/`both` 返回；`cycles[]` 每项 `{symbols, edges}`；`unresolved[]` 每项 `{from, name, reason, candidates, file, line}`；`risks[]`、`verify`、`next.cursor`、`index`（可选 `index_notice`）、`truncated`/`truncated_reason` 与 `report`。`summary_only=true` 只返回摘要信封与计数（`counts.returned/paths_returned` 为 0），`next.cursor` 去掉 `summary_only` 后从同一 offset 展开。
  - 边类型与置信度：`direct_call` 带 `exact`（限定名精确命中索引内方法）/ `inferred`（`scope` 为当前类字段时按字段声明类型解析）/ `name_only`（简单名唯一候选）；`interface_impl` 与 `override` 为 `inferred`（按继承/实现关系、同名与参数类型匹配）。`unresolved` 列出 `ambiguous`（同名多候选）与 `unresolved` 调用，不静默断链。
  - 有界与截断：节点上限 200，超限置 `node_budget_hit:true`（不发节点列表，由 `counts`/`report`/`risks` 说明）；深度到上限时 `depth_limited:true` 并把深度边界节点列入顶层 `boundary_nodes`（节点限定名字符串数组）与 `counts.boundary_nodes`；调用环（含自调用）终止遍历并写入 `cycles`；`cycles`/`unresolved`/`entry_points` 列表有上限，`counts` 中给出完整总数。`truncated_reason` 取 `limit` / `node_budget` / `depth_limit` / `byte_budget` 或空串。
  - 边界：不启用符号求解器做类型推断——方法参数/局部变量上的作用域调用不做类型解析，同名多候选仍列 `ambiguous`；仅覆盖同一索引内 `calls` 表与可推断的虚派发边，反射、动态代理、字符串/SpEL/配置驱动调用与容器事件总线不产生边；重载共用同一方法限定名节点。
- `StorageService.findApiRoutesBySymbolId(long)`：按 handler 方法符号查询 `api_routes`，供 `paths` 的入口归类使用。
- 新增 `analysis/ImpactPathsAnalyzer`（有界多跳 BFS、调用边分类、接口/重写虚派发推断、环检测、入口归类）与 `mcp/ImpactPathsFacadeTest`（7 个用例）。

### Compatibility
- 仅新增 `jcode_impact` 的 `paths` mode 与 `direction`/`depth` 参数（这两个参数仅在 `paths` 生效）；既有 mode、full 档 32/34 工具、配置键、索引格式/数据库 schema 与 `/v1/refresh` 不变，无迁移。

### Tests
- 全量离线 `mvn -o test`（JDK 21）：764 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS；其中 `ImpactPathsFacadeTest` 7 个用例全部通过（多跳 callers/callees 与边证据、接口多实现/重写、环终止与报告、name_only 与 unresolved/ambiguous、入口聚合、分页/`summary_only`/参数校验、节点与字节预算截断）。

## [3.6.1] - 2026-12-26

### Fixed
- **`jcode_config(mode:"trace")` 不再把父前缀承接说成子键命中**：仅由 `parent_prefix` 承接且没有 `exact`/`child_binding` 时，answer 明确说明“未精确命中该子键，也未由子键绑定证实该叶子键存在”；仍保留命中的父键绑定证据与 `parent_prefix_only:true`，不会把请求的不存在子键冒充成已证实配置。混合结果含 exact/child_binding 时仍正常计数，并附父前缀承接的边界说明。
- **brief 证据省略不再静默**：`jcode_config(mode:"trace")` 的匹配列表同时包含配置项与绑定时，brief 的 `evidence[]` 仍保留 5 条紧凑上限，但超出时输出 `evidence_truncated:true`、`evidence_total`、`evidence_omitted`、`evidence_note` 及被省略的列表名；`verbose:true` / `detail:"full"` 返回完整列表。`truncated` 继续只表示分页/结果字节截断，不把紧凑展示上限误报成数据截断。
- **`summary_only` / brief 的分页只描述主匹配集合**：`jcode_audit` 等工具在 `total_candidates`、`total` 等主结果为 0 时，不再因辅助诊断列表（`framework_usage`、`read_write_asymmetry`、uncertain）非空而返回 `has_more:true`、无意义的 `next.cursor` 或 `truncated:true`。当前过滤条件下存在更多主结果时才给 cursor；被置信度/原因过滤掉的候选通过 `filtered_out_candidates` 等计数说明，仍需看诊断信息时去掉 `summary_only`。`jcode_config(mode:"trace")` 的配置项与绑定作为一个匹配集合计算分页、下一页与停止原因。

### Compatibility
- 仅修正输出措辞、紧凑省略披露与游标语义；不新增工具、参数或配置键，不改变索引格式、数据库 schema、full 档契约与 `/v1/refresh`。新增字段均为向后兼容的可选键；`next.cursor` 仍绑定查询条件，可在 summary_only / verbose / 分页投影间复用。

### Tests
- `CoreFacadeProfileTest` 扩充并覆盖：不存在的子键只返回 `parent_prefix` 时不得称“找到”，以及 `verbose:true` 保留完整 `sync-interval-ms` 与三配置项/三绑定；brief 在超过 5 条时须明确披露省略；`jcode_audit(min_confidence:"high", summary_only:true)` 在候选为 0 时 `has_more:false`、`next:null`、`truncated:false`，且小 `max_result_bytes` 不制造假 cursor。
- 全量离线 `mvn -o test`（JDK 21）：757 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS；`CoreFacadeProfileTest` 16 个用例全部通过。
- 对接细节见 `doc/plugin-integration-3.6.1.md`；供 jairouter 复测的随包构建见插件 1.8.1。

## [3.6.0] - 2026-12-26

### Added
- **P1 配置 trace 的证据前移**：`jcode_config(mode:"trace")` 的 brief `evidence[]` 携带命中的绑定（`file`、`line`、`field_path`、`matched_key`、`match_type`、`match_label`、类型/签名等），并区分 `exact` 精确叶子键、`parent_prefix` 父键前缀承接子键、`child_binding` 父键下子键绑定。answer 与 `report.summary` 给出 `bindings_by_match`、`config_entries_by_match`、`value_reads_note`，有字段绑定时 answer 附完整字段路径示例；`field_path` 对 `FIELD` 符号使用字段完整限定名（不重复字段名），`Environment` 读取点属于 `METHOD`，不伪造字段路径。`value_reads=0` 明示“仅静态可解析的 @Value 范围内未发现读取点”，不推断配置未使用。
- **P1 审计可解释、可过滤、三分层**：`jcode_audit` 每个候选新增 `reason_code`、`reason_label`、`review_priority`、`review_bucket` / `review_label`（`likely_safe_to_delete` / `needs_review` / `probably_still_used`）与可读 `confidence_reason`。`report.summary`（及 summary_only 的 `counts`）新增 dead code 与 uncertain 的原因分布、`uncertain_top_reasons`、`uncertain_top_reason_share`、生效过滤与过滤前总量。`min_confidence`（low/medium/high）和 `reason`（稳定原因码精确匹配）同时过滤候选与展开的 uncertain；非法置信度报 `invalid_min_confidence`。
- **P2 路由 evidence 元数据**：`jcode_routes` evidence 含 `http_method`、`full_path`、`java_method`、`handler`、`controller`、`signature`、`parameters`、`return_type`；同 Controller 路由可按 handler 区分。索引写入 `api_routes.symbol_id` 改为真正的方法符号 id；旧索引读取仍兼容。
- **P2 否定性结论就地说明**：facade 零结果 answer 直接写明是否可作为否定证据及依据；仅当索引 fresh 且 AST 用法完整时允许，否则明示不可靠并要求先查 `jcode_index(status)`。
- **P3 状态与 cursor**：`index_commit_line` 对未知/不适用脏文件摘要改用明确措辞，不再输出 `? 个`；`evidence:[]` 附 `evidence_note`；`summary_only→展开`、`brief→verbose` 等投影切换可复用同一 `next.cursor` 从正确 offset 开始，真正改变查询条件仍返回明确不匹配错误。

### Changed
- **P2 `summary_only` 语义对齐**：仅返回摘要信封（`answer`/`counts`/`verify`/`next`/`index`/可选 `index_notice`/`truncated`/`expanded:false`/`detail_omitted:true`），不返回 `evidence`/`report`/明细列表或 `pagination`。`counts.returned` 恒为 0、`expanded:false`；`has_more`、`total` 为可展开匹配账本并带 `note` 说明，`truncated`/`pagination` 不再作为页内计数暴露；小型原因分布与 `filters` 保留在 counts。
- 版本 `3.6.0`；索引格式、数据库 schema、六个 facade 名称、`full` 档契约与 `/v1/refresh` 保持兼容。旧索引的 `api_routes.symbol_id` 类型兼容读取，但只有重建索引后新写入值才指向 handler 方法。

### Tests
- `CoreFacadeProfileTest` 覆盖 P1–P3 验收：父键承接 brief evidence、完整字段路径不重复、`Environment` 读取点不伪造字段路径与 `value_reads` 说明、exact/reason/confidence 过滤与原因分布、路由 GET/PUT handler 区分与元数据、summary_only 字段与计数语义、cursor projection 切换与 query 改变明确报错、fresh/stale/不完整零结果分支、未知脏文件数文案。
- 全量 `mvn -o test`（JDK 21）：755 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS。
- 插件适配见 `doc/plugin-integration-3.6.0.md`（jcodeindex 插件 1.8.0 捆绑此版本，供 jairouter 开发 agent 复测反馈）。

## [3.5.0] - 2026-12-26

### Added
- **#16 `jcode_impact` 新增 `mode:"changes"`：从 git 变更直接进入影响预检**。`base`（兼容 `since`，默认 `HEAD`）对照工作区已跟踪改动，并纳入未跟踪的非忽略文件；按 `.java/.kt/.scala` 源码、测试、配置与其他文件分类计数。默认聚焦最多 6 个（`limit`，上限 20）变更符号：每个源码文件优先取公开/受保护方法（没有则取其他方法，最多 2 个）加首个类型；对每个符号复用 `precheck` 的三类证据摘要。返回 `answer`、`counts`、`changes`（`base`、有界 `files[]`、截断标记、扫描上限、`untracked_included`）、`impacts[]`、`risks[]`、`verify[]`、`next_steps[]`、`index`、`truncated`、`next:null`；非 `summary_only` 时保留 `evidence[]`。最多扫描 50 个变更源码文件、详情文件默认 15（非摘要 50）；仅资源/配置变更、空结果、索引不新鲜、未索引源码、扫描或聚焦截断均以风险/下一步明示，不能当作“无影响”的证明，也不替代逐符号下钻与测试验证。
- 工作区定位增强：业务工具的 `project` 先按配置别名精确匹配，再按配置根目录的规范化路径/真实路径匹配；仍找不到时可接受唯一的相对路径后缀或唯一目录名（如 `service`、`gamma/alpha`），`index` 仍回传规范别名与项目根。同名目录、重复后缀或歧义路径一律报错并列出候选，不猜第一个项目。

### Tests
- 新增 `ChangeImpactFacadeTest`（3 个用例）：无改动/无效 base 的诚实降级、未跟踪新源码与 XML-only 变更的区分、有界聚焦/截断与 `summary_only` 字段；扩充 `McpProjectRequiredTest`（4 个用例）覆盖绝对路径、唯一目录名、相对路径后缀、歧义拒绝和单项目兼容。受影响测试类合计 10 个用例通过；全量 `mvn -o -q test`：100 个测试报告、747 个用例全部通过（0 失败/错误/跳过）。

### Compatibility
- 工具清单（core 6 个 facade；full 旧工具保留）、索引格式 4、数据库 schema、`/v1/refresh` 契约与既有 `jcode_impact` 模式不变；新增 `changes` 模式与 `base`/`since` 参数。多项目省略 `project` 仍按 #13 拒绝。

## [3.4.2] - 2026-12-26

### Added
- **#15 `jcode_impact` `mode:"precheck"`：改动前一次调用同时返回三类静态影响**。以 `name`（符号、接口或类名）为入口，一次聚合 `references`、`implementations`、`related_tests` 的证据与计数，附 `risks[]`、`verify[]`、`next_steps[]` 和 `next`（预检不分页，恒为 `null`）。沿用 facade 的 `summary_only`、`limit`、`max_result_bytes` 与索引/刷新旁路；`summary_only:true` 保留可行动摘要而省略大列表。空结果、非 fresh 索引、刷新中或索引安全标记不可靠时，明示这是静态线索而非“无影响”的安全证明；动态代理、反射、运行态装配与未索引模块仍需验证。core 档仍为 6 个 facade，不新增工具名。

### Changed
- **#13 多项目模式下业务工具强制显式 `project`**：facade、full 档旧工具和配置/Bean/路由等查询在缺失、`null` 或空白 `project` 时返回 `PROJECT_REQUIRED`，错误消息列出可用项目，不再静默回落到字典序第一个项目。`project` 参数说明、工具 schema 与单项目模式默认行为同步；`list_projects`、`health` 等无项目上下文工具保持兼容。插件主动提示推荐的工具调用统一携带当前工作区对应的 `project`。
- **#14 core facade 首查对小增量做有限等待**：自动刷新入口计算出可增量的变更路径、且变更文件数为 1–8 个时，本次查询最多等待任务 3 秒（`DEFAULT_CORE_INCREMENTAL_WAIT_MS`，等待实现有 30 秒硬上限）。成功则失效健康度缓存，本次响应直接使用新索引并返回 `fresh`、无 `index_notice`，业务结果包含刚改的代码；预算耗尽、任务失败、全量/空索引/大改动仍保持非阻塞，返回真实的 `stale`/`refreshing`、`job_id` 与 `index_notice`，不谎称 fresh。等待超时不取消、不重复提交任务；single-flight、15 秒自动刷新冷却和 full 档原有非阻塞语义不变。`ReindexJob` 的终态写入与 `awaitCompletion` 使用同一监视器，避免漏唤醒。

### Tests
- 新增 `ImpactPrecheckFacadeTest`（三类证据聚合与分页限制、`summary_only` 与参数校验、非 fresh 风险声明）、`McpProjectRequiredTest`（facade/full 旧工具缺省、`null`、空白 project 均拒绝，显式 project 可用，单项目兼容，schema 声明），并扩充 `AutoRefreshMcpTest`（小增量预算内首查 fresh 且见新符号；零预算非阻塞并返回 job_id，任务完成后恢复 fresh）。相关定向测试 27 个用例通过；全量 `mvn -o test` 通过。

### Compatibility
- MCP 工具清单不变（full 档单项目 32 / 多项目 34，core 档 6 个 facade）；索引格式 4、数据库 schema、OutputShaper 字段与 `/v1/refresh` 契约不变。`jcode_impact` 新增 mode 值 `precheck`。多项目调用方若过去省略 `project` 并依赖首个项目，需要显式传入工作区对应的项目名；单项目模式不受影响。对接说明见 `doc/plugin-integration-3.4.2.md`。

## [3.4.1] - 2026-12-26

### Fixed
- **#11 并发写下的 SQLite 事务竞态**（`[SQLITE_BUSY] The database file is locked (cannot commit transaction - SQL statements in progress)`、后台 job 内 `[SQLITE_ERROR] SQL error or missing database (cannot start a transaction within a transaction)`）：
  - 根因：整个进程共用 `DatabaseManager` 的**单个 JDBC Connection**。`StorageService` 等读/写入口直接 `getConnection()` 后在调用线程上执行语句，而 `Indexer` 的 `executeInTransaction` 只对事务入口加 `synchronized`，`commit()`/`rollback()` 不在连接互斥内。自动索引持事务期间，其他线程提交的语句或自动提交写入会落到同一连接上，导致 SQLite 报「提交时有语句在进行」；该事务失败后连接仍可能残留 `autoCommit=false`，下一次入口在未提交事务上再次 `setAutoCommit(false)` 即报「事务内不能开启事务」。并发触发（入口自动索引 + 控制面 `POST /v1/reindex` / watcher 增量刷新）即可复现。
  - 修复（`DatabaseManager`）：引入 `ReentrantLock accessLock` 串行化单连接访问。`getConnection()` 返回受保护的 `Connection` 代理，语句从创建到 `close()` 持锁（`Statement.close()` 释放本线程持有的锁）；`executeInTransaction` 全程持锁执行 `setAutoCommit(false)`→ 动作 → `commit()`/`rollback()` → 恢复 `autoCommit(true)`，用 `transactionDepth` **显式拒绝嵌套/重入事务**（抛 `IllegalStateException`，不再依赖 SQLite 报错）；`checkpointWalTruncate`、`storageMetrics`、`close`、`initialize*` 同锁，避免维护/初始化与事务/语句交错。`executeInTransactionVoid` 复用同一实现。`rawConnection()` 仅供内部事务/维护逻辑使用。
  - 忙锁恢复：`executeInTransaction` 仅在 `rollback` + 恢复 `autoCommit` 成功后、且仅对 SQLite 忙/锁错误（错误码 5/6、SQLState、错误消息、`nextException` 链）退避重试，共最多尝试 3 次（退避 100 ms / 200 ms）；非忙锁错误立即抛出，不吞异常。回滚/恢复自身失败时不再重试并保留原始异常，附加失败作为 suppressed。事务一旦提交成功即视为完成：此后恢复 `autoCommit` 失败直接抛出，绝不再整段重跑写动作。
  - 后台任务：`McpServer.runReindexJob` 对整体因忙锁失败的执行最多重跑 3 次（250 ms / 500 ms 退避，期间 `job.status` 保持 `running`，`phase` 更新为等待数据库写锁重试）；重试耗尽或非忙锁错误才 `markFailed`，消息保留原始错误。`Indexer` 增量单文件/元数据写入遇忙锁错误改为向上抛出交由 job 重试，不再仅记 `log.error` 后当成功继续，避免索引静默漏文件；其他异常维持原有容错。
  - 附带：`Indexer` 全量解析清理与 `StorageServiceTest` 中两处未关闭的 JDBC 语句改为 try-with-resources（受保护连接下语句未 `close()` 会永久占锁）。
- **#12 `index_status` 收尾窗口状态不一致**（`state:"fresh"` 与 `indexing:true`/`refreshing:true`/`job.status:"running"` 同时出现）：
  - 根因：`IndexHealthAssessor` 对健康度做约 3 秒 TTL 缓存，读取 `indexing` 参数只在缓存副本上覆写 `indexing`，不会因为后台仍在刷新而把缓存里的 `fresh` 降级；同时 `McpServer.callIndexStatus` 先按 `isProjectIndexing` 取健康度、再读 job，后台刷新在元数据写完但 job 尚未 `succeed` 的收尾窗口里 `isIndexing()==false` 而 job 仍 `running`，于是返回 `state:"fresh"` + `refreshing:true` + `job.status:"running"`。
  - 修复：`IndexHealthAssessor.assess(indexing=true)` 对 `state=="fresh"` 的返回副本统一降级为 `state:"stale"`、`detection:"indexing"`，并把 `message` 更新为提示后台索引仍在运行、请等待任务结束后重新评估，不污染缓存；`McpServer.callIndexStatus` 先确定 job，再对齐健康度：活动 job 存在但 `indexing` 为假（或 health 仍为 fresh）时强制 `assess(true)`，活动标记消失而 job 仍活动时若 `isProjectIndexing()` 已为假则降回 `assess(false)`，并以 `health.indexing` 回写 `indexing`/`refreshing`，保证 `state`、`indexing`、`refreshing` 与 `job.status` 同向；job 进入 `succeeded` 后下一次读取收敛为 `fresh` + `indexing:false`/`refreshing:false`。查询结果的 `index` 戳、`health.project_stats[]`、`list_projects`、`/v1/status`、`/v1/overview` 均经同一 `assess(indexing)` 入口，因此一致。这是读模型的收尾窗口，不改变任务状态机：`job.status` 仍是任务完成的权威信号（`queued`/`running` → `succeeded`/`failed`）。

### Tests
- `DatabaseManagerTest` +5 用例（共 16）：`concurrentRawReadsAndWriteTransactionsAreSerialized`（并发原始读取/写入与显式写事务全部成功，最终行数完整）；`nestedTransactionIsRejectedAndOuterTransactionSurvives`（外层事务内嵌套 `executeInTransaction`/`executeInTransactionVoid` 被拒绝，行数不受影响）；`transientBusyLockIsRetriedUntilWriterReleases`（独立原生连接持写锁、`busy_timeout=100`，锁释放后写事务经退避重试成功提交）；`exhaustedBusyLockRollsBackAndConnectionRemainsUsable`（`busy_timeout=50` 持续占锁，重试耗尽后异常仍被分类为忙锁、连接恢复可用且无半成品行）；`isBusyErrorClassifiesSqliteBusyAndLockedOnly`（仅错误码 5/6、SQLState、消息或包装链命中忙锁才算，`SQLITE_ERROR` 与其他异常不算）。测试中用独立原生连接持有写锁复现真实 `SQLITE_BUSY`。
- `IndexHealthAssessorTest` +1 用例（共 13）`freshIndexAssessedAsIndexingIsDowngradedWithoutPollutingCache`：`fresh` 索引在 `indexing=true` 时降级为 `stale`/`detection:"indexing"`，且后续 `assess(false)` 仍返回 `fresh`（外部快照与缓存均未被污染），活动标记消失后恢复 `fresh`。
- `AutoRefreshMcpTest` +1 用例（共 11）`freshIndexWithActiveJobNeverReportsFreshAndConvergesAfterJobSucceeds`：先预热 `fresh` 健康度缓存，再注入一个 `running` 的假任务（模拟元数据已写完、任务尚未终态的收尾窗口）；断言 `index_status`、`controlStatus`、`controlOverview` 都返回 `stale` + `indexing/refreshing:true` + `job.status:"running"`；随后对任务调用 `succeedIncremental`（此时活动 job 表尚未清理），断言下一次 `index_status` 立即收敛为 `state:"fresh"`、`indexing:false`、`refreshing:false`、`job.status:"succeeded"`。
- 全量 `mvn -o -q test`：**97 个测试类 / 735 个用例，0 失败、0 错误、0 跳过**（日志见发布记录；`target` 不提交）。

### Changed
- 只读语句/写事务的并发代价从「偶发 SQLite 竞态」变为「锁内排队」；读语句从创建到 `close()` 持锁，调用方必须关闭语句（`try (PreparedStatement ps = db.getConnection().prepareStatement(...))`），否则会阻塞其他线程。这与既有代码风格一致。
- 后台 `reindex` / `refresh` job 在 SQLite 忙锁时会停留 `running` 并自动重试，耗时可能长于此前；调用方仍以 `job.status` 终态为准，无需因 `stale`+`refreshing:true` 重新提交（重复提交会复用同一任务）。

### Compatibility
- 索引格式、数据库 schema、MCP 工具清单（full 档 32/34、core 档 6 facade）与 `OutputShaper` 契约均不变；`GET /v1/status`、`/v1/overview`、`POST /v1/reindex`、`/v1/refresh` 的请求/响应结构不变，仅上述状态组合不再出现。
- 插件对接说明见 `doc/plugin-integration-3.4.1.md`；插件侧无需改动代码，只需保持「轮询 `/v1/refresh`，以 `job.status` 终态为准」的推荐做法。

## [3.4.0] - 2026-12-25

### Added
- **策略感知刷新控制面 `POST /v1/refresh`**：核心根据 `IndexHealthAssessor` 的状态/判定自行决策刷新方式，返回 `status`（`accepted`/`fresh`/`already_running`/`cooldown`/`disabled`/`manual_attention_required`）、`decision`、`mode`、`changed_files`、`retry_after_ms`、`job_id`/`job` 与 `message`。仅 `stale`/`empty` 且 `auto_refresh=true` 时提交任务；`stale` 且 detection 属于可增量集合（`git_commit_and_mtime`/`worktree_changed`/`mtime`）且有变更路径→`incremental`，其余→`full`；已有活动任务或索引器忙碌→`already_running`（复用同一任务）；冷却内→`cooldown`；`unknown`/`error`/`config_error`→`manual_attention_required`。提交任务 `trigger="control_refresh"`，与入口 `auto_refresh` 共享 single-flight/冷却。默认项目的省略语义、错误码、Bearer 校验与既有控制面一致；新增 `IndexControlApi.refresh(String)` default 方法（未实现的自定义控制面显式报不支持）。
- `AutoRefreshMcpTest` 增补 2 个用例（策略刷新 empty→full→fresh noop；`auto_refresh=false`→disabled 不排队）；`IndexControlServerTest` 增补 `/v1/refresh` POST-only、项目透传与空 body 默认项目用例。

### Changed
- 插件集成契约（核心侧）：插件后台/面板轮询发现非 fresh 项目后应调用 `POST /v1/refresh`，不再直接调用强制全量的 `POST /v1/reindex`，也不在插件内维护 60s/2 次的刷新决策；启动时不再传 `--no-auto-index-on-start`，启动自动索引策略由核心配置决定。README/README.zh-CN 控制面章节已记录该接口。

### Compatibility
- 索引格式、数据库 schema、full 档 32/34 工具、core 档 6 个 facade 与 `OutputShaper` 契约均不变；`/v1/reindex` 及所有既有控制面路由保持原语义。`auto_refresh=false` 时 `/v1/refresh` 返回 `disabled`，显式强制路由仍可用。
- 核心 `McpServer.controlRefresh` 与 HTTP 路由测试 17 个用例通过；全量测试与随包插件适配见后续发布记录。

## [3.3.0] - 2026-12-25

### Added
- **facade 省 token 三件套（core 档 6 个 `jcode_*` 工具）**：
  - `summary_only=true`：只返回 `answer`、`counts`（含 `total/returned/has_more/summary`）、`verify`、`next`、`index`、`truncated`，不返回 `evidence`/`report`/列表；用于先看数量与结论再决定是否下钻。
  - `verify[]`：自动给出下一步核实命令——`git grep -n -F '<符号>'` 与 `read <file>:<line>`（最多 2 条），减少使用者二次推理；零引用（`total==0`）的引用类回答会追加证据模式与「ambiguous/unresolved 不能当未使用」的提醒。
  - `index.fresh` 与 `index.negative_claim_safe`：布尔标记，只有 `state=="fresh"` 且未在重建时为 true；非 fresh 的 facade `answer` 会追加「零结果与未使用类结论不可靠，请先看 jcode_index status 并重建索引」。
- 新增 `FacadeTokenEconomyTest`（2 个用例）：默认页 5、`summary_only` 不返回 evidence/report 且有 counts/verify、零引用回答含证据模式提醒。

### Changed
- core 档 facade（`jcode_impact`/`jcode_routes`/`jcode_beans`/`jcode_config`/`jcode_audit`/`jcode_index`）默认 `limit` 从 10 降到 **5**；brief 默认响应字节预算收紧为 `min(服务端 max_result_bytes, 12288)`（显式传 `max_result_bytes` 或 `detail=full`/`verbose=true` 仍可放宽）。
- full 档 32/34 个工具契约、`search_code` 及底层分页/字段契约保持不变；新增字段均为向后兼容的可选键。

## [3.2.0] - 2026-12-25

### Added
- **离线精度基准（M3）**：新增 `scripts/benchmark/`（固定人工标注 JVM 样本：17 个生产 Java 文件、1 个测试 Java 文件、`pom.xml`、`application.yml`、`logback.xml`，以及 `ground-truth.json`、`run-benchmark.ps1`、`README.md`）。样本覆盖 Logback XML 反射 setter、`@Autowired` 字段注入（`bench.App.injectedProps`）、record/Jackson/Lombok 访问器、配置绑定 setter、public_api、仅测试使用、字符串/注解字符串提及、真正未用、半接线组件、YAML 未绑定键与已绑定未读字段。脚本对发布 jar 在临时索引上运行 `index` + `audit all`，并额外运行 `audit dead-code --include-fields` 断言字段级 `framework_usage`（`bench.App.injectedProps → injected_field`），与真值比对并输出 `result.json`。实跑报告见 `doc/benchmark/3.2.0-precision.md`（口径、3.1.0 基线 vs 3.2.0 结果、coverage/limits 与何时不该用）。
- **规则校准回归测试**：`M3PrecisionBenchmarkTest`（2 个用例：固定夹具上断言 high 候选的 TP/FP/FN 与 precision/召回代理、`framework_usage` 归类计数、`read_write_asymmetry` 组件、配置审计 `unbound` / `bound_but_unread` 数字，以及 MCP 服务层与 audit CLI 结果一致）与 `M3RuleCalibrationTest`（6 个用例：Logback setter 按 XML 属性归类、`jackson_annotated_field` 仅在 `include_fields` 时归类、普通字符串/文本块提及仅进 uncertain、非写入动词 `void` 不算半接线、框架注解 owner 跳过半接线、配置容器/嵌套前缀与 Lombok owner 跳过 unread）。
- audit CLI 的 `dead-code` 审计新增 `framework_usage` finding 类型（`by_type.framework_usage` 与 `summary.framework_usage_total`），列出正向框架/反射使用（Logback XML 类与 setter、Lombok、Jackson、Spring 配置绑定、持久化、注入字段）；这些行计入 `findings_total`，但永不计入死代码候选。`report_schema_version` 仍为 `1`，仅新增可选键。

### Changed / Fixed（规则校准，宁少勿滥）
- **`DeadCodeDetector`**：Logback setter 改为与 `logback*.xml` 中实例化该类的元素属性子元素匹配（`<queue-size>` ↔ `setQueueSize`/`setQueuesize`）；未在 XML 中配置的 `setX` 不再被当作反射 setter 排除（无属性子元素的旧式类配置保留原按名启发式以兼容既有测试）；`logback*.xml` 中实例化的类自身进入 `framework_usage`（`logback_xml_class`）；带 Jackson 注解的字段在 `include_fields=true` 时进入 `framework_usage`（`jackson_annotated_field`）；普通字符串字面量/文本块中的标识符提及降级为 `uncertain`（`string_literal_mention`），不再作为 high 候选。
- **`ReadWriteAsymmetryAnalyzer`**：写角色仅按写动词前缀判定（大小写感知的驼峰词首），非写动词的 `void` 方法（如 `render`）既不算写入也不算读取；owner 类带框架注解（Lombok、Jackson、`@ConfigurationProperties`、持久化等）的类跳过，不计入不对称列表。
- **`audit_config_tree`**：容器/复杂类型配置字段（`Map`/`Collection`/嵌套 `@ConfigurationProperties` 类型）的下层键视为已消费，修复 `custom.dynamic-key`、`nested.child.name` 误报；带 Lombok 注解（`@Data` 等生成访问器）的类字段不再报告 `bound_but_unread`。

### Compatibility
- 索引格式保持 4，无数据库 schema 变更；`full` 档既有工具/字段/分页/游标契约不变（规则校准只影响候选/归类集合，不改变响应形状；`confidence_reason` 对新 reason 增加说明文字）。
- 插件对接说明见 `doc/plugin-integration-3.2.0.md`；基准详情见 `doc/benchmark/3.2.0-precision.md`，样本说明见 `scripts/benchmark/README.md`。

### Tests
- 全量 96 个测试类 / 723 个用例通过（94 个既有类 715 个用例 + 新增 2 个类 8 个用例；failures=0、errors=0、skipped=0）。

## [3.1.0] - 2026-12-25

### Added
- **`auto_refresh` 自动刷新（默认 `true`）**：MCP 工具调用入口（含 core 档 5 个业务 facade，`jcode_index` 除外）检测 `IndexHealthAssessor` 的 `stale`/`empty`/`legacy`，启用时经现有 `MaintenanceCoordinator` → `ReindexJob` 后台调度刷新：单飞（同一项目同时只允许一个刷新任务，`reindex` 进行中时不重复提交）、冷却（成功提交后 15 秒内不重复触发）、增量优先（仅 `legacy` / 索引范围变化 / 无索引/空索引走全量）。当次调用立即返回并带 `index.state` 与 `refreshing:true`，绝不阻塞工具调用；空/过期/legacy 索引的静态结果带 `notice` 说明刷新已调度或索引状态。刷新完成后结果恢复最新且 notice 消失。`auto_refresh: false`（配置或环境变量 `INDEXER_AUTO_REFRESH=false`）完全不调度；非法值抛 `ConfigException`（`config_error`）。`auto_index_on_start` 与既有启动行为保持兼容。
- **audit CLI 子命令（不依赖模型会话）**：`java -jar java-code-indexer-3.1.0.jar audit dead-code|config|half-wired|all --project-root <p> --data-dir <d> --format md|json|both --out <dir> [--include-fields]`。复用 MCP 服务层/现有 handler（`detect_dead_code`、`audit_config_tree`、`ReadWriteAsymmetryAnalyzer` 等），生成 `report_schema_version: 1` 的稳定报告：元数据（git commit、dirty digest、生成时间、索引状态/检测结果）、摘要计数、结构化 `findings[]` 与 `evidence[]`（`file:line`）、去重 `verify_commands[]`、`coverage` 与 `limits`。默认写到 `<project>/.jindexer/reports/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}`；JSON 供 agent 读取，Markdown 供人阅读。只读已存在索引、不启动 MCP stdio、绝不触发任何索引；索引缺失/为空/legacy/证据不完整时立即以退出码 3 退出并提示先 `--index` 或 MCP `initialize`/`reindex`。退出码：`0` 成功、`2` 参数/配置错误、`3` 索引不可用、`1` 其他运行时错误（如写报告失败）。详见 README 的 “Audit CLI” 章节与 `doc/plugin-integration-3.1.0.md`。
- 测试：新增 `ConfigLoaderAutoRefreshTest`（9 个用例，默认开启、关闭、严格类型校验/环境变量校验）、`AutoRefreshMcpTest`（8 个用例，stale/empty/legacy 触发后台刷新且当次调用不阻塞、刷新后结果更新/notice 消失、单飞、冷却、core facade）与 `AuditCliServiceTest`（11 个用例：参数解析、退出码、真实索引下的报告结构/内容、Markdown 与 JSON 产物、真实 `CliMain` 子进程退出码）。

### Compatibility
- 索引格式保持 4，`full` 档既有工具/字段/分页/游标契约不变；无数据库 schema 迁移。`auto_refresh` 默认开启只影响新触发路径（后台调度刷新），不改变单次调用的同步语义与返回结构（仅可能新增 `index.refreshing`/`notice`）。
- 插件对接说明见 `doc/plugin-integration-3.1.0.md`。

## [3.0.1] - 2026-12-25

### Fixed
- **`jcode_config` 的 `key` 别名不生效**：schema 声明 `key` 会按 `mode` 映射到 `config_key`（trace）或 `config_prefix`（bindings），但 handler 只读取 `name`；现同时接受 `key`/`config_key`/`name`（`name` 兜底），并把 `key` 从下传参数中移除。
- **非法 `JINDEX_TOOL_PROFILE` 环境变量被静默忽略**：此前只 warn 后回落 `full`，与文档“非法值加载时抛 `ConfigException`”矛盾；现环境变量显式配置了非法值时直接抛 `ConfigException`（与 `config.yaml` 根级 `tool_profile` 行为一致）。
- **facade 末页 `answer` 文案误导**：最后一个分页 `next:null`、`truncated:false` 时 `answer` 仍提示“用 next.cursor 继续”。现 `answer` 的继续提示严格依据真实 `has_more`/`next`，而不再用 `total > 本页条数` 推断。

## [3.0.0] - 2026-12-25

### Added
- **MCP 工具档位 `tool_profile`（`full` 默认 / `core`）**：`config.yaml` 根级 `tool_profile` 或环境变量 `JINDEX_TOOL_PROFILE` 选择工具面；非法值在加载配置时抛 `ConfigException`（`config_error`）。`full` 档保持既有工具不变（单项目 32 个，多项目 34 个），调用 `jcode_*` 返回 `tool_not_available_in_full_profile`；`core` 档 `tools/list` 只暴露 6 个任务型 facade，调用既有工具（含 `search_code`）返回 `tool_not_available_in_core_profile`。
- **6 个 answer-first 任务型 facade（core 档）**：`jcode_impact`（references / implementations / overrides / tests）、`jcode_routes`、`jcode_beans`（dependencies / dependents / conditional / by_annotation）、`jcode_config`（trace / bindings / audit）、`jcode_audit`（dead_code / half_wired / all）、`jcode_index`（status / reindex）。每个 facade 接受 `limit`（默认 10）、`cursor`、`verbose`、`detail`、`max_result_bytes`、`fields` 与多项目 `project`。
- **统一信封与不透明游标**：`brief` 响应固定为 `answer`、`evidence`（当前页最多 5 条 `{file,line,symbol,kind,note?}`）、`next`（`{cursor}` 或 `null`）、`index`（`state/commit/head/committed_line`，索引中时 `refreshing:true`）、`truncated`、`report`（`summary`/`total`/`pagination` 等）。`cursor` 为 Base64URL 编码的无状态偏移，绑定 facade 名与规范化查询参数哈希，跨工具或改查询复用会报错；`verbose:true`/`detail:"full"` 在信封之外返回完整底层整形结果。
- `jcode_audit` 的 `half_wired` 模式在 `report` 中附带 `config_bound_but_unread_total` 与最多 10 条 `config_bound_but_unread_sample`。

### Compatibility
- `full` 档是默认值，既有 MCP 工具、字段与分页契约保持不变；`tool_profile` 未配置时行为与 2.9.0 相同。插件对接说明见 `doc/plugin-integration-3.0.0.md`。
## [Unreleased]

### Fixed
- 文档勘误：`detect_dead_code` 的 `framework_usage[]` 与 `read_write_asymmetry[]` 实际始终返回（随 `offset`/`limit` 分页），并不存在 `include_framework_usage` / `include_read_write_asymmetry` 参数；仅 `uncertain[]` 由 `include_uncertain` 控制折叠。已修正 README（中英）、CHANGELOG 与插件对接说明中的错误描述，实现与已发布的 v2.7.0 资产不变。

## [2.9.0] - 2026-12-20

### Fixed
- **YAML 同名叶子键行号错位（#8）**：`ConfigFileParser` 改用 `Yaml.compose` 的 `MappingNode`/`SequenceNode` 位置标记，为每个完整点分路径叶子键记录自己的 1 基行号，同名叶子不再互相串行。
- **`.properties` 解析不完整（#8）**：支持 `=`、`:` 与空白分隔（`key value`、`key = value`）；`#`/`!` 注释；奇数个尾部反斜杠续行（行号取逻辑行起始行）；`\uXXXX`/`\n`/`\t`/`\r`/`\f` 及转义分隔符；UTF-8 BOM。值后的 `#` 仍属于值（Java Properties 无行内注释）。
- **`.env` 解析不完整（#8）**：剥离小写 `export ` 前缀；未加引号值的行内注释仅在前有空白的 `#` 开始，保留 `https://…/#frag`、`COLOR=#fff` 与带引号值中的 `#`；空值与未闭合引号有确定行为。

### Added
- **Ant / Ivy 依赖解析（#10）**：新增 `AntParser`，`find_dependencies` 支持 `dep_type: "IVY"`，解析 `ivy.xml` 与 `build.xml` 内联 Ivy `<dependency org/name/rev|revConstraint|version/conf/classifier>`（含命名空间前缀、单双引号、BOM、`conf="compile->default(compile)"` 这类含 `>` 的属性值）。`scope` 按 `conf` 启发式映射（`test`→`test`、`provided`/`system`→`provided`、`runtime`→`runtime`、其余→`compile`）。`ivy.xml` 缺失 `org` 时回退 `<info organisation>`。这是静态解析：不执行 Ant，不计 `fileset`/`pathelement`/`file` 依赖；Ant 多模块不自动发现。`find_dependencies` 结果在根目录存在 `build.xml`/`ivy.xml` 或索引内有 IVY 依赖时带 `notice` 说明限制。
- `Dependency.DepType` 新增 `IVY`；旧库 `dependencies` 表 CHECK 约束通过 `migrateDependencyTypes` 就地迁移（保留已有 POM/GRADLE 行并重建索引），新库直接创建含 `'IVY'` 的表。
- 默认 `Config.includePatterns` 追加 `**/build.xml`、`**/ivy.xml`；`ConfigFileParser` 会为它们产出 IVY 依赖行（`dependencies` 行号指向清单文件）。

### Changed
- 版本升至 `2.9.0`；MCP 工具数量、输出契约与索引格式保持兼容（`dep_type` 取值集合扩大，新增 `notice` 字段）。
- 文档：[doc/index.md](doc/index.md) 工具数更正为 34；README 中英文补充 2.9.0 配置解析与 Ant/Ivy 说明及 `include_patterns` 默认值；新增[插件对接说明 2.9.0](doc/plugin-integration-2.9.0.md)。
- 测试：`ConfigFileParserTest` 新增 6 个；新增 `AntParserTest`（4）、`AntDependencyIntegrationTest`（1）、`DependencyTypeMigrationTest`（2）。

## [2.8.0] - 2026-12-20

### Fixed
- **Gradle 依赖解析（#2/#3/#7）**：`GradleParser` 支持旧式命名参数/闭包写法（`group = '…' name = '…' version = '…'`，可跨行、可带括号与逗号分号）；修正各类配置的作用域归类（如 `runtimeOnly` 归 `runtime`）；版本变量解析支持 `gradle.properties` 点号键（`${gson.version}`）与旧测试中的整词变量；由构建脚本目录向上查找 `gradle.properties`，不再因行号或子串误匹配而错配版本；被注释或普通字符串里的配置不会被当成依赖。
- **Maven POM 依赖解析**：只读取项目自身 `<dependencies>` 下的直接依赖，`<exclusions>`、`<dependencyManagement>`、`<build>` 插件依赖与 `<profiles>` 不再混入；重复 `artifactId` 的行号按出现顺序一一对应；`${project.version}`/继承自 `<parent>` 的版本在子模块未声明自身版本时正确回退；同时修正了读取 `<project>` 直接子 `<version>` 的逻辑（PR #1，避免误取 `<parent>` 的版本）。
- **多模块发现**：Maven 忽略以 `.` 开头的目录、`parent` 与重复 `<module>`；Gradle 忽略注释/普通字符串中的 `include`、跳过缺失或越出根目录的模块目录、忽略未以 `:` 开头的条目。
- **旧版平铺配置别名互相覆盖**：`config_loader.normalizeFlatKeys` 此前每次从原始 map 重建小节，导致同一小节下的多个平铺键（如 `indexing_threads` 与 `max_file_size_kb`）只有最后一个生效；现从已累积的小节继续合并，嵌套写法仍优先；旧版平铺键不再重复报“未知配置项”。严格类型校验：YAML 布尔位写整数 `1`/`0` 会被拒绝并给出 `config_error`，请写 `true`/`false`（或带引号的 `"yes"`/`"on"` 等可识别字符串布尔）。
- **`search_config` / `find_dependencies` 分页与字面量匹配**：`limit`/`offset` 现由 `OutputShaper` 统一切片，handler 以放大后的 `limit` 取回整页数据并以独立 `COUNT(*)` 返回真实 `total`；`query` 中的 `%`、`_`、`\` 通过 `LIKE … ESCAPE '\'` 按字面量匹配，不再当通配符；非法 `limit`（≤0）或 `config_type`/`dep_type` 给出可读错误。`find_dependencies` 的 `query="*"` 仍表示全部。
- **`OutputShaper` 单列表分页越界**：当 handler 给出的 `total` 大于本次取回行数时，切片严格限制在实际列表长度内，不再 `IndexOutOfBounds`，`has_more`/`next_offset` 仍按真实 `total` 计算。
- **`*.gradle.kts` 被 Kotlin 解析器重复处理**：`Indexer` 在扫描与解析分派时先判为 Gradle 文件，不再交给 Kotlin AST 解析器。

### Changed
- 版本升至 `2.8.0`；索引格式、MCP 工具数量与已发布的 2.7.0 输出契约保持兼容（无破坏性变更）。
- 测试：`GradleParserTest` 新增 4 个用例、`PomParserTest` 新增 3 个、`ModuleDiscoveryTest` 新增 4 个、`ConfigLoaderTest` 新增 6 个、`OutputShaperTest` 新增单列表 handler 总数分页用例，并新增 `McpSearchDependencyPagingTest`（3 个场景：`search_config` 字面量 `%`/`_` 与真实 `total` 翻页、非法参数错误响应、`find_dependencies` 字面量 `_` 与分页）。

## [2.7.0] - 2026-12-20

### Added
- **框架/反射使用独立成类 `framework_usage[]`**：`detect_dead_code` 不再把 Logback XML 反射 setter、`@Autowired`/`@Value`/`@Resource`/`@Inject` 字段、record/Jackson/Lombok 访问器、`@ConfigurationProperties` setter 混入 `dead_code[]`/`uncertain[]` 或普通 `excluded_by`；这些符号进入新增的 `framework_usage[]`：`category: "framework_or_reflective_usage"`、`confidence: "high"`（正向框架使用归类），`reason` 为具体原因码 `logback_reflection_setter`（项目内 `logback*.xml` 中 `class="…"` 引用的工程类之 `setX` 方法）、`injected_field`、`record_accessor`、`jackson_accessor`（`DeadCodeDetector.JACKSON_ANNOTATIONS` 词表）、`lombok_generated_accessor`、`configuration_binding_accessor`、`persistence_accessor`。条目与其他候选同构（同一 evidence/verify_commands），`summary.framework_usage_total` 计数；始终返回在 `framework_usage[]`（随 `offset`/`limit` 分页，无展开开关）。
- **读写不对称/半接线组件报告 `read_write_asymmetry[]`**：新增 `analysis/ReadWriteAsymmetryAnalyzer`。按方法名与返回类型把每个类的方法分角色：`void` 方法及 `WRITE_PREFIXES` 开头的方法（`set/with/put/add/remove/delete/save/store/cache/publish/emit/send/handle/process/update/insert/upsert/append/register/…`）为写入型；`get*/is*/has*`、`find*/query*/list*/load*/read*/count*/…`（`READ_PREFIXES`）及其余非 void 返回值方法默认读取型。仅统计解析到该方法的 `EXACT` 生产 `CALL` 用法（自调用、歧义/未解析调用不计；测试文件调用单列 `test_calls`）。类同时有两种角色、读取侧有生产调用、写入侧生产调用为 0 时进入独立列表：`class_name`、`qualified_name`、`file`、`line`、`category: "read_write_asymmetry"`、`confidence: "medium"`、`reason: "read_paths_called_but_write_paths_uncalled"`、`confidence_reason`、`write_prod_calls`、`read_prod_calls`、`write_test_calls`、`read_test_calls`、`write_methods`/`read_methods`（每项 `name`、`qualified_name`、`line`、`method_kind`、`prod_calls`、`test_calls`、`prod_call_locations`）、`verify_commands`。启发式信号，需复核；始终返回在 `read_write_asymmetry[]`（随 `offset`/`limit` 分页，无展开开关），`summary.read_write_asymmetry_total` 计数。
- **候选项直接给出生产/测试引用与置信度理由**：`detect_dead_code` 的 `dead_code[]`、`uncertain[]`、`framework_usage[]` 每项的 `evidence` 内新增 `prod_refs`（`exact_usages + ambiguous_usages`）、`test_refs`（`test_usages`）、`last_test`（`sample_locations` 中第一条测试文件路径的 `"file:line"` 字符串，无则 `null`）；顶层新增 `confidence_reason`（按 `reason` 映射的中文说明文字）与 `verify_commands`（两条 `git grep -n -F '…'`，第二条限定 `'*.java'`）。`used_only_by_tests` 直接显示 `evidence.prod_refs: 0`、`evidence.test_refs: N`、`evidence.last_test`，不必再手工 `git grep`。`read_write_asymmetry[]` 使用上述调用计数字段。
- **配置树审计新工具 `audit_config_tree`**（MCP 工具总数 33→34，整形列表工具 25→26）：① `unbound_config_keys[]` —— 索引内 YAML/Properties/.env 中存在、但与任何静态绑定都不匹配的键（键等于已绑定键或是其父前缀；绑定键来自 `@ConfigurationProperties` 前缀与 `prefix.<kebab-case field>`、`@Value("${key}")` 及 `Environment` 字面量；等价 `NoUnboundElementsBindHandler` 的静态版），每项含 `key`、`normalized_key`、`value`、`config_type`、`file`、`line`、`occurrences`、`locations`、`confidence: "medium"`、`reason: "no_static_binding_consumer"`、`confidence_reason`、`verify_commands`；② `bound_but_unread_fields[]` —— `@ConfigurationProperties` 已绑定字段中生产读取点为零的项（排除 getter/setter/构造器/同类访问器方法后的 `EXACT` 字段用法，以及 `ref_name` 为 `getX`/`isX`/字段名的生产方法用法；setter、构造器不计读取），每项含 `config_key`、`normalized_key`、`field_name`、`binding_type`、`owner_class`、`owner_qualified_name`、`file`、`line`、`getter_names`、`field_prod_reads`、`getter_prod_calls`、`confidence: "medium"`、`reason: "bound_but_no_getter_or_field_read"`、`confidence_reason`、`verify_commands`。返回 `summary { distinct_config_keys, bindings_total, configuration_properties_fields, unbound_config_keys_total, unbound_config_keys_returned, bound_but_unread_fields_total, bound_but_unread_fields_returned }`、`coverage`、`notice`；动态键/SpEL/构造器绑定/Map 整体绑定等限制写入 coverage。
- **索引新鲜度：HEAD commit + 工作区脏文件摘要**：`GitInfo.worktreeDirtyEntries(root)` 读取 `git status --porcelain=v1 --untracked-files=all` 的路径列表，`GitInfo.worktreeDigest(entries)` 计算 SHA-256 前 16 位十六进制。索引完成时记录 `worktree_dirty_digest`、`worktree_dirty_files`；`IndexHealthAssessor` 在每次评估时计算当前值并在 `index_status`/`health` 暴露 `index_worktree_digest`、`current_worktree_digest`、`indexed_worktree_dirty_files`、`current_worktree_dirty_files`。记录提交与当前 `HEAD` 不一致（切分支/合并/rebase）→ `stale` 并提示落后于 git HEAD；同一 `HEAD` 但脏路径摘要变化 → `stale`、`detection: "worktree_changed"`。**`index_commit_line` 的返回位置**：带顶层 `project` 字段的普通查询工具结果顶层附带该行（索引对应提交 short SHA vs 当前 HEAD short SHA）；`index_status` 在 git 工作区顶层返回这些字段；`health` 顶层不含它们，位于 `health.project_stats[]` 与 `health.index_notice` 内；非 git 目录省略这些字段。摘要仅覆盖路径名不含内容；非 git 项目或空索引评估时不运行 `git status`（避免 CLI 首次状态查询在 SQLite 写入未释放时叠加 git 扫描超时）。
- **批量导出完整候选清单**：`detect_dead_code` 新增 `export`（boolean，默认 `false`，schema 已声明）。为 `true` 时把完整未截断报告（四个列表全量、summary、excluded_by、usage_status）写入项目根 `.jindexer/exports/dead-code-<timestamp>.json`（UTF-8，不受 `limit`/`include_*`/`max_result_bytes` 影响），响应附 `export { file, relative_path, bytes, lists, hint }`；日常仍可用 `offset`/`next_offset` 游标分页。
- **配置项 `index_non_java_sources`**（bool，默认 `false`）：默认只索引 Java 源文件、`.yml/.yaml/.properties/.env` 配置与 `pom.xml`/`build.gradle(.kts)`；Kotlin/Scala/Shell 脚本不再进入默认索引，避免 `innerdoc/**` 等 vendored 脚本解析失败使 AST 标记长期不完整。需要时设为 `true` 恢复（已有索引需完整 `reindex`）。`search_code` 工作区文本扫描不受源类型限制。
- **默认排除解析噪声目录**：`ProjectScope` 在 `respect_gitignore: true` 时追加默认排除 `**/innerdoc/**`、`**/tmp/**`、`**/temp/**`、`**/.tmp/**`（`respect_gitignore: false` 时不生效，可显式纳入）；索引与 `search_code` 共用该范围。

### Changed
- `OutputShaper` 注册 `audit_config_tree`（多列表：`unbound_config_keys`、`bound_but_unread_fields`，默认 limit 50/最大 200）与 `detect_dead_code` 四个列表（`dead_code`/`uncertain`/`framework_usage`/`read_write_asymmetry`，默认 limit 50/最大 500）。整形列表工具由 25 增至 26。
- `index_status` 与 `health.project_stats[]` 返回新鲜度摘要字段；`health` 的 `index_notice` 包含 `index_commit_line`。`detect_dead_code` 的 `evidence_mode` 顶层字段保留（`symbol_usages` / `legacy_fallback`）。
- 版本升至 `2.7.0`，兼容 2.6.x 的索引格式 4（`worktree_dirty_*` 元数据与 `index_non_java_sources` 只影响后续索引）。

### Fixed
- **真实 CLI 进程下首次 `index_status` 偶发/必现 5s HTTP 超时**：临时目录首次索引仅 ~3.9s，SQLite 写入期间同进程 `/v1/status` 请求排队，随后 `IndexHealthAssessor.compute()` 又在非 git 目录执行 `git status`（实测单次 250ms+），叠加后超过测试/面板 5s 轮询超时。现 `compute()` 在非 git 项目或空索引（0 symbols 且 0 files）时跳过 `git status`（`currentDirtyDigest=null`）；索引完成后 `successAssessor.invalidate()` 使下一次查询重新计算并记录脏摘要。`IndexingSwitchCliTest` 恢复通过。
- 恢复 Kotlin/Scala 相关索引测试为显式开启 `index_non_java_sources: true`（默认行为改变的预期适配）。

### Tests
- 新增 `src/test/java/com/sodlinken/jindexer/mcp/McpV270FeaturesTest.java`（7 个场景）：框架/反射 `framework_usage`、仅测试引用 `used_only_by_tests` 的 `evidence.prod_refs/test_refs/last_test`、读写不对称、`audit_config_tree`、新鲜度元数据/`index_commit_line`、默认扫描范围（非 Java 不索引、`innerdoc/**`/`tmp/**` 被排除、可选开启）、`export` 导出。
- 新增 `src/test/java/com/sodlinken/jindexer/util/GitInfoWorktreeTest.java`（2 个）：真实 git 仓库下脏路径/未跟踪文件摘要变化与稳定性；非 git 返回 `null`。
- 全量 `mvn -o -q test`：**86 个测试类、642 个用例，0 失败 / 0 错误 / 0 跳过**（target/surefire-reports 汇总）。文档：`README.md`、`README.zh-CN.md`、`doc/plugin-integration-2.7.0.md`。

## [2.6.4] - 2026-12-20

### Fixed
- **完整/大幅增量索引过慢：引用写入退化为逐条 `LIKE` 全表扫描与逐条 INSERT**。模型仓库（1967 个文件）带诊断的实测表明解析只占约 14.5s，真正瓶颈是详情写入（每文件引用解析 0.3–4.7s）：`Indexer` 对每个引用先查全限定名，失败后调用 `StorageService.searchSymbolsByName(refName, 10)`（`LIKE '%query%'` 全表扫描 + 排序），且每个引用、调用各执行一次单行 INSERT/预编译。优化：
  - `Schema` 新增 `idx_symbols_name ON symbols(name)`（放入 `allDDL()`，既有索引库启动自动补建）；
  - `StorageService` 新增 `findSymbolIdBySimpleName(String)`：仅精确等值匹配 `name`，按 `CLASS → METHOD → FIELD → 其他` 与限定名排序取第一个，语义与旧回退首个命中一致但走索引；
  - `Indexer.writeParsedFile` 引用段按文件缓存 `refName → symbolId`（先 `findSymbolIdByQualifiedName`，再 `findSymbolIdBySimpleName`），改为收集后用 `insertReferences(List)` 批量写入；调用段按文件缓存被调方查找结果，改为收集后 `insertCalls(List)` 批量写入（被调方仍按全限定名 `findSymbolByQualifiedName` 解析，不改变调用边语义）；
  - 每文件只调用一次 `findSymbolsByFile` 并在注解、配置绑定、API 路由、Bean 依赖、测试映射各段复用，消除 N+1 查询；路由/Bean 的“类符号”ID 预计算一次。
  - `Indexer.index()` 保留汇总 `阶段耗时(ms): 扫描=… 哈希=… 解析=… 符号写入=… 详情写入=… 收尾=… 合计=…` 日志（仅逐文件诊断埋点被移除），便于后续区分解析与写入瓶颈。
- **release 流水线 Docker 离线镜像资产**: 修复 `docker-image-*.tar.gz` 始终为空(20 字节)的问题 —— 构建输出改用 buildx `type=docker` 直接导出离线 tar(原 `docker save` 在 `docker-container` driver 下无法访问 buildkit 内的镜像)。此项沿 [Unreleased] 带入本版。

### Changed
- 版本升至 `2.6.4`；新增回归与性能测试 `IndexLookupPerformanceTest`（4 个：索引排序优先级、精确匹配非通配、`idx_symbols_name` 存在且被查询计划使用、引用经批量解析后正确落库）。全量 `mvn -o test`：84 个测试类、633 个用例全部通过（0 失败/错误/跳过）。
- **性能实测（本机，Windows 10/11 类桌面环境，JVM 单进程，SQLite WAL）**：`D:\IdeaProjects\model-router` 1967 个文件（Java 1837 / Shell 40 / Config 89 / POM 1）全新 data-dir 完整索引：旧代码带诊断运行首个 50 文件详情写入约 63s（约 1.26s/文件，推算全程 >40 分钟；另一次运行 8.5 分钟仅到 300/1974）。优化后 **全量 113412ms**（扫描 7914、哈希 640、解析 14480、符号写入 11187、详情写入 79141、收尾 50），无错误/告警/AST 待重试；同库空变更增量 **4595ms**（进程墙钟 8.7s）。说明：优化前后模型仓库文件数 1974→1967 有变化，旧值为带诊断推断而非同一轮完整计时，仅作数量级对照；测试阈值不依赖机器速度。
- 文档同步：`README.md`、`README.zh-CN.md` 的索引策略章节补充精确查找/缓存/批量写入与阶段耗时日志说明；新增 `doc/plugin-integration-2.6.4.md`（纯性能版本，插件侧只需替换 JAR，契约不变）。Release 资产 `java-code-indexer-2.6.4.jar` 的 SHA-256 为 `b8f0982ce6ad72fc621987e79469d29d06042ffc7ae314f57e4f8e5a7f21f602`，校验文件为 `checksums-2.6.4.sha256`。

## [2.6.3] - 2026-12-20

### Fixed
- **YAML 空值配置项导致完整索引在差分阶段崩溃**: `ConfigEntry.value()` 对空 YAML 键（如 `key:` 或 `key: null`）为 `null`，`Indexer.writeConfigEntries` 旧实现对已存在键调用 `old.value().equals(newValue)` 会抛 `NullPointerException`，完整 `reindex` 在写入符号等数据之后中止。现统一用 `Objects.equals` 做 null-safe 比较；对已存在但值变化（含变为 `null` 或从 `null` 变为非空）的键先删除旧行再插入新行——`config_entries` 没有 `(file_path, key)` 唯一约束，避免重复行累积；只在旧索引中存在、新解析结果中已不存在的键仍会被删除。由 `1f61a1f` 先行合入，本版发布一并带上。
- **AST 用法回填后增量索引永久退化为全量重解析**: 2.6.1 的 `ast_usage_version` 只在“无任何解析错误”时落账；一旦仓库有个别 Java 文件解析失败（JSON 语法损坏、非法编码、解析器读取异常等），该标记永远缺失，之后每次 `index`/`reindex` 都通过 `requiresFullParse` 重解析所有文件。新增 `ast_usage_failed_files` 元数据（换行分隔的相对路径）：每轮索引结束时**总是**写入 `ast_usage_version`（表示已对当前全部 Java 文件尝试提取 AST 用法），同时把本轮仍提取失败的 Java 文件记入失败清单；后续索引只对哈希变化及失败清单中的文件重新解析，不再整仓重解析。失败清单为空时删除该键；上次失败但本轮已删除的文件自然从清单消失。非 Java 解析器的错误汇总为告警，不阻塞 AST 用法标记。
- **解析错误被静默吞掉，`reindex` 只报告 `errors: []`**: `JavaParserAdapter.parse` 捕获的读取/解析异常原先只在内部列表记录、`Indexer.parseFile` 未汇总；现在 `FileParseResult` 携带解析器的 `parseErrors`，`Indexer` 将 Java 解析器错误并入 `IndexResult.errors`，并把 Kotlin/Scala/Shell/配置类解析器的错误并入新增的 `IndexResult.warnings`。后台任务 `reindex` 的 `job` 对象新增 `warnings` 与 `ast_usage_pending_files`（`errors` 原本已有）；CLI 汇总会在错误之外打印告警与 `ast_usage_pending_files`。
- **AST 用法证据不完整时 `detect_dead_code` 不再给出确定候选**: `DeadCodeDetector.analyze(includeFields, indexing)` 在判定前评估证据完整性：索引正在后台更新、`ast_usage_version` 缺失或与期望值不一致、或失败重试清单非空时，`summary.usage_evidence_complete=false`；原本应进入 `dead_code[]` 的候选全部降级到默认折叠的 `uncertain[]`（`reason:"usage_index_incomplete"`、`confidence:"low"`），响应附带 `warning` 说明原因，不再输出确定性未使用结论。报告与响应新增 `usage_evidence_complete`、`usage_status`（`complete`/`indexing`/`ast_usage_missing`/`ast_usage_version_mismatch`/`ast_usage_pending_files`）、`ast_usage_version`、`ast_usage_pending_files`（数量）；`usageStatus` 的判定只依赖上述元数据，不把“健康项目的 `symbol_usages` 恰好为空”误判为不完整。
- **索引状态与死代码门槛自相矛盾**: `index_status` / `health`（含 `health.project_stats[]`、`list_projects` 的条目）新增 `ast_usage_version`、`ast_usage_expected_version`、`ast_usage_complete`、`ast_usage_pending_files`、`ast_usage_pending_sample`；AST 用法未完成时索引 `state` 为 `stale`，`detection` 为 `ast_usage_missing` 或 `ast_usage_incomplete`，并给出提示。`detect_dead_code` 发现证据不完整时会使该项目健康度缓存立即失效，随后调用 `index_status` 不会因 3 秒缓存仍返回 `fresh`。

### Changed
- 版本升至 `2.6.3`；测试数增至 629（83 个测试类，新增 `DeadCodeCompletenessTest` 7 个、`McpDeadCodeCompletenessTest` 1 个，并为 `IndexerTest`、`IndexHealthAssessorTest` 增加回归用例，另含随 `1f61a1f` 合入的配置空值回归用例）。全量 `mvn -o test`：629 通过、0 失败/错误/跳过。
- 文档同步：`README.md`、`README.zh-CN.md` 更新证据完整性门槛、AST 用法版本/失败重试清单、新增状态字段；新增 `doc/plugin-integration-2.6.3.md` 供插件侧适配。

## [2.6.2] - 2026-12-19

### Fixed
- **完整索引遇到无法归属的关联时不再写入非法外键**: `api_routes`、`bean_dependencies` 与 `test_mappings` 只有在能解析到真实符号时才写入，避免把 `-1`/`0` 哨兵写入严格外键列；`config_bindings` 的读取点在无法确定所属符号时保留文件与行号，并将可空的 `symbol_id` 写为 `NULL`。这修复了部分 Spring 项目在 2.6.1 的 AST 用法回填全量重建时，第二阶段因 `SQLITE_CONSTRAINT_FOREIGNKEY` 中断并残留部分新数据的回归。关联无法归属的索引项现在表达“位置已知、所属符号未知”，不再用虚构符号 ID 污染引用图。

## [2.6.1] - 2026-12-19

### Fixed
- **旧索引升级必须真正回填 AST 用法**: 新增独立元数据 `ast_usage_version`。当索引格式版本变化或该标记缺失时，即使源码 SHA-1 未变、甚至 `index_format_version` 已被写成 4（2.6.0 升级过程中可能出现但 `symbol_usages` 仍为空），完整索引也会强制重新解析全部文件，写入 `symbol_usages` 后再记录标记。完整成功后的下一次增量索引仍会跳过未修改文件。修复从 2.3–2.5 或 2.6.0 升级后运行 `reindex` 却因旧哈希命中而只更新格式标记、引用仍回退 `code_references`、死代码仍显示 `usages_indexed=0` 的问题。

## [2.6.0] - 2026-12-19

### Added
- **统一输出协议 `OutputShaper`**: 除 `search_code` 外，25 个列表型 MCP 工具（`get_call_graph`、`detect_dead_code`、`trace_config_key`、`get_file_info`、`get_type_hierarchy`、`find_*`、`search_symbols`、`search_config`、`get_bean_*`、`complexity_report`、`find_related_tests` 等）经过统一整形：公共参数 `offset`、`limit`、`detail`（`compact`/`full`）、`fields` 字段白名单、`max_result_bytes` 已注入对应工具 `inputSchema`；响应返回 `total`、`offset`、`limit`、`returned`、`has_more`、`next_offset`、`stop_reason`（`limit`/`byte_budget`）；多列表工具额外提供 `pagination.<list>`（`get_call_graph`、`detect_dead_code`、`trace_config_key`、`get_file_info`、`get_type_hierarchy`），顶层 `next_offset` 取各列表推进量的最小值以防跳过条目。默认 `compact` 将 `context`/`content` 截为 160 字符并标 `context_truncated`，按 `notice`/`coverage` 生成 `hint_codes`；`fields` 未知识别为 `invalid_fields`，身份字段始终保留；`summary.returned`/`truncated`、`find_conditional_beans` 的名称列表、`trace_config_key` 的计数按当前页重算。每页每个列表至少 1 条；`search_code` 保持自有的符号/分块/文本三类切片，只追加 `pagination`/`hint_codes`。`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`、`find_route` 原样返回。
- **配置项 `max_result_bytes`**: `config.yaml` 根级可选整数（默认 `32768`，加载时钳制到 `1024..524288`，非整数抛 `ConfigException`），作为整形输出的 UTF-8 字节软预算。
- **`detect_dead_code` 证据模型（P0 + P1 + P2）**: `dead_code[]` 只在“无生产结构化引用、无精确生产调用、无测试引用、无歧义用法、无注解字符串提及、无词法文本提及”时输出；存在正向证据的符号静默剔除；仅歧义证据的进入新的 `uncertain[]`（`confidence:"low"`，原因 `ambiguous_usage`、`used_only_by_tests`、`annotation_string_mention`、`text_mention_only`、`self_reference_only`），默认折叠并经 `summary.uncertain_total`/`uncertain_by_reason` 暴露，`include_uncertain:true` 展开。候选只给 `high`（非 public/protected 且文本扫描完整、`no_usage_evidence`）或 `medium`（public/protected API 面 `public_api_no_internal_usage`，或扫描不完整）；列表项新增 `category`、`evidence {exact_usages, ambiguous_usages, test_usages, self_usages, annotation_string_mentions, unresolved_same_name_usages, resolution_bases, sample_locations}`（`resolution_bases` 同时置于条目顶层）；`summary` 新增 `usages_indexed`、`unresolved_usages`、`external_usages`；`excluded_by` 类别补齐 `override_supertype`、`persistence_field`、`configuration_binding_accessor` 等。文本扫描剥离注释、字符串/字符/文本块、`import`/`package` 与自身声明；注解实参内字符串字面量另行扫描，其中的标识符只作低置信 `annotation_string_mention` 线索（不做 SpEL/EL 求值，不计入 `text_occurrences`）。P1 起方法/字段/类型证据来自 `symbol_usages` 的 AST 用法经 `UsageResolver` 在查询时解析的结果（`exact` 正向证据、`ambiguous` 歧义证据）；`ambiguous_usage` 仅在无生产精确引用/精确用法、但存在生产代码中的歧义用法时作为不确定原因。索引无 `symbol_usages`（旧格式）时回退到 `calls` 名称级调用边与 `code_references` 并在 `coverage`/`notice` 说明。
- **AST 语法用法索引与查询时解析（P1）**: `JavaParserAdapter` 新增 `SymbolUsageExtractor`，对每个 Java 文件提取 `symbol_usages`（`ref_kind` 取 `CALL`/`METHOD_REF`/`FIELD_ACCESS`/`NAME_USE`/`TYPE_USE`/`CTOR`/`ANNOTATION`），记录 `ref_name`、`qualifier`、`receiver_type`（能静态推断时：`this`/`super`/局部变量/字段/方法返回类型/类名等）、`arg_count`、`from_file`、`from_line`、`caller_symbol`（lambda 内用法归属外层方法）与 `context`；导入/包声明/注释/Javadoc 不计。新增 `analysis/UsageResolver`：按 receiver 类型闭包（自身+父类+接口及 `super`/`this`/裸名→外层类型）与参数个数收窄重载；receiver 为无法解析的外部/未知类型时退化为全名+参数个数的名称级解析（唯一→`exact_by_unique_name`，多个→`ambiguous`/`same_name_multiple_candidates`，避免把外部类型误判为“项目同名方法无人使用”）；receiver 为项目内类型但闭包无该成员时标为 `external`（`no_member_in_receiver_type_closure`）而非制造同名歧义；字段同理。`UsageResolver` 结果分 `EXACT`/`AMBIGUOUS`/`UNRESOLVED`/`EXTERNAL`。
- **`find_references` 新契约**: 当索引含 `symbol_usages` 时，`find_references` 改为基于 AST 用法 + `UsageResolver`：`references[]` 每条含 `id`、`symbol_id`、`target`（目标全限定名）、`from_file`、`from_line`、`ref_kind`、`ref_name`、`qualifier`、`receiver_type`、`arg_count`、`caller_symbol`、`context`、`resolution`（`exact`/`ambiguous`）、`ambiguous`、`basis`（如 `receiver_type`、`this_or_owner_type`、`arg_count`、`same_name_multiple_candidates`）、`scope`（`production`/`test`）；顶层含 `symbols_matched[]`（`id/name/qualified_name/kind/file/line`）、`references`、`total`、`exact_count`、`ambiguous_count`、`unresolved_same_name_usages`、`usages_indexed`、`evidence_mode: "symbol_usages"` 与说明 `AMBIGUOUS` 非使用证明的 `notice`。支持 `symbol_id` 精确查询，或 `symbol_name` 子串/`*` 通配匹配名称或全限定名（重载可用 `symbol_id` 区分）；`limit` 等统一输出参数照常生效。旧索引无 `symbol_usages` 时回退到原 `code_references` 名称级匹配并返回 `evidence_mode: "code_references"` 与 `notice`。
- **索引格式 4（`INDEX_FORMAT_VERSION = "4"`）**: `Schema` 新增 `symbol_usages` 表及 `ref_name`/`from_file` 索引，`DatabaseManager` 增加 v1.9.0（索引格式 4）迁移以对既有数据库 `CREATE TABLE IF NOT EXISTS`；增量索引对每个 Java 文件先删旧 `symbol_usages` 再整批写入；格式低于 4 的索引被 `IndexHealthAssessor` 标为 `legacy`。旧格式数据库升级后新表为空，`find_references` 回退、`detect_dead_code` 走旧证据并在说明中提示；运行一次完整 `reindex` 以获得 AST 用法证据。
- **P2：接口/父类分派展开、框架规则数据化、注解字符串线索、性能基准**:
  - `UsageResolver` 新增子类型索引（从 `CLASS` 符号的 `superClass`/`interfaces` 构建反向边，泛型父类名归一化，外部父类忽略）。方法命中某类型后沿已索引子类型传递展开同名同参数个数的覆盖方法：声明方法与每个覆盖方法都记为 `exact`，`basis` 追加 `+subtype_dispatch`（如 `receiver_type+subtype_dispatch`）；`this`/外层类型/裸名分支同样展开；字段与类型用法不展开。`super.foo()`/`super::foo` 在 receiver 分支之前处理，只按调用者父类型闭包解析（`basis: "super_type"`），绝不被分派到子类覆盖方法（修复了提取器把 `super` 的 receiverType 推断为父类名时被误展开的问题）。重载在展开前已按参数个数收窄。
  - 新增 `analysis/FrameworkRules`：框架注解词表数据化为 `Rule(annotation, target, category)` 列表（`Target` TYPE/METHOD/FIELD × `Category` FRAMEWORK/INJECTION/CONFIG_BOUND/PERSISTENCE/LOMBOK），`allAnnotations()` 并入 `@Override`，`DeadCodeDetector` 改为按类别查询，不再内嵌注解集合。词表扩充至 Spring Boot/测试切片/AOP/`@Transactional`/缓存、JAX-RS/Servlet/WebSocket、`@KafkaListener`/`@RabbitListener`/`@JmsListener`/`@StreamListener`/`@MessageMapping`、JPA 生命周期回调、持久化实体与 Lombok 等注解。
  - `DeadCodeDetector` 文本扫描新增注解字符串扫描：只统计注解实参内字符串字面量（SpEL/EL/类名等）中的标识符，优先序在测试证据之后、普通文本提及之前，归入 `uncertain` 的 `annotation_string_mention`（`confidence:"low"`，样本位置写入 `evidence.sample_locations`，计数写入 `evidence.annotation_string_mentions`）。不做表达式求值，仅名称级匹配。
  - 新增测试：`FrameworkRulesTest`（规则非空/唯一/五类齐全）、`UsageResolverDispatchTest`（接口分派、传递子类型与外部父类、`super` 不展开、规模化基准）、`P2EvidenceTest`（端到端：DI 接口字段调用 → 实现类方法获得 `exact` + `+subtype_dispatch` 证据、`super.ping()` 只指向父类型、`@Value("#{vault.refresh()}")` → `annotation_string_mention`、`@KafkaListener`/`@Service` 被框架排除）。`resolveAll()` 的最后一个参数仍为可选的 `projectRoot`。

### Fixed
- **同文件重载方法在索引中丢失**: `Indexer.writeFileSymbols` 的符号 diff 键由 `qualifiedName|kind` 改为 `qualifiedName|kind|signature`。此前同文件内的重载方法因 `qualifiedName` 相同在增量/全量写入的 symbol map 中相互覆盖，只剩最后一个重载，导致 `arg_count` 收窄与 `find_references` 重载解析失效；修复后同文件内的每个重载各自保留独立符号行。

### Changed
- MCP 工具数仍为 33（未新增/删除）；控制面 HTTP 协议不变。**索引层有变更**：`INDEX_FORMAT_VERSION` 由 `3` 升至 `4`，新增 `symbol_usages` 表（旧库自动建空表，需一次完整 `reindex` 才能启用新证据；旧索引上的 `find_references`/`detect_dead_code` 保持回退兼容并带 `notice`）。
- `detect_dead_code`、`find_references` 工具描述与 README/README.zh-CN 更新（证据模型、统一输出协议、配置项、AST 用法解析、P2 分派/框架规则/注解字符串线索）；`doc/plugin-integration-2.6.0.md` 供插件侧对接并补充 P2 说明。
- 测试数增至 612（81 个测试类；新增 `OutputShaperTest` 8、`UsageEvidenceTest` 3、`FrameworkRulesTest` 3、`UsageResolverDispatchTest` 5、`P2EvidenceTest` 1，扩展 `McpDeadCodeTest`、`McpFindReferencesTest` 等）。全量 `mvn -o test`：612 通过、0 失败/错误/跳过。接口分派规模化基准（400 接口 / 400 实现 / 4000 条分派用法，含构造解析与 `forSymbol` 证据归属）：本机取三轮最优约 220 ms（测试阈值 5000 ms，仅用于防退化，不代表所有机器）。
- 版本升至 `2.6.0`。

## [2.5.0] - 2026-12-19

### Added
- **扫描范围指纹与一致性检测**: 索引时记录生效范围的 `scope_fingerprint`（`scope-v1:` + SHA-256，覆盖 `include_patterns`、`exclude_patterns`、`respect_gitignore` 与真实生效的 `.gitignore` / `.git/info/exclude` 内容）；`index_status` / `health` / `find_*` 的 `index_notice` 同时给出 `scope_fingerprint` 与 `current_scope_fingerprint`。有效范围变化（包括长驻进程只改配置文件或 `.gitignore`）时报告 `state:"stale"`、`detection:"scope_changed"`、`changed_files:null` 并提示全量 `reindex`；`INDEX_FORMAT_VERSION` 升至 `3`，旧索引按 `legacy` 报告。全量 `index()` 开始前通过 `ConfigLoader.reloadScope(config)` 重新读取范围配置。
- **扫描范围配置严格校验（`ConfigException`）**: `config.yaml` 的 `include_patterns` / `exclude_patterns` 必须是字符串列表（或逗号/换行分隔字符串），`respect_gitignore` 必须是布尔开关；非法值抛 `ConfigException`。健康评估捕获后返回 `state:"unknown"`、`detection:"config_error"` 并沿用上一次有效范围；MCP `health` / `index_status` 仍可用。
- **统一的 WAL 维护协调器**: 新增 `MaintenanceCoordinator`、`Indexer.runMaintenance("checkpoint_truncate")`、`Indexer.maintenanceSnapshot()` 与 `ProjectBusyException`；全量/重建索引末尾自动做一次 `PRAGMA wal_checkpoint(TRUNCATE)`（trigger `auto_reindex`）并把维护回执放入 `IndexResult.maintenance`；显式维护（trigger `manual`）返回回执并记录 `{state, last}` 快照。回执字段：`action`、`trigger`、`status`（`done`/`partial`/`failed`）、`busy`、`logFrames`、`checkpointedFrames`、`durationMs`、`before`/`after`、`reclaimedBytes`、`finishedAt`、`message`。
- **存储指标 `storage`**: `DatabaseManager.storageMetrics()` / `StorageMetrics` 返回 `dbBytes`、`walBytes`、`shmBytes`、`totalBytes`、`pageSize`、`pageCount`、`freelistPages`、`freeBytesEstimate`；新增到 `index_status` 与 `health.project_stats[]`（MCP 与 HTTP 控制面 `/v1/overview`、`/v1/status` 同步可见）；`index_status` 与 `health.project_stats[]` 新增 `maintenance` 对象。
- **HTTP 控制面 `POST /v1/maintenance`**: body `{"action":"checkpoint_truncate","project":"<可选>"}` → 200 回执（含 `project`）；忙时 `409 {"error":"project_busy","status":"busy",...}`；空 body / 缺失、非字符串或不支持的 `action` → `400 bad_request`；仅 POST。项目内所有索引与维护共用 `Indexer.maintenanceLock`：全量索引/显式维护强制互斥（拿不到锁立即抛 `ProjectBusyException`），文件监听的增量索引在锁被占用时直接跳过并记录 warn。

### Changed
- **增量索引不再执行阻塞式 TRUNCATE checkpoint**（依赖 `PRAGMA wal_autocheckpoint=1000`），避免文件监听线程在存在并发读连接时被长时间阻塞；全量索引与手动维护仍会尽力 TRUNCATE。`DatabaseManager.checkpointWalTruncate()` 保留为底层操作，由 `MaintenanceCoordinator` 统一调用并记录回执；新增 `DatabaseManager.storageMetrics()` 与 `StorageMetrics`。
- `Indexer.index()` 在锁冲突时由抛 `IllegalStateException("索引正在进行中...")` 改为抛 `ProjectBusyException`；增量索引 `incrementalReindex` 在锁冲突时跳过。
- 测试数增至 592（新增 `IndexerMaintenanceTest`；扩展 `IndexControlServerTest`、`IndexHealthAssessorTest`、`McpControlPlaneTest` 覆盖维护回执、忙时 409、`scope_changed` / `config_error` 等场景）。
- 版本升至 `2.5.0`。

## [2.4.0] - 2026-12-19

### Added
- **统一的项目作用域（`.gitignore` 感知）**: 新增 `ProjectScope`，全量索引、增量索引、过期文件清理与 `search_code` 工作区文本扫描共用同一套范围规则：内置排除目录（`target`/`build`/`.git`/`node_modules`/`.jindexer`/`.idea`）→ 根与嵌套 `.gitignore`（`!` 取反、锚定、仅目录规则）与 `.git/info/exclude` → `exclude_patterns`。解决 `innerdoc/`、shell 脚本、未跟踪/被忽略目录被误索引、误报符号与污染检索的问题。
- **`config.yaml` 的 `respect_gitignore`（默认 `true`）**: 设为 `false` 可显式纳入被忽略路径；`include_patterns` 默认同时收录 Kotlin/Scala/Shell 源码；`include_patterns`/`exclude_patterns` 现可从 `config.yaml` 真正生效（此前仅存在于 `Config` 字段而未加载）。
- **`search_code` 的 `search_scope`**: 结果中回显 `gitignore_applied`、`config_exclude_patterns`、`include_patterns_applied_to_text_scan` 与说明；`include_patterns` 只限制进入索引的文件，不限制文本检索，被 `.gitignore`/`exclude_patterns` 排除的路径不会再出现在文本命中中。
- **`detect_dead_code` 降噪重写**: 输出 `confidence`（`high`/`medium`）、`excluded_by` 分类统计、`text_scan` 覆盖信息与 `coverage` 说明；默认排除非 Java、测试源、record/Lombok DTO 及其访问器/方法、接口/枚举、`@Override`、框架入口（`@Bean`、`@Scheduled`、`@EventListener`、请求映射、消息监听、`@Test`、AOP/事务/缓存等）以及被文本证据表明仍被使用的标识符；字段默认折叠（`include_fields: true` 才输出）。`summary.truncated` 为被截断数量。
- **`find_conditional_beans` 的 `include_unknown`（默认 `false`）**: 默认只展开 `present`/`absent` 明细，`unknown` 折叠为计数（`summary.unknown`/`unknown_total`）与 `hint`；需要时传 `include_unknown: true` 展开。修复“无假设配置时一次返回上百条 unknown、体积数十 KB”的问题。
- **索引后 WAL checkpoint**: 全量与增量索引结束后尽力执行 `PRAGMA wal_checkpoint(TRUNCATE)` 合并并收缩 `-wal`；被其他连接占用时仅记录日志，不影响索引结果。新增 `DatabaseManager.checkpointWalTruncate()` / `WalCheckpointResult`。

### Changed
- `search_code` 工具描述更新为默认服从 `.gitignore`，并在输出中新增 `search_scope`。
- `.gitignore` 或 `include_patterns`/`exclude_patterns`/`respect_gitignore` 变更需 `reindex` 后才会同步到符号索引；增量索引会跳过新进入排除范围的文件，并清理变为被忽略的旧文件。
- 测试数增至 585（新增 `ProjectScopeTest`、`IndexerScopeIntegrationTest`、`WorkspaceSearchScopeTest`、`McpDeadCodeTest` 及 WAL 相关测试），README/README.zh-CN 与 `detect_dead_code`/配置说明同步更新。
- 版本升至 `2.4.0`。

## [2.3.0] - 2026-12-19

### Added
- **`search_code` 检索范围扩大到工作区文本**: 新增 `source` 参数（`all` 默认 / `index` / `files`）。`all` 与 `files` 会遍历项目根目录下符合 `include`/`exclude` 的文本文件并返回 `matches[]`（`file`、`line`、`column`、`file_line`、`scope`、`text`），即使项目索引为空（0 符号）或文件类型不在索引范围内（`.md`、`.sql`、`.json`、`.txt`、`.xml`、脚本等）也能检索。
- **工作区扫描的诚实上限统计**: `workspace_scan { files_scanned, files_skipped_large, files_skipped_binary, files_skipped_unreadable, bytes_scanned, truncated, stop_reason }`；单文件上限 2 MB、单次扫描上限 50,000 个文件 / 512 MB 内容，触顶时 `truncated: true` 并给出 `stop_reason`（`max_files` / `max_total_bytes` / `walk_error`）；`sources` 标明参与检索的语料（`index` / `files`）。
- **`search_all_projects` 复用同一引擎**: 每个项目返回与 `search_code` 相同的结构（`matches`、`sources`、`workspace_scan`、`by_scope`、`total` 为三类命中之和），未就绪项目在自己条目上带 `index_notice`；单项目失败只进入该项目的 `error` 与顶层 `errors`，不影响其他项目。
- **就绪度汇总字段**: `health` 顶层新增 `ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects`，`project_stats[]` 每项附带 `state` / `indexing` / `notice` / `index_notice` 等；`list_projects.projects[]` 同样附带就绪度字段并新增顶层 `ready` / `not_ready`，插件面板可直接消费而无需自行探测 git/sqlite。

### Changed
- `search_code` 输出新增 `total_matches`、`returned_matches`、`matches`、`source`、`sources`、`workspace_scan`；`total` 现在是 `total_symbols + total_chunks + total_matches`，`returned` 是三类返回数量之和，`by_scope` 统计全部三类命中；`offset`/`limit` 同时独立分页索引结果与文本行命中。索引为空/陈旧时仍附 `index_notice`，但工作区文本命中仍有效。
- README 更新 `search_code`、`health`、`list_projects`、`search_all_projects` 文档与审计速查表（增加“工作区文本/常量在何处使用”一行），并补充 `workspace_scan` 限制与文本检索复核边界。
- 版本升至 `2.3.0`。

### Fixed
- 修复“索引为空或文件未被索引时 `search_code` 返回 0 命中，容易被误读为工作区中不存在该文本”的问题：默认检索不再局限于索引，且明确区分索引命中与工作区文本命中。

## [2.2.0] - 2026-12-19

### Added
- **空索引/陈旧索引透明度**: `index_status` / `health` 返回 `state` (`empty`/`stale`/`fresh`/`unknown`)、`detection`、`last_indexed_commit` / `head_commit`、`changed_files` / `changed_paths_sample`、`index_format_version`、`notice`；带 `project` 的查询结果附带 `index_notice`（空索引、陈旧、旧格式或在建任务），空结果不再被静默当作“无调用/无引用”。
- **异步索引与任务状态**: `reindex` 立即返回 `status:"accepted"`、`job_id` 与嵌套 `job`，后台线程执行；用 `index_status`（可带 `job_id`）轮询 `job.status` / `phase` / `current` / `total`；同一项目进行中的任务复用；客户端提供 `progressToken` 时发送 MCP `notifications/progress`。
- **`find_conditional_beans` 工具**: 列出带条件注解的 Bean 候选（含继承类级条件的 `@Bean` 方法），按 `config_overrides` 静态评估 `@ConditionalOnProperty` → `present` / `absent` / `unknown`，逐条给出 `reason` 与 `coverage`；`@ConditionalOnMissingBean` / `@Profile` 等一律 `unknown`。
- **`trace_config_key` 工具**: 配置键端到端追踪 —— YAML / Properties / .env 定义 + `@ConfigurationProperties` 字段（camelCase → kebab-case）/ 字段级 `@Value` 字面量占位符 / `Environment` 字面量读取，返回 `file:line`、`summary` 与 `coverage`。
- **`find_config_bindings` 真正可用**: 新增 `ConfigBindingExtractor` 并在索引时写入 `config_bindings` 表；按前缀查询时返回绑定类型、所在文件与读取行。
- **本地控制面 HTTP（面向插件面板）**: MCP 启动后在 `127.0.0.1` 随机端口提供 `GET /v1/health`、`GET /v1/overview`、`GET /v1/status`、`POST /v1/reindex`；原子写入 `<data-dir>/control.json`（port / token / pid / version），Bearer 鉴权，与 MCP 工具共享同一进程内任务表与索引锁。
- **`auto_index_on_start` 开关**: MCP 启动时仅对空索引（0 符号且 0 文件）后台建索引；可用配置 `auto_index_on_start: false`、CLI `--auto-index-on-start false` / `--no-auto-index-on-start`、环境变量 `INDEXER_AUTO_INDEX_ON_START` 关闭（优先级：环境变量 > CLI > config.yaml > 默认 `true`）。
- **`search_code` 增强**: 本地扫描所有已索引符号与代码块；支持字面子串、`*`/`?` 通配、Java 正则；路径 `include`/`exclude`（默认排除 target / build / .git / node_modules / .jindexer / .idea）；`offset`/`limit` 分页与 `next_offset`；结果带 `file:line`、`scope`（production/test）、`by_scope` 与字面量查询的 `highlights`。

### Changed
- **`get_call_graph` 覆盖率改进**: 记录 lambda 体内的调用（归属外层方法）与方法引用边（`kind:"method_reference"`）；裸方法名与 `this.method` 调用在同一文件内解析到唯一的同名方法；回退到简单名匹配时返回 `match_mode:"loose_name_only"`、每项 `match:"unresolved_name_match"` 与 `notice`；始终返回 `coverage.complete=false` 及 includes / limitations 说明。
- 索引格式版本升级到 `2`（`INDEX_FORMAT_VERSION`）；增量索引不会补齐新表数据，旧索引首次需完整 `reindex`；旧格式索引被识别为 `state:"stale"`、`detection:"legacy"`。
- 新增 `find_conditional_beans` 与 `trace_config_key` 两个工具（注册总数 33 个；单项目模式 31 个，`list_projects` / `search_all_projects` 仅多项目模式注册）。
- README 增补 `search_code` 参数与语义、`get_call_graph` 覆盖/匹配模式、索引新鲜度与旧格式说明、`find_conditional_beans` / `trace_config_key` 用法、审计速查表、配置优先级与本地控制面 HTTP 契约。

### Fixed
- `find_config_bindings` 此前因解析器从未写入 `config_bindings` 而始终返回空。
- `@ConfigurationProperties` 字段此前未抽取注解（仅类/方法级），现补充字段与 record 组件的注解抽取用于绑定追踪。

## [2.1.1] - 2026-08-23

### Fixed
- **MCP 协议缺口**: initialize 响应声明 `progress` capability;`notifications/initialized` 通知被正确识别处理;`ping` 返回空 result(符合 JSON-RPC/MCP 规范)
- **list_modules 工具注册**: 单项目模式下不再被 `auto_discover` 条件门控,始终注册(描述注明仅在 auto_discover 模式返回数据)
- **complexity_report 每方法复杂度**: 现在按方法返回 `cyclomatic_complexity` 和 `cognitive_complexity`;`class_name` 参数先定位类再按文件取方法,修复类名下方法列表为空的问题
- **返回格式统一**: `find_route`、`get_type_hierarchy`、`index_status` 补充 `total` 字段;单项目模式 `project` 返回项目根目录名而非 `"default"`

### Changed
- 文档/仓库卫生: README、CONTRIBUTING、mkdocs 中失效的 `sodlinken` 仓库 URL 统一更新为 `Lincoln-cn/JCodeIndexer`;README 添加 CI/Release/License badges

## [2.1.0] - 2026-08-02

### Added
- **两阶段写入索引**: 先写入所有符号再解析引用,解决跨文件引用解析的顺序依赖问题
- **并行化索引引擎**: 消除索引性能瓶颈,大幅提升大项目索引速度
- **Shell 脚本解析器**: 索引 `.sh` 文件
- **Python 解析器**: 索引 Python 文件
- **get_call_graph 增强**: 新增 `filter`(all/project/jdk)和 `limit` 参数;callee 类型推断(JDK/VARIABLE_METHOD/STATIC_METHOD/OPTIONAL/STREAM/RECORD_ACCESSOR/UNKNOWN)
- **JavaParser SymbolResolver 集成**: 解析项目内方法调用,生成完全限定名

### Fixed
- `insertReferences` 不再跳过 symbolId=0 的未解析引用
- `deleteAllByFiles` 列名映射和 `incrementalReindex` 两阶段适配
- 引用解析支持简单名称查找和精确匹配优先
- `get_file_info` 返回格式修正
- `find_by_annotation` 注解关联逻辑修复

### Changed
- README 更新反映两阶段索引架构和并行化优化
- 设计文档补充数据库迁移机制说明

## [2.0.0] - 2026-07-18

### Added
- **循环依赖检测**: 类间循环依赖分析
  - 新增 `CircularDependencyDetector` 工具类
  - 新增 MCP 工具: `find_circular_deps`
- **MCP Resources**: 暴露索引数据为 MCP Resources
  - `indexer://stats` - 索引统计信息
  - `indexer://projects` - 项目列表
- **索引进度通知**: reindex 时通过 MCP notifications 报告进度
- **配置热更新**: 修改 config.yaml 后自动触发重新索引
- **测试**: 新增 440+ 测试

### Changed
- `McpServer` 支持 `resources/list` 和 `resources/read` MCP 方法
- `EventFileWatcher` 检测配置文件变化并触发全量索引

## [1.9.0] - 2026-07-18

### Added
- **@Bean 追踪**: 从 @Configuration 类提取 @Bean 方法，追踪 Bean 来源
  - 新增 MCP 工具: `find_bean_sources`
  - 新增 `bean_sources` 数据库表
- **@ConfigurationProperties 追踪**: 配置绑定关系分析
  - 新增 MCP 工具: `find_config_bindings`
  - 新增 `config_bindings` 数据库表
- **Kotlin Spring 支持**: KotlinParserAdapter 提取 Spring 注解
  - 支持 @RestController, @RequestMapping, @GetMapping 等路由注解
  - 支持 @Autowired, @Inject 字段和构造函数注入
- **Scala Spring 支持**: ScalaParserAdapter 提取 Spring 注解
  - 支持路由注解和依赖注入注解
- **代码复杂度分析**: 圈复杂度 + 认知复杂度计算
  - 新增 `ComplexityAnalyzer` 工具类
  - 新增 MCP 工具: `complexity_report`
- **死代码检测**: 检测未被引用的 public 方法/类
  - 新增 `DeadCodeDetector` 工具类
  - 新增 MCP 工具: `detect_dead_code`
- **测试**: 新增 430+ 测试

### Changed
- `ParseResult` 新增 `beanSources` 字段
- `DatabaseManager` 执行 v1.8.0 迁移（bean_sources 表、config_bindings 表、复杂度字段）

## [1.8.0] - 2026-07-18

### Added
- **文件监听升级**: 支持 WatchService 事件驱动模式
  - 新增 `EventFileWatcher`：基于 Java NIO WatchService，延迟 < 100ms
  - 配置 `watch.mode: event|polling`（默认 event）
  - 配置 `watch.debounce_ms: 500`（去抖间隔）
  - 支持 OVERFLOW 事件时自动 fallback 到全量 SHA-1 比对
- **多模块自动发现**: Maven/Gradle 多模块项目自动索引子模块
  - Maven: 递归解析 `pom.xml` 的 `<modules>` 标签
  - Gradle: 解析 `settings.gradle` / `settings.gradle.kts` 的 `include` 语句
  - 配置 `auto_discover: true` 启用自动发现
  - 新增 MCP 工具: `list_modules`
- **版本号统一**: 所有版本号从 pom.xml 引用，不再硬编码
  - 新增 `Version.java` 工具类，运行时读取 `version.properties`
- **文件删除清理**: 增量索引时自动清理已删除文件的索引数据

### Changed
- 重命名 `FileWatcher` → `PollingFileWatcher`
- 新增 `EventFileWatcher` 事件驱动实现
- `McpServer` 启动时自动创建并启动文件监听器
- `McpServer` 关闭时自动停止文件监听器
- `StorageService` 新增 `findAllFileMeta()` 方法

### Testing
- 新增 422 个测试（+27）
- `EventFileWatcherTest`: 5 个测试
- `VersionTest`: 3 个测试
- `ModuleDiscoveryTest`: 8 个测试
- `PomParserTest`: 3 个测试（parseModules）
- `ConfigLoaderTest`: 4 个测试（watch.mode/debounce_ms/auto_discover）
- `StorageServiceTest`: 2 个测试（findAllFileMeta）
- `IndexerTest`: 1 个测试（cleanupDeletedFiles）
- `McpAutoDiscoverTest`: 1 个测试

## [1.7.0] - 2026-07-17

### Added
- **文件监听**: 后台自动检测文件变化并增量重新索引
  - 基于 SHA-1 哈希检测文件变化
  - 可配置检查间隔和排除目录
  - 新增 MCP 工具: `reindex`, `index_status`
- **增强搜索**: 支持按类型、注解过滤的符号搜索
  - 新增 MCP 工具: `search_symbols`
- **代码度量**: 获取类/文件的代码统计信息
  - 行数、方法数、字段数
  - 新增 MCP 工具: `get_code_metrics`
- **配置增强**: 新增文件监听配置项
  - `watch.enabled`: 是否启用后台监听
  - `watch.interval`: 检查间隔（秒）
  - `watch.exclude`: 排除的目录
- **数据库**: 新增 2 个表 (index_metadata, code_metrics)
- **测试**: 11 个新测试，总计 395 个测试全部通过
- **文档**: 更新 README 配置示例，修正 release notes 安装说明

### MCP Tools
- 工具总数: 22 → 26
- 新增工具: `reindex`, `index_status`, `search_symbols`, `get_code_metrics`

### Changed
- 优化新增工具描述，提升大模型理解
- 统一中英文 README 内容
- 移除 README 中的版本标注，保持描述简洁

## [1.6.0] - 2026-07-16

### Added
- **API 路由映射**: Spring Boot API 路由自动提取
  - 支持 @GetMapping, @PostMapping, @PutMapping, @DeleteMapping, @PatchMapping
  - 支持 @RequestMapping 的 method 属性提取
  - 类级别 + 方法级别路径自动拼接
  - 新增 MCP 工具: `find_api_routes`, `find_route`
- **类型层次结构**: 完整的类继承链查询
  - 向上查询父类链和实现的接口
  - 向下查询所有子类
  - 新增 MCP 工具: `get_type_hierarchy`
- **Bean 依赖图**: Spring Bean 注入关系自动提取
  - 支持字段注入 (@Autowired, @Inject, @Resource)
  - 支持构造函数注入
  - 支持 Setter 注入
  - 新增 MCP 工具: `get_bean_dependencies`, `get_bean_dependents`
- **测试覆盖映射**: 测试类与源类自动关联
  - 支持 XxxTest, XxxTests, XxxSpec, TestXxx 命名模式
  - 新增 MCP 工具: `find_related_tests`
- **Bug 修复**:
  - 修复注解索引丢失问题（每次 re-index 注解被清空）
  - 修复批量 insertSymbols 缺少 Scala 字段 (is_trait, is_case_class)
- **数据库**: 新增 3 个表 (api_routes, bean_dependencies, test_mappings) + 9 个索引
- **测试**: 54 个新测试，总计 384 个测试全部通过

### MCP Tools
- 工具总数: 15 → 22
- 新增工具: `find_api_routes`, `find_route`, `get_type_hierarchy`, `get_bean_dependencies`, `get_bean_dependents`, `find_related_tests`

## [1.5.0] - 2026-07-13

### Added
- **注解支持增强**: 完整的注解识别支持
  - 支持 Spring Boot 注解 (@RestController, @Service, @Repository, @Component)
  - 支持 Spring MVC 注解 (@RequestMapping, @GetMapping, @PostMapping, @DeleteMapping)
  - 支持 JPA 注解 (@Entity, @Table, @Column, @Id)
  - 支持 Lombok 注解 (@Data, @Builder, @Getter, @Setter)
  - 支持 Validation 注解 (@NotNull, @Size, @Min, @Max, @Email)
  - 支持 MyBatis 注解 (@Mapper, @Select, @Insert, @Update, @Delete)
  - 支持 Swagger 注解 (@Api, @ApiOperation, @ApiParam)
  - 支持 Security 注解 (@EnableWebSecurity, @PreAuthorize, @Secured)
  - 支持 Cache 注解 (@EnableCaching, @Cacheable, @CacheEvict, @CachePut)
  - 支持 Async 注解 (@EnableAsync, @Async)
  - 支持 Scheduling 注解 (@EnableScheduling, @Scheduled)
- **测试**: 330 个测试全部通过
- **API 文档**: 完善注解支持文档

## [1.4.5] - 2026-07-13

### Added
- **测试验证**: 完整测试套件验证
  - 330 个测试全部通过
  - 覆盖所有新功能

### Testing
- 330 个测试全部通过

## [1.4.4] - 2026-07-13

### Added
- **API 文档更新**: 完善注解支持文档
  - 支持的注解列表
  - 使用示例

### Testing
- 330 个测试全部通过

## [1.4.3] - 2026-07-13

### Added
- **注解扩展测试**: 3 个端到端注解测试
  - Spring Boot 项目注解
  - JPA 项目注解
  - 混合注解项目
- **新增测试**: 3 个注解扩展测试

### Testing
- 330 个测试全部通过

## [1.4.2] - 2026-07-13

### Added
- **注解识别综合测试**: 新增 8 个注解识别测试
  - Validation: @Valid
  - Spring: @Configuration, @ComponentScan
  - MyBatis: @Mapper
  - Swagger: @Api, @RestController
  - Security: @Configuration, @EnableWebSecurity
  - Cache: @Service, @EnableCaching
  - Async: @Service, @EnableAsync
  - Scheduling: @Component, @EnableScheduling

### Testing
- 327 个测试全部通过

## [1.4.1] - 2026-07-13

### Added
- **注解识别增强**: 新增 Spring Boot / JPA / Lombok 注解测试
  - Spring Boot: @RestController, @RequestMapping, @GetMapping, @PostMapping
  - JPA: @Entity, @Table, @Id, @GeneratedValue, @Column
  - Lombok: @Data, @Builder, @NoArgsConstructor, @AllArgsConstructor
- **新增测试**: 3 个注解识别测试

### Testing
- 319 个测试全部通过

## [1.4.0] - 2026-07-13

### Added
- **Scala 支持**: 完整的 Scala 语言支持
  - ScalaParserAdapter 解析 Scala 文件
  - 支持 class, case class, object, trait
  - 支持函数、值声明、继承
  - Indexer 自动扫描 .scala/.sc 文件
  - MCP 工具完全支持 Scala 代码
- **测试**: 20 个 Scala 相关测试
- **API 文档**: 新增 Scala 语言支持说明

### Testing
- 316 个测试全部通过

## [1.3.5] - 2026-07-13

### Added
- **Scala 集成测试**: 2 个端到端 Scala 项目测试
  - 完整 Scala 项目索引
  - Java/Kotlin/Scala 混合项目
- **API 文档**: 新增 Scala 语言支持说明

### Testing
- 316 个测试全部通过

## [1.3.4] - 2026-07-13

### Added
- **MCP 工具 Scala 支持**: 验证所有 MCP 工具对 Scala 代码的支持
  - find_symbol 支持 Scala class/trait/object
  - find_references 支持 Scala 引用
  - 增量索引支持 Scala 文件
- **新增测试**: 5 个 Scala MCP 集成测试

### Testing
- 314 个测试全部通过

## [1.3.3] - 2026-07-13

### Added
- **Indexer Scala 集成**: Indexer 现在支持 Scala 文件索引
  - 自动扫描 .scala/.sc 文件
  - 使用 ScalaParserAdapter 解析
  - 支持增量索引和 diff 策略
- **新增测试**: 3 个 Indexer Scala 测试

### Testing
- 309 个测试全部通过

## [1.3.2] - 2026-07-13

### Added
- **Scala 解析器**: 新增 ScalaParserAdapter
  - 支持 class, case class, object, trait
  - 支持函数和值声明
  - 支持继承和 trait 实现
  - 支持注解提取
- **新增测试**: 12 个 Scala 解析测试

### Testing
- 306 个测试全部通过

## [1.3.1] - 2026-07-13

### Added
- **Scala 支持准备**: Symbol 新增 Scala 特有字段
  - isTrait: trait 标记
  - isCaseClass: case class 标记
- **数据库迁移**: 自动添加 Scala 字段

### Testing
- 294 个测试全部通过

## [1.3.0] - 2026-07-13

### Added
- **注解支持**: 完整的 Java/Kotlin 注解支持
  - Annotation 数据模型
  - JavaParserAdapter 提取类/方法注解
  - KotlinParserAdapter 提取注解
  - Indexer 自动索引注解
  - MCP 工具支持注解查询
- **MCP 工具**: 新增 2 个注解查询工具
  - `find_annotations`: 查找符号的所有注解
  - `find_by_annotation`: 查找带特定注解的符号
- **工具总数**: 13 → 15 个 MCP 工具
- **测试**: 22 个注解相关测试

### Testing
- 294 个测试全部通过

## [1.2.5] - 2026-07-13

### Added
- **注解集成测试**: 4 个端到端注解测试
  - Java 注解索引
  - 注解查询
  - 按注解查找符号
  - 混合注解项目
- **API 文档**: 新增 find_annotations, find_by_annotation 文档

### Testing
- 294 个测试全部通过

## [1.2.4] - 2026-07-13

### Added
- **MCP 工具**: 新增 2 个注解查询工具
  - `find_annotations`: 查找符号的所有注解
  - `find_by_annotation`: 查找带特定注解的符号
- **工具总数**: 13 → 15 个 MCP 工具
- **新增测试**: 4 个 MCP 注解工具测试

### Testing
- 290 个测试全部通过

## [1.2.3] - 2026-07-13

### Added
- **Indexer 注解集成**: Indexer 现在支持注解索引
  - 索引时自动删除旧注解
  - 支持 Java 和 Kotlin 文件
- **新增测试**: 1 个 Indexer 注解测试

### Testing
- 286 个测试全部通过

## [1.2.2] - 2026-07-13

### Added
- **注解提取**: JavaParserAdapter 和 KotlinParserAdapter 支持提取注解
  - 支持类注解
  - 支持方法注解
  - 支持 Marker 注解 (@Override)
  - 支持 SingleMember 注解 (@RequestMapping)
  - 支持 Normal 注解 (@Table)
- **ParseResult 扩展**: 新增 annotations 字段
- **新增测试**: 4 个注解提取测试

### Testing
- 285 个测试全部通过

## [1.2.1] - 2026-07-13

### Added
- **注解支持准备**: 新增 Annotation 数据模型
  - Annotation record: id, symbolId, name, attributes
  - annotations 表: 存储符号注解信息
  - StorageService 注解 CRUD 方法
- **数据库迁移**: 自动创建 annotations 表
- **新增测试**: 9 个注解 CRUD 测试

### Testing
- 281 个测试全部通过

## [1.2.0] - 2026-07-13

### Added
- **Kotlin 支持**: 完整的 Kotlin 语言支持
  - KotlinParserAdapter 解析 Kotlin 文件
  - 支持 class, object, data class, sealed class
  - 支持函数、属性、继承、接口实现
  - Indexer 自动扫描 .kt/.kts 文件
  - MCP 工具完全支持 Kotlin 代码
- **测试**: 26 个 Kotlin 相关测试
- **API 文档**: 新增支持语言说明

### Testing
- 272 个测试全部通过

## [1.1.5] - 2026-07-13

### Added
- **Kotlin 集成测试**: 3 个端到端 Kotlin 项目测试
  - 完整 Kotlin 项目索引
  - Java/Kotlin 混合项目
  - 增量索引 Kotlin 文件
- **API 文档**: 新增支持语言说明

### Testing
- 272 个测试全部通过

## [1.1.4] - 2026-07-13

### Added
- **MCP 工具 Kotlin 支持**: 验证所有 MCP 工具对 Kotlin 代码的支持
  - find_symbol 支持 Kotlin 类/函数
  - find_references 支持 Kotlin 引用
  - find_implementations 支持 Kotlin 接口实现
  - 增量索引支持 Kotlin 文件
- **新增测试**: 9 个 Kotlin MCP 集成测试

### Testing
- 269 个测试全部通过

## [1.1.3] - 2026-07-13

### Added
- **Indexer Kotlin 集成**: Indexer 现在支持 Kotlin 文件索引
  - 自动扫描 .kt/.kts 文件
  - 使用 KotlinParserAdapter 解析
  - 支持增量索引和 diff 策略
- **新增测试**: 2 个 Indexer Kotlin 测试

### Testing
- 260 个测试全部通过

## [1.1.2] - 2026-07-13

### Added
- **Kotlin 解析器**: 新增 KotlinParserAdapter
  - 支持 class, object, data class, sealed class
  - 支持函数和属性提取
  - 支持继承和接口实现
  - 支持 import 引用
- **新增测试**: 12 个 Kotlin 解析测试

### Testing
- 258 个测试全部通过

## [1.1.1] - 2026-07-13

### Added
- **Kotlin 支持准备**: Symbol 新增 Kotlin 特有字段
  - isDataClass: data class 标记
  - isObject: object 单例标记
  - isSealed: sealed class 标记
  - isCompanion: companion object 标记
- **数据库迁移**: 自动添加 Kotlin 字段，兼容旧数据库

### Testing
- 246 个测试全部通过

## [1.1.0] - 2026-07-13

### Added
- **继承关系支持**: 完整的 Java 类继承和接口实现支持
  - Symbol 新增 superClass, interfaces 字段
  - JavaParserAdapter 自动提取 extends/implements
  - StorageService 提供继承关系查询
- **MCP 工具扩展**: 新增 3 个 Java 特有工具
  - `find_implementations`: 查找接口的所有实现类
  - `find_overrides`: 查找方法的所有重写
  - `find_usages`: 查找字段的所有使用位置
- **工具总数**: 10 → 13 个 MCP 工具
- **数据库迁移**: 自动添加新字段，兼容旧数据库
- **集成测试**: 4 个端到端继承关系测试
- **API 文档**: 新增工具文档

### Testing
- 246 个测试全部通过

## [1.0.5] - 2026-07-13

### Added
- **集成测试**: 4 个端到端继承关系测试
- **API 文档**: 新增 find_implementations, find_overrides, find_usages 文档

### Fixed
- insertSymbols 方法现在正确存储继承信息

### Testing
- 246 个测试全部通过

## [1.0.4] - 2026-07-13

### Added
- **MCP 工具扩展**: 新增 3 个 Java 特有工具
  - `find_implementations`: 查找接口的所有实现类
  - `find_overrides`: 查找方法的所有重写
  - `find_usages`: 查找字段的所有使用位置
- **工具总数**: 10 → 13 个 MCP 工具
- **新增测试**: 6 个 MCP 工具测试

## [1.0.3] - 2026-07-13

### Added
- **继承关系查询**: StorageService 新增 3 个查询方法
  - `findImplementations`: 查找接口的所有实现类
  - `findOverrides`: 查找方法的所有重写
  - `findFieldUsages`: 查找字段的所有使用位置
- **新增测试**: 8 个继承查询测试

## [1.0.2] - 2026-07-13

### Added
- **继承信息提取**: JavaParserAdapter 自动提取 extends/implements 信息
  - 支持类继承 (extends)
  - 支持接口实现 (implements)
  - 支持 Record 实现接口
- **新增测试**: 5 个继承提取测试

## [1.0.1] - 2026-07-13

### Added
- **继承关系支持**: Symbol 新增 superClass 和 interfaces 字段
  - superClass: 父类限定名
  - interfaces: 实现的接口列表 (JSON 数组)
- **数据库迁移**: 自动添加新字段，兼容旧数据库

### Changed
- StorageService 优化 SQL 查询，使用公共列常量

## [1.0.0] - 2026-07-13

### Added
- **Gradle 解析器测试**: 13 个测试覆盖 Groovy/Kotlin DSL、版本变量、scope 映射
- **配置文件解析器测试**: 19 个测试覆盖 YAML/Properties/ENV 格式
- **数据库管理器测试**: 10 个测试覆盖事务、初始化、连接管理
- **StorageService 边界测试**: 29 个测试覆盖空值、重复、批量、特殊字符
- **Chunker 边界测试**: 21 个测试覆盖空文件、嵌套类、Record、Lambda
- **Indexer 单元测试**: 21 个测试覆盖增量索引、文件变更、错误处理
- **MCP 工具集成测试**: 27 个测试覆盖所有工具边界情况
- **性能基准测试**: 11 个测试覆盖索引速度、搜索延迟、内存占用

### Changed
- **文档完善**: 新增配置详解、故障排查、贡献者指南
- **API 参考更新**: 补充 search_all_projects、health 工具文档
- **架构设计更新**: 反映最新工具数量和模块结构

### Testing
- 223 个单元测试全部通过 (+210%)
- 覆盖所有核心模块边界情况

## [0.7.2] - 2026-07-13

### Added
- **索引导出**: 新增 `--export <file>` 命令，将索引数据导出为 JSON 文件
  - 导出所有符号、引用、调用、代码块、配置、依赖
  - 包含版本号、导出时间、项目路径
  - 支持 pretty-print 格式化输出

### Testing
- 72 个单元测试全部通过

## [0.7.1] - 2026-07-13

### Added
- **多项目搜索**: 新增 `search_all_projects` 工具（仅多项目模式可用）
  - 跨所有已索引项目搜索
  - 返回每个项目的结果，包含 project 标识
  - 支持 limit 参数控制每个项目的返回数量

## [0.7.0] - 2026-07-13

### Added
- **搜索结果高亮**: search_code 返回匹配关键词的位置信息
  - 符号名高亮 (highlights 字段)
  - 代码块内容高亮 (highlights 字段)
  - 支持大小写不敏感匹配

## [0.6.3] - 2026-07-13

### Changed
- **索引统计增强**: --status 和 health 工具显示更详细信息
  - Top 5 文件（按符号数）
  - 代码总行数
  - 平均每文件符号数
  - 最近索引时间

## [0.6.2] - 2026-07-13

### Changed
- **搜索排序优化**: FTS5 符号搜索优先精确匹配 > 类型优先级 > rank
- **搜索排序优化**: FTS5 代码块搜索按类型排序（CLASS > METHOD > FILE_HEADER > ANNOTATION）
- **索引统计增强**: --status 和 health 工具显示详细分类统计
  - 符号按类型统计（CLASS/METHOD/FIELD）
  - 代码块按类型统计（CLASS/METHOD/FILE_HEADER/ANNOTATION）
  - 文件按类型统计（java/yaml/properties/xml/gradle/env）
  - 依赖按类型统计（POM/GRADLE）

## [0.6.1] - 2026-07-13

### Added
- **health 工具**: MCP 服务器健康检查，返回状态、版本、运行时间、项目统计
- MCP 工具总数从 8 增加到 9

## [0.6.0] - 2026-07-13

### Fixed
- **DatabaseManager 事务安全**: 非 SQL 异常时正确回滚事务，DDL 失败时恢复 autoCommit
- **DatabaseManager 连接状态**: 检查连接是否已关闭，损坏时自动重建
- **DatabaseManager 完整性检查**: 初始化时执行 PRAGMA integrity_check
- **ConfigLoader 类型安全**: YAML 值类型错误时优雅降级（不再抛出 ClassCastException）
- **ConfigLoader 路径验证**: 非法路径字符时给出警告而非崩溃
- **McpServer OOM 保护**: Content-Length 超过 10MB 时拒绝并跳过
- **CliMain 错误处理**: 索引错误时返回非零退出码

### Changed
- 版本号更新为 0.6.0
- DatabaseManager.close() 现在将 connection 设为 null

## [0.5.0] - 2026-07-13

### Added
- **ChunkerTest** (6 tests): 小类整体切分、大类头部提取、方法切分、文件头、Record 类型、包名提取
- **JavaParserAdapterTest** (7 tests): 类/方法/字段符号提取、引用提取、调用关系、空文件、语法错误
- **McpE2ETest** (3 tests): 改为 JUnit 格式，数据库统计、符号搜索、空库搜索
- **CLI 增强**: --version, --status, --search 命令
- **FTS5 布尔搜索**: `Config AND Loader` 正常工作
- **Indexer 性能优化**: 逐条查询替代全量加载 10000 符号

### Testing
- 单元测试从 38 增加到 54 个，全部通过
- ChunkerTest: 6 个测试覆盖所有切分场景
- JavaParserAdapterTest: 7 个测试覆盖核心解析逻辑
- McpE2ETest: 改为 JUnit 格式，可被 `mvn test` 执行

## [0.4.0] - 2026-07-12

### Added
- **FTS5 全文搜索**: 使用 SQLite FTS5 虚拟表实现高性能全文搜索
- FTS5 触发器自动同步：INSERT/UPDATE/DELETE 时自动维护 FTS 索引
- 布尔搜索支持：`Config AND Loader`、`Config OR Service`、`NOT test`
- 前缀搜索：`Mcp*` 匹配所有 Mcp 开头的符号
- 短语搜索：`"import java"` 精确匹配短语
- StructuredSearch 优先使用 FTS5，降级到 LIKE 查询

### Fixed
- **FTS5 布尔搜索**: 修复 `AND`/`OR`/`NOT` 被当作普通词处理的问题
- **PomParser `${project.version}`**: 支持解析项目自身版本（不仅限 parent version）

### Performance
- 搜索性能提升 10-100x（FTS5 vs LIKE）
- 平均搜索耗时从 ~50ms 降到 ~6ms

### Documentation
- 更新 API 文档：移除 semantic_search，工具数从 9 改为 8
- 更新设计文档：移除 embedding 表引用，工具计数 9→8
- 更新入门文档：修正配置示例，添加多项目模式
- 新增开发推进计划（innerdoc/roadmap/）
- 新增设计文档（innerdoc/design/v0.4.0-fts5-search.md）

### Testing
- 新增 PomParserTest (5 tests)
- 新增 StructuredSearchTest (5 tests)
- 扩展 StorageServiceTest (+12 tests)
- 总测试数从 16 增加到 38

## [0.3.1] - 2026-07-12

### Fixed
- **安全漏洞**: SnakeYAML 使用 SafeConstructor 防止反序列化攻击
- **PomParser.findLineNumber**: 现在正确读取文件定位行号
- **性能优化**: SHA-1 缓存避免重复计算

## [0.3.0] - 2026-07-12

### Fixed
- **find_references**: 引用 symbol_id=0 被跳过导致返回空结果
- **find_dependencies**: SQL 查询未处理 NULL 值导致通配符查询失败
- **get_file_info**: Windows 路径分隔符不匹配
- Release workflow needs 条件修复

### Changed
- 移除语义搜索功能（embedding/vector 相关代码）
- Python E2E 测试改用环境变量
- 单元测试精简为 16 个

### Added
- CI workflow (ci.yml)
- Release workflow 添加测试步骤
- CHANGELOG 文件

### Documentation
- 重写设计文档
- 完善 API 参考
- 修复 MkDocs 配置
