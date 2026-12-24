# JCodeIndex 3.1.0 插件对接说明（dsh-jcodeindex）

核心 3.1.0 在 3.0.x 基础上新增两项能力，供插件 1.0.0 的“主动送达”与一键审计 UI 对接：

1. **`auto_refresh`（默认 `true`）**：MCP 查询工具入口发现索引 `stale`/`empty`/`legacy` 时，**后台**调度刷新；当次调用立即返回，并带 `index.state` 与 `refreshing`。
2. **`audit` CLI 子命令**：不启动 MCP stdio、不依赖模型会话，直接对已存在的索引生成 `report_schema_version: 1` 的 JSON/Markdown 审计报告。

兼容性：索引格式仍为 **4**，无数据库 schema 迁移；`full` 档既有工具名、字段、分页/游标契约不变，只在查询结果上增量追加索引状态字段与 `index_notice`。3.0.0 的对接说明（`doc/plugin-integration-3.0.0.md`）继续有效。

---

## 1. `auto_refresh`

### 1.1 配置

| 方式 | 取值 | 说明 |
|------|------|------|
| `config.yaml` 根级 `auto_refresh` | YAML 布尔值 `true` / `false` | 默认 `true`；`"true"`、`1`、`yes` 等非布尔值视为非法 |
| 环境变量 `INDEXER_AUTO_REFRESH` | 仅 `true` / `false`（大小写不敏感，去除首尾空白） | 优先级高于配置文件；非空白非法值（包括 `1`、`0`、`yes`）一律非法；空白值视为未设置，保持配置文件/默认值 |
| CLI 参数 | 无 | 不存在 `--auto-refresh` 之类参数 |

非法值在加载配置时抛 `ConfigException`，MCP 服务以 `config_error` 报告，**不会静默回退到默认值**。插件生成配置/环境变量时应只写 `true`/`false`。`auto_index_on_start`（含 `--auto-index-on-start`/`--no-auto-index-on-start` 与 `INDEXER_AUTO_INDEX_ON_START`）保持 3.0.x 语义，与 `auto_refresh` 相互独立。

### 1.2 入口与调度语义

入口在 MCP 请求处理中，**任何工具处理之前**执行（失败静默跳过，不影响当次调用）：

- 覆盖：`full` 档的所有查询工具，以及 `core` 档的 5 个业务 facade（`jcode_impact`/`jcode_routes`/`jcode_beans`/`jcode_config`/`jcode_audit`）。
- 不触发：`full` 档状态/控制类工具 `health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`，以及 `core` 的 `jcode_index`。多项目模式下未解析到项目（例如缺少 `project` 参数）时也不触发，由工具本身返回参数错误。
- `auto_refresh: false` 时完全不检测、不调度，也不消耗冷却。

检测调用 `IndexHealthAssessor.assess(false)`（与 `index_status`/`health` 相同的 freshness 判定），按下表决定动作：

| 索引状态 | `detection` | 动作 |
|----------|-------------|------|
| `fresh` | 任意 | 不调度 |
| `stale` | `git_commit_and_mtime` / `worktree_changed` / `mtime`，且能给出**完整非空**的 `changed_paths` | 提交**增量**刷新任务（`mode=incremental`，带变更路径） |
| `stale` | 同上，但变更路径为空/无法确定 | 提交**全量**刷新任务（`mode=full`） |
| `stale` | `legacy`、`scope_changed`、`ast_usage_*` 等其它取值 | 提交**全量**刷新任务（`mode=full`） |
| `empty` | 任意 | 提交**全量**刷新任务（`mode=full`） |
| `unknown` / 评估失败（`config_error`/`error`） | — | 不调度（刷新不能修复配置错误或损坏的索引，交给 `notice` 提示人工处理） |

调度约束（均按项目独立）：

- **单飞**：刷新经既有 `MaintenanceCoordinator`/`ReindexJob` 机制提交（`submitReindexJob(project, null, "auto_refresh", mode, changedPaths)`，与 MCP `reindex` 共用任务表与 `ReindexJob`）。若项目已有活动任务（启动自动索引、手动 `reindex`、已提交的自动刷新）或索引器正在运行，直接跳过，不重复提交。
- **冷却**：同一项目两次**成功提交**的自动调度至少间隔 **15 秒**（生产默认 `DEFAULT_AUTO_REFRESH_COOLDOWN_MS = 15_000`）。时间戳记录的是**成功提交调度**的时刻；在冷却期内被拒绝的入口调用不会刷新它。冷却只限制自动调度，不影响显式 `reindex`/`initialize`。
- **不阻塞**：入口只做健康评估与任务提交，不等待索引完成；工具处理完毕后立即返回。当次结果基于**调用时**的索引内容。

### 1.3 响应中 `index` / `refreshing` / `index_notice` 的语义

**`full` 档查询工具**（响应顶层带 `project` 字段的工具，经既有 notice 装饰器）：

```json
{
  "index": {
    "state": "stale",
    "refreshing": true,
    "detection": "git_commit_and_mtime",
    "last_indexed_commit": "abc1234",
    "head_commit": "def5678"
  },
  "refreshing": true,
  "index_notice": {
    "state": "stale",
    "indexing": true,
    "detection": "git_commit_and_mtime",
    "index_format_version": 4,
    "last_indexed_commit": "abc1234",
    "head_commit": "def5678",
    "changed_files": 3,
    "ast_usage_version": 2,
    "ast_usage_complete": true,
    "ast_usage_pending_files": 0,
    "index_worktree_digest": "…",
    "current_worktree_digest": "…",
    "indexed_worktree_dirty_files": 0,
    "current_worktree_dirty_files": 2,
    "index_commit_line": "索引对应提交 abc1234 vs 当前 HEAD def5678（落后 1 个提交）",
    "message": "索引落后于 git HEAD …"
  }
}
```

- `index.state`：**当次结果所依据的**索引状态（`fresh`/`stale`/`empty`/`unknown`），不是刷新后的预期状态。
- `index.refreshing` / 顶层 `refreshing`：`true` 表示该项目此刻有后台索引/刷新任务在进行，或**当次调用刚提交**了自动刷新（即使任务在响应构造前已极快结束，本次响应仍标记 `true`，明确告知结果基于刷新前的索引）；`false` 表示此刻没有进行中的任务——**不保证索引是 fresh**（例如冷却期内被跳过、或 `auto_refresh: false` 时 stale 索引同样会是 `false`，此时仍带 `index_notice`）。插件应以 `index.state == "fresh"` 判断结果是否新鲜，而不是以 `refreshing == false` 判断。
- `index_notice`：仅在需要提示时出现（`IndexHealthAssessor.needsNotice`：empty/stale/legacy/后台索引中/未知等），字段与 `index_status` 的 notice 同构；`indexing` 与 `refreshing` 同义。`fresh` 且无后台任务时该字段不存在（不是 `null`，用“是否存在/是否非空”判断）。始终保留既有 `index_commit_line`。
- 兼容性：`full` 档原有工具、字段、分页与 `OutputShaper` 整形逻辑不改；`index`/`refreshing`/`index_notice` 只是追加字段，不改变原有字段取值。

**`core` 档业务 facade**：信封 `index` 为

```json
{"state": "stale", "commit": "abc1234", "head": "def5678", "committed_line": "索引对应提交 abc1234 vs 当前 HEAD def5678（落后 1 个提交）", "refreshing": true}
```

`refreshing` 的含义同上（当次已提交自动刷新或该项目有后台任务在跑）。需要提示时信封额外带 `index_notice`（与 full 档同构）。`jcode_index`（status/reindex）不触发入口自动刷新，其 `report` 中原有 `indexing`/`state`/`notice` 字段语义不变。

**刷新完成后**：后续工具调用基于新索引，`state` 恢复 `fresh`，stale/empty 的 `index_notice` 消失，`refreshing` 回落为 `false`。若刷新失败，任务错误在 `index_status`/`jcode_index status` 的 `job.error`（以及控制面）中可见，下一次入口调用在冷却之后会再次尝试（直到成功或配置被修正）。

### 1.4 插件侧建议

- 渲染 `index.state` 与 `index.refreshing`：`refreshing: true` 时提示“索引刷新中，当前结果可能不完整/基于旧索引”，不要当成错误；`fresh` 后再展示“已就绪”。
- 不要因为 `refreshing: true` 立刻重试工具调用：冷却/单飞会跳过重复调度，等待完成可轮询 `jcode_index status`（或 full 档 `index_status`）或订阅本地 HTTP 控制面。
- 需要确定性 fresh 结果时（如生成审计报告前），由插件显式预热：调用 `jcode_index mode=reindex`（或 CLI `--index`），等待任务完成后再调用 `audit` CLI。
- `auto_index_on_start` 保持：启动时仅对 `empty` 索引后台建索引；非空 stale 索引现在由 `auto_refresh` 在首次工具调用入口后台刷新，插件无需额外覆盖 `auto_index_on_start`。

---

## 2. `audit` CLI 子命令

### 2.1 定位与命令

```
java -jar java-code-indexer-3.1.0.jar audit <dead-code|config|half-wired|all> [选项]
```

- **不启动** MCP stdio 服务，不需要模型会话/子代理，可与 UI 后台任务直接集成。
- 复用 MCP 服务层与现有 handler：`detect_dead_code`（`dead_code`、`uncertain`、`read_write_asymmetry`）、`audit_config_tree`（`unbound_config_keys`、`bound_but_unread_fields`）；审计类型映射：
  - `dead-code` → `dead_code` + `dead_code_uncertain`
  - `half-wired` → `read_write_asymmetry`（组件）
  - `config` → `config_unbound` + `config_bound_but_unread`
  - `all` → dead-code + half-wired + config（`half_wired` 取 `read_write_asymmetry`，不包含单独的 config 绑定未读；config 部分由 `audit_config_tree` 提供）
- `uncertain` **始终展开**（等价 `include_uncertain=true`），报告给出全量条目（不受 200 条分页上限限制）。
- **只读现有索引**：强制关闭 `auto_index_on_start`、`auto_refresh`、`watch_enabled`，`DatabaseManager.initializeReadOnly()` 打开 `<data-dir>/index.db`，绝不创建、初始化或刷新索引。

### 2.2 参数

| 参数 | 取值 | 默认 | 说明 |
|------|------|------|------|
| `<kind>` | `dead-code` / `config` / `half-wired` / `all` | 必填 | 位置参数（不可重复）；缺失或未知 → 退出码 2 |
| `--project-root <dir>` | 已存在的目录 | 当前目录 | 绝对/相对路径均可，规范化为绝对路径；不存在 → 退出码 2 |
| `--data-dir <dir>` | 目录 | `<project>/.jindexer` | 读取 `<data-dir>/index.db`；不会创建该目录/数据库 |
| `--format <md\|json\|both>` | `md` / `json` / `both` | `all` → `both`；其他 → `json` | 明确指定 `md` 只写 Markdown，`json` 只写 JSON，`both` 同时写两种 |
| `--out <dir>` | 目录 | `<project>/.jindexer/reports` | 不存在则创建；与 `--data-dir` 无关，始终默认基于 `--project-root` |
| `--include-fields` | 开关 | 关 | 仅影响死代码候选（等价 MCP `detect_dead_code` `include_fields=true`，字段纳入 `dead_code`）；不影响 `half-wired`/`config` 的列表定义 |
| `--help` / `-h` | 开关 | — | 出现即打印用法到 stdout 并返回 0（优先于其他参数） |

说明：需求中的 `--format md|json` 在实现中扩展为 `md|json|both`；`all` 不显式指定格式时默认两者都生成。配置加载使用与 MCP 相同的 `ConfigLoader`；配置文件无效同样返回退出码 2。

### 2.3 输出文件与 stdout/stderr

- 文件：`<out>/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}`；时间戳为**本地时间**、精确到毫秒；`both` 时 JSON 与 MD 共用同一前缀。JSON 在前、MD 在后写入。
- JSON：UTF-8，带缩进，键顺序稳定（`report_schema_version`、`kind`、`metadata`、`summary`、`findings`、`evidence`、`verify_commands`、`coverage`、`limits`）。
- Markdown：UTF-8，章节 `# JCodeIndex 审计报告（<kind>）`、`## 摘要`、`## 发现`、`## 证据表（file:line）`、`## 核实命令（全部去重）`、`## coverage（覆盖范围）`、`## limits（限制）`。

**stdout 回执**（每次正常/失败执行一行紧凑 JSON；`--help` 输出用法文本除外）：

```json
{"ok":true,"exit_code":0,"kind":"all","format":"both","report_schema_version":1,"files":["D:/work/my-app/.jindexer/reports/20261225-021500-123-all.json","D:/work/my-app/.jindexer/reports/20261225-021500-123-all.md"],"findings_total":140,"message":""}
```

```json
{"ok":false,"exit_code":3,"kind":"dead-code","format":"json","report_schema_version":1,"files":[],"error":"index_unavailable","message":"索引不可用：数据库文件不存在 (…)。 请先完成 initialize/reindex …"}
```

- 成功：stdout 打印成功回执（`files` 是写出的绝对路径，正斜杠）；stderr 为空（除日志外）。
- 失败：stderr 打印 `[audit] <message>`；当请求的格式不是纯 `md`（即 `json`/`both`/默认）时，stdout 还会打印失败回执（`ok:false`、`files:[]`、`error` 为 `index_unavailable` 或 `audit_failed`）。
- 参数错误：stderr 打印 `[audit] 参数错误: <原因>` 与用法；stdout **为空**；退出码 2。

### 2.4 退出码

| 退出码 | 含义 | 典型场景 |
|--------|------|----------|
| `0` | 成功 | 报告已写出（含 `--help`） |
| `2` | 参数错误/配置错误 | 未知/缺少审计类型、未知参数、选项缺值、非法 `--format`、`--project-root` 不存在、配置文件无效（`ConfigException`） |
| `3` | 索引不可用 | `<data-dir>/index.db` 不存在；索引为空（0 符号/0 文件）；索引为旧格式（`detection=legacy`）；AST 用法证据不完整（`detection` 以 `ast_usage_` 开头）；索引状态为 `unknown`/无法评估；只读打开或读取索引失败（损坏、版本不兼容、缺少审计所需表） |
| `1` | 其它运行时错误 | 写报告失败（如 `--out` 不可写）、未预期异常 |

- 退出码 3 时**不会**生成报告，也不会创建数据库。`message` 会提示先执行：`java -jar java-code-indexer-3.1.0.jar --project-root <dir> --data-dir <dir> --index`（或在 MCP 会话中调用 `initialize`/`reindex`）。
- **stale 索引仍可审计**：返回 0 并生成报告，`metadata.index.state` 为 `stale`，`limits` 含一条 stale 提示（结果基于当时的索引，建议先 reindex）。是否接受 stale 由插件决定：一键审计 UI 可在 stale 时加警告徽标，或先预热索引再生成。

### 2.5 报告 JSON schema（`report_schema_version: 1`）

顶层字段：

| 字段 | 类型 | 说明 |
|------|------|------|
| `report_schema_version` | int | 固定 `1` |
| `kind` | string | `dead-code` / `config` / `half-wired` / `all` |
| `metadata` | object | 见下 |
| `summary` | object | 计数与各审计原始 summary |
| `findings[]` | array | 结构化的候选/目标条目 |
| `evidence[]` | array | 扁平证据（`file:line`） |
| `verify_commands[]` | array&lt;string&gt; | 去重后的核实命令 |
| `coverage` | object | 各项覆盖说明 |
| `limits[]` | array&lt;string&gt; | 限制与注意事项 |

`metadata`：

```json
{
  "tool_version": "3.1.0",
  "generated_at": "2026-12-25T02:15:00Z",
  "project_root": "D:/work/my-app",
  "data_dir": "D:/work/my-app/.jindexer",
  "git": {
    "commit": "abc1234…",
    "dirty": true,
    "dirty_digest": "…",
    "dirty_files": 2
  },
  "index": {
    "state": "fresh",
    "detection": "git_commit_and_mtime",
    "index_format_version": 4,
    "last_indexed_commit": "abc1234…",
    "head_commit": "abc1234…",
    "last_indexed_at": 1766628900000,
    "last_indexed_at_iso": "2026-12-25T02:15:00Z",
    "message": "…",
    "…": "其余为 IndexHealthAssessor 健康度字段（已去掉 changed_paths 列表）"
  }
}
```

- `git.commit`：当前 `HEAD`；非 git 项目或不可得时为 `null`。`dirty`/`dirty_digest`/`dirty_files` 来自工作区脏文件列表（与 freshness 判定同源）；非 git 时为 `null`。
- `index`：`IndexHealthAssessor.assess(false)` 的完整健康度对象去掉 `changed_paths`；至少包含 `state`、`detection`、`message`、`last_indexed_commit`、`head_commit`、`index_format_version` 等。

`summary`：

```json
{
  "findings_total": 140,
  "by_type": {
    "dead_code": 75, "dead_code_uncertain": 20,
    "read_write_asymmetry": 4,
    "config_unbound": 40, "config_bound_but_unread": 1
  },
  "dead_code": { "…": "MCP detect_dead_code 的 summary 原样" },
  "half_wired": { "components_total": 4 },
  "config": { "…": "MCP audit_config_tree 的 summary 原样" }
}
```

- `by_type` 只包含本次 kind 范围内的类型键（每键必有整数计数，未命中为 0）；`findings_total == findings.size() == sum(by_type)`。
- `dead_code` 仅 `dead-code`/`all` 存在；`half_wired` 仅 `half-wired`/`all`；`config` 仅 `config`/`all`。

`findings[]` 每项：

```json
{
  "id": "dead_code:1",
  "type": "dead_code | dead_code_uncertain | read_write_asymmetry | config_unbound | config_bound_but_unread",
  "name": "…",
  "qualified_name": "…",
  "file": "src/main/java/com/example/Foo.java",
  "line": 42,
  "confidence": "high | medium | …",
  "reason": "…",
  "verify_commands": ["git grep -n \"Foo\" -- .", "…"],
  "evidence": [{"finding_id": "dead_code:1", "type": "dead_code", "file": "src/main/java/com/example/Foo.java", "line": 42, "role": "definition", "location": "src/main/java/com/example/Foo.java:42"}],
  "details": { "…": "原始 MCP 条目（字段随类型不同，例如 evidence 计数、verify_commands、getter_names 等）" }
}
```

- `id` 为 `<type>:<序号>`（每个 type 从 1 递增，顺序与 MCP 结果一致）；它只在**单份报告内**唯一，不承诺跨运行稳定——插件需要稳定键时请用 `type + file + line + qualified_name` 组合。
- `details` 保留原始 MCP 条目的全部字段（死代码条目的 `evidence` 计数、`verify_commands`、读写不对称的读写角色/方法位置、配置绑定字段的 getter 名等），便于 UI 展开；schema 稳定字段是上表这些，`details` 内容随审计类型而变。
- `evidence[]`（顶层）：所有 finding 证据的扁平列表，元素 `{finding_id, type, file, line, role, location}`；`location` 统一为 `file:line`。`role` 取值：`definition`（定义位置）、`usage_sample`（死代码条目中的引用样本）、`write_method` / `read_method`（读写不对称中写/读方法定义行）、`prod_call`（生产调用位置）、`occurrence`（配置键出现位置）。`file` 为相对项目根目录的路径（除非源条目已是绝对路径）。
- `verify_commands[]`（顶层与每项 finding 内）：来自源条目的 shell 命令（`git grep -n …` 等）；顶层为所有 finding 命令的并集，去重保序。插件可直接复制给用户或在终端执行。
- `coverage`：`dead_code {statement, include_fields, include_uncertain（固定 true）, usage_evidence_complete, usages_indexed, ast_usage_version, usage_status}`；`half_wired {statement}`；`config {statement}`。仅本次 kind 范围内各项存在；`usage_*` 来自 `detect_dead_code` 的 `summary`，用于说明 AST 用法证据是否完整。
- `limits[]`：始终含“静态候选不是证明……”一条；按范围加入死代码字段/uncertain 说明、半接线限制、`dead_code`/`config` 的 `notice`（非空时）；stale 时追加 stale 提示。内容为中文，可直接在 UI 中展示或折叠。

`schema` 前向兼容约定：顶层字段名与类型在 `report_schema_version: 1` 内稳定；后续版本只追加字段，不改变既有字段含义；解析时忽略未知字段。

### 2.6 插件一键审计 UI 对接建议

1. 菜单/按钮“死代码审计 / 半接线组件 / 配置审计 / 全部”映射到 `audit dead-code|half-wired|config|all`。后台以进程参数数组启动（不经 shell 拼接，路径含空格/中文安全），`--project-root <workspace>`、`--data-dir <插件/工作区 .jindexer 数据目录>`、`--out <reportsDir 默认 <project>/.jindexer/reports>`；需要同时打开两种格式时传 `--format both`，仅列表读取 JSON 可传 `--format json`。
2. 读取退出码与 stdout 最后一行 JSON 回执：`ok`、`exit_code`、`files[]`、`findings_total`、`error`、`message`。成功后在列表中展示报告（人读用 `.md`，agent/详情用 `.json`），进度可用进程状态/“运行中”占位。
3. 退出码 3：显示 `message` 并引导“先构建索引”。一键 UI **不依赖** audit 触发索引，需要时由插件先调用 MCP `jcode_index mode=reindex`（或后台 `java -jar … --index`）并等待完成，再重新运行 audit。退出码 2 表示参数/配置问题，应直接展示 stderr；退出码 1 展示一般失败。
4. stale 索引会正常生成报告（退出 0）：建议在 UI 上显示 stale 警告并提示可先重建；不要认为报告是 fresh。
5. 报告目录（默认 `<project>/.jindexer/reports`）属于生成产物，请按插件约定处理 gitignore；一次运行可能产生多份带时间戳的文件，可按 `metadata.generated_at`/文件名排序。
6. 审计是只读的（只读 SQLite 连接），不占用 MCP 请求通道；不要启动 stdio MCP 服务来执行 audit。建议插件内对同一项目串行化多次 audit 调用以控制 CPU/SQLite 争用，并设置超时/取消。

---

## 3. 插件 1.0.0 验收对照

- core 档启动（`tool_profile: core` / `JINDEX_TOOL_PROFILE=core`）并保留 `auto_refresh` 默认开启（不显式覆盖为 `false`）。
- 处理 `index.refreshing` / `index.state` / `index_notice`：刷新中提示基于旧索引；`fresh` 后提示消失；不把 `refreshing:false` 等同于 fresh。
- 一键审计 UI 调用 `audit` CLI（不依赖模型会话），生成并列出/打开 MD 与 JSON 报告；退出码 3 时给出先构建索引的路径；报告目录 gitignore 处理。
- 插件自身预热/ensure-index 与核心 `auto_refresh` 并存：显式 `reindex`/`initialize` 不受 `auto_refresh:false` 影响。

## 4. 已知限制

- `auto_refresh` 只覆盖 `stale`/`empty`（含表现为 `stale`+`detection=legacy` 的旧格式索引）；`unknown`/`config_error`/评估失败不会自动重试。刷新是异步的，当次调用不会等待新索引；`refreshing:false` 不保证 fresh。
- 冷却 15 秒/项目（从成功提交调度算起），冷却内或已有活动任务时不会重复提交；生产默认值，测试可注入。
- `audit` 是静态分析：不覆盖反射、动态代理、SpEL/EL、模板、生成代码与未索引的外部调用方；配置审计不感知 `Binder`/整体 `Map`/`List` 绑定、构造器绑定、第三方自动配置与常量拼接键等，具体见报告 `coverage`/`limits`。候选需用 `verify_commands` 人工核实后才能删除或修改。
- `audit` 对数据库缺失/为空/legacy/AST 用法证据不完整/无法评估状态直接以退出码 3 退出，不自动修复；stale 索引可生成报告但会在 `limits` 中标注。
- 索引格式仍为 4；`full` 档既有契约不变，仅增量追加索引状态字段。
