# JCodeIndex 2.3.0 核心侧完成报告与插件对接说明

> 日期：2026-12-19
> 范围：JCodeIndex 核心仓（`D:\IdeaProjects\JcodeIndex`）。
> 状态：核心侧改动只在本地工作区，**尚未 commit / push / 发布 GitHub Release / 更新原生二进制与 SHA-256 / 更新插件版本常量**。2.3.0 包含 2.2.0 的全部能力（空索引与陈旧索引提示、异步 reindex、条件装配与配置键查询、调用图标注、本地控制面 HTTP），2.2.0 的完整契约仍见 [plugin-integration-2.2.0.md](plugin-integration-2.2.0.md)。
> 本地产物：`target/java-code-indexer-2.3.0.jar`（shaded，25,484,395 字节；`java -jar target/java-code-indexer-2.3.0.jar --version` → `java-code-indexer v2.3.0`）。

---

## 1. 本轮要解决的问题

用户反馈：**「search 范围扩大 那个问题 还没有解决，你看一下设计并完善那个功能」**，并要求逐项核对本次实际使用报告。

问题根因：`search_code` 只扫描索引中的 `symbols` / `chunks`。当项目索引为空（如 jairouter 的 0 符号）、索引陈旧，或文本位于未被索引器解析的文件（`.md` / `.sql` / `.json` / `.txt` / `.xml` / 脚本等）时，它返回 0 命中——很容易被误读成“工作区里没有这段代码”，进一步被当成“没有引用 / 没有调用”的证据。2.2.0 补了 `index_notice` 来提示索引状态，但没有解决“索引外文本搜不到”本身。

2.3.0 的做法：

1. **`search_code` 默认检索范围从“仅索引”扩大为“索引 + 工作区文本文件”**（`source: "all"`），新增逐行文本命中 `matches[]` 及扫描覆盖统计 `workspace_scan`；可用 `source: "index"` / `"files"` 精确选择语料。
2. **`search_all_projects` 复用同一个检索引擎与结果结构**，未就绪项目带 `index_notice`，单项目失败不影响其它项目。
3. **`health` / `list_projects` 聚合索引就绪度**（`ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects`，`ready` / `not_ready`，每个项目 `state` / `indexing` / `notice` / `index_notice`），插件面板无需自行探测 SQLite / git，即可区分“已就绪”“空索引”“陈旧”“索引中”。

---

## 2. 新的 `search_code` 契约

### 2.1 参数

| 参数 | 说明 |
|------|------|
| `query` | 必填，查询文本（按 `regex` 解释） |
| `regex` | 默认 `false`。`false` 时若含 `*`/`?` 按通配符匹配（`*` 任意字符序列、`?` 恰好一个字符，其余字面量）；否则为不区分大小写的子串匹配。`true` 时为 Java 正则、区分大小写的部分匹配（需要不区分大小写请写 `(?i)`）；非法正则会返回可读错误 |
| `include` / `exclude` | 逗号、中文逗号、分号或换行分隔的路径模式（OR 关系）；`exclude` 优先。无 `*`/`?` 视为相对路径的子串（不区分大小写）；通配符不含 `/` 只匹配文件名；含 `/` 匹配项目根下的完整相对路径，`*` 不跨目录、`**` 跨目录、`**/` 可匹配零层目录 |
| `source` | `all`（默认）= 索引 `symbols`/`chunks` + 工作区文本 `matches`；`index` = 仅索引；`files` = 仅工作区文本。其它值报错：`source 只能是 all、index 或 files，当前为: <值>` |
| `offset` | 默认 0，负数报错 |
| `limit` | 默认 20，上限 200（超过被截到 200），`<= 0` 报错 |

**始终排除的目录**（即使 `include` 命中也不扫描）：`target`、`build`、`.git`、`node_modules`、`.jindexer`、`.idea`（按目录名、任意深度）。

### 2.2 工作区文本命中 `matches[]`

每条包含：

| 字段 | 说明 |
|------|------|
| `file` | 相对项目根的路径（`/` 分隔） |
| `line` | 1 起始的行号 |
| `column` | 1 起始的列号（匹配在该行的起始字符位置） |
| `file_line` | `"<file>:<line>"` |
| `scope` | `production` 或 `test`（按路径启发式判定，见 2.5） |
| `text` | 该行文本：保留前导缩进、去行尾空白，最多 300 字符（超出截断并加 `…`）；**同一行只记第一个匹配**；跨行正则匹配记在匹配起始行 |

文本匹配不看 `highlights`（`highlights` 只属于索引里的 `symbols`/`chunks`，且仅子串查询返回）；请用 `line` / `column` 定位。

### 2.3 工作区扫描的边界与诚实统计 `workspace_scan`

- 依次遍历项目根下符合 `include`/`exclude` 的常规文件（**不跟随符号链接目录**）；按相对路径字典序遍历。
- 跳过：大小 **> 2 MiB** 的文件（`files_skipped_large`）；前 8 KiB 含 NUL 字节的二进制文件（`files_skipped_binary`）；空文件不计命中但仍计入已读文件；无法读取的文件（`files_skipped_unreadable`）。
- 单次扫描硬上限：**50,000 个文件** 或 **512 MiB 的文件内容**。达到上限即停止：`workspace_scan.truncated=true`，`stop_reason` 为 `max_files` 或 `max_total_bytes`；目录遍历出错时为 `walk_error`；正常完成为 `none`。
- 字段：`files_scanned`、`files_skipped_large`、`files_skipped_binary`、`files_skipped_unreadable`、`bytes_scanned`、`truncated`、`stop_reason`。
- **`truncated=true` 时文本命中结果是部分结果**，不能据此断言“不存在”；应缩小 `include` 后重试。
- 文本按 UTF-8 解码（非法字节会被替换），不搜索压缩包 / jar / 二进制文件，**不读取 `.gitignore`**（用 `include`/`exclude` 控制）；编码非 UTF-8 的文件可能漏匹配。重要结论用 `git grep` / IDE / 运行态复核。

### 2.4 结果结构与计数语义

```json
{
  "project": "jairouter",
  "source": "all",
  "symbols": [ { "name": "...", "qualified_name": "...", "kind": "METHOD", "file": "...", "line": 10, "file_line": "src/...:10", "scope": "production", "highlights": [] } ],
  "chunks":  [ { "file": "...", "name": "...", "type": "...", "line": 10, "file_line": "src/...:10", "scope": "production", "highlights": [] } ],
  "matches": [ { "file": "src/main/java/...", "line": 3, "column": 18, "file_line": "src/main/java/...:3", "scope": "production", "text": "    String jwt = \"...\";" } ],
  "total_symbols": 0, "total_chunks": 0, "total_matches": 2,
  "total": 2, "offset": 0, "limit": 20,
  "returned_symbols": 0, "returned_chunks": 0, "returned_matches": 2, "returned": 2,
  "has_more": false,
  "by_scope": { "production": 1, "test": 1 },
  "sources": ["index", "files"],
  "workspace_scan": { "files_scanned": 2, "files_skipped_large": 0, "files_skipped_binary": 0, "files_skipped_unreadable": 0, "bytes_scanned": 1234, "truncated": false, "stop_reason": "none" },
  "mode": "substring", "scan": "local_scan", "query_time_ms": 3
}
```

- `total = total_symbols + total_chunks + total_matches`（分页前的全部命中）；`returned = returned_symbols + returned_chunks + returned_matches`；`by_scope.production + by_scope.test` 等于三类全部命中之和（不是仅本页）。
- `offset` / `limit` **分别独立作用于三个列表**（`symbols`、`chunks`、`matches`），所以 `source=all` 一页最多 `3 * limit` 条。`next_offset` 仅在还有下一页时出现（否则该字段被省略）。**`has_more`/`next_offset` 只反映分页，与 `workspace_scan.truncated` 是两回事**，两者都要检查。
- `sources` 是实际参与检索的语料：`all` → `["index","files"]`；`index` → `["index"]`；`files` → `["files"]`。
- 索引为空/陈旧/旧格式或索引中时，仍返回 `index_notice`（与 2.2.0 同结构：`state`、`indexing`、`detection`、`index_format_version`、`last_indexed_commit`、`head_commit`、`changed_files`、`message`）。**它描述的是索引，不是工作区文本**：`index_notice.state="empty"` 时 `matches` 依然有效，`total_chunks/total_symbols` 为 0 不代表代码不存在。
- 同一位置可能同时出现在 `symbols` / `chunks` / `matches` 中并在各自列表计数；去重由调用方按 `file:line` 自行完成。

### 2.5 `scope` 判定

`production` / `test` 由 `CodeSearchEngine.isTestPath` 按路径启发式判定，非构建元数据：

- 目录段包含（不区分大小写）：`test`、`tests`、`__tests__`、`testfixtures`、`test-fixtures`、`testcases`、`test-cases`、`androidtest`、`integrationtest`、`integration-test`、`e2etest`、`e2e-test`，或 `src/it`。
- 文件名（Java/Kotlin/Scala/Groovy）：以 `Test` / `Tests` / `IT` / `ITCase` / `Spec` / `TestSpec` / `TestCase` 结尾（区分大小写，如 `OrderServiceTest.java`）。
- 脚本/其它：`test_*.py`、`*_test.go`、`*.test.ts`、`*.spec.js`、`test-*.sh` 等常见命名。

---

## 3. `search_all_projects` 与就绪度汇总

### 3.1 `search_all_projects`

- 参数与 `search_code` 相同（`query`、`regex`、`include`、`exclude`、`source` 默认 `all`、`offset`、`limit` 默认 10），对全部项目逐个调用同一个 `buildSearchResult`。
- 每个项目的结果与 `search_code` 同结构（含 `project` 字段，无 `index_notice` 时可省略该键；未就绪项目在自己条目上附 `index_notice`）。
- 顶层：`results[]`、`total`（各项目 `total` 之和）、`returned`（各项目 `returned` 之和）、`projects_total`、`projects_searched`、`errors[]`。
- 某一个项目出错（例如非法 `source`、正则错误）：该项目条目只有 `project` 与 `error`，同时 `errors` 追加 `"<project>: <message>"`；其它项目照常返回。**因此 `projects_searched + errors.size() == projects_total`，`errors` 非空时不要声称“所有项目都没有命中”。**

### 3.2 `health` / `list_projects` 就绪度字段

- `health.project_stats[]` 与 `list_projects.projects[]` 每一项都带：
  `state`（`empty`/`stale`/`fresh`/`unknown`）、`indexing`、`last_indexed_commit`、`head_commit`、`changed_files`、`detection`、`index_format_version`、`notice`（不需要提示时为 `""`），需要提示时再附 `index_notice`。
- `health` 顶层：`ready_projects`（`state=="fresh"` 且未在索引）、`empty_projects`、`stale_projects`、`indexing_projects`（后三类按评估结果 `state` 统计；`indexing_projects` 为正在索引的项目数）。
- `list_projects`：保留 `total`、`default_project`，新增 `ready`、`not_ready`（`not_ready = total - ready`）。
- 判定意义：`empty` / `stale` / `unknown` / `indexing` 的项目都**未就绪**；面板应显示为“需重建 / 索引中”，不要展示成“已索引，可放心查询”。
- 2.2.0 的规则继续有效：`auto_index_on_start=true`（默认）时 MCP 启动只对**空**索引自动后台建索引；非空但陈旧的不会自动重建，只能提示后调用 `reindex`。`reindex` 异步立即返回 `status:"accepted"` + `job_id`，用 `index_status(job_id=…)` 轮询 `job.status`（`queued`/`running`/`succeeded`/`failed`）。

---

## 4. 验证记录

| 项目 | 命令 / 结果 |
|------|-------------|
| 针对性测试 | `mvn -o -q -Dtest=WorkspaceSearchExpansionTest,McpWorkspaceSearchAndReadinessTest,McpSearchCodeEnhancedTest,CodeSearchEngineTest test` → 25 个测试全通过（8 + 4 + 4 + 9），exit 0 |
| 全量测试 | `mvn -o -q test` → exit 0；surefire 68→**71 个套件、572 个测试，0 failures / 0 errors / 0 skipped** |
| 打包 | `mvn -o -q package -DskipTests` → exit 0；生成 `target/java-code-indexer-2.3.0.jar`（25,484,395 字节） |
| 版本 | `java -jar target/java-code-indexer-2.3.0.jar --version` → `java-code-indexer v2.3.0` |

新增测试覆盖：

- `WorkspaceSearchExpansionTest`（引擎级，8 个）：空索引仍能搜到工作区文本；默认排除目录/二进制/超大文件；`source` 三态与非法值；CRLF/行尾空白/列号；跨行正则、超长行截断；跨 scope 精确分页与去重；`include`/`exclude` 组合；扫描上限（`max_files` / `max_total_bytes`）与 `truncated`/`stop_reason`；测试路径启发式。
- `McpWorkspaceSearchAndReadinessTest`（MCP 端到端，4 个）：空索引项目 `search_code` 的行为与 `index_notice`；`health` 顶层与 `project_stats[]` 就绪度；已建索引项目 `fresh` 且不附 `index_notice`；多项目 `list_projects`、`search_all_projects` 复用同引擎（`files`/正则 + `include`/`total`/`errors`/每项目 `index_notice`）；`tools/list` schema 暴露新参数与描述。
- `McpSearchCodeEnhancedTest`（4 个）与 `CodeSearchEngineTest`（9 个）：既有语义保持，其中分页测试已按“三列表独立分页、`total` 为三类之和”更新断言。

---

## 5. 对用户“本次实际使用情况”的逐项核对

| 反馈 / 现象 | 核心侧核对结论 | 状态 |
|---|---|---|
| `list_projects / health` 识别到 jairouter（`D:\IdeaProjects\model-router`）与 jcodeindex 两个项目，但 jairouter 统计 0 符号 / 0 文件、`last_indexed_at: unknown` | 这是**插件项目发现**与**核心空索引**叠加的现象。核心自 2.2.0 起把这种项目标为 `state:"empty"`、`detection:"none"`、`notice` 非空（“索引为空…请先 reindex”），查询结果附 `index_notice`；2.3.0 起 `health` 顶层给出 `empty_projects`，`list_projects` 每项带 `state`/`indexing`/`notice`/`index_notice`，面板可直接显示“空索引”。当 `auto_index_on_start=true` 时 MCP 启动即会为该空项目后台建索引（只对**空**索引触发）。**“DSH 当前工作区自动作为默认项目”仍不在核心里（见下条）** | 部分已解决（核心已显式暴露；默认项目、启动时序在插件侧） |
| `reindex jairouter` 直接返回 `REQUEST_TIMEOUT: Request timed out`，但后台实际完成了索引 | 2.2.0 起 `reindex` 改为**异步**：在毫秒级内返回 `status:"accepted"` + `job_id` + 嵌套 `job`，不再因全量索引耗时数分钟而触发 MCP 请求超时；用 `index_status(job_id=…)` 轮询 `job.status`（`queued`/`running`/`succeeded`/`failed`）与 `phase`/`current`/`total`，同项目再次 `reindex` 复用进行中的任务。插件侧需要让模型/客户端**识别 `accepted` 并改为轮询**，而不是等待同步完成。旧版本核心（< 2.2.0）仍会同步执行，需按版本判断 | 已解决（核心）；插件提示词/客户端轮询需跟进 |
| `find_by_annotation @Scheduled`、`search_symbols`/`find_symbol`、`find_references`、`get_bean_dependencies`、`find_api_routes`、`detect_dead_code` 可用，定位到 `ScheduledTaskLock`、`ConcurrentStreamLimiter`、`JwtSubProtocolHandshakeInterceptor`；拦截器的 `@ConditionalOnProperty(jwt.enabled=true)` 暴露 #1508 | 这些工具本轮未改动。注意：它们都**只读索引**，在 `state` 非 `fresh` / `indexing` 时结果可能不完整，结果里会带 `index_notice`。`#1508` 形态的问题可用 2.2.0 的 `find_conditional_beans`（`@ConditionalOnProperty` 静态评估）配合 `@ConfigurationProperties`/`trace_config_key` 结构化排查 | 维持可用；配合新就绪度字段使用 |
| `get_call_graph` 多次返回空（`total 0`），Reactor/lambda 密集的调用关系解析不出来 | 2.2.0 已改进：记录 lambda 体内的调用（归属外层方法）与方法引用边（`kind:"method_reference"`）；同文件裸方法名与 `this.method` 能解析到唯一的同名方法；回退到简单名匹配时返回 `match_mode:"loose_name_only"`、每项 `match:"unresolved_name_match"` 与 `notice`；始终 `coverage.complete=false` 并列出 `includes`/`limitations`。**仍不支持**泛型/响应式链路的运行时传播、反射/字符串拼接/动态调用、跨文件重载区分、lambda 回调时序归属；这些必须 grep 或运行态复核。2.3.0 未再改调用图。“`total 0` 且无 `notice`、`match_mode:"none"`”仍不能单独证明无调用；需确认索引新鲜度并复核 | 部分已解决；残余边界已如实标注 |
| 仪表盘/台账里“已合并修复”的假象：#1508 根因是条件装配 | 2.2.0 新增 `find_conditional_beans`：列出带条件注解的 Bean 候选（含继承类级条件的 `@Bean` 方法），按 `config_overrides`（如 `"jairouter.security.jwt.enabled=false"` 逗号分隔）静态评估 `@ConditionalOnProperty` → `present`/`absent`/`unknown`，逐条给出 `reason` 与 `coverage`。**只有 `@ConditionalOnProperty` 可评估**；`@ConditionalOnMissingBean`、`@Profile`、类路径条件一律 `unknown`。这是静态评估，不启动 Spring 容器，关键结论仍需运行态（如 `jwt.enabled=false` 启动一次或读 `ApplicationContext`）验证 | 基本解决（有明确边界） |
| 缺少“YAML 键 → `@ConfigurationProperties` 字段 → 读取点”链路；多次“配置键与代码对不上”靠人工 grep | 2.2.0 修复 `find_config_bindings`（此前解析器从未写 `config_bindings`，永远返回空），并新增 `trace_config_key`：配置定义（YAML/Properties/.env）+ `@ConfigurationProperties` 字段（camelCase→kebab-case）/ 字段级 `@Value` 字面量占位符 / `Environment` 字面量读取，带 `file:line`、`summary`、`coverage`。**仅支持字面量**：常量前缀、字符串拼接、嵌套占位符、构造器/方法参数上的 `@Value`、`java.util.Properties` 或自定义封装、第三方 jar 不提取——空结果时用 grep / 运行态复核 | 已解决（字面量覆盖，边界在 `coverage` 中注明） |
| 没有路径/包过滤、分页与覆盖率标注；`find_references` 需再人工筛生产/测试；多项目时必须每次显式传 `project` | `search_code`：`include`/`exclude`、`offset`/`limit`、`scope`、`by_scope`、`file_line`（2.2.0；2.3.0 加入工作区文本的 `file:line:column` 与 `workspace_scan` 覆盖统计）。但 **`find_references`/`find_symbol`/`search_symbols` 等未新增 scope 或路径过滤/分页参数**，仍返回索引内全部命中；其 `file`/`line` 已足以让插件渲染层按同一测试路径规则标注 production/test，但核心没有替它们分类。**默认项目仍是项目列表的第一个（单项目模式即该项目）**，核心不认识 DSH 工作区/当前 cwd 会话；多项目查询仍需显式 `project`，应由插件传当前工作区对应项目 | 部分已解决（`search_code` 已完善；其它工具与默认项目在插件侧/未改） |
| `search_code` 缺正则、路径 include/exclude（默认排除 target、.git）、分页；输出缺生产/测试区分与 `file:line` | 2.2.0 已加：`regex`、通配、`include`/`exclude`、默认排除 `target`/`build`/`.git`/`node_modules`/`.jindexer`/`.idea`、`offset`/`limit`（默认 20、上限 200）、`scope`（production/test）、`by_scope`、`file_line`；2.3.0 进一步把**默认范围扩大到工作区文本**（`matches[]` 带 `line`/`column`/`file_line`/`scope`/`text`），并给出 `workspace_scan` 是否截断。注意 `highlights` 仍仅对索引子串结果给出 | 已解决 |

### 5.1 对“优化建议”的逐条核对

| 建议 | 2.2.0 / 2.3.0 状态 |
|---|---|
| 索引生命周期：DSH 启动或首次查询自动以当前工作区为默认项目 | **不在核心仓**。核心没有 DSH 工作区概念；需插件在调用 MCP 工具时显式传 `project`（或使用单项目模式指向当前工作区）。插件侧处理 |
| 索引为空或落后 git HEAD 时显式提示 `last_indexed_commit` + 变更文件数 | 2.2.0 已实现（`index_status` / `health` / 带 `project` 的查询工具 `index_notice`）；2.3.0 `health`/`list_projects` 给出汇总就绪度 |
| 甚至自动触发（增量）索引 | 2.2.0：`auto_index_on_start=true` 时 MCP 启动仅对**空**索引自动后台建索引；非空陈旧索引只提示不自动重建。异步 `reindex`；文件监听器的增量重建为既有能力。陈旧索引的自动全量/增量触发未默认开启（审计时避免意外长时间任务） |
| `reindex` 异步化：返回 job_id、进度轮询、或 git diff 增量 | 2.2.0 已实现异步 + `job_id` + `index_status(job_id)` 轮询 + 进度通知；未改为 git diff 增量，仍是带 SHA1 跳过未变文件的全量扫描（`Indexer.index`） |
| `find_conditional_beans`（含假设配置如 `jwt.enabled=false` 返回将缺席 Bean） | 2.2.0 已实现；仅静态评估 `@ConditionalOnProperty`，其它条件 `unknown`，见上述边界 |
| 配置键追踪（双向） | 2.2.0 `trace_config_key`：给定键 → 定义 + 绑定字段 + 读取点；`find_config_bindings`：按前缀/字段查绑定。反向“字段 → 配置键”可通过 `find_config_bindings` 前缀或 `trace_config_key` 前缀查询（前缀会列出子键绑定）；仅字面量 |
| 调用图补全与诚实标注（lambda/方法引用/响应式回调；解析不了明确标“覆盖不完整”） | 2.2.0 已补同文件 lambda 体内调用、方法引用边、宽松匹配标注；`coverage.complete` 恒为 `false` 并列出 `limitations`。响应式链路的运行时/泛型回调传播未做，仍需 grep/运行态 |
| `search_code`：正则、路径 include/exclude、默认排除 target/.git、分页；输出区分生产/测试并附 file:line | 2.2.0 已实现；2.3.0 扩大范围（工作区文本）并区分索引命中与文本命中、给出 `workspace_scan` |
| 使用侧文档：DSH 审计速查表，说明哪些结论要走 grep/运行态复核 | 核心 README 的 Audit Cheat Sheet/各节已更新（2.2.0 + 2.3.0）。**DSH 插件侧自己的 SKILL/prompt 文档需要插件 agent 按新语义更新**（见第 6 节） |

---

## 6. 插件侧（DSH 插件 agent）需要处理的事项

1. **版本与发布清单**（待核心 commit/release 后）：`runtime.js` 的 `JCODEINDEX_VERSION` → `2.3.0`，Release 下载 URL、三平台原生包名、SHA-256、`check-package` 的 JAR 哈希/文件清单；`SKILL.md`、`README.zh-CN`/插件 README、`CHANGELOG`、smoke 工具数量。**在核心发布前不要把插件常量指向不存在的资产**；本地联调可把 `jarPath` 指到 `D:\IdeaProjects\JcodeIndex\target\java-code-indexer-2.3.0.jar`。2.2.0 报告里关于旧版核心（<2.2.0）降级路径、版本 gate、`--no-auto-index-on-start` 未知参数兼容性验证的条目仍适用。
2. **当前工作区 = 默认项目**：DSH 会话工作区为 jcodeindex 时不应把 jairouter 当作默认；多项目工具调用显式传 `project`（或按工作区方向单项目模式启动）。插件配置里 `config.json` 只指向 JcodeIndex 的同时，面板/提示词要提示其他项目需显式选择。
3. **空索引 / jairouter 现象**：确认插件给 MCP 的启动配置里 `auto_index_on_start` 未被关闭（默认 true），否则通过控制面 `/v1/reindex` 或 `reindex` 工具异步启动；面板直接展示 `health.empty_projects` / `list_projects` 每项的 `state`、`notice`、`indexing`。别再让 UI 把 0 符号项目显示为“已就绪”。
4. **模型提示词 / SKILL 更新**：
   - `search_code` 默认 `source:"all"`；查具体文本/常量、未索引文件类型或空索引项目时用默认或 `source:"files"`；查符号/引用/调用/路由等结构化问题仍用专用工具（不要因为 search 能搜文本就替代结构工具）。
   - 读 `matches[]`（`file`、`line`、`column`、`file_line`、`scope`、`text`），`total` = 三类之和；**同时检查 `workspace_scan.truncated`（范围是否截断）和 `has_more`/`next_offset`（分页）**；`index_notice` 描述索引状态，`state:"empty"` 时 `matches` 仍有效。
   - `search_all_projects` 的 `errors` 非空时不能说“所有项目都没有命中”；某项目失败时其结果条目只有 `project` + `error`。
   - `find_references`、`find_symbol`、`search_symbols`、`get_call_graph` 等仍只基于索引且返回全量命中，测试/生产分类需插件渲染层按路径判断；`get_call_graph` 的 `coverage.complete` 恒为 false，响应带 `notice` 或 `match_mode:"loose_name_only"` 时必须复核。
   - `reindex` 返回 `status:"accepted"` → 轮询 `index_status(job_id)` 到 `job.status` 为 `succeeded`/`failed`；`index_status` 顶层 `state`/`ready_projects` 等用于判断是否可信。
5. **调度统一（2.2.0 报告 P0，2.3.0 未改）**：面板重建索引改走 `<data-dir>/control.json` 的本地控制面 `/v1/reindex` + `/v1/status` 轮询，与模型 `reindex` 共享同一任务表；停止插件侧再起 `--index` 子进程，避免 Node 任务表 / MCP `ReindexJob` / CLI 子进程三份任务表并存与跨进程无互斥（详见 [plugin-integration-2.2.0.md](plugin-integration-2.2.0.md)）。降级到 CLI 时需版本 gate 与 UI 标注。
6. **MCP 客户端超时**：`reindex` 已异步，超时不再是问题；但新的 `search_code`（默认 `all`）在首次会遍历工作区文件（最多约 512 MiB / 50,000 文件），大仓单次可能耗时数秒，请给 `search_code` 足够超时，并在 UI/提示中建议用 `include`/`exclude`/`source:"files"` 收窄。`search_code` 不接受 `project` 以外的“当前工作区”隐含语义。

---

## 7. 改动文件索引（本轮 2.3.0 相对 2.2.0）

- `src/main/java/com/sodlinken/jindexer/search/CodeSearchEngine.java`：引擎重写（工作区文本扫描、`source` 三态、`matches`、`workspace_scan`、独立三列表分页、`isTestPath` 扩展）。
- `src/main/java/com/sodlinken/jindexer/mcp/McpServer.java`：`buildSearchResult`、`callSearchCode`、`callSearchAllProjects`、`callHealth`、`callListProjects` 就绪度接线；schema/描述更新。
- `src/test/java/com/sodlinken/jindexer/search/WorkspaceSearchExpansionTest.java`（新增，8 测试）
- `src/test/java/com/sodlinken/jindexer/mcp/McpWorkspaceSearchAndReadinessTest.java`（新增，4 测试）
- `src/test/java/com/sodlinken/jindexer/mcp/McpSearchCodeEnhancedTest.java`（分页断言按三列表更新）
- `README.md`、`README.zh-CN.md`、`CHANGELOG.md`、`pom.xml`（版本 `2.3.0`）、`doc/plugin-integration-2.3.0.md`（本文）。
- 2.2.0 的其余改动（控制面、异步任务、条件装配等）保持原样未回退。
