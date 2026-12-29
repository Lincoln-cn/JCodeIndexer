# JCodeIndex 能力路线图（2026-12-26 使用方能力交接）

> 状态：**计划与建议，不构成交付承诺**。优先级仅表示相对顺序；版本号是提议节奏，最终以维护者确认为准。截至 2026-12-30，JCodeIndex 核心 **3.9.0** 已交付 C1（传递影响与调用链，3.7.0）、C2（最小测试选择，3.8.0；3.8.1 为 C2 的补丁修复，#38–#42；3.8.2 为稳定性修复，#43–#46）与 C3（配置到行为链路，3.9.0，#19）；其余 C4–C12 仍为计划中或探索中。
>
> 来源：[使用方能力交接（2026-12-26）](https://github.com/Lincoln-cn/JCodeIndexer/issues/32)，基于对 `model-router` 的实测。各能力的正式讨论与验收以对应 issue 为准。

## 1. 交接背景与定位方向

使用方基于 `model-router` 的实测，提出 12 项深入能力建议（C1–C12）、3 项实测改进建议（R1–R3），以及一个待讨论的问题：是否要支持整图调用图分析。

方向结论：JCodeIndex 定位为 **JVM 结构化代码索引与影响分析引擎**（Java / Kotlin / Scala），并对 Java/Spring 提供语义级结构知识：HTTP 路由到 handler、Bean 装配、配置绑定；所有结论以 `file:line` 证据、显式置信度与静态分析边界呈现。不是通用语义搜索 / 知识图谱问答 / 运行期证明，也不以“完整调用图”为承诺能力。

## 2. 当前基线（3.9.0）

- 6 个 core facade：`jcode_index`（索引状态与刷新）、`jcode_impact`（影响分析）、`jcode_routes`（HTTP 路由到 handler）、`jcode_beans`（Bean 装配与依赖）、`jcode_config`（配置绑定与追踪）、`jcode_audit`（死代码与接线审计）。详见 [MCP 工具契约](../reference/mcp-tools.md)。
- 默认 `brief` 信封：`answer`、`evidence`（`file:line`）、`next`（`cursor` 或 `null`）、`index`（`state`/`commit`）、`truncated`、`counts`/`report` 等；`summary_only` 只返回摘要与 `verify`。
- `jcode_config` 三类匹配：`exact` / `parent_prefix` / `child_binding`；`value_reads=0` 仅指可静态解析的 `@Value` 读取点。3.9.0 起新增 `mode:"chain"`（配置到行为链路，见下）。
- `jcode_audit` 带 `reason_code`、`reason_label`、`review_priority`、`review_bucket`、`confidence_reason` 与 `min_confidence`/`reason` 过滤。
- 静态分析边界：本地 SQLite；索引基于快照 commit；零结果区分“静态确定没有 / 覆盖不足 / 索引过期”；死代码与读写不对称是待核实候选，不替代测试。
- 3.7.0（C1）：`jcode_impact mode="paths"` 提供有界多跳调用链，带边类型/置信度/证据、入口归类、环与截断报告；不启用符号求解器，参数/局部变量接收者不做类型解析。契约见 [MCP 工具契约](../reference/mcp-tools.md)。
- 3.8.0（C2）：`jcode_impact mode="tests"` 原地升级为最小测试选择：沿与 `paths` 相同的有界调用图倒向给出强关联 Java JUnit 4/5 测试方法（`tests[]` 带 `selector`、`bucket`、`confidence`、`depth`、`covers[]` 及逐跳 `edges[]`），`name_only` 路径与 `name_pattern` 只进 `weak_candidates[]`，建议命令只建议不执行；输入支持 `name`、`files[]` 或 `base`/`head` 的 git diff 行级定位。**破坏性变更**：旧 `tests` 参数（`class_name`/`symbol_name`/`interface_name`/`method_name`/`symbol_id`/`direction`）明确报错，`related_tests` 字段移除（`find_related_tests` 仍在 full 档底层保留）。
- 3.8.1（C2 补丁，2026-12-26）：修复 #38–#42——`tests`/`paths` 的 `next` 改为 `{"cursor"}` 对象；`summary_only` 文案不再指向未返回的 `report`/`suggested_commands`；`counts`/`report` 增加 `changes_analyzed` 并区分命中数与实际分析数；生命周期方法改动映射到归属类（含 `@Nested` 与子类）的 `@Test` 强关联（`edges[].kind:"lifecycle"`）；`@Nested` 测试使用 JVM 二进制名 `Outer$Inner` 且嵌套类可解析外层字段（索引格式 5，旧索引需完整重建一次）。
- 3.8.2（稳定性修复，2026-12-28）：修复 #43–#46——`/v1/overview`、`/v1/status` 只读查询有界等待（默认 3 s，超时 503 `control_timeout`），索引写入中 `/v1/overview` 对写入中项目返回内存降级快照（`degraded:true`、`state:"stale"`、`detection:"indexing"`）；索引记录 `snapshot_kind`（`full`/`refresh_incremental`/`watcher_incremental`），`negative_claim_safe` 收紧为 fresh + 未刷新 + AST 完整 + 来源可核对（git `last_indexed_commit == head_commit`，非 git 有 `snapshot_kind`）；core 档自动刷新在预算内等待任何 `incremental` 任务（不再受 8 个变更文件限制），`index`/`index_notice` 暴露 `waited_ms`、`stale_reason`、`refresh_blocked_reason`、`next_retry_after_ms`；工具参数错误返回 JSON-RPC `-32602 Invalid params`（`PROJECT_REQUIRED` 附 `error.data.available_projects`）。详见 [CHANGELOG 3.8.2](../../CHANGELOG.md)。
- 3.9.0（C3，2026-12-30）：`jcode_config mode="chain"`（及 full 档 `trace_config_chain`）沿“配置项 → 绑定字段 → 静态读取点 → 有界调用图 → 注解行为入口（HTTP/调度/事件/MQ）”输出强关联链路与逐步证据，区分配置项存在、绑定存在、字段被静态读取、运行时生效四层；`callees` 方向的 `entry_point.kind:"config_reader"` 只是配置读取方法本身（非注解入口）；`@ConditionalOnProperty` 字面量关系以 `inferred` 单列 `conditional_usages[]`，不判定运行时是否生效；无链路/无入口/歧义/绑定未解析分别进 `gaps[]`。索引格式与 schema 不变。详见 [CHANGELOG 3.9.0](../../CHANGELOG.md)。

## 3. 能力建议总表（C1–C12）

| 编号 | 能力 | 优先级 | 状态 | 建议目标版本 | Issue |
| --- | --- | --- | --- | --- | --- |
| C1 | 传递影响与调用链（Transitive Impact & Call Chains） | P0 | Implemented（3.7.0） | 3.7.0 已交付 | [#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17) |
| C2 | 最小测试选择（Impacted Test Selection） | P0 | Implemented（3.8.0） | 3.8.0 已交付 | [#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18) |
| C3 | 配置到行为链路（Config-to-Behavior Trace） | P0 | Implemented（3.9.0） | 3.9.0 已交付 | [#19](https://github.com/Lincoln-cn/JCodeIndexer/issues/19) |
| C4 | 变更风险摘要（Change Risk Summary） | P0 | Planned | 3.10.0（聚合 C1–C3） | [#20](https://github.com/Lincoln-cn/JCodeIndexer/issues/20) |
| C5 | 跨层契约图（Cross-Layer Contract Map） | P1 | Planned | P1 排期 | [#21](https://github.com/Lincoln-cn/JCodeIndexer/issues/21) |
| C6 | 一致性守卫（Consistency Guards） | P1 | Planned | P1 排期 | [#22](https://github.com/Lincoln-cn/JCodeIndexer/issues/22) |
| C7 | 语义 / 混合检索（Hybrid Semantic Search） | P1 | Planned | P1 排期 | [#23](https://github.com/Lincoln-cn/JCodeIndexer/issues/23) |
| C8 | 跨语言与跨文件类型覆盖（Cross-Language Coverage） | P1 | Planned | P1 排期 | [#24](https://github.com/Lincoln-cn/JCodeIndexer/issues/24) |
| C9 | 运行时数据融合（Runtime Data Fusion） | P2 | Exploratory | 探索 | [#25](https://github.com/Lincoln-cn/JCodeIndexer/issues/25) |
| C10 | 文档漂移检查（Documentation Drift Check） | P2 | Planned | P2 排期 | [#26](https://github.com/Lincoln-cn/JCodeIndexer/issues/26) |
| C11 | Issue / PR 工作流集成（Issue & PR Workflow Integration） | P2 | Planned | P2 排期 | [#27](https://github.com/Lincoln-cn/JCodeIndexer/issues/27) |
| C12 | 图查询与路径解释（Graph Queries & Path Explanation） | P2 | Exploratory | 探索 | [#28](https://github.com/Lincoln-cn/JCodeIndexer/issues/28) |

优先级口径：**P0** = 高价值、建议优先排出下一步；**P1** = 建议；**P2** = 探索或后续。状态：**Implemented** = 已实现；**Planned** = 计划中；**Exploratory** = 探索中（先做可验证的小实验）。

## 4. 分步版本节奏

**第 0 步（2026-12-26 已完成，不占版本号）**：文档与仓库介绍更新——重写双语 README（按“为什么 → 当前能力 → 边界 → Roadmap”组织）、抽取 `doc/reference/` 长尾参考、新增本文档、更新 GitHub About/Topics、同步插件仓库 README 与 issues。当时无代码变更、不 bump 版本、不打 tag、不写“已发布”。

之后**一版一个能力**，先 P0 后 P1/P2：

| 版本（建议） | 主题 | 核心交付 |
| --- | --- | --- |
| 3.7.0（已交付） | C1 传递影响与调用链 | `jcode_impact mode="paths"`：有界多跳传递影响与调用链，带证据、置信度、入口归类与截断报告 |
| 3.8.0（已交付） | C2 最小测试选择 | `jcode_impact mode="tests"`：沿与 `paths` 相同的有界调用图倒向给出 Java JUnit 测试方法级强关联集，带覆盖路径/置信度/证据；`name_only` 与 `name_pattern` 只进弱候选，建议命令只建议不执行 |
| 3.8.1（已交付） | C2 补丁修复 | 修复 #38–#42：`tests`/`paths` 的 `next` 统一为 `{"cursor"}` 对象、`summary_only` 文案、`changes_analyzed`、生命周期方法强覆盖、`@Nested` 二进制名与外层字段解析（索引格式 5） |
| 3.8.2（已交付） | 稳定性修复 | 修复 #43–#46：控制面只读超时与 overview 降级快照、索引快照来源 `snapshot_kind`/`commit_verified` 与 `negative_claim_safe` 收紧、增量刷新等待与 stale 重试提示、参数错误 -32602 |
| 3.9.0（已交付） | C3 配置到行为链路 | `jcode_config mode="chain"`（full 档 `trace_config_chain`）：配置项 → 绑定字段 → 静态读取点（getter/字段直读/Environment）→ 有界调用图 → 注解行为入口；附 `gaps[]` 与 `@ConditionalOnProperty` 条件关系（inferred），四层语义严格区分 |
| 3.10.0 | C4 变更风险摘要 | 聚合 C1–C3，输出结构化变更风险摘要与建议关注测试 |
| 3.11.0+ | P1：C5 / C6 / C7 / C8 | 跨层契约图、一致性守卫、语义/混合检索、跨语言/跨文件类型覆盖；C10、C11 可并行 |
| 更远 | C9 / C12 探索项 | 运行时数据融合、受限图查询与路径解释，先做小实验 |

依赖关系：C2 依赖 C1 的路径信息；C4 聚合 C1–C3；C5 可复用 C1/C12 的路由与引用；C8 为 C5 提供前端/多语言解析基础；C9 与 C12 为独立探索项。

**每个版本的完成定义（DoD）**：

1. 至少一个 core facade 或 `jcode_*` 查询可用，并在 `doc/reference/` 写明参数、返回字段、语义与边界；
2. fixture 覆盖正例与反例，回归测试通过（新能力还应有独立测试）；
3. 证据以 `file:line` 给出；不确定性以 `resolved` / `inferred` / `unresolved` 显式表达；零结果区分三态（确定没有 / 覆盖不足 / 索引过期先刷新）；
4. 截断显式：`truncated`、未展示数量、继续方式，不静默省略；
5. 现有输出字段向后兼容，有测试保证；有意的破坏性变更须在对应 issue 与 `CHANGELOG.md` 中明说并获维护者批准（C2 的 `tests` 原地升级即属此类）；
6. `CHANGELOG.md`、双语 README 的“当前能力”一节、参考文档与插件 skill 同步更新；
7. 维护者验收后再进入下一步；未验收不推进版本号、不打 tag。

## 5. 各项能力要点（摘要；完整验收问题见各自 issue）

### C1 传递影响与调用链（P0，3.7.0，已实现）

- 问题：`jcode_impact` 仅覆盖直接引用/实现/测试，缺少“改动会影响哪些入口、服务、调用者/被调用者”的有界多跳视图。
- 最小形态：在 `jcode_impact` 增加有界传递影响/调用链（上游调用方与下游被调用方，或二者皆可），支持深度/节点/路径数/超时预算；每条路径带证据 `file:line` 与边类型，区分 resolved/inferred/unresolved，截断显式。
- 验收要点：fixture 多跳调用链顺序与证据正确；预算/超时触发时报告截断；接口多实现与重载显式列出不静默丢弃；现有 mode 与输出不变。

> 交付记录（3.7.0，2026-12-26）：`jcode_impact mode="paths"`（`direction` / `depth` / `limit` / `summary_only` / `cursor`）与 `StorageService.findApiRoutesBySymbolId`、`ImpactPathsAnalyzer` 已实现，7 个新测试与全量 764 个测试通过。实现不引入超时参数，预算为节点上限 200 与深度上限 5；详见 [MCP 工具契约](../reference/mcp-tools.md) 与 [CHANGELOG 3.7.0](../../CHANGELOG.md)。

### C2 最小测试选择（P0，3.8.0，已实现）

- 问题：旧 `jcode_impact(mode="tests")` 只做直接关联测试（`find_related_tests` 名称模式），缺少“最小充分集”与为什么选它的可解释路径。
- 交付形态：`jcode_impact mode="tests"` 原地升级（破坏性变更）。输入 `name`（方法/类）与/或 `files[]`，或由 `base`/`head` 指定的 git diff（默认 `HEAD` 对工作区含未跟踪新文件，行级 `-U0` 定位；`max_changes` 默认 20 上限 50，超限截断并置 `changes_truncated`）；沿与 `paths` 相同的有界调用图（深度默认 3 上限 5、节点预算 200）倒向找 Java 方法上的 JUnit 4/5 测试注解。`tests[]` 每项带 `test`、`test_class`、`method`、`file`、`line`、`selector`、`bucket`（`direct` ≤1 跳 / `transitive`）、`confidence`、`depth`、`covers[]`（`changed_symbol`、`bucket`、`confidence`、`depth`、`reason` 可读调用路径、`edges[]` 逐跳证据）。仅路径最低边置信度 `exact`/`inferred` 的测试进入 `tests[]`；`name_only` 路径与测试类名 `name_pattern` 映射只进 `weak_candidates[]`（不计入强关联）。`changes[]` 标 `covered`/`weak_only`/`no_test_found`；`suggested_commands[]` 仅建议 Maven/Gradle 命令（`executed:false`），强关联超过 50 个测试时不生成单条命令，从不执行测试。零强关联明确写“未发现与这些改动关联的测试，不能据此跳过测试”。`summary_only` 不返回 `tests[]` 等明细（`counts.returned=0`）。
- 验收要点：区分同一测试类中的不同测试方法（`selector` 到方法级）；无关测试不列入；每个入选测试附覆盖路径与 `file:line` 证据；缺失调用边/字段与类级改动进不了调用图时明确说明只做弱候选或 `no_test_found`，不推断 MockMvc 路由字符串、配置键、Bean 名称等语义关联。

> 交付记录（3.8.0，2026-12-26）：`analysis/ImpactTestsAnalyzer`、`mcp/ImpactTestsFacadeTest`（5 个用例）与 `util/GitInfo.diffHunksAgainst`/`resolveCommit` 已实现；全量 770 个测试通过。**破坏性变更（已获维护者批准）**：旧 `tests` 参数 `class_name`/`symbol_name`/`interface_name`/`method_name`/`symbol_id`/`direction` 明确报错，旧 `related_tests` 字段移除；`find_related_tests` 仍在 full 档底层保留。其余 `jcode_impact` 模式与 full 档工具、配置、索引 schema 不变。详见 [MCP 工具契约](../reference/mcp-tools.md) 与 [CHANGELOG 3.8.0](../../CHANGELOG.md)。
> 补丁记录（3.8.1，2026-12-26）：修复 #38–#42（`next` 形状、`summary_only` 文案、`changes_analyzed` 截断计数、生命周期方法覆盖、`@Nested` 二进制名与外层字段解析）；`ImpactTestsFacadeTest` 增至 7 个用例，全量 772 个测试通过；索引格式由 4 升为 5（嵌套类型改用 JVM 二进制名，旧索引需完整重建一次）。详见 [CHANGELOG 3.8.1](../../CHANGELOG.md)。
> 稳定性修复记录（3.8.2，2026-12-28）：修复 #43–#46（控制面只读有界超时与 overview 写入期降级快照、快照来源与 `negative_claim_safe` 收紧、增量等待不再限 8 个变更文件并给出 stale 原因与重试时机、参数错误改 -32602）；`AutoRefreshMcpTest` 18 个用例、`McpProjectRequiredTest` 5 个用例，全量 778 个测试通过。详见 [CHANGELOG 3.8.2](../../CHANGELOG.md)。

### C3 配置到行为链路（P0，3.9.0，已实现）

- 问题：`jcode_config` 已能给配置项与绑定字段，但“配置改了到底影响哪个 Bean、哪个入口”仍需手工拼装。
- 最小形态：以配置项为起点，把配置项 → 绑定字段 → 静态读取点 → 承载 Bean → 入口路由（HTTP/MQ/调度）按置信度分层串联，支持方向/深度限制；不把绑定当“已生效行为”，`value_reads=0` 只限定可静态解析 `@Value` 的范围。
- 验收要点：fixture 覆盖完整链路并给每跳证据；区分 exact/parent_prefix/child_binding；缺失/动态环节显式标注；先复核并修复 R1–R3（若当前版本仍未修）。

> 交付记录（3.9.0，2026-12-30）：`analysis/ConfigBehaviorAnalyzer`、`mcp/ConfigChainFacadeTest`（12 个用例）与 `McpServer` 的 `jcode_config mode="chain"` / full 档 `trace_config_chain` 已实现；`CoreFacadeProfileTest` 同步 full 档工具数断言（32 → 33）；全量 **793** 个测试通过。入口以 `config_key` 为起点（`direction`=`callers`（默认）/`callees`/`both`，`depth` 默认 3、上限 5），不改变既有 `trace`/`bindings`/`audit` 输出与索引 schema（索引格式 5 不变）。`callers` 方向只归到注解行为入口（`http_route`/`scheduled`/`event_listener`/`messaging_listener`，不含 `test`）；`callees` 方向的 `entry_point.kind:"config_reader"` 只是配置读取方法本身；`@ConditionalOnProperty` 字面量关系列在 `conditional_usages[]`（`confidence:"inferred"`，未给假设配置时 `evaluation:"unknown"`，不判定运行时是否生效）。字段直读按 AST 字段访问统计（无法区分读写）并排除配置类 setter/构造器赋值与 getter 方法；record 隐式访问器按名称与接收者类型推断为 `inferred`。详见 [MCP 工具契约](../reference/mcp-tools.md) 与 [CHANGELOG 3.9.0](../../CHANGELOG.md)。

### C4 变更风险摘要（P0，3.10.0，聚合 C1–C3）

- 问题：改动评审需要把引用、测试、配置、路由的影响汇总成“哪里风险高、先测什么”，目前仍需多次查询人工汇总。
- 最小形态：输入 `changes` 或修订范围，聚合 C1–C3 输出结构化风险摘要：受影响入口、配置触点、风险类别（路由 handler 改动、被多处引用的核心方法、配置绑定变更、权限相关、纯测试等）、建议重点测试与理由，逐条带证据与置信度并可下钻；只列有证据的条目，不编造评级。
- 验收要点：fixture 中各改动命中应列文件与理由；纯文档类改动不被误报为 API 变更；摘要可复现。

### C5 跨层契约图（P1）

- 问题：前端有哪些调用点在调用后端路由？有没有调用后端不存在的路由？权限码、DTO 字段、测试与路由是否对得上？
- 最小形态：静态提取前端调用点（先支持字面量常见模式），按 HTTP 方法 + 规范化路径与 `jcode_routes` 匹配，产出契约矩阵（endpoint → 后端 handler → 前端调用点 → 权限码/注解 → 请求/响应 DTO → 关联测试）；置信度分层 `resolved` / `inferred` / `unresolved`，字符串匹配单列 `string-match`。
- 验收要点：字面量调用精确匹配并给两侧 `file:line`；增删调用后能报“后端有前端无”或“前端有后端无”；动态拼接标 inferred 不误报缺失；未覆盖语言/框架显式说明。

### C6 一致性守卫（P1）

- 问题：权限码、路由注解、配置键、实体字段、迁移、枚举/常量等跨处约定容易漏改，目前靠人工或 AGENTS 规则检查。
- 最小形态：规则驱动守卫集合，每条规则可独立开关，返回 `pass` / `fail` / `unknown` + 证据 + 原因；提供可脚本化 CLI 与 JSON 输出供 CI；只报告不改代码；不支持场景标 `unsupported`。
- 验收要点：每条规则有正例与反例 fixture；无法解析返回 unknown；稳定 JSON 与非零退出码；只读。

### C7 语义 / 混合检索（P1）

- 问题：只有一句自然语言描述（如“API Key 轮换失败时哪里记录审计”）时，无法依赖准确方法名做结构化查询。
- 最小形态：在本地索引上增加符号/注释/代码块的自然语言检索，优先混合关键词/符号/轻量 embedding；模型与依赖可插拔、可离线；结果给 `file:line`、符号、片段、命中原因、置信度；明确区分结构命中与语义命中；与 grep/BM25 基线对比 recall@K / MRR。
- 验收要点：带人工标注查询集可复现；结果可定位真实代码；模糊查询给多个带理由候选；无结果不说“不存在”。

### C8 跨语言与跨文件类型覆盖（P1）

- 问题：只能看 Java（以及 Kotlin/Scala 的 regex 适配器），前端 TS/Vue、SQL 迁移、部分 YAML 尚未进入统一符号/引用图。
- 最小形态：逐语言/文件类型接入 parser adapter，维护能力矩阵；统一符号标识与跨适配器引用；前端调用/迁移脚本连到 Java 符号时给置信度与证据；未支持类型返回 `unsupported` / 覆盖提示；索引格式变更需版本号与迁移说明。
- 验收要点：新 adapter 的 fixture 覆盖定义/引用/跨文件/不支持降级；现有 Java/Kotlin/Scala 能力与统计不回归；规模扩大时增量索引仍可用。

### C9 运行时数据融合（P2，Exploratory）

- 问题：静态索引看不到运行期：“最近测试有没有覆盖到？”“哪些入口实测从未走到？”“哪些反射调用实际发生了？”
- 最小探索形态：以独立覆盖层导入 Surefire、JaCoCo（后续再评估日志/指标），绑定同一 commit 与时间戳；与静态符号合并视图；不覆盖静态证据；缺失时返回 unknown 而非 0 覆盖；日志导入前脱敏。
- 验收要点：fixture 报告映射到正确符号并带来源；commit 不一致显式警告；可选依赖不影响纯静态使用。

### C10 文档漂移检查（P2）

- 问题：文档/README 示例中的配置键、权限码、路由是否与代码一致？人工 grep 裸键名易误伤同名活前缀。
- 最小形态：脚本化检查：从文档代码块/标注片段提取配置键、路由路径、权限码，对照当前索引；YAML 用祖先链追真实前缀；区分“文档有、代码没有”与“无法判断”；占位/示例可忽略；“代码有文档没写”可单独开关；只报告不自动改文档。
- 验收要点：fixture 中错键/错前缀/不存在的路由能命中并给双侧证据；同名活配置不误报；占位示例不误报；只读可接 CI。

### C11 Issue / PR 工作流集成（P2）

- 问题：把 issue 描述丢给工具，能否给出最可能候选文件/符号与最近修改？打开 PR 时能否自动产出变更摘要与建议测试？
- 最小形态：`suggest` / `issue_candidates` 类查询结合 C7、关键词/符号、最近修改、路由/配置关键词输出候选与理由；PR 摘要复用 C1–C4 输出稳定 JSON/Markdown；不自动改代码、不自动发评论；无网络时核心可用；描述模糊时诚实说明需要更多信息。
- 验收要点：fixture issue 返回带理由的候选；模糊输入不硬编文件；PR 摘要可复现。

### C12 图查询与路径解释（P2，Exploratory）

- 问题：任意两个类/方法之间的调用路径、共同调用者、入口到服务可达性，缺少受限查询接口与解释。
- 最小探索形态：少量受限查询（`path(from, to, direction, maxDepth)`、`commonCallers(a, b)`、`reachableFrom(entry)`、`entrypointsTo(symbol)` 或等价安全 DSL）；每条路径输出节点、边类型、证据 `file:line`、置信度；不确定性显式挂在边上；超时/深度/条数上限；解释文本只做确定性描述，不新增图中没有的事实。
- 验收要点：有 A→B→C 与 A→D→C 的 fixture 能稳定返回最短路径并带证据；共同调用者与入口可达正确；有环/大图时报告截断。

## 6. 实测改进建议 R1–R3

| 编号 | 问题 | 优先级 | Issue |
| --- | --- | --- | --- |
| R1 | 不存在的子键经父键前缀承接后仍显示“找到 1 条结果” | P2 | [#29](https://github.com/Lincoln-cn/JCodeIndexer/issues/29) |
| R2 | 父键查询 brief 的 evidence 少于 total 且 truncated=false | P2 | [#30](https://github.com/Lincoln-cn/JCodeIndexer/issues/30) |
| R3 | 高置信过滤 0 条时仍给 next.cursor 且 has_more=true | P3 | [#31](https://github.com/Lincoln-cn/JCodeIndexer/issues/31) |

交接快照基于 3.6.x；3.6.1 已改进 `parent_prefix` 文案、`evidence` 省略标注（`evidence_truncated` / `evidence_total` / `evidence_omitted` / `evidence_note`）与 `summary_only` 主匹配集 cursor 语义。因此 R1–R3 **开工前需先在当前版本复核**；若已修复则关闭对应 issue 并补上回归断言。

## 7. 共用验收原则

所有 C 项与 R 项遵循交接文档 §4.2 的共用验收原则：

1. **证据可复现**：每个结论附 `file:line`、符号、输入。
2. **置信度显式**：`resolved` / `inferred` / `unresolved`。
3. **零结果三态**：静态确定没有 / 覆盖不足 / 索引过期（先刷新）。
4. **截断透明**：`truncated`、未展示数量、继续方式，不静默省略。
5. **向后兼容**：已有输出字段不破坏。
6. **测试**：正反例 fixture + 回归测试。
7. **本地与隐私**：默认不上传源码。
8. **性能**：只写实测数字，不写推测数字。

## 8. 关于“整图调用图”的意见

仓库 GitHub Topics 已移除 `call-graph`：JCodeIndex 当前不提供整图调用图分析。后续也**不建议把“通用完整调用图 / 图数据库”作为主线**：

- **完备性不可承诺**：JVM 调用图在静态分析下难以完备（接口多实现、反射、代理、AOP、SpEL、事件总线等动态分发），把“整图”作为卖点会违背“证据 + 置信度 + 零结果三态”的产品契约；使用方的实际需求是“改动会影响哪些入口/服务/测试”，有界多跳影响与受限路径查询即可回答。
- **性能与 token 风险**：整图导出或可视化在大仓库上有明显开销。

建议形态：**C1（有界传递影响与调用链）+ C12（受限模板路径查询）**；每条边带证据与未解析标注，深度/超时/节点预算受控。若需要整图导出或可视化，可作为独立探索 spike，不在主线上承诺完备。Issue 中不添加 `call-graph` Topic，不使用“完整调用图”文案。

## 9. 待确认事项

- 已决：3.7.0 只做 C1（未附带 C12）；R1–R3 已在 3.6/3.6.1 修复并关闭。3.8.0 只做 C2：`mode:"tests"` 原地升级、不保留 `related_tests` 旧字段；`name_only` 与 `name_pattern` 属弱候选不进 `tests[]`；只在 Java 方法上识别 JUnit 4/5；只做基于 C1 调用图的测试选择，不推断路由/配置/Bean 语义关联；`class_name` 等旧测试参数直接报错（新契约只用 `name`）。3.9.0 只做 C3：新增 `jcode_config mode:"chain"`（不改既有模式输出），入口以 `config_key` 为起点（`callers` 默认 / `callees` / `both`），`callers` 只归到注解行为入口（不含测试），`callees` 的 `config_reader` 不是注解入口；`@ConditionalOnProperty` 关系不判运行时生效；不修改索引 schema，不扩展到 C4 聚合。
- C7 的模型与依赖选型（本地 embedding 模型、BM25 库）；C5 先支持哪类前端项目；C8 先接哪种文件类型（TS？Vue？SQL？）。
- “整图导出/可视化”是否需要单独立一个探索 spike，还是本轮不做？

## 10. 参考

- 跟踪与讨论：[Issue #32](https://github.com/Lincoln-cn/JCodeIndexer/issues/32)
- MCP 工具契约：[doc/reference/mcp-tools.md](../reference/mcp-tools.md)
- CLI 参考：[doc/reference/cli.md](../reference/cli.md)
- 配置参考：[doc/reference/configuration.md](../reference/configuration.md)
- 变更历史：[CHANGELOG.md](../../CHANGELOG.md)
