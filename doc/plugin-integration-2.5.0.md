# JCodeIndex 2.5.0 插件对接报告（给 DSH 插件侧 agent）

日期：2026-12-19　核心仓：`D:\IdeaProjects\JcodeIndex`　版本：`2.5.0`

本报告只描述**与插件/控制面面板有关**的变更。2.2.0–2.4.0 的完整契约仍在各自报告与 `README.md` 中，本次全部保持兼容。

## 1. 产物与验证

| 项目 | 值 |
|------|----|
| Maven 版本 | `2.5.0`（`pom.xml`） |
| JAR | `target/java-code-indexer-2.5.0.jar`（25,530,881 字节，shaded，`--version` 输出 `java-code-indexer v2.5.0`） |
| SHA-256 | `e1375737dd3a65cb3801f5669618abda57b2425cf76d295b077bdf2d4d88f8fc` |
| 测试 | `mvn -o -q clean test` → 76 个测试类、592 个用例、0 失败 / 0 错误 / 0 跳过 |
| 控制面协议版本 | `protocol_version` 仍为 `1`（仅增量新增端点与字段，旧字段不删不改名） |
| MCP 工具数 | 不变（本次未新增/删除 MCP 工具） |

相关测试：`IndexerMaintenanceTest`（3）、`IndexControlServerTest`（6）、`IndexHealthAssessorTest`（9）、`McpControlPlaneTest`（5）、`DatabaseManagerTest` 等全部通过。

## 2. 索引就绪度（`state` / `detection`）新增取值

`index_status`、`health.project_stats[]`、`list_projects.projects[]`、`/v1/overview`、`/v1/status`、以及查询结果里的 `index_notice` 统一由 `IndexHealthAssessor` 计算。插件若已按 2.4.0 的枚举做映射，需要补两种新值：

| 场景 | `state` | `detection` | 插件建议 |
|------|---------|-------------|----------|
| 有效扫描范围与建索引时不一致（改了 `include_patterns` / `exclude_patterns` / `respect_gitignore`，或实际生效的 `.gitignore` / `.git/info/exclude` 内容变了；长驻进程只改文件也能发现） | `stale` | `scope_changed` | 展示为“扫描范围已变化，需要重建”；`changed_files:null`、`changed_paths_sample:[]`；引导调用 `reindex`（全量） |
| 扫描范围配置非法（类型错误等 `ConfigException`） | `unknown` | `config_error` | 展示 `message`（含“扫描范围配置非法 … 沿用上一次有效配置”），不要当作空项目；修正 `config.yaml` 后恢复，无需重建（若修复后范围与建索引时一致） |
| 旧格式索引（`index_format_version` 缺失或 `< 3`） | `stale` | `legacy` | 仍按 2.4 处理：提示完整重建一次；2.4.0 建的索引没有范围指纹，也会走 `legacy` |

补充字段与语义：

- `index_status`（以及 `/v1/status`、`/v1/overview` 的每项）新增：
  - `scope_fingerprint`：建索引时记录的 `scope-v1:<sha256>`，旧索引为 `null`。
  - `current_scope_fingerprint`：当前有效范围的指纹。
  - `storage`：`{dbBytes, walBytes, shmBytes, totalBytes, pageSize, pageCount, freelistPages, freeBytesEstimate}`（`totalBytes = dbBytes + walBytes + shmBytes`）。
  - `maintenance`：`{state, last}`；`state` 为 `idle` 或 `checkpointing`；`last` 为最近一次维护回执或 `null`。
- `health.project_stats[]` 的每个项目对象同样新增 `storage` 与 `maintenance`。
- `health` 顶层 `ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects` 统计逻辑未变（`unknown`/`stale` 不计入 ready）。
- 扫描范围配置严格校验：`include_patterns` / `exclude_patterns` 只接受字符串列表或逗号/换行分隔的字符串；`respect_gitignore` 只接受 `true/false/1/0/yes/no/on/off`（大小写与空白不敏感）。插件在写 `config.yaml` 时应保证类型正确，类型错误会让整个项目进入 `config_error`。

## 3. WAL 收尾策略变了（面板展示请同步）

旧版（2.4.0）：全量与增量索引结束都会做 `PRAGMA wal_checkpoint(TRUNCATE)`。

2.5.0：

- **全量索引 / 重建（`Indexer.index()`，包括 `POST /v1/reindex` 与 MCP `reindex`）结束时自动执行一次 TRUNCATE checkpoint**（`trigger:"auto_reindex"`），回执挂在 `IndexResult.maintenance`；后台任务把它写进 `index_status.maintenance.last`，任务对象的 `job.maintenance` 也带这份回执。
- **增量索引（文件监听 `incrementalReindex`）不再执行阻塞式 TRUNCATE**，只依赖 SQLite `PRAGMA wal_autocheckpoint=1000`。因此 `walBytes` 在增量写入后可能非零，这是预期行为，不是故障。
- 需要把 WAL 压回主库时，由插件/面板调用下面的 `POST /v1/maintenance`。

## 4. 新 HTTP 端点：`POST /v1/maintenance`

与 `/v1/health`、`/v1/overview`、`/v1/status`、`/v1/reindex` 相同的鉴权（`Authorization: Bearer <token>`）与 JSON/no-store 规则，监听地址仍是 `control.json` 里的 `127.0.0.1:<port>`。

请求：

```json
{ "action": "checkpoint_truncate", "project": "jairouter" }
```

- `action`：必填，目前只支持 `checkpoint_truncate`。
- `project`：可选；省略 / `null` / 空串 → 默认项目（单项目=项目名；多项目=第一个配置项目）。未知项目 → `400 {"error":"bad_request",...}`。
- 只接受 `POST`；`GET` → `405 method_not_allowed` 且带 `Allow: POST`。
- body > 256 KiB → `413 payload_too_large`；空 body、非法 JSON、`action` 缺失/非字符串/不支持、`project` 非字符串 → `400 bad_request`。

成功 `200`（回执顶层附带 `project`）：

```json
{
  "project": "jairouter",
  "action": "checkpoint_truncate",
  "trigger": "manual",
  "status": "done",
  "busy": false,
  "logFrames": 12,
  "checkpointedFrames": 12,
  "durationMs": 3,
  "before": { "dbBytes": 123456789, "walBytes": 12100000, "totalBytes": 135556789 },
  "after":  { "dbBytes": 123456789, "walBytes": 0, "totalBytes": 123456789 },
  "reclaimedBytes": 12100000,
  "finishedAt": 1797672600000,
  "message": ""
}
```

- `status`：`done`（WAL 已完全 checkpoint 并截断；空闲时 `after.walBytes=0`）/ `partial`（`PRAGMA wal_checkpoint(TRUNCATE)` 返回 `busy=1`，最多重试 3 次、间隔 100ms 仍被其他连接占用；`message` 说明原因，数据库仍有效，可稍后重试）/ `failed`（checkpoint 异常，`message` 为原因；**不会**让索引失败）。
- `reclaimedBytes = before.totalBytes - after.totalBytes`（实际物理回收，不直接假定等于 WAL 大小）。
- **忙时**（项目正在建索引/重建，或另一条维护在跑）：立即返回 `409 {"error":"project_busy","status":"busy","message":"项目正在执行索引或维护任务，…"}`，不排队等待。插件应把它当作可重试状态（稍后再点，或依赖索引结束时的自动收尾）。
- 同一把项目维护锁：`POST /v1/reindex` 触发全量索引时占锁；增量索引遇到锁被占用会跳过并记录 warn；显式维护遇到锁被占用立刻 409。**CLI 进程（插件后台面板现在用 `--index` 的方式）是独立进程，不共享这把锁**——插件面板应优先走 `/v1/reindex` 与 `/v1/maintenance`（同一 MCP 进程的任务表 + 锁），不要同时对同一项目另起 CLI `--index`。
- MCP 侧等价入口：`Indexer.runMaintenance("checkpoint_truncate")`；控制面面板不需要直接调 MCP 工具。

## 5. 对插件侧的具体行动清单

1. **状态映射**：在现有 `detection` 枚举中补 `scope_changed`、`config_error`；`config_error` 时 `state` 是 `unknown`，必须把 `message` 透出，不能把空结果当“无引用/无调用”。
2. **旧索引**：升级内置核心到 2.5.0 后，2.4.0 及更早建立的索引首次会被识别为 `state:"stale", detection:"legacy"`（格式版本 3）。面板/引导应提示用户做一次完整重建；不要自动把它标成错误。
3. **显示存储信息**：读取并展示 `index_status.storage`（主库、WAL、SHM、总大小、页信息）与 `index_status.maintenance.last`（上次收尾时间、`reclaimedBytes`、`status`）；这些字段在 `/v1/overview` 的每个项目项里也有一份。
4. **加一个“清理 WAL / 压缩数据库”动作**：调用 `POST /v1/maintenance {"action":"checkpoint_truncate"}`；按钮在 `indexing==true` 或 `maintenance.state!="idle"` 时可禁用，收到 `409 project_busy` 时提示稍后重试。优先在项目空闲时手动触发；全量重建后核心已自动收尾，不必重复点。
5. **重建动作统一**：面板的重建优先调用 `POST /v1/reindex`（异步拿 `job_id` 后轮询 `/v1/status`），并与核心共享任务表/锁；不要同时起 CLI `--index` 进程，避免跨进程锁不互斥、重复干活。
6. **配置校验**：插件生成的 `config.yaml` 中 `include_patterns` / `exclude_patterns` 必须是字符串列表；`respect_gitignore` 用布尔的 `true`/`false`。写入 `false` 时提醒用户需要 `reindex`；修改 `.gitignore` 或范围配置后 `detection:"scope_changed"` 是预期行为，引导全量重建一次。
7. **文档/技能**：可补充“项目处于 `scope_changed` / `legacy` / `config_error` 时先重建/修正配置再信任空结果”；`storage`/`maintenance` 为新增只读字段。

## 6. 证据（本地回归）

- 针对性测试：`IndexerMaintenanceTest` 3/3、`IndexControlServerTest` 6/6、`IndexHealthAssessorTest` 9/9、`McpControlPlaneTest` 5/5 全部通过。
- 全量：`mvn -o -q clean test` → `CLASSES=76 TESTS=592 FAILURES=0 ERRORS=0 SKIPPED=0`。
- 打包：`mvn -o -q clean package -DskipTests` → `target/java-code-indexer-2.5.0.jar`；`java -jar target/java-code-indexer-2.5.0.jar --version` → `java-code-indexer v2.5.0`。
- 未提交 git：核心仓改动仍在工作区（含 2.2.0–2.5.0 全部未提交文件），交付物以 `target/java-code-indexer-2.5.0.jar` 为准。
