# JCodeIndex 3.0.0 插件对接说明（dsh-jcodeindex）

核心 3.0.0 新增 MCP 工具档位与 6 个任务型 facade。**默认 `full` 档保持 2.9.0 的全部工具与返回契约不变**；插件 0.9.0 规划为默认以 `core` 档启动并瘦身 SKILL。

> 3.0.1 修订：`jcode_config` 的 `key` 别名已按本文映射生效；非法 `JINDEX_TOOL_PROFILE` 环境变量严格抛 `ConfigException`；facade 末页 `answer` 不再出现“用 next.cursor 继续”。接口契约无其他变化。

## 1. 工具档位 `tool_profile`

- 取值：`full`（默认）或 `core`；其他值在加载配置时抛 `ConfigException`（`config_error`）。
- 配置方式（二选一，环境变量优先）：
  - `config.yaml` 根级 `tool_profile: core`
  - 环境变量 `JINDEX_TOOL_PROFILE=core`
- 不存在 `--tool-profile` CLI 参数。
- `core` 档 `tools/list` 只暴露 6 个 facade；调用任何底层工具（含 `search_code`、`index_status`）返回 `tool_not_available_in_core_profile`。
- `full` 档工具不变：单项目 32 个、多项目 34 个（多 `list_projects` / `search_all_projects`）；在 `full` 档调用 `jcode_*` 返回 `tool_not_available_in_full_profile`。

## 2. core 档 6 个任务型 facade

| 工具 | 参数 | 底层能力 |
|---|---|---|
| `jcode_impact` | `mode` = `references`(默认)/`implementations`/`overrides`/`tests`；`name`（按 mode 自动映射），或显式 `symbol_name`/`symbol_id`/`interface_name`/`method_name`/`class_name` | `find_references`、`find_implementations`、`find_overrides`、`find_related_tests` |
| `jcode_routes` | `query`、`path`、`http_method` | `find_api_routes` |
| `jcode_beans` | `mode` = `dependencies`(默认)/`dependents`/`conditional`/`by_annotation`；`name` 或 `bean_name`/`annotation_name`/`filter`/`config_overrides`/`include_unknown` | `get_bean_dependencies`、`get_bean_dependents`、`find_conditional_beans`、`find_by_annotation` |
| `jcode_config` | `mode` = `trace`(默认)/`bindings`/`audit`；`key` 或 `config_key`/`config_prefix` | `trace_config_key`、`find_config_bindings`、`audit_config_tree` |
| `jcode_audit` | `mode` = `dead_code`(默认)/`half_wired`/`all`；`include_uncertain`、`include_fields`、`export` | `detect_dead_code`（half_wired 额外附带 `config_bound_but_unread_total` 与最多 10 条 `config_bound_but_unread_sample`） |
| `jcode_index` | `mode` = `status`(默认)/`reindex`；`job_id`、`include_fields`、`verbose`、`detail` | `index_status`、`reindex`（异步返回 `job_id`） |

所有 facade 额外接受：`limit`（默认 10，上限 200）、`cursor`、`verbose`（= `detail:"full"`）、`detail`（`brief` 默认 / `full`）、`fields`、`max_result_bytes`，多项目模式另接受 `project`。

## 3. brief 信封

默认 `brief` 只返回固定信封（用带 `serializeNulls` 的 Gson 输出，`next: null` 等字段显式存在）：

```json
{
  "answer": "找到 15 条引用（本页 4 条，用 next.cursor 继续）。",
  "evidence": [
    {"file": "src/main/java/com/example/UserService.java", "line": 42, "symbol": "UserService.load", "kind": "METHOD", "note": "exact"}
  ],
  "next": {"cursor": "eyJ0IjoiamNvZGVfaW1wYWN0IiwibyI6NH0.a1b2c3d4e5f60708"},
  "index": {"state": "fresh", "commit": "abc1234", "head": "abc1234", "committed_line": "索引对应提交 abc1234 vs 当前 HEAD abc1234（干净）", "refreshing": false},
  "truncated": true,
  "report": {"total": 15, "pagination": {"offset": 0, "limit": 10, "returned": 4, "has_more": true, "next_offset": 4, "stop_reason": "limit|byte_budget"}}
}
```

- `evidence`：当前页最多 5 条 `{file,line,symbol,kind,note?}`；`jcode_impact` references 在条目没有 `symbol` 时回退到查询里的符号名。
- `next`：还有下一页时为 `{cursor}`，否则 `null`。`truncated = has_more || stopReason == "byte_budget"`。
- `index`：`state/commit/head/committed_line`，索引进行中时 `refreshing: true`；未知字段为显式 `null`。
- `report`：底层整形结果（`OutputShaper` 输出）的顶层键（如 `total`、`has_more`、`next_offset`、`stop_reason`、`summary` 等），并额外补 `pagination`；`jcode_audit half_wired` 追加 `config_bound_but_unread_total` 与 `config_bound_but_unread_sample`。
- `verbose: true`（或 `detail:"full"`）：在信封之外附上底层完整整形结果的全部字段。

## 4. 游标规则

- `cursor` 是不透明、无状态的 base64url（无填充）编码 JSON `{"t":facade,"o":offset,"q":queryHash}`，不含签名；只能把 `next.cursor` **原样**回传给**同一个 facade、同一组查询参数**。
- 游标绑定 facade 名 + 规范化查询参数哈希（排除 `cursor`/`offset`/`limit`/`page_size`/`verbose`/`detail`/`fields`/`max_result_bytes`）。
- 跨 facade 复用或修改查询参数后复用游标会报错（参数/游标不匹配）；改 `limit`、`detail`、`fields` 等展示参数不改变查询哈希，可用新参数重放同一游标。不要自行构造或解析游标。
- 偏移越界/非法游标报错；到达末页时 `next: null`。

## 5. 插件侧（0.9.0）待办

1. 默认以 `tool_profile: core`（或 `JINDEX_TOOL_PROFILE=core`）启动内置核心；保留用户覆盖为 `full` 的配置通道。
2. SKILL 瘦身为面向 6 个 facade 的决策流程：先 `jcode_index status` 确认就绪，再 `jcode_impact`/`jcode_routes`/`jcode_beans`/`jcode_config`/`jcode_audit`；分页永远透传 `next.cursor`；大量候选用 `jcode_audit export:true`。
3. 渲染层消费信封字段 `answer/evidence/next/index/report/truncated`，不要假设旧的 `result` 平铺字段；`verbose:true` 时才按 `OutputShaper` 平铺字段读取。
4. 对 `tool_not_available_in_core_profile` / `tool_not_available_in_full_profile` / `invalid_fields` / 游标错误给出可读提示。
5. 工具数量/冒烟测试更新为 core 档 6 个工具、full 档 32/34 个工具。

## 6. 兼容性

- `full` 档是默认值：未设置 `tool_profile` 时 `tools/list`、所有既有工具名与字段不变。
- 索引格式仍为 4，无需重建；本版本只涉及配置项、工具面与 facade。
- 先前版本（2.9.0）的对接说明仍然有效。
