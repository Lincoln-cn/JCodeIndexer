# JCodeIndex 2.2.0 核心侧完成报告与插件对接说明

> 读者：DSH 插件 `dsh-plugin-jcodeindex` 的维护 agent / 维护者。
> 范围：JCodeIndex 核心仓（`D:\IdeaProjects\JcodeIndex`）本轮 2.2.0 改动已经完成并通过测试；本文说明核心提供了什么、插件侧还需要做什么，以及可以直接验收的契约。
> 状态（2026-12-19）：核心侧改动只在本地工作区，**尚未提交、尚未发布 GitHub Release / Maven 制品、原生二进制与 SHA-256 尚未更新**。本地构建产物为 `target/java-code-indexer-2.2.0.jar`（含全部依赖的 shaded jar）。

---

## 0. 结论摘要

1. **调度冲突的核心能力已经补齐**：MCP 进程（`java -jar java-code-indexer-2.2.0.jar ...`）启动后在回环地址提供本地 HTTP 控制面（`<data-dir>/control.json` 发现文件 + Bearer 鉴权），暴露 `health` / `overview` / `status` / `reindex`。它与 MCP 工具共享同一进程内的任务表和 Indexer 锁。插件侧可以把「面板重建」和「模型 reindex」统一到这一个任务来源，面板不再需要自己起 `--index` 子进程。
2. **核心支持显式关闭启动自动索引**：MCP 启动时仅对空索引自动建索引（默认 `auto_index_on_start: true`）。插件启动 MCP 时可传 `--no-auto-index-on-start`（或 `--auto-index-on-start false`，或 env `INDEXER_AUTO_INDEX_ON_START=false`），避免与插件自己的后台索引并发。开关在单项目、多项目模式都生效；多项目配置会自动继承顶层值。
3. **其他此前评审项的落地结果**：
   - `reindex` 异步化：立即返回 `status:"accepted"` + `job`，用 `index_status`（可带 `job_id`）轮询 `job.status`/`phase`/`current`/`total`；同项目进行中任务复用；客户端在 `tools/call` 传了 `_meta.progressToken` 时发送 `notifications/progress`。
   - 索引新鲜度与空/旧索引提示：`index_status`/`health` 返回 `state`、`detection`、`last_indexed_commit`/`head_commit`、`changed_files`/`changed_paths_sample`、`index_format_version`、`notice`；带 `project` 的查询结果附带 `index_notice`；旧格式索引识别为 `state:"stale", detection:"legacy"`。
   - 条件装配查询 `find_conditional_beans`（仅 `@ConditionalOnProperty` 可判定，其余 `unknown`）。
   - 配置键追踪 `trace_config_key`（YAML/Properties/.env + `@ConfigurationProperties` 字段 + `@Value` 字面量 + `Environment` 字面量，带 `file:line`、`coverage`）；`find_config_bindings` 真正写入并可用。
   - `get_call_graph` 记录 lambda 体内调用（归属外层方法）与方法引用边（`kind:"method_reference"`）、同文件同名/`this.` 解析；`match_mode`、`coverage.complete:false` 与 `notice` 诚实标注。
   - `search_code` 本地扫描：正则/通配/子串、`include`/`exclude`、`offset`/`limit` 分页、生产/测试 `scope`、`file:line`。
4. **剩余动作在插件侧**：统一调度实现、面板状态/进度数据源改为控制面、版本与发布清单同步（含 native 版本校验）、skill/文档更新、集成测试。详见第 3 节。

---

## 1. 核心侧新增/变更的对外契约

### 1.1 MCP 工具

工具注册总数 33（单项目模式 31；`list_projects`、`search_all_projects` 仅多项目模式注册）。本次新增 `find_conditional_beans`、`trace_config_key`。

#### `reindex`（异步）
- 参数：无（多项目模式可选 `project`，语义同其它工具）。
- 返回（顶层由 `job.toMap()` 拷贝 + 以下字段；示例）：

```json
{
  "job_id": "3f0c…（32 位 hex，无连字符）",
  "project": "jairouter",
  "trigger": "manual",
  "status": "accepted",
  "phase": "queued",
  "current": 0,
  "total": 0,
  "started_at": 1797672600000,
  "finished_at": null,
  "duration_ms": null,
  "files_processed": null,
  "files_updated": null,
  "symbols_count": null,
  "error": null,
  "job": { "job_id": "3f0c…", "project": "jairouter", "trigger": "manual", "status": "queued", "phase": "queued", "current": 0, "total": 0, "started_at": 1797672600000, "finished_at": null, "duration_ms": null, "files_processed": null, "files_updated": null, "symbols_count": null, "error": null },
  "message": "索引已在后台启动（异步执行，不阻塞本次响应）。请调用 index_status 轮询进度，直到 job.status 变为 succeeded 或 failed；重复调用 reindex 会复用正在进行中的任务。",
  "poll_with": "index_status"
}
```

- **顶层 `status:"accepted"` 只表示请求被受理；真实状态看嵌套 `job.status`**：`queued → running → succeeded | failed`。`trigger` 取值 `manual | auto | control`。终态 `succeeded` 时 `phase:"done"`，并填 `files_processed`/`files_updated`/`symbols_count`/`duration_ms`/`finished_at`；`failed` 时 `phase:"failed"` 并有 `error`。
- 同一项目已有进行中任务时直接复用同一个 `job_id`（`control` / `manual` / `auto` 共用一张表）。
- MCP 文本响应由 Gson 默认不序列化 `null`：为 `null` 的字段在 MCP 工具结果里**可能整体缺省**（`job` 在 `index_status` 中也可能缺省）；通过控制面 HTTP 读取时这些字段会显式为 `null`。插件解析时两者都要兼容。
- 进度通知：仅当客户端在 `tools/call` 的 `params._meta.progressToken`（字符串或数字）里提供 token 时，服务端发送 `notifications/progress`，params 为 `{progressToken, progress: current, total, phase, project}`。没有 token 不发。

#### `index_status`
- 参数：`job_id`（可选；不传返回该项目最近一次任务）；`project`（仅多项目）。
- 返回顶层字段（`LinkedHashMap` 顺序）：`project`、`last_indexed_at`（原始毫秒字符串或 `"unknown"`）、`symbols`、`chunks`、`files`、`config_entries`、`dependencies`、`total`（= symbols）、`indexing`、`state`、`last_indexed_at_iso`、`last_indexed_commit`、`head_commit`、`changed_files`、`changed_paths_sample`、`detection`、`index_format_version`、`notice`、`health`（嵌套完整新鲜度 map）、`job`（最新/指定任务快照或 null）、`job_error`（指定 `job_id` 不存在时 `"未找到 job_id: …"`）。
- `state`：`empty`（0 符号且 0 文件）｜`stale`｜`fresh`｜`unknown`（评估失败）。
- `detection`：`none`（空索引）｜`legacy`（旧格式索引）｜`mtime`（无记录提交，仅按 mtime）｜`git_commit_and_mtime`｜`unknown`（缺 `last_indexed_at`）｜`error`。
- `legacy`：`index_format_version` 缺失/非数字/低于当前 `2` → `state:"stale", detection:"legacy", changed_files:null`，提示需要完整 `reindex`（增量不会补齐新表）。**旧版建立的索引第一次必须完整重建**。
- `changed_files`：`git diff --name-only <last_indexed_commit>..HEAD` 的索引相关文件变化 + mtime 晚于 `last_indexed_at` 的变更合并；不可得时为 `null`（此时若 commit 不一致仍判 `stale`）。`changed_paths_sample` 最多 10 个示例路径。
- `indexing`：本进程 Indexer 正在建索引，或有进行中的后台 job（`queued`/`running`）。
- `health` 嵌套字段：`state, symbols, files, last_indexed_at(ISO), last_indexed_at_ms, last_indexed_commit, last_indexed_commit_short, index_format_version, head_commit, head_commit_short, changed_files, changed_paths_sample, detection, message`；缓存 TTL 约 3 秒，任务结束会失效缓存。
- 启动自动索引只对 **empty** 项目触发（需 `auto_index_on_start: true`，默认）；非空但 `stale` 不会自动索引，需调用 `reindex` 或控制面 `POST /v1/reindex`。

#### `index_notice`
- 除 `health`、`index_status`、`reindex`、`list_projects`、`list_modules`、`search_all_projects` 外，凡返回顶层 `project` 字段的工具结果，在评估为 `indexing` 或 `state != fresh` 时会附加：

```json
"index_notice": {
  "state": "legacy", "indexing": false, "detection": "legacy",
  "index_format_version": null, "last_indexed_commit": null, "head_commit": "…",
  "changed_files": null,
  "message": "索引由旧版本创建（…）。请调用 reindex 完整重建一次（增量索引不会补齐这些数据）。"
}
```

- 若后台索引进行中，`message` 前缀为 `"后台索引进行中，当前结果可能不完整（可用 index_status 轮询进度）。…"`。
- 插件侧展示查询结果或做审计时，应先检查 `index_status.state/indexing` 或该 `index_notice`；空结果不应当作“无引用/无调用”。

#### `find_conditional_beans`（新增）
- 参数：`config_overrides`（如 `"jairouter.security.jwt.enabled=false"`，逗号分隔多个 `key=value`；仅 `@ConditionalOnProperty` 评估）、`filter`（按类名/限定名/条件注解名，忽略大小写）、`limit`（默认 100）、`project`（多项目）。
- 输出：`project`、`assumptions`、`summary {total, present, absent, unknown, returned, truncated}`、名称数组 `present`/`absent`/`unknown`（各至多 `limit`）、`beans[]`（`name, qualified_name, kind, file, line, evaluation, conditions[]`，每个 condition 含 `annotation, attributes, scope, owner, evaluation, reason`）、`evaluable_annotations:["ConditionalOnProperty"]`、`coverage`（中文说明）。
- 语义：`@ConfigurationProperties` 类本身不直接列（除非它带条件注解）；候选 = 带条件注解的符号（类/方法）+ `@Bean` 方法（继承同文件内所在类的类级条件，`scope:"class_inherited"`）。`absent` = 假设配置与条件矛盾；`present` = 在假设下所有条件可证满足；其余 `unknown`。**未在 `config_overrides` 里给出的属性一律 `unknown`，即使 `matchIfMissing=true`**。`@ConditionalOnMissingBean`、`@ConditionalOnBean`、`@ConditionalOnClass`、`@ConditionalOnExpression`、`@Profile` 等一律 `unknown`（原因：依赖运行时 Bean 定义/类路径/profile）。排序：`absent` 优先，再 `unknown`，最后 `present`，同级按 `qualified_name`。

#### `trace_config_key`（新增）
- 参数：`config_key`（如 `app.jwt.enabled`；也可只传父前缀列出其下子键）、`limit`（每部分条数上限，默认 50）、`project`（多项目）。
- 输出：`project`、`config_key`、`normalized_key`、`config_entries[]`（`key, normalized_key, value, config_type, file, line, content?`）、`bindings[]`（`config_key, normalized_key, field_name, binding_type, file, line, owner_qualified_name?, owner_name?, owner_kind?, type?, signature?`）、`summary {config_entries, bindings, configuration_properties_bindings, value_reads, environment_reads, config_entries_returned, bindings_returned}`、`coverage`。
- 覆盖：YAML/Properties/`.env` 定义 + `@ConfigurationProperties` 字段（camelCase ↔ kebab-case）+ 字段级 `@Value("${key:default}")` + 名为 `*env*` 的接收者调用 `getProperty`/`getRequiredProperty`/`containsProperty` 且键为字面量。父子前缀按点号匹配；`.env` 键按小写、`_`→`.` 近似。
- **仅字面量**：常量引用（如 `@ConfigurationProperties(prefix = CONST)`）、拼接触发、嵌套占位符、构造器/方法参数上的 `@Value`、`java.util.Properties`/自定义封装、第三方 jar 均不提取（`coverage` 文案会说明）。

#### `find_config_bindings`
- 参数：`config_prefix`（必需）、`limit`（默认 20）、`project`。
- 输出：`project`、`config_prefix`、`bindings[]`（`config_key, field_name, binding_type, file, line, owner?, owner_kind?, field_type?`）、`total`（全部命中数，非截断后数量）。此前永远为空的问题已修复：`ConfigBindingExtractor` 在索引时把 `@ConfigurationProperties` 字段、`@Value` 字段级占位符、`Environment` 字面量读取写入 `config_bindings`。

#### `get_call_graph`
- 参数不变：`method_name`、`direction`（`both|callers|callees`）、`filter`（`all|project|jdk`）、`limit`（默认 50）。
- 新增返回/语义：
  - lambda 体内的调用归属到定义 lambda 的外层方法（静态归属，不代表运行时调用栈）；
  - `this::method` 等记录为 `kind:"method_reference"` 的名称级调用边；
  - 裸方法名、`this.method()` 在同文件内解析到唯一的同名方法符号（`calleeFile` 被填充）；
  - 精确查询没有结果时回退到简单名匹配（只对调用者一侧按 `calleeMethod` 简单名，或对该方法本身作为 caller 的简单名）：`match_mode:"loose_name_only"`，每条 `match:"unresolved_name_match"`，并附带 `notice`；
  - `match_mode`：`exact`（精确限定名找到）｜`loose_name_only`（回退简单名）｜`none`（没有记录）；
  - 顶层输出：`project, method, filter, limit, match_mode, callers[], callees[], total, coverage, notice?`；`callees[]` 每项含 `kind`（`method_call|method_reference`）与 `resolved_file`（bool）；
  - **`coverage.complete` 恒为 `false`**（`method_resolution: "name_based_partial"`）：`coverage.includes`/`limitations` 明确列出已覆盖与未覆盖的情况（多态/重载/反射/动态调用/响应式回调执行时机等）。空结果 + 无记录时附 `notice` 提示“空结果不能证明没有调用者”。

#### `search_code`
- 参数：`query`（必需）、`regex`（默认 false）、`include`、`exclude`、`offset`（默认 0）、`limit`（默认 20，上限 200）、`project`（多项目）。
- 匹配模式：`substring`（不区分大小写字面子串）｜`wildcard`（`*` 任意字符序列、`?` 恰好一个字符，其余字面量）｜`regex`（Java 正则，区分大小写，部分匹配 `find`；可用 `(?i)`）。非法正则会报错误。
- `include`/`exclude`：逗号/中文逗号/分号/换行分隔（列表内 OR）。不含 `*`/`?` 的模式为相对路径子串（忽略大小写）；含通配符但无 `/` 时只匹配文件名（如 `OrderService*.java`、`*.kt`）；含 `/` 时从项目根匹配完整相对路径（`*` 不跨层、`**` 跨层、`**/` 可匹配零层）。默认排除目录（优先级高于 `include`）：`target`、`build`、`.git`、`node_modules`、`.jindexer`、`.idea`。
- `offset`/`limit` 同时作用于 `symbols` 与 `chunks` 两个列表（各自分页），单页最多 `2*limit` 条；`next_offset` 为下一页 offset，没有更多时缺省（HTTP 序列化为 null）。`limit > 200` 截到 200；`limit <= 0` 或 `offset < 0` 报错。
- 输出字段：`project, symbols[], chunks[], total, total_symbols, total_chunks, offset, limit, returned, returned_symbols, returned_chunks, has_more, next_offset, by_scope{production,test}, mode, scan:"local_scan", query_time_ms`。每条（symbol/chunk）含 `file, line, file_line("path:line"), scope("production"|"test")`；symbol 有 `name, qualified_name, kind, highlights`，chunk 有 `name, type, highlights`（仅当 `content != null`）。`highlights` 仅字面子串查询非空；通配符/正则为空数组。
- `scope`/`by_scope` 是按路径/文件名启发式（`test`, `tests`, `__tests__`, `testFixtures`, `src/it`, `androidTest`, `*Test`, `*Tests`, `*IT`, `*Spec`, `test_*` 等），不解析构建配置。`by_scope` 统计的是全部命中，不是当前页。
- 实现是**本地全量内存扫描**（读所有已索引 symbol 与 chunk），`total` 与分页精确，但大仓库每次调用较慢；`search_all_projects` 与 CLI 仍用 FTS5。结果反映当前索引（检查 `index_notice` 或 `index_status`）。

### 1.2 本地控制面 HTTP（面向插件面板）

#### 发现文件 `<data-dir>/control.json`

MCP 进程启动即启动控制面（不依赖 `initialize` 握手，也不依赖客户端何时连接）。`<data-dir>` 是**顶层**数据目录：`--data-dir` 参数 > config.yaml `data_dir` > `<project-root>/.jindexer`。多项目/自动发现模式下：每个项目自己的库在 `<module-root>/<data-dir-name>/index.db`，但 `control.json` 仍在顶层数据目录（例如 `<DSH_HOME>/.../workspaces/projects-<hash>/.jindexer/control.json`，取决于插件传给 MCP 的 `--data-dir`/配置）。只有 MCP 模式会启动控制面；CLI `--index` / `--status` 等模式不启动。

```json
{
  "service": "jcodeindex-control",
  "protocol_version": 1,
  "version": "2.2.0",
  "host": "127.0.0.1",
  "port": 51234,
  "pid": 12345,
  "token": "<64 位小写 hex>",
  "started_at": "2026-12-19T09:30:00Z",
  "started_at_ms": 1797672600000
}
```

- 原子写入（临时文件 + move）。每次进程启动**重新生成 token**（32 字节随机）并绑定**随机端口**；正常关闭时仅当文件里的 token 仍等于自己的 token 才删除 `control.json`。插件每次刷新进程后必须重新读取该文件，不要缓存 port/token。
- 文件不存在 ⇒ MCP 进程未运行、启动时没有 dataDir，或控制面启动失败（启动失败只记 warn，不影响 MCP 工具）。
- 文件是可被本机其他用户/进程读取的普通文件（插件应按本地敏感凭据对待，不写日志）。

#### 鉴权
- **所有**请求（包括 `/v1/health`）都需 `Authorization: Bearer <token>`（常量时间比较，不接受 query/cookie 传 token）。缺失/错误 → `401 {"error":"unauthorized","message":"缺少或无效的 Bearer 令牌"}`。
- 服务只监听 `127.0.0.1` 的临时端口；不要对外暴露或改为 0.0.0.0。

#### 端点

| 方法与路径 | 请求 | 成功响应 |
|---|---|---|
| `GET /v1/health` | 无 | `{ok:true, service:"jcodeindex-control", version, protocol_version:1, pid, started_at_ms}` |
| `GET /v1/overview` | 无 | `{service, version, pid, default_project, total, projects:[…]}`；每个项目项 = `index_status` 该项目的全部字段 + `name` + `root`（项目根路径）；单项目评估异常时该条目含 `error` |
| `GET /v1/status?project=<name>&job_id=<id>` | 查询参数都可省；`project` 省略时用默认项目（单项目模式=项目名，多项目=第一个配置项目）；`job_id` 省略返回该项目最近一次任务 | 与 MCP `index_status` 相同字段（另 `job:null` 与 `job_error` 表示未知 job_id） |
| `POST /v1/reindex` | body 可空，或 JSON `{"project":"<name>"}`（`project` 必须为字符串，可空/缺省=默认项目） | `200`：顶层 `job.toMap()` 字段 + `status:"accepted"` + 嵌套 `job:{…}` + `message` + `poll_with:"index_status"`。响应立即返回，不等待索引结束 |

- **异步**：`POST /v1/reindex` 的顶层 `status:"accepted"` 仅表示受理；请轮询 `job.status`（嵌套 `job` 或 `GET /v1/status`）直到 `succeeded` 或 `failed`。
- 同项目已有 `queued`/`running` 任务时 `POST /v1/reindex` 返回**同一个** `job_id`（`trigger` 保持原值，如面板先触发 `control`，模型再调 `reindex` 会看到 `trigger:"control"`）。反过来，模型通过 MCP `reindex` 触发的任务同样能被 `GET /v1/status` 看到。
- 错误响应：`400 {"error":"bad_request","message":"…"}`（未知 project、非法 JSON、非对象 body、`project` 非字符串、JSON 嵌套过深等）；`401 unauthorized`；`404 {"error":"not_found","message":"未知路径: …"}`；`405 {"error":"method_not_allowed","message":"…"}` 并带 `Allow` 头；`413 {"error":"payload_too_large","message":"…"}`（body 超过 256 KiB）；`500 {"error":"internal_error","message":"…"}`。所有响应为 UTF-8 JSON，带 `Cache-Control: no-store`、`X-Content-Type-Options: nosniff`。
- 现有端点仅这四个；协议版本 `protocol_version: 1`，`service: "jcodeindex-control"`。

#### 任务字段（`job`）

`job_id, project, trigger(manual|auto|control), status(queued|running|succeeded|failed), phase, current, total, started_at(ms), finished_at(ms|null), duration_ms(null|ms), files_processed, files_updated, symbols_count, error`。运行中 `phase` 由索引器阶段更新（`starting` → 实际索引阶段）；终端 `succeeded` 时 `phase:"done"`，`failed` 时 `phase:"failed"`。

### 1.3 启动自动索引开关 `auto_index_on_start`

- 默认 `true`：MCP 启动时对所有 **空索引**（0 符号且 0 文件）项目 `beginReindex(trigger="auto")`；非空项目不会自动建索引。
- 关闭方式（优先级：环境变量 > CLI > config.yaml > 默认值）：
  - config.yaml 根级 `auto_index_on_start: false`；
  - CLI：`--auto-index-on-start true|false` 或 `--no-auto-index-on-start`；
  - 环境变量：`INDEXER_AUTO_INDEX_ON_START=false`（接受 `true/false/1/0/yes/no/on/off`，忽略大小写；非法值告警忽略，不当作 false）。
- 多项目/自动发现模式下，子项目配置继承顶层 `autoIndexOnStart`（`McpServer.createProjectConfig`），所以顶层一个开关即可。
- **`auto_index_on_start: false` 只关闭“启动时对空索引自动建索引”**；显式 MCP `reindex`、控制面 `POST /v1/reindex` 以及 watcher 的增量索引仍会工作。CLI `--index` 是独立同步进程，不受该开关影响。
- 优先级提醒：若插件同时向 MCP 子进程 env 传 `INDEXER_AUTO_INDEX_ON_START`，它会压过 CLI 开关。**推荐插件给 MCP 传 `--no-auto-index-on-start`**（除非用户显式通过 env 覆盖）。插件自己的 CLI 子进程（降级用）不需要 `--index` 之外的开关。

### 1.4 版本与索引格式

- 核心 `pom.xml` 版本已从 `2.1.1` 升为 `2.2.0`；`version.properties` 由 Maven 资源过滤写入（运行时 `Version.getVersion()` → `2.2.0`，MCP `initialize` serverInfo、`health.version`、`control.json.version`、`/v1/health.version` 均来自它）。
- `INDEX_FORMAT_VERSION = "2"`（元数据键 `index_format_version`）；旧版索引（无该键或值 < 2）在 `index_status` 里显示 `state:"stale", detection:"legacy"`，查询工具会带 `index_notice`。**旧索引第一次必须完整 `reindex` 一次**（`find_conditional_beans`/`trace_config_key`/`find_config_bindings`/方法引用调用边/`last_indexed_commit`/`index_format_version` 都依赖新写入的数据）。仅靠 watcher 增量不会补齐旧数据。面板应对 `legacy` 给出明显的“需要完整重建”提示，不能显示“已就绪”。

---

## 2. 本机验证状态（核心侧）

- 离线编译（Java 21）：成功。
- 全量测试 `mvn -o test`：**560 个测试全部通过**（0 failures / 0 errors / 0 skipped），`target/surefire-reports` 可查；其中包含本轮新增的 `IndexControlServerTest`、`McpControlPlaneTest`、`McpLegacyIndexNoticeTest`、`McpAuditFeatureTest`、`McpSearchCodeEnhancedTest`、`CodeSearchEngineTest`、`ConfigLoaderAutoIndexTest`、`IndexingSwitchCliTest`、`IndexHealthAssessorTest`、`ConditionalBeanEvaluatorTest`、`ConfigBindingExtractorTest` 等。
- `mvn -o package -DskipTests` 成功：`target/java-code-indexer-2.2.0.jar`（shaded，约 25.5 MB；含 `IndexControlServer`、`CodeSearchEngine` 等类；`version.properties` 过滤为 2.2.0；`java -jar target/java-code-indexer-2.2.0.jar --help` 输出 v2.2.0）。
- 仓库状态：核心改动未提交（`git status` 中有 8 个修改的 Java 源文件、`README.md`、`CHANGELOG.md`、`pom.xml`，8 个新主类、11 个新测试文件；另有 3 个历史遗留的 `.mimocode` 删除项不属于本轮）。
- **未做**：未打 tag、未改 `release/` 资产脚本产物、未上传 GitHub Release、未生成/更新原生二进制及 SHA-256。插件侧发布前请等核心发版完成（或由维护者协调顺序）。

---

## 3. 插件侧待办（`dsh-plugin-jcodeindex`）

> 以下按优先级排列；P0 建议作为 2.2.0 配套发布的阻塞项。

### P0-1 统一索引调度（消除双任务表 / 跨进程并发）
- **现状问题**：DSH 插件面板的“重建索引”走自起的 `jcodeindex ... --index` 子进程（Node 侧 `jobs` Map）；MCP 侧 `reindex` 是 MCP JVM 内任务；两者互不可见，也互不加锁（进程内锁不跨进程）；同时新增工作区时插件 `reconcileProjects` 还会自动 pushJob 一个 `--index`，而 MCP 启动也会对空索引自动建索引 → 重复启动。
- **推荐实现（核心已就绪）**：
  1. 注册/启动 MCP 时传入 `--no-auto-index-on-start`（优先 CLI 参数；仅当用户显式配置 `INDEXER_AUTO_INDEX_ON_START` 时尊重 env 并记录）。目标：MCP 启动不再自动建索引。
  2. 面板触发重建 / 新增工作区自动初始化时，主进程作为控制面 HTTP 客户端：读取 `<mcp-data-dir>/control.json` → `POST /v1/reindex`（带 Bearer）→ 立即得到 `job_id` → 以 `GET /v1/status`（500ms~1s 轮询）或 `GET /v1/overview` 更新面板进度；终态 `succeeded`/`failed` 后刷新项目状态。
  3. 面板/模型看到的 `trigger=control`（面板触发）与 `trigger=manual`（MCP `reindex` 触发）都在同一个任务表：模型调 `reindex` 时若面板任务在跑，会复用同一个 `job_id`，相反亦然。**去掉 Node 侧第二个“面板任务表”作为唯一真相**（可保留 UI 状态缓存，但进度/终态必须来自 core）。
  4. 降级路径：`control.json` 不存在、连接失败、401/协议不匹配（旧核心 < 2.2.0）时，才退回 `--index` CLI 子进程；并在 UI 明确标示“降级：CLI 任务”（此时仍可能与 MCP 索引并发，面板应在该模式下避免同时让模型触发 reindex，或至少串行化）。旧核心不认识 `--no-auto-index-on-start`：需确认其参数解析会忽略未知参数（CLI 可能把未知 flag 当作错误，或忽略；请在集成测试中验证并做版本 gate）。
  5. 工作区/多项目映射：面板数据目录应与启动 MCP 的 `dataDir` 一致（插件生成 mcp 配置时传的 `--data-dir` 或 workspace `.jindexer`）；多项目模式下 `control.json` 在顶层 dataDir，`projects[].name` 是核心项目名（来自 `projects[].name` / 自动发现名 / 单项目根目录名）——面板的 workspace 到核心 `project` 名要做映射。
- **不推荐的备选**：只关掉 MCP 启动自动索引而继续让面板用 `--index` CLI 任务。这只能避免“新工作区双自动启动”，面板 CLI 任务与模型 MCP `reindex` 仍会并发写同一个 SQLite 索引库；如必须采用，需自行做跨进程互斥（例如面板侧文件锁 + 禁止在 CLI 运行时从 MCP 触发，后者无法强制），因此不推荐。
- 若插件集成层将来能直接调用 MCP 工具（当前 DSH mcpManager 未见对应公开接口），可改为调用 MCP `reindex`/`index_status`，因共享同一任务表，效果等价；不需要改核心。

### P0-2 面板状态/进度改为以 core 新鲜度为准
- 用 `GET /v1/overview` 或每项目 `GET /v1/status` 替换/升级现有 `deriveProjectState()` 的“只看 SQLite 是否有行”的判断。至少展示：
  - `state`（empty/stale/fresh/unknown）与 `detection`（none/legacy/mtime/git_commit_and_mtime/unknown/error）；
  - `last_indexed_commit`/`head_commit`（full 与 `health.*_short`）、`changed_files`/`changed_paths_sample`；
  - `indexing` 与 `job`（`job_id/trigger/status/phase/current/total/error`）；
  - `notice`/`index_notice` 文案（空索引/陈旧/旧格式/正在索引时不要显示“已就绪”）。
- `MCP 未运行 / control.json 不存在 / 请求失败` 时显示「索引服务不可用 / MCP 未运行」（可配合现有启动 MCP 按钮），不得显示 fresh。每次 MCP 重启后重读 `control.json`（端口/token 变化）；请求失败 401/连接拒绝时按“需要重启或重读发现文件”处理。
- `legacy` 要给出显眼的“索引由旧版本创建，请完整重建”操作入口（调 `POST /v1/reindex`）；重建完成后会变为 `fresh`（除非紧接着又有源码改动）。
- 面板在 `POST /v1/reindex` 之后不要等待请求返回的 `status:"accepted"` 就判定完成；必须轮询 `job.status` 到 `succeeded`/`failed`，`failed` 时展示 `job.error`。
- 面板显示的“索引版本”应来自控制面 `version` / `index_format_version`，不要用插件自身的 `JCODEINDEX_VERSION` 代替实际运行核心的版本。

### P0-3 版本与发布清单同步（发布核心 2.2.0 之后）
- 插件侧 `runtime.js`：`JCODEINDEX_VERSION`（当前 2.1.1 → 2.2.0）、release 下载 URL、三平台原生包名与 SHA-256、`JCODEINDEX_JAR` 等路径/描述。
- `lib/index.js`：BUNDLED_JAR 路径/描述、`configDescription`、向 MCP 子进程传递 `--no-auto-index-on-start`（与 P0-1 相关）、`pushJob` 降级逻辑；确认 `mcpManager` 连接参数（env/args）实际传给了新进程。
- `client.js`：工具清单/数量（当前描述“单项目 31 / 多项目 33”）、UI 面板状态文案（empty/stale/legacy/indexing 等）。
- `scripts/check-package.mjs`、`scripts/smoke.mjs` 及测试中硬编码的 2.1.1 / 期望工具列表（新增 `find_conditional_beans`、`trace_config_key`）；`README.md`、`README.zh-CN.md`、`CHANGELOG.md`。
- **native 版本校验**：现有 `probeNative`/`resolveNative`/`install` 复用已有二进制时不会比较版本；仅 bump `JCODEINDEX_VERSION` 时，通过 `nativePath` 或手工放置的旧 native 二进制可能被静默复用并缺少新工具。请改为：探测运行中的 native 版本（如 `--version`）并与要求的 `JCODEINDEX_VERSION` 比较；不匹配则重新下载/提示升级/报错，不要静默使用。托管安装目录虽带 `v${JCODEINDEX_VERSION}`，但下载端也需校验资产版本。
- 发布顺序：核心先发 Release（shaded jar、三平台 native、SHA-256 校验和、release notes 注明 2.2.0 与索引格式 2 需要完整重建）→ 再更新插件常量并跑打包校验与冒烟。**在核心发版前，插件不要改 `JCODEINDEX_VERSION` 指向不存在的资产**；本地联调可用 `jarPath` 指向 `D:\IdeaProjects\JcodeIndex\target\java-code-indexer-2.2.0.jar` 或等价测试夹具。

### P1 文档 / 技能 / 使用侧说明
- `SKILL.md` 及其副本/说明中：工具数 29/31 的旧数字改为 31/33（或按插件实际暴露口径统一）；新增 `find_conditional_beans`、`trace_config_key` 工具条目；`find_config_bindings` 描述更新（不再“等/可能为空”，而覆盖 `@ConfigurationProperties`/`@Value`/`Environment` 字面量读取）；`reindex` 从同步改为异步（不要写“通常返回处理文件数、符号数与耗时”；改为返回 `status:"accepted"` + `job`，用 `index_status(job_id=…)` 轮询 `succeeded`/`failed`，并按需等待）；`index_status` 检查 `state`/`detection`/`indexing`/`job`/`index_notice`，旧索引 `legacy` 需完整重建；`get_call_graph` 的 `match_mode`（`exact`/`loose_name_only`/`none`）、`notice`、`coverage.complete=false`；`search_code` 新参数与 `scope`/`by_scope`/`highlights` 限制；“空结果先怀疑索引或覆盖范围”的规则保留并强化（结果带 `index_notice` 时先看提示）。
- 确保 skill 引用与新字段一致（如 `index_notice` 字段名、`state` 取值、`detection` 新增 `legacy`、`scan:"local_scan"` 等）。
- 其它散落位置：docs 目录/site 工具表、帮助文案、测试快照等一起更新。

### P2 可选改进（不阻塞发布）
- `find_conditional_beans` 可增加对 `@ConditionalOnExpression` 字面量表达式的求值（当前只处理 `@ConditionalOnProperty`，其它均 `unknown`）；插件面板可基于 `unknown` 数量给出“该结果不是完整装配结论”的提示。
- `trace_config_key` 的 `Environment` 读取目前依赖接收者变量名包含 `env`（`*env*` 近似）；如需要更全面，可在后续核心版本扩展（插件侧文档先如实标注）。
- 控制面可在后续协议版本增加 `GET /v1/jobs`、SSE/WebSocket 推送等；当前请用轮询（`/v1/status` 或 `/v1/overview`）。

---

## 4. 验收清单（建议写成插件集成测试）

调度统一：
1. 新建空工作区：仅插件启动一次索引（经控制面 `POST /v1/reindex` 或插件初始化流程）；MCP 启动不再自动创建第二个任务（`/v1/overview` 中该项目的 `job` 为插件触发那一个，`trigger:"control"` 或 `"auto"` 仅一个）；CPU/SQLite 无重复并发写。
2. 面板点“重建索引”：`POST /v1/reindex` 返回 200 且有 `job_id`；之后 `/v1/status?job_id=…` 的 `job.status` 经过 `queued/running` 到 `succeeded`；面板进度显示与之一致（含 `current/total`、终态耗时/文件数/符号数）。
3. 任务进行中再次点重建（或模型调 MCP `reindex`）：返回同一 `job_id`，无第二个任务启动。
4. 控制面不可达（MCP 未运行或旧核心）：面板走降级 CLI `--index` 并在 UI 标注；MCP 恢复运行后不出现双重任务。
5. 旧核心（2.1.1）下插件行为有定义：不传不支持的参数或降级；新参数（`--no-auto-index-on-start`）不被旧核心误识别为索引项目等（做版本 gate）。

状态准确：
6. 空索引：`state:"empty"`，`detection:"none"`；`index_notice` 出现；面板显示“空/需要索引”。
7. 2.1.1 生成的旧索引（有符号、有 `last_indexed_at`、无 `index_format_version`/`last_indexed_commit`）：`state:"stale"`、`detection:"legacy"`、`changed_files:null`；面板显示旧格式/需重建；完整 `reindex` 后变为 `fresh`，`index_format_version:"2"`，`detection` 为 `git_commit_and_mtime`（git 项目有提交时）或 `mtime`。
8. 在 git 项目把 HEAD 前进 1 个提交（改了索引相关文件）：`changed_files >= 1`、`state:"stale"`、`last_indexed_commit != head_commit`；`reindex` 后一致且 `fresh`。
9. 后台建索引期间：`indexing:true`，其它查询结果带 `index_notice`（若带 `project`），`index_status.job.status` 为 `running`；面板显示进行中且禁用/排队重复重建。
10. MCP 重启后 `control.json` 的 `port`/`token` 更新；插件读取新文件后请求成功；旧 token 请求返回 401。未授权 / 无 `control.json` 时面板不显示“已就绪”。

接口与技能：
11. `find_conditional_beans` 在带 `@ConditionalOnProperty` 的样例项目上按假设配置返回 `absent`/`present`/`unknown`；未提供的键（含 `matchIfMissing=true`）为 `unknown`；`@Profile` 等为 `unknown`。
12. `trace_config_key` 能列出 YAML 定义、`@ConfigurationProperties` 字段与 `@Value`/`Environment` 读取点，带 `file:line`；对非字面量/第三方键返回空并给出 `coverage`。
13. `get_call_graph` 对含 lambda 内调用、`this::method`、同文件裸方法调用的样例返回 `kind:"method_reference"`、`match_mode`/`coverage`/`notice`；`coverage.complete` 恒为 `false`。
14. `search_code` 的 `regex`/`wildcard`/`substring`、`include`/`exclude`（含默认排除目录在 `include` 显式包含时仍被排除）、`offset`/`limit`/`next_offset`、`by_scope`、`file:line` 均按第 1.1 节契约返回；`limit>200` 被截到 200。
15. 插件侧 README/SKILL 中不再出现“同步 reindex 返回耗时”等旧表述；工具列表/数量与 33（31/33）一致；smoke 测试期望的工具集合包含两个新工具。

---

## 5. 核心侧已知边界与限制（请插件文案如实标注）

- **静态分析能力边界**：`find_conditional_beans` 仅 `@ConditionalOnProperty` 可判定为 present/absent；缺失假设一律 unknown；不分析第三方 jar auto-configuration 与索引外 Bean 注册。`trace_config_key` 仅字面量；`@Value` 占位符只覆盖字段级；`Environment` 仅识别变量名含 `env` 的接收者；`.env` 键为近似映射；`get_call_graph` 为名称级部分覆盖（无反射/动态/多态展开，lambda 归属外层方法）；`search_code` 的 production/test 为路径启发式、`highlights` 仅字面量子串；均为 `coverage.complete:false` 或响应中说明。
- **`auto_index_on_start`** 只针对空索引；非空 `stale`/`legacy` 不会自动重建，需显式 `reindex`/控制面触发。watcher 增量索引只更新变更文件，不会补齐旧格式索引缺失的表（`legacy` 必须完整重建）。
- **索引互斥只在单个 JVM 内**：`Indexer.index` 的锁 + `activeJobsByProject` 表都在 MCP 进程内。任何 CLI `--index` 子进程都不在其中，无法被 `index_status`/`/v1/overview` 看到，也不与其互斥。插件若保留任何 CLI 触发路径，必须自行保证不与 MCP 任务并发，且 UI 明示该任务不在 core 任务表内。
- **`index_notice` 只附加到返回顶层 `project` 的非排除工具结果**；排除列表：`health`、`index_status`、`reindex`、`list_projects`、`list_modules`、`search_all_projects`。`search_all_projects` 仍是 FTS 聚合结果（不应用新 `search_code` 的本地扫描/分页/scope 规则）；单项目检索用 `search_code`。
- **MCP 与 HTTP 的 null 序列化差异**：MCP 文本响应默认 Gson 不输出 null 字段；控制面 HTTP 使用 `serializeNulls` 会输出 `null`。插件对两种形态做防御式解析。
- 控制面每次启动新端口/token；没有跨重启持久任务表（进程内 `reindexJobs`/`activeJobsByProject` 不落盘，重启后历史 job 不再可查，重新启动仅能看到新的任务；索引本身的统计与新鲜度来自 SQLite 元数据仍然可用）。
- `find_config_bindings` 的前缀匹配为 SQLite `LIKE prefix%`（字符串前缀，可能包含同前缀的更长键）；`total` 为全部命中数，`bindings[]` 为截断后列表。
- `get_call_graph` 仍可能漏掉动态/反射/第三方回调；空结果 + `match_mode:"none"` 时响应带 `notice` 明确说明“空结果不能证明没有调用者”。

---

## 6. 参考

- 核心仓 `README.md`：`search_code`、`get_call_graph` 覆盖/匹配模式、`Async reindex and Index Freshness`、`Local Index Control Plane (HTTP, for editor/plugin panels)`、`find_conditional_beans`、`trace_config_key`、`Audit Cheat Sheet`、配置优先级与 `auto_index_on_start`。
- 核心仓 `CHANGELOG.md` 的 `[2.2.0] - 2026-12-19` 条目。
- 源码锚点：`src/main/java/com/sodlinken/jindexer/mcp/IndexControlServer.java`、`src/main/java/com/sodlinken/jindexer/mcp/IndexControlApi.java`、`src/main/java/com/sodlinken/jindexer/mcp/ReindexJob.java`、`src/main/java/com/sodlinken/jindexer/mcp/McpServer.java`、`src/main/java/com/sodlinken/jindexer/indexer/IndexHealthAssessor.java`、`src/main/java/com/sodlinken/jindexer/search/CodeSearchEngine.java`、`src/main/java/com/sodlinken/jindexer/analysis/ConditionalBeanEvaluator.java`、`src/main/java/com/sodlinken/jindexer/parser/ConfigBindingExtractor.java`。
