# JCodeIndex 2.6.3 插件对接报告（给 DSH 插件侧 agent）

> 面向插件侧：本报告只描述 2.6.3 相对 2.6.0 契约的新增/变化部分，重点是**索引证据完整性**与**死代码结论的门槛**。2.6.0 的统一输出协议、`find_references` 的 `evidence_mode`、`detect_dead_code` 证据模型与统一分页仍然有效，本版没有移除或重命名字段。
>
> 工具数仍为 33（0 新增/删除），控制面 HTTP 路径不变；`health`、`index_status`、`detect_dead_code` 的响应只**新增**字段，不改变旧字段类型（`summary.returned/truncated` 等仍按页重算）。

## 1. 产物与验证

| 项 | 值 |
|---|---|
| 版本 | `2.6.3`（`pom.xml`、`--version`、manifest） |
| 核心产物 | `target/java-code-indexer-2.6.3.jar` |
| 索引格式 | `INDEX_FORMAT_VERSION = "4"`，无新增表 |
| 新增元数据键 | `ast_usage_version`（期望 `"1"`）、`ast_usage_failed_files`（换行分隔相对路径，可为空则删除） |
| 全量测试 | `mvn -o -q test`：83 个测试类、629 个用例，0 失败 / 0 错误 / 0 跳过 |

## 2. 索引生命周期：`errors`、`warnings`、`ast_usage_pending_files`

### 2.1 问题背景

- 2.6.1 起用 `ast_usage_version` 保证旧索引升级会回填 AST 用法；但旧实现只在该标记“已写入”后跳过全量重解析，而写入条件是**零解析错误**。真实项目中若有个别损坏的 Java 文件，标记永远缺失 → 每次增量索引都退化为全仓库重解析。
- 同时 `Indexer.parseFile` 未把解析器内部捕获的 `errors` 汇总出来，`reindex` 的 `job.errors` 只包含切片/写入类异常，解析失败不可见。

### 2.2 新行为

- 每轮索引结束**总是写入** `ast_usage_version = "1"`（语义：已对当前版本全部 Java 文件**尝试**提取 AST 用法）。
- 本轮仍有解析/读取错误的 Java 文件写入 `ast_usage_failed_files`；清单为空时删除该键。
- 下一轮 `index`/`reindex` 的待重解析集合 = 哈希变化/新增/格式升级的文件 ∪ 失败清单中的文件（只重试失败文件，不再整仓全量解析）。已删除的失败文件自然从清单消失。
- 失败清单在后续索引中被清空（全部恢复）后，下一次索引才恢复纯哈希增量行为。
- 非 Java 解析器（Kotlin/Scala/Shell/配置类）的错误汇总为告警，不阻止 AST 用法版本落账，也不进入失败清单。
- 健康项目的 `symbol_usages` 可以为空（例如仓库里只有未被调用的方法）；**空表本身不是错误证据**，门槛只依赖元数据与后台任务状态。

### 2.3 `reindex` 作业对象新增字段

`job`（`reindex` 的返回、`index_status.job`、`GET /v1/status` 的 `job`）新增：

| 字段 | 类型 | 说明 |
|---|---|---|
| `warnings` | `string[]` | 非阻塞告警（含非 Java 解析器错误）；成功任务也可能非空 |
| `errors` | `string[]` | 原有字段；现在包含 Java 解析器的读取/解析错误（`<相对路径>: <错误>`） |
| `ast_usage_pending_files` | `string[]` | 本轮结束后仍提取 AST 用法失败的 Java 文件相对路径；空数组表示完整 |

CLI 汇总同步打印告警与 AST 用法待重试清单。

### 2.4 插件侧建议

- `job.status === "succeeded"` 且 `ast_usage_pending_files.length > 0`：展示为“索引完成，但 N 个 Java 文件 AST 用法未回填，将在下次索引重试”，不要等同完全就绪。
- `errors` / `warnings` 非空时在进度/结果面板给出可折叠明细；不要因 `warnings` 非空把任务标为失败。
- 对旧索引（2.6.0–2.6.2）升级到 2.6.3 后：若旧库已写入 `ast_usage_version` 但存在失败文件（旧版根本没有失败清单），首次索引不会自动发现这些文件；如需保证，请提示用户执行一次完整重建（`reindex`）。本版新产生的索引自愈。

## 3. `index_status` / `health` / `list_projects` 的证据完整性字段

以下字段出现在 `index_status`、`health` 的每个项目对象与其 `project_stats[]` 条目、`list_projects.projects[]`（`health` 顶层聚合不含这些字段）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `ast_usage_version` | `string \| null` | 索引记录的 AST 用法版本（缺失为 `null`） |
| `ast_usage_expected_version` | `string` | 当前核心期望值（`"1"`） |
| `ast_usage_complete` | `boolean` | 版本匹配且无失败清单且在非索引中评估时为 `true`；`unknown/error/config_error` 类结果中为 `false` |
| `ast_usage_pending_files` | `integer \| null` | 上次索引留下的待重试 Java 文件数量（未知时为 `null`） |
| `ast_usage_pending_sample` | `string[]` | 待重试文件样例（最多若干条） |

`state` / `detection` 新取值：

- `detection: "ast_usage_missing"`：`ast_usage_version` 缺失（含旧格式或 2.6.0 已写格式 4 但未回填的索引）。
- `detection: "ast_usage_incomplete"`：版本不匹配，或存在待重试 Java 文件。
- 上述两种情况下 `state` 为 `"stale"`，`notice` 提示需要完整 `reindex`（或等待/重试失败文件）。
- `find_references` 的旧索引回退不受影响：只要 `symbol_usages` 为空就继续 `evidence_mode: "code_references"` + `notice`。
- `health` 顶层 `ready_projects` / `stale_projects` 等聚合按 `state` 计算：证据不完整的项目自然归入 `stale_projects`，`ready=false`。

插件侧建议：面板“就绪”判定除 `state === "fresh"` 与 `!indexing` 外，可把 `ast_usage_complete === false` 明示为“AST 证据不完整”；该状态下的引用空结果和死代码结论都不可信。

## 4. `detect_dead_code`（2.6.3 新增门槛）

### 4.1 新增请求参数

无。沿用 2.6.0 的 `offset`、`limit`、`detail`、`fields`、`max_result_bytes`、`include_fields`、`include_uncertain`、`project`。

### 4.2 判定门槛

在原有证据评估之前先算 `usage_status`，优先级（从高到低）：

1. `indexing`：项目当前有活跃后台索引任务；
2. `ast_usage_missing`：`ast_usage_version` 缺失；
3. `ast_usage_version_mismatch`：版本不是 `"1"`；
4. `ast_usage_pending_files`：失败重试清单非空；
5. `complete`：以上皆否。

仅当 `usage_status === "complete"` 时，原本会进入 `dead_code[]` 的候选才按 2.6.0 规则输出（`high` / `medium`）。否则：

- 这些候选**全部**进入 `uncertain[]`，`reason: "usage_index_incomplete"`、`confidence: "low"`（仍默认折叠，`include_uncertain: true` 才展开分页）；
- 不再输出任何 `dead_code[]` 候选（`dead_code` 为空数组，`summary.total_candidates=0`，原有的计数体现在 `summary.uncertain_total` / `uncertain_by_reason.usage_index_incomplete`）；
- 响应顶层附 `warning` 字符串说明原因与恢复方式；
- `coverage` 文案与 `notice` 说明证据不完整（`coverage` 是字符串；静态覆盖始终不完整，删除前仍需人工复核）。

### 4.3 新增响应字段

`summary` 新增：

| 字段 | 类型 | 说明 |
|---|---|---|
| `usage_status` | `string` | `complete` / `indexing` / `ast_usage_missing` / `ast_usage_version_mismatch` / `ast_usage_pending_files` |
| `usage_evidence_complete` | `boolean` | 等价于 `usage_status === "complete"` |
| `ast_usage_version` | `string \| null` | 索引记录的版本 |
| `ast_usage_pending_files` | `integer` | 待重试 Java 文件数量 |

`summary` 还新增 `ast_usage_expected_version`（当前期望值 `"1"`）。`uncertain[]` 条目新增一种 `reason`：`usage_index_incomplete`（同时出现在 `summary.uncertain_by_reason`）。其余 `summary`、`evidence`、`excluded_by`、`text_scan` 的结构不变。

### 4.4 与 `index_status` 的一致性

`detect_dead_code` 若判定 `usage_evidence_complete === false`，会立即使该项目的健康度缓存（默认 TTL 3 秒）失效，因此紧接着调用 `index_status` / `health` 会看到 `state: "stale"` 与新 `detection`，不会再出现“死代码说证据不完整、状态说 fresh”的矛盾。插件可以放心把两者交叉展示。

### 4.5 插件侧 UI 建议

- 仅当 `summary.usage_evidence_complete === true` 时，才把 `dead_code[]` 展示为“未使用候选”；否则展示 `warning` 与“证据不完整，无法给出确定候选”，可引导调用 `reindex`。
- `uncertain` 折叠提示同时展示 `usage_index_incomplete` 计数；不要把 `uncertain` 条目计入死代码候选总数。
- `detail: "compact"` 下 `warning` 不会被截断，可直接展示。

## 5. 兼容性与升级路径

- **索引格式**仍为 4，无 schema 迁移；旧库打开即用。
- **旧的 `ast_usage_version` 缺失索引**（2.6.0 状态）：首次 `reindex` 完整解析并写入版本；若仍失败，失败文件入清单，后续增量只重试它们。不会再有“永远全量重解析”。
- **2.6.1/2.6.2 已写入版本的索引**：无需重新回填；正常增量即可。若怀疑历史失败文件，可手动一次完整重建。
- **统一输出协议**（2.6.0）与 `find_references` 契约无变化；`index_status` / `health` / `detect_dead_code` 新增字段不破坏旧字段。
- 版本号、文档与 CHANGELOG 已由核心侧更新；插件侧需自行升级内置 jar、更新工具描述与结果映射，并按插件仓库的发布流程发行新版本（建议下一补丁版本）。
