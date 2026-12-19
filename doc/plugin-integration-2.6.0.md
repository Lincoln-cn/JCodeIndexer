# JCodeIndex 2.6.0 插件对接报告（给 DSH 插件侧 agent）

日期：2026-12-19　核心仓：`D:\IdeaProjects\JcodeIndex`　版本：`2.6.0`

本报告只描述与插件/MCP 客户端有关的变更。索引生命周期（2.2.0）、工作区检索（2.3.0）、扫描范围（2.4.0）、维护与存储指标（2.5.0）保持兼容；MCP 工具数仍为 33，未新增/删除工具，控制面 HTTP 协议不变。**索引层有变更**：索引格式从 3 升到 4，新增 `symbol_usages` AST 用法表；旧库打开时自动 `CREATE TABLE IF NOT EXISTS` 建空表（原有数据保留），但旧索引要到下一次**完整 `reindex`** 才会写入 AST 用法证据——增量索引不回填。升级后插件无需改配置即可工作：未重建前 `find_references`/`detect_dead_code` 走旧数据回退路径并带 `notice`。

## 1. 产物与验证

| 项目 | 值 |
|------|----|
| Maven 版本 | `2.6.0`（`pom.xml`） |
| 全量测试 | `mvn -o -q test` → 81 个测试类、612 个用例、0 失败 / 0 错误 / 0 跳过（见 surefire 报告汇总） |
| JAR | `target/java-code-indexer-2.6.0.jar`（25,599,145 字节，shaded；`java -jar target/java-code-indexer-2.6.0.jar --version` 输出 `java-code-indexer v2.6.0`，退出码 0） |
| SHA-256 | `da1c4ce27cf2444b209f2e726a3bcc2145fa518a92da1f7763099d6b102e7179` |
| 控制面协议版本 | 仍为 `1`（本次未改 HTTP 控制面） |
| 数据库 schema / MCP 工具数 | 索引格式升至 `4`，新增 `symbol_usages` 表（旧库自动建空表，旧索引回退兼容；建议完整 `reindex` 启用新证据）；工具数仍为 33（0 新增） |

相关测试：`OutputShaperTest`（8）、`UsageEvidenceTest`（3，端到端覆盖重载收窄、lambda 归属外层方法、字段/类名/方法引用用法、`detect_dead_code` 新证据模型）、`McpDeadCodeTest`（证据模型与 `uncertain` 折叠）、`McpFindReferencesTest`（4，含 `symbol_id`/重载/旧索引回退/分页）、`FrameworkRulesTest`（3，P2 框架注解词表）、`UsageResolverDispatchTest`（5，P2 接口分派/传递子类型/`super` 不展开/规模化基准）、`P2EvidenceTest`（1，P2 端到端：DI 接口字段调用→实现类方法获得 `exact` + `+subtype_dispatch`、`super.ping()` 只指向父类型、`@Value("#{vault.refresh()}")`→`annotation_string_mention`、`@KafkaListener`/`@Service` 被框架排除）及既有 2.5.0 测试全部通过。注意：验证均为单元/集成测试与 CLI 冒烟；未在真实 DSH 插件进程里做端到端联调，插件侧消费新分页/`compact` 截断或新引用字段时请以其自身测试为准。

## 2. 统一输出协议（所有列表型 MCP 工具）

25 个返回列表的工具（除 `search_code` 外均套用分页/detail/fields/字节预算）现在经过 `OutputShaper` 统一整形。插件消费 Tool 返回时请按下面的新契约处理；**未传新参数时 `detail` 默认为 `compact`，输出会与 2.5.0 有两点不同**：列表项 `context`/`content` 超过 160 字符会被截断并多一个 `context_truncated: true`，且可能多出 `hint_codes` 数组。需要旧版完整字段时请显式传 `detail: "full"`。

未套用整形的工具：`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`、`find_route`（单对象）；`search_code` 保留自己的切片，只追加 `pagination`/`hint_codes`。

### 2.1 请求参数（已注入对应工具的 `inputSchema.properties`）

| 参数 | 类型 | 默认 | 说明 |
|------|------|------|------|
| `offset` | integer ≥ 0 | `0` | 起始位置；非法/负数报 `参数无效: offset …`（`tools/call` 返回 JSON-RPC error） |
| `limit` | integer > 0 | 按工具（多数 20–50，`get_file_info` 200，`find_conditional_beans` 100） | 上限：多数 200，`detect_dead_code` 500；超过上限被钳制并返回 `limit_clamped: true`；≤0 或非整数报错 |
| `detail` | `"compact"` \| `"full"` | `"compact"` | compact：截断长 `context`/`content` 并追加 `hint_codes`；full：原样 |
| `fields` | string[]（解析层也接受逗号分隔字符串） | 无（全字段） | 字段白名单；身份字段始终保留：`id`、`name`、`qualified_name`、`file`、`line`、`from_file`、`from_line`、`method`、`config_key`、`field_name`、`http_method`、`path`。未知字段报 `invalid_fields: … 可用字段: […]` |
| `max_result_bytes` | integer `1024..524288` | `config.yaml` 根级 `max_result_bytes`（默认 32768；加载时钳制到同范围） | 投影后每个列表项的 UTF-8 序列化字节软预算；越界报 `参数无效: max_result_bytes …` |

不作用于 `search_code`：`detail`、`fields`、`max_result_bytes`（仍会校验但只影响顶层 `hint_codes` 的生成，不做投影/截断）。

### 2.2 响应结构

**单列表工具**（顶层即分页信息）：

```
total, offset, limit, returned, has_more, next_offset, stop_reason, [limit_clamped: true]
```

- `has_more: true` 时把 `next_offset` 作为下一次 `offset`；最后一页 `has_more: false`、`next_offset: null`、`stop_reason: null`。
- `stop_reason`：`"limit"`（按条数还有下一页）或 `"byte_budget"`（本轮被 `max_result_bytes` 截停）。没有下一页时为 `null`。
- `limit_clamped` 仅在为 true 时出现。
- `total` 为分页前该列表全量条数；`returned` 为当前页条数；`summary.returned` / `summary.truncated` 若存在会按当前页修正（`truncated = max(0, total_candidates - offset - returned)`）。
- `summary.*` 中 `trace_config_key` 的 `config_entries_returned` / `bindings_returned` 会按当前页重算。

**多列表工具**：`get_call_graph`（`callers`/`callees`）、`detect_dead_code`（`dead_code`，展开时另有 `uncertain`）、`trace_config_key`（`config_entries`/`bindings`）、`get_file_info`（`symbols`/`chunks`）、`get_type_hierarchy`（`parents`/`children`）。

- 顶层：`total`、`offset`、`limit`、`returned`（各列表当前页之和）、`has_more`（任一列表还有后续）、`next_offset`（= `offset` + 仍有后续的列表中**最小**的 `returned`，避免被字节预算截断的列表被跳过；无后续时 `null`）、`stop_reason`（任一列表 `byte_budget` 则 `byte_budget`，否则 `limit`；无后续时 `null`）、`[limit_clamped: true]`。
- 另有 `pagination: { <listName>: { offset, limit, total, returned, has_more, next_offset, stop_reason } }`，每个 active 列表一项；`pagination.<list>.total` 永远是该列表自身全量条数。
  - `get_call_graph` 顶层 `total` = callers + callees；
  - `detect_dead_code` 顶层/各 `total` = `dead_code[]` 候选数（**不含** `uncertain`）；
  - `trace_config_key` 等其他多列表工具顶层 `total` = 各 active 列表全量条数之和。
- 若各列表后续推进量不同，逐列表续取请用 `pagination.<list>.next_offset`；用顶层 `next_offset` 会导致推进快的列表被重复返回部分条目（客户端应按 offset 去重）。

**`search_code`**（保留引擎自己的分页语义）：

- 顶层仍为 `offset`/`limit`、`total_symbols`/`total_chunks`/`total_matches`、`returned_*`、`symbols`/`chunks`/`matches` 等旧字段，`offset`/`limit` 同时分页三类结果；另有顶层 `has_more`、`stop_reason`（`limit` 或 `null`）、`limit_clamped`（true 时出现）。
- 新增顶层 `pagination: { symbols: {...}, chunks: {...}, matches: {...} }`，每项含 `offset, limit, total, returned, has_more, next_offset, stop_reason`；`next_offset` = `offset + limit`。各列表 `has_more` 在 `returned < total && returned >= limit` 时为 true（沿用原语义，不是精确的剩余计数）。

### 2.3 `hint_codes`（仅 `detail: compact`）

由原始结果的 `notice`/`coverage` 文本生成，去重数组，可能缺失。取值：`index_empty`、`legacy_index`、`indexing`、`coverage_limited`、`name_based_match`、`see_notice`。插件可把它映射为图标/提示；`notice` 原文仍在。`detail: full` 时不会出现 `hint_codes`。

### 2.4 `detail: compact` 与 `fields` 的作用顺序

先按 `fields` 过滤每个列表项（身份字段始终保留），再对命名字段为 `context` 或 `content` 且长度 > 160 的字符串截断并添加 `context_truncated: true`；未知字段在整形前被拒绝。`total`/`returned`/`has_more` 不受投影/截断影响。字节预算按投影后每个条目的 UTF-8 JSON 字节数累加；**每个列表每页至少返回 1 条**（即使单条就超出预算），以保证 `next_offset` 前进；不会出现返回 0 条且 `has_more: true` 的停滞页。

### 2.5 插件侧建议

1. 统一写一个 `callShapedTool()`：循环读取 `has_more` / `next_offset`（多列表逐项取 `pagination`），直到 `has_more:false` 或达到插件自己的最大页数；用 `offset` 去重。
2. 需要完整条目（例如展示代码片段）时传 `detail:"full"`；请求明确字段时传 `fields:[…]`（MCP schema 声明为 string 数组）。
3. 列表工具的错误仍以 JSON-RPC error（`-32603 Tool execution failed: …`）返回，参数校验失败信息可读（`参数无效: …` / `invalid_fields: …`）。
4. 配置面板若支持写入 `config.yaml`，`max_result_bytes` 为可选整数（1024..524288，默认 32768）；写错类型会让配置校验抛 `ConfigException`。

## 3. `detect_dead_code` 契约变更（P0 + P1 + P2 证据模型）

2.5.0 的 `detect_dead_code` 把符号分为 `dead_code[]`（`confidence: high/medium`）并排除文本提及；2.6.0 改为“只有没有任何正向证据的符号才进入 `dead_code[]`”，并新增独立的 `uncertain[]`。P1 起证据来源从名称级调用边升级为 AST 用法 + 查询时解析（`UsageResolver`）：`exact` 是正向证据，`ambiguous` 只进 `uncertain`。P2 起 `UsageResolver` 把经接口/父类类型的调用按子类型分派展开到已索引的覆盖方法（`basis` 追加 `+subtype_dispatch`，声明方法与覆盖方法都获得 `exact` 证据）；框架注解词表数据化到 `analysis/FrameworkRules`；注解实参内字符串字面量的标识符命中作为 `annotation_string_mention` 进入 `uncertain`。工具仍不提供“确信未使用”的结论。

### 3.1 请求参数

| 参数 | 默认 | 说明 |
|------|------|------|
| `limit` / `offset` | 50（上限 500）/ 0 | 统一输出协议分页 |
| `include_fields` | `false` | 为 true 时才把字段纳入候选分析 |
| `include_uncertain` | `false` | 为 true 时响应包含 `uncertain[]`；否则只在 `summary` 给出计数 |
| `detail` / `fields` / `max_result_bytes` | compact / 无 / 32768 | 统一输出协议 |

### 3.2 判定规则

1. 先按排除规则过滤不可由静态引用判定的形态并计入 `excluded_by`：`non_java_source`、`test_source`、`interface_type`、`record_dto`、`enum_type`、`lombok_dto`、`framework_entrypoint`、`field_excluded_by_default`、`record_component`、`lombok_dto_field`、`injected_field`、`interface_constant`、`enum_field`、`configuration_property_field`、`persistence_field`、`main_method`、`override_method`、`override_supertype`、`record_accessor`、`record_method`、`interface_method`、`enum_method`、`lombok_class_method`、`configuration_binding_accessor`、`persistence_accessor` 等。
2. 剩余符号评估四类证据来源（前三个彼此独立）：
   - 结构化引用 `code_references`（原有名称级引用表）；
   - AST 用法 `symbol_usages`（格式 4 索引；由 `UsageResolver` 在查询时对每条用法解析目标：`exact` = 按 receiver 类型/外层类型成员/唯一同名候选且参数个数匹配，或经接口/父类类型分派展开到已索引子类型的覆盖方法（`basis` 带 `+subtype_dispatch`）；`ambiguous` = 多个同名候选或 receiver 未知且同名不唯一）；
   - 旧调用边表 `calls`（**仅当索引没有 `symbol_usages` 时**才用于正向证据；格式 4 索引不再参考它）；
   - 词法扫描：所有已索引 `.java` 源文件去掉注释/字符串/import 等后的标识符文本。
   分类：
   - **正向**：生产代码结构化引用，或精确解析到该符号的生产 AST 用法 / 精确生产调用边 → 已使用，**静默剔除**（不进 `dead_code[]`、`uncertain[]` 或 `excluded_by`）。
   - **歧义**：生产代码中的歧义 AST 用法（`reason: "ambiguous_usage"`，多个同名候选或 receiver 未知且同名不唯一；该原因只在无正向证据时出现）；仅测试源码引用/用法 → `used_only_by_tests`；仅注解字符串字面量内的标识符提及 → `annotation_string_mention`（如 `@Value("#{vault.refresh()}")`、`@PreAuthorize("@auth.check()")`；不做 SpEL/EL 求值，仅名称级匹配，优先级低于测试证据、高于普通文本提及）；仅词法文本提及 → `text_mention_only`；仅自身用法/调用 → `self_reference_only`。这些条目 `confidence: "low"`、`category: "uncertain"`。
   - **无正向/歧义证据**：无生产引用、无精确生产用法、无测试引用、无歧义用法、无注解字符串提及、无文本提及 → 才进入 `dead_code[]`。仅非 API 面（非 public/protected）且文本扫描完整、无未解析用法时为 `confidence: "high"`、`reason: "no_usage_evidence"`；public/protected（API 面）或文本扫描缺失/不完整（或存在未解析用法）时为 `confidence: "medium"`、`reason: "public_api_no_internal_usage"` 或 `no_usage_evidence`。
3. 文本扫描是词法级的：剥离注释、字符串/字符/文本块、`import`/`package` 与符号自身声明后，剩余代码标识符的命中只作为 `text_mention_only` 进入 `uncertain`，不再直接排除候选。P2 起注解实参内的字符串字面量被单独扫描：其中的标识符只作为 `annotation_string_mention` 线索（`confidence:"low"`，样本位置在 `evidence.sample_locations`，计数在 `evidence.annotation_string_mentions`，不计入 `text_occurrences`），不做表达式求值，因此例如 SpEL 中实际调用的方法只能得到低置信“可能相关”，不会被判为已使用。
4. 框架排除由 `analysis/FrameworkRules` 数据化管理（`Target` TYPE/METHOD/FIELD × `Category` FRAMEWORK/INJECTION/CONFIG_BOUND/PERSISTENCE/LOMBOK）。类型级框架注解（`@Service`、`@Component`、`@Configuration`、`@SpringBootApplication`、`@Mapper`、`@Entity`、测试切片等）与方法级框架入口（`@Bean`、`@Scheduled`、`@EventListener`/`@KafkaListener`/`@RabbitListener`/`@JmsListener`/`@StreamListener`、请求映射、`@MessageMapping`、`@Test`/JUnit 生命周期、`@Transactional`/缓存/AOP、JPA 生命周期回调等）统一计入 `excluded_by.framework_entrypoint`（不再有单独的 `framework_bean` 键）。插件侧无需关注内部规则表，只需知道被排除数可能因新增识别到的注解而上升。

### 3.3 响应结构

```
{
  "project": "...",
  "summary": {
    "total_candidates": <dead_code[] 全量条数，不含 uncertain>,
    "returned": <本页 dead_code[] 条数>,
    "truncated": <本页之外未返回的 dead_code[] 条数>,
    "include_fields": bool, "include_uncertain": bool, "uncertain_expanded": bool,
    "high_confidence": n, "medium_confidence": n,
    "uncertain_total": n, "uncertain_by_reason": { "<reason>": n },
    "usages_indexed": n, "unresolved_usages": n, "external_usages": n,
    "scanned_symbols": n, "java_unreferenced_symbols": n
  },
  "dead_code": [ DeadCodeItem... ],
  "uncertain": [ DeadCodeItem... ]  // 仅 include_uncertain=true 时出现
  "total": <同 total_candidates>,
  "excluded_by": { "<category>": n },
  "text_scan": { "performed": bool, "files_scanned": n, "files_unreadable": n, "complete": bool },
  "coverage": "...",
  "notice": "...",
  "pagination": { "dead_code": {...}, "uncertain": {...} },  // uncertain 仅在展开时出现
  ...统一分页顶层字段
}
```

`DeadCodeItem`：`name`、`qualified_name`、`kind`、`file`、`line`、`reason`、`confidence`、`category`（`candidate`/`uncertain`）、`text_occurrences`、`resolution_bases`（如 `receiver_type`、`receiver_type+subtype_dispatch`、`this_or_owner_type`、`this_or_owner_type+subtype_dispatch`、`super_type`、`same_name_multiple_candidates`；歧义原因列表同样置于条目顶层）、`evidence { exact_usages, ambiguous_usages, test_usages, self_usages, annotation_string_mentions, unresolved_same_name_usages, resolution_bases, sample_locations }`，字段候选另有 `is_field: true`。`sample_locations` 最多 5 条，`file:line` 形式。

`summary.usages_indexed` 为参与判定的 AST 用法条数（`symbol_usages` 行数，故旧索引回退时为 0）；`summary.unresolved_usages` 为解析器未能解析的用法数（同名候选无法按 receiver/参数个数匹配）；`summary.external_usages` 为 receiver 属于外部/不可解析到项目代码的用法数。后两者 >0 时不要据“无候选”推断符号未被使用；`coverage`/`notice` 会说明原因。

### 3.4 与 2.5.0 的差异（插件映射需注意）

- `dead_code[]` 从“结构化引用为空且无强文本证据”收紧为“无任何正向/歧义证据”；原先因文本出现而被排除的符号现在多数进入 `uncertain[]`（`reason: "text_mention_only"`）而非消失。候选列表应显示为“待复核候选”，不要在 UI 上写“确认未使用”。
- 新增 `uncertain[]`（默认折叠、`confidence: "low"`）、`summary.uncertain_total`、`summary.uncertain_by_reason`、`summary.uncertain_expanded`；`summary.total_candidates` 仍只统计 `dead_code[]`。
- `excluded_by` 新增/更名类别：`override_supertype`、`configuration_property_field`、`persistence_field`、`configuration_binding_accessor`、`persistence_accessor`（旧的 `text_evidence_of_usage` 不再出现）。
- 列表项新增 `category`、`evidence`、`resolution_bases`（P1）；`reason` 新增 `public_api_no_internal_usage` / `ambiguous_usage` / `used_only_by_tests` / `annotation_string_mention` / `text_mention_only` / `self_reference_only`；`confidence` 新增取值 `low`（仅 uncertain）；`evidence` 新增 `annotation_string_mentions`（P2）。
- **P1 行为变化**：`ambiguous_usage` 的来源由“名称级/未解析调用边”改为“生产代码中歧义的 AST 用法”（`UsageResolver` 的 `AMBIGUOUS` 解析）。同名但唯一命中且参数个数匹配的旧“名称级调用”现在解析为 `exact`（`basis: "exact_by_unique_name"`）并被当作正向证据静默剔除；精确到 receiver 类型的用法解析为 `exact`（`basis: "receiver_type"`、`"this_or_owner_type"` 等）。外部类型 receiver 的用法不再制造“项目内同名方法被歧义使用”的假象：若项目中有多个同名候选仍为 `ambiguous`，若无候选或 receiver 的成员闭包中不存在该成员则归为 `external`/`unresolved`，只影响覆盖度说明而不进入 `uncertain[]`。
- **P2 行为变化**：① 经接口/父类类型的调用（`Greeter greeter; greeter.greet("x")`）现在同时为声明方法与所有已索引子类型中的同名同参数个数覆盖方法产生 `exact` 引用，`basis` 末尾带 `+subtype_dispatch`，因此实现类方法可能从原 `dead_code[]`/`uncertain[]` 中消失（这是预期行为：它有精确证据了）；同名同参数个数被当作覆盖是静态启发式，子类型只含索引内类型。② `super` 限定调用永远不展开到子类覆盖方法，`basis: "super_type"`，所以子类覆盖方法不会因 `Child.ping()` 里的 `super.ping()` 获得证据。③ 注解字符串（`@Value`、`@PreAuthorize` 等）中的标识符命中会让方法从 `dead_code[]` 进入 `uncertain[]`（`annotation_string_mention`），而不是被判为已使用——类名全限定名（`@ConditionalOnClass` 等）可能命中同名符号而只给出低置信提示。④ 排除计数中新增识别的框架注解（含类型级）统一记在 `excluded_by.framework_entrypoint`。
- 旧索引（无 `symbol_usages`）行为与 P0 相同（`calls` + `code_references` + 文本扫描），`coverage`/`notice` 中会说明缺少 AST 用法证据；完整 `reindex` 后切换到 P1 语义。
- 重要修复：同文件重载方法过去在符号写入时相互覆盖（只剩最后一个重载），导致 `arg_count` 与按 `symbol_id` 的引用解析丢失目标；现以 `qualifiedName|kind|signature` 作为符号 diff 键，同文件内每个重载都有独立符号行。
- `detail: "compact"` 下 `dead_code[]`/`uncertain[]` 条目的 `context`/`content` 字段若存在且 >160 字符会被截断；需要完整时传 `detail:"full"`。
- 分页：`dead_code` 与 `uncertain` 使用同一 `offset`/`limit`；顶层 `next_offset` 取仍有后续列表的最小推进量；逐列表续取请用 `pagination.<list>.next_offset`。`summary.truncated` 只针对 `dead_code[]`。

### 3.5 覆盖边界（`coverage` / `notice`）

反射、动态代理、SpEL、模板引擎、生成代码、跨未索引模块调用方、被 gitignore/exclude 的路径都不可见；`high` 仅表示“在已索引源码里没找到正向/歧义证据，且非 API 面、文本扫描完整、无未解析用法”。AST 用法只覆盖可静态解析的构造：receiver 类型未知时退化为名称级（可能 `ambiguous`），receiver 为外部类型或项目内已知类型闭包无成员时归为 `external`/`unresolved`，不会据此下结论。接口/父类分派展开是静态启发式（同名同参数个数视为覆盖、只覆盖索引内子类型、外部父类忽略），不能识别跨模块实现或运行时代理实现。注解字符串只按标识符名称匹配、不做 SpEL/EL 求值，其命中只是低置信的 `uncertain` 线索而非使用证明；因此依赖 SpEL/注解字符串的实际调用仍需运行态复核。旧索引无 `symbol_usages` 时不能给出 `exact`/`ambiguous` 结论。删除前要求人工结合 `find_references`、调用图 `coverage`、含 ignored 文件的 `git grep` 与运行态验证。

## 4. `find_references` 契约变更（P1，索引格式 4）

### 4.1 新语义

格式 4 索引含 `symbol_usages` 时，`find_references` 返回 AST 用法在查询时经 `UsageResolver` 解析到目标符号的结果；每条引用带 `resolution`：

| `resolution` | 含义 | 能否作为“已使用”证据 |
|---|---|---|
| `exact` | receiver 类型/外层类型成员/唯一同名候选且参数个数匹配，解析到该符号 | 是 |
| `ambiguous` | 名称与参数个数匹配到多个同名候选（`ambiguous: true`） | **否**，只表示“可能” |

`basis` 常见取值：`receiver_type`（receiver 类型已知且成员在类型闭包中；方法会先用参数个数收窄）、`receiver_type+subtype_dispatch`（P2：在 receiver 类型命中后，沿已索引子类型展开到同名同参数个数的覆盖方法，声明方法与每个覆盖方法都获得 `exact` 引用；传递子类型、`extends`/`implements` 及泛型父类名归一化）、`this_or_owner_type` / `this_or_owner_type+subtype_dispatch`（`this`/裸名从外层类型及其父类/接口找到成员，并同样按子类型展开）、`super_type`（`super.ping()`/`super::ping` 只在调用者父类型闭包内解析；唯一为 `exact`，多个为 `ambiguous` 并带 `super_type_overload_ambiguous`；**绝不展开到子类覆盖方法**）、`exact_by_unique_name`（receiver 类型未知或为外部类型，但全索引中同名同参数个数候选唯一）、`same_name_multiple_candidates`（方法同名多候选，歧义）、`unqualified_field_in_owner` / `qualified_this_or_super`（字段按外层类型闭包命中；字段与类型用法不做子类型展开）、`exact_by_unique_type_name`（类型名唯一）、`qualified_type_name`（类型按限定名命中）。重载/字段歧义会带 `_overload_ambiguous`、`_multiple_fields` 等后缀；插件应把 `basis` 当不透明字符串展示/记录。P2 新增的 `+subtype_dispatch` 后缀表示该条证据是启发式分派展开的结果，不能区分“运行时一定调用该实现”；展示时可标注为“可能通过接口/父类分派调用”。

### 4.2 请求参数

- 目标二选一：`symbol_id`（整数，精确；重载首选，取自 `find_symbol` 结果）或 `symbol_name`（字符串，支持子串与 `*` 通配，匹配简单名或全限定名）。
- 旧索引回退路径：`symbol_name` 仍按原 `limit` 截断查询结果（`code_references` 名称级匹配）；`symbol_id` 按 id 精确取。
- 统一输出参数 `offset`/`limit`/`detail`/`fields`/`max_result_bytes` 生效（`references` 为整形列表，`compact` 下超长 `context` 截为 160 字符并标记 `context_truncated: true`）。

### 4.3 响应结构（格式 4）

```
{
  "project": "...",
  "query": "symbol_id=123" | "symbol_name=...",
  "symbols_matched": [ { "id", "name", "qualified_name", "kind", "file", "line" } ],
  "references": [ RefItem... ],
  "total": <references 全量条数>,
  "exact_count": n, "ambiguous_count": n,
  "unresolved_same_name_usages": n,
  "usages_indexed": n,
  "evidence_mode": "symbol_usages",
  "notice": "...",
  ...统一分页顶层字段（offset/limit/returned/has_more/next_offset/stop_reason/pagination）
}
```

`RefItem`：`id`、`symbol_id`、`target`（目标全限定名）、`from_file`、`from_line`、`ref_kind`（`CALL`/`METHOD_REF`/`FIELD_ACCESS`/`NAME_USE`/`TYPE_USE`/`CTOR`/`ANNOTATION`）、`ref_name`、`qualifier`、`receiver_type`（可静态推断时）、`arg_count`、`caller_symbol`（lambda 内用法归属外层方法）、`context`、`resolution`、`ambiguous`（boolean）、`basis`、`scope`（`production`/`test`）。

- 一个 `symbol_name` 命中多个重载时，`symbols_matched` 列出全部重载，`references` 同时包含指向各重载的引用（`symbol_id` 区分）；需要只看某个重载请改用 `symbol_id`。
- 有歧义的用法对每个候选各输出一条（`resolution: "ambiguous"`、`ambiguous: true`），`ambiguous_count` 计的是引用条目数；`exact_count` 同理是条目数而非去重符号数。
- `unresolved_same_name_usages` 为“名称与查询目标同名、但解析器无法解析到任何符号”的用法条数；`>0` 时不能断言该符号未被使用。
- `usages_indexed` 为索引中 `symbol_usages` 总行数。
- **P2 接口分派示例**：夹具 `Greeter { String greet(String); }`、`GreeterImpl implements Greeter`（`@Override greet`）、`Service` 持有 `final Greeter greeter` 并调用 `greeter.greet("x")`。`find_references(symbol_id=GreeterImpl.greet)` 返回 1 条 `from_file=Service.java`、`ref_kind=CALL`、`receiver_type=Greeter`、`arg_count=1`、`caller_symbol=Service.exercise`、`resolution=exact`、`basis=receiver_type+subtype_dispatch`、`scope=production` 的引用；`Greeter.greet` 同样得到该引用。`Child.ping()` 中的 `super.ping()` 只为 `Base.ping` 生成 `from_file=Child.java`、`caller_symbol=Child.ping`、`basis=super_type` 的 `exact` 引用，`Child.ping` 只有来自 `Service`（静态类型 `Child`，`c.ping()` 父子同名同参数个数歧义）的 `ambiguous` 引用，不会得到 `super.ping()` 的证据。
- **旧索引回退**：无 `symbol_usages` 时返回 `evidence_mode: "code_references"`，`references[]` 仅含 `id`/`symbol_id`（按 `symbol_id` 查询时无 `symbol_id` 字段）/`from_file`/`from_line`/`context`，`total` 为返回条数，没有 `exact_count`/`ambiguous_count`/`resolution` 等字段，并附 `notice` 提示重建。插件应检查 `evidence_mode` 再决定 UI 如何呈现。

### 4.4 覆盖边界

只覆盖已索引文件中静态可见的 Java 构造。反射、`MethodHandle`、动态代理/SpEL、字节码生成、指向外部 jar 的调用、被 gitignore/exclude 的路径中的用法不可见；receiver 类型无法推断时退化为名称级解析（同名唯一才 `exact`，否则 `ambiguous`）；receiver 为项目内已知类型但其继承层次中找不到同名且参数个数匹配的成员时记为 `external`（不出现在 `references`），不计作歧义；外部类型/未知 receiver 有同名候选但无候选匹配参数个数时记为 `unresolved`（只计入 `unresolved_same_name_usages` / `summary.unresolved_usages`，同样不出现在 `references`）。字符串字面量/注解字符串中的名称提及不进入 `references`（它们只作为 `detect_dead_code` 的不确定证据：普通文本为 `text_mention_only`，注解字符串为 P2 的 `annotation_string_mention`）。接口/父类分派展开为静态启发式：同名同参数个数即视为覆盖、只展开索引内已声明的子类型、外部父类忽略，可能多报（把非真正 override 的方法视为覆盖）或漏报（运行时生成的实现、跨未索引模块的实现），因此 `+subtype_dispatch` 的引用应展示为“按类型层次推断的可能调用”。

## 5. 其他

- 新配置项 `max_result_bytes`（根级，int，默认 32768，加载时钳制到 1024..524288，非整数抛 `ConfigException`）。与 `mcp.max_result_bytes` 无关，不要写成嵌套键。
- Tool schema 变更：除 `search_code` 外所有整形工具的 `inputSchema.properties` 新增 `offset`/`limit`（若原本没有）、`detail`、`fields`、`max_result_bytes`；`detect_dead_code` 另有 `include_uncertain`（boolean）。已有同名参数不覆盖。
- README/README.zh-CN 已同步：工具表、统一输出协议、`find_references` / `detect_dead_code` 说明、legacy 索引与配置项表。
- P2（同在 2.6.0 内）：框架注解词表数据化到 `analysis/FrameworkRules`（新增识别 JAX-RS/Servlet/WebSocket/消息监听/`@MessageMapping`/JUnit 生命周期/JPA 回调等注解，排除键仍为 `framework_entrypoint`）；`find_references` / `detect_dead_code` 的 `basis` 可能带 `+subtype_dispatch`，`super_type` 不再被分派展开；`detect_dead_code` 的 `uncertain_by_reason` 可能新增 `annotation_string_mention`，`evidence` 新增 `annotation_string_mentions`。插件若之前硬编码只接受固定 `basis` 值或固定四类 uncertain 原因，需要放宽为透传字符串/动态键。接口/父类分派规模化基准（测试内，400 接口 / 400 实现 / 4000 条分派用法）：本机三轮最优约 220 ms（测试阈值 5000 ms 仅防退化，不代表所有机器）。
- 控制面 HTTP 接口无变更。**数据库 schema 有变更**：`INDEX_FORMAT_VERSION` 由 `3` 升至 `4`，`Schema` 新增 `symbol_usages` 表及 `ref_name`/`from_file` 索引；`DatabaseManager` 增加 v1.9.0 迁移对旧库 `CREATE TABLE IF NOT EXISTS`，旧数据保留。索引格式低于 4 的库被 `IndexHealthAssessor` 判为 `legacy`/`stale`；升级后新表为空，`find_references` 回退到 `code_references`、`detect_dead_code` 回退到 `calls` 表 + `code_references`，并在 `notice`/`coverage` 说明。**必须运行一次完整 `reindex`** 才能写入 AST 用法证据并切换 P1 语义（增量索引不会回填旧文件的 `symbol_usages`）。
- 插件侧消费 `detect_dead_code` 时不要假定 `evidence` 只有 P0 的四个字段；消费 `find_references` 时按 `evidence_mode` 分支，并把 `resolution == "ambiguous"` 的引用显示为“可能相关”而不是“已使用”。
