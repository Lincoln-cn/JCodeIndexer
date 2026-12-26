# 配置参考（3.6.x）

> 本文是 [README](../../README.zh-CN.md) 的详细参考附录，收录完整配置示例、配置优先级与逐项说明。新读者先看 README 的“配置”一节；与代码或 [CHANGELOG.md](../../CHANGELOG.md) 冲突时以代码与 CHANGELOG 为准。
## 配置示例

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

### 配置示例优先级

环境变量 → CLI 参数 → 配置文件 → 默认值

`auto_index_on_start` 还可用 `INDEXER_AUTO_INDEX_ON_START`（`true`/`false`/`1`/`0`/`yes`/`no`/`on`/`off`）或 CLI 参数 `--auto-index-on-start` / `--no-auto-index-on-start` 覆盖。

`auto_refresh`（3.1.0 新增，默认 `true`）可在 `config.yaml` 中设置，或用环境变量 `INDEXER_AUTO_REFRESH` 覆盖（环境变量优先）。取值严格校验：YAML 必须是真正的布尔值（`"true"`、`1` 等字符串/数字不合法）；环境变量只接受 `true`/`false`（大小写不敏感）；非法值在加载配置时抛 `ConfigException`（`config_error`），不会静默回退。没有对应的 CLI 参数。

启用后，当 MCP 查询类工具（full 档查询工具，以及 core 档业务 facade；状态/控制类工具 `health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects` 与 core 的 `jcode_index` 不触发）在调用入口发现索引为 `stale`/`empty`/`legacy` 时，当次调用基于当前索引立即返回，同时通过 `MaintenanceCoordinator`/`ReindexJob` 在后台调度刷新：**单飞**（同一项目同时只允许一个活动刷新任务，已有任务时不重复提交）、**冷却**（生产默认 15 秒/项目，从成功提交调度算起；窗口内被拒绝的尝试不重置时间戳）、**增量优先**（只有 `IndexHealthAssessor` 能给出完整变更路径的 mtime/git/worktree 型 stale 才增量），`legacy`、扫描范围变化（`scope_changed`）、空/无索引、无法确定变更集时走全量。

当次响应中：full 档查询结果的 `index` 对象为 `{state, refreshing, detection, last_indexed_commit, head_commit}`，并在顶层带 `refreshing` 布尔值；core facade 的信封 `index` 为 `{state, commit, head, committed_line, refreshing}`。刚提交自动刷新（或项目已有后台任务在运行）时 `refreshing: true`，`state` 为调用时观察到的状态（结果基于刷新前的索引）；空/过期/legacy/索引中时附带 `index_notice` 结构化提示（原有 notice 机制）。刷新完成后后续调用基于更新后的索引，恢复 fresh 后 stale/empty 提示消失。设为 `false` 只关闭入口后台调度：显式 `reindex`/`initialize` 与 HTTP 控制面仍可用，`auto_index_on_start` 保持原有启动语义。

**策略感知刷新（3.4.0）**：HTTP 控制面新增 `POST /v1/refresh`（body 可选 `{"project":"<name>"}`，空 body = 默认项目）。这是给插件/面板后台轮询用的入口，调用方不再自己判断刷新模式，由核心评估新鲜度后返回 `status`：`accepted`（已提交后台任务，含 `mode` `incremental`/`full`、`decision` `incremental_refresh`/`full_rebuild`、`changed_files`、`job_id`、`job`）、`fresh`（`decision:"noop"`，不建任务）、`already_running`（复用已有任务或索引器正在运行）、`cooldown`（含 `retry_after_ms`）、`disabled`（`auto_refresh=false` 时 `decision:"auto_refresh_disabled"`）、`manual_attention_required`（`unknown`/`error`/`config_error` 需人工处理）。已受理任务 `trigger` 固定为 `control_refresh`，与入口 `auto_refresh` 共用 single-flight、冷却与增量优先规则；不会把非 fresh 索引无条件全量重建（强制重建仍走 `POST /v1/reindex` 或 MCP `reindex`）。`auto_refresh=false` 同时关闭入口调度与该策略刷新入口，显式控制面重建/维护不受影响。插件侧应移除自己的刷新决策与 `--no-auto-index-on-start` 硬编码，只调用本接口；启动策略由核心配置（`auto_index_on_start`/`auto_refresh`/文件监听）决定。

**并发写与状态一致性（3.4.1）**：SQLite 单连接改为互斥访问——写事务全程独占连接、拒绝嵌套/重入；语句从创建到 `close()` 持有连接锁；事务遇 `SQLITE_BUSY`/`SQLITE_LOCKED` 回滚后按 100/200 ms 退避，最多尝试 3 次；后台索引任务仍遇忙锁时整体重跑至多 3 次（250/500 ms 退避，期间 `job.status` 保持 `running`），非忙锁错误不吞。状态侧，`index_status`、MCP `health`、`list_projects`、`GET /v1/status`、`GET /v1/overview` 与查询结果附带的 `index` 戳在后台索引/刷新进行中（`indexing`/`refreshing` 为 true 或 `job.status` 为 `queued`/`running`）绝不报告 `state:"fresh"`：收尾窗口（元数据已写完但任务尚未终态、此前健康度缓存为 `fresh`）统一返回 `state:"stale"`、`detection:"indexing"`，且 `indexing`/`refreshing` 与 `state` 来自同一份评估快照；任务进入 `succeeded`/`failed` 后下一次读取收敛为 `fresh` 且 `indexing:false`/`refreshing:false`（若索引确实新鲜）。调用方应以 `job.status` 终态判断任务完成，不要把 `stale` + `refreshing:true` 当作需要人工重建的信号。详见 [doc/plugin-integration-3.4.1.md](../plugin-integration-3.4.1.md)。

**工作区直达影响预检（3.5.0）**：多项目 `project` 支持配置别名、已配置项目根的规范化绝对路径/真实路径，以及唯一的相对路径后缀或目录名；同名目录/重复后缀/不存在仍拒绝，不回落第一个项目。`jcode_impact` 新增 `mode:"changes"`（`base` 可选，默认 `HEAD`；兼容 `since`）：读取工作区已跟踪改动与未跟踪非忽略文件，把变更源码聚焦为最多 6 个（`limit` 1–20）符号并逐个复用 precheck 摘要；最多扫描 50 个源码文件，结果附 `changes`、`impacts`、`risks`、`verify`、`next_steps`、`counts`、`index`、`truncated`（`next:null`）。仅配置/XML/SQL 改动、空 diff/空索引、未索引源码或截断都会明确写入风险和验证线索，不得视为“无影响”。详见 [doc/plugin-integration-3.5.0.md](../plugin-integration-3.5.0.md)。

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
