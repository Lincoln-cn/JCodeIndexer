# JCodeIndex 3.4.0 插件对接说明：索引刷新策略归核心

## 背景

旧插件的 `buildOverview` 在轮询到 stale/empty/unknown/error 且无运行中任务时直接调用
`POST /v1/reindex`，核心固定以 `trigger:"control"`、`mode:"full"` 重建（例如重启后对已存在的
项目做无谓全量）。同时插件启动参数固定带 `--no-auto-index-on-start`，使核心的
`auto_index_on_start` / 文件监听 / `auto_refresh` 策略无法按配置生效。

## 3.4.0 契约

- 新端点：`POST /v1/refresh`，body 可选 `{"project":"<name>"}`（空 body 使用核心默认项目）。
  Bearer 校验、错误码、256 KiB body 限制与 `/v1/reindex` 相同；非 POST 返回 405。
- 响应字段：`project`、`trigger:"control_refresh"`、`state`、`detection`、`status`、`decision`、
  `message`；按结果附带 `mode`（`incremental`|`full`）、`changed_files`、`job_id`、`job`、
  `retry_after_ms`。
- `status` 语义：
  | status | 触发条件 | 插件动作 |
  |---|---|---|
  | `accepted` | stale/empty 且 `auto_refresh=true`，提交了后台任务 | 用 `job` 更新项目任务，进入 indexing |
  | `fresh` | 已是 fresh/其他非 stale/empty 且非手动处理态 | 不改状态，不创建任务 |
  | `already_running` | 同项目活动任务复用之，或索引器（文件监听等）正在运行 | 若带 `job` 则关联，继续轮询 |
  | `cooldown` | 同一项目策略刷新冷却窗口内 | 按 `retry_after_ms` 稍后再试，不要自建计时器 |
  | `disabled` | 核心 `auto_refresh=false` | 视为不可自动刷新；不要回退调用 `/v1/reindex` |
  | `manual_attention_required` | `unknown`/`error`/`config_error` | 仅展示提示，交用户处理 |
- 策略：`stale` 且 detection 为 `git_commit_and_mtime`/`worktree_changed`/`mtime` 且有 changed_paths →
  `incremental` 刷新；否则（empty、scope_changed、其他无法定位变更的 stale）→ `full` 重建。
  复用核心 single-flight、15s/项目冷却与 `ReindexJob` 任务表，任务可见于 `index_status`/`/v1/status`。
- `auto_refresh=false` 同时关闭入口 `auto_refresh` 与 `/v1/refresh`（返回 `disabled`）；
  显式 `POST /v1/reindex`、MCP `reindex` 与 `/v1/maintenance` 仍可用。

## 插件需要做的适配（0.7.x → 当前主线）

1. `lib/core-client.js`：新增 `refresh(dataDir, {project})` → `POST /v1/refresh`。
2. `lib/index.js` 的 `buildOverview` 自愈逻辑：发现项目 `state ∈ {stale, empty, unknown, error}` 且没有运行中任务时
   调用 `coreClient.refresh(...)`；将 `reply.status/decision/mode/retry_after_ms/job_id/message` 记录到
   项目的 `autoRepair` 信息；若带回 running 的 `job`，更新 `project.job` 并将项目状态置为 `indexing`。
   删除插件侧 `autoRepairAttempts` 的 60s/2 次计数逻辑，不再调用 `coreClient.reindex`。
3. `launchArgs`：去掉 `--no-auto-index-on-start`（Java 与 native 两种模式），启动自动索引交给核心配置。
4. 更新测试与文档：`test/config.test.mjs`、`test/runtime.test.mjs`、`test/plugin.test.mjs` 中启动参数断言；
   建议新增“stale 项目调用 refresh 而非 reindex / 带 job 时进入 indexing / core 返回 fresh 时不改状态”的回归测试。

## 核心侧本次验证

- `AutoRefreshMcpTest`（10 个用例）与 `IndexControlServerTest`（7 个用例）共 17 个用例通过：
  empty→full 策略刷新、完成后 fresh/noop、`auto_refresh=false`→disabled 不排队；`/v1/refresh` POST-only、
  `project` 透传、空 body 默认项目。
