# JCodeIndex 2.7.0 插件对接说明（给插件侧 agent）

> 范围：核心仓 `java-code-indexer` 2.7.0（对应插件仓 0.7.4 之后的下一版适配）。
> 索引格式版本仍为 `4`，无新表/迁移；升级只需替换 JAR，但旧索引建议执行一次完整 `reindex` 以写入新的 `worktree_dirty_*` 元数据。
> 工具总数 **33 → 34**（新增 `audit_config_tree`），经 `OutputShaper` 整形的列表工具 **25 → 26**。

## 1. `detect_dead_code`：新增三个独立列表与一个参数

新增布尔参数 `export`（默认 `false`）。`framework_usage[]` 与 `read_write_asymmetry[]` **始终返回**（没有展开开关；实测传 `include_framework_usage` / `include_read_write_asymmetry` 会被忽略，请勿在插件提示或 UI 中暴露这两个不存在的参数）：

| 参数 | 作用 |
|---|---|
| `export` | 把完整未截断报告写到项目根 `.jindexer/exports/dead-code-<yyyyMMdd-HHmmss-SSS>.json` |

响应顶层新增（`framework_usage`、`read_write_asymmetry` 两个数组始终在最终响应中，随 `offset`/`limit` 分页；只有 `uncertain[]` 受 `include_uncertain` 控制折叠）：

- `framework_usage[]`：`category: "framework_or_reflective_usage"`、`confidence: "high"`（正向框架使用归类，不是死代码候选），`reason` 为具体原因码：
  `logback_reflection_setter`、`injected_field`、`record_accessor`、`jackson_accessor`、`lombok_generated_accessor`、`configuration_binding_accessor`、`persistence_accessor`。
  条目结构与 `dead_code[]`/`uncertain[]` 完全同构（`name/qualified_name/kind/file/line/reason/confidence/category/…` + `evidence` + `confidence_reason` + `verify_commands`）。
- `read_write_asymmetry[]`：每个条目代表一个同时有读取型和写入型方法、读取侧有生产调用、写入侧生产调用为 0 的类：
  `class_name`、`qualified_name`、`file`、`line`、`category: "read_write_asymmetry"`、`confidence: "medium"`、`reason: "read_paths_called_but_write_paths_uncalled"`、`confidence_reason`（说明文字）、`write_prod_calls`、`read_prod_calls`、`write_test_calls`、`read_test_calls`、`write_methods[]`/`read_methods[]`（每项 `name`、`qualified_name`、`line`、`method_kind`（`WRITE`/`READ`）、`prod_calls`、`test_calls`、`prod_call_locations` 最多 5 个 `file:line`）、`verify_commands`。**没有 `name`、`evidence`、`prod_refs`、`test_refs` 字段**；它只有生产 `EXACT` AST `CALL` 计数（歧义/未解析/自调用不计），是启发式线索。
- `export`（仅 `export: true` 时出现）：`{ file, relative_path, bytes, lists, hint }`，其中 `file` 为绝对路径，`lists` 为四个列表（`dead_code`、`uncertain`、`framework_usage`、`read_write_asymmetry`）的全量条数。导出文件包含四个**全量**列表（不受 `include_*`/`limit`/`max_result_bytes` 影响），并可含 `summary`、`totals`、`excluded_by`、`usage_status`。导出失败时为 `{ error: "export_failed: …" }`。
- `summary` 新增 `framework_usage_total`、`framework_usage_by_reason { reason: count }`、`read_write_asymmetry_total`。
- 通知 `notice` 文案在 2.7.0 中略有调整，请勿依赖精确文本匹配。

### 引用计数快捷字段在 `evidence` 内

`dead_code[]`、`uncertain[]`、`framework_usage[]` 每项的 `evidence` 新增：

- `prod_refs` = `exact_usages + ambiguous_usages`
- `test_refs` = `test_usages`
- `last_test` = `sample_locations` 中第一条属于测试文件路径的 `"file:line"` 字符串，没有则为 `null`（**不是对象**）

顶层（`dead_code`/`uncertain`/`framework_usage` 每一项）另有：

- `confidence_reason`：按 `reason` 映射的中文说明文案（不是枚举码；不要把 `reason` 与 `confidence_reason` 混用）。
- `verify_commands`：两条 `git grep -n -F '…'`（第二条限定 `'*.java'`）。

`used_only_by_tests` 应展示为 `evidence.prod_refs: 0`、`evidence.test_refs: N`、`evidence.last_test`；不要读取顶层 `prod_refs`。

## 2. 新工具 `audit_config_tree`

- 参数：`project` + 公共输出参数（`offset`、`limit`、`detail`、`fields`、`max_result_bytes`）；无专用参数，无 `export`。
- 返回两个列表（默认已排序/整形，默认 limit 50、最大 200）：
  - `unbound_config_keys[]`：`key`、`normalized_key`、`value`、`config_type`（`YAML`/`PROPERTIES`/`ENV`）、`file`、`line`、`occurrences`、`locations`（最多 10 个 `file:line`）、`confidence: "medium"`、`reason: "no_static_binding_consumer"`、`confidence_reason`、`verify_commands`。
  - `bound_but_unread_fields[]`：`config_key`、`normalized_key`、`field_name`、`binding_type`、`owner_class`、`owner_qualified_name`、`file`、`line`、`getter_names`、`field_prod_reads`、`getter_prod_calls`、`confidence: "medium"`、`reason: "bound_but_no_getter_or_field_read"`、`confidence_reason`、`verify_commands`。
- `summary { distinct_config_keys, bindings_total, configuration_properties_fields, unbound_config_keys_total, unbound_config_keys_returned, bound_but_unread_fields_total, bound_but_unread_fields_returned }`、`coverage`、`notice`。
- 所有条目都是静态 `medium` 候选，限制见 `coverage`（不覆盖 Binder/整体 Map/List 绑定、构造器绑定、SpEL、反射、未索引模块等）。

插件侧需要：在工具注册/提示中暴露该工具，并在结果渲染时区分两类列表、展示 `confidence_reason`/`coverage` 与分页字段；不要在 UI 中把它标成“确定未使用”。

## 3. 索引新鲜度（`index_status` / `health` / 每个工具结果）

新增字段：`index_worktree_digest`、`current_worktree_digest`、`indexed_worktree_dirty_files`、`current_worktree_dirty_files`。

- 记录的提交与当前 `HEAD` 不一致 → `state: "stale"`，消息提示落后于 git HEAD（仍可继续查询，但须提示 `reindex`）。
- 同一 `HEAD` 但工作区脏路径摘要变化 → `state: "stale"`、`detection: "worktree_changed"`。
- 非 git 项目或空索引（0 symbols 且 0 files）时评估器不执行 `git status`，这四个字段为 `null`。
- **返回位置（实测）**：带顶层 `project` 字段的普通查询工具结果顶层附带 `index_commit_line`（如 `索引对应提交 abc1234 vs 当前 HEAD abc1234`）；`index_status` 在 git 工作区顶层返回 worktree 四字段与 `index_commit_line`，非 git 目录时这些字段省略；`health` 顶层没有这些字段，它们位于 `health.project_stats[]` / `health.index_notice` 内。状态类工具（`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`）不走通用 notice 装饰。插件 normalize 应同时兼容顶层与 health 内层；非 git 或空索引时值为 `null`/省略。

## 4. 默认索引范围变化（需要插件提示用户）

- 配置项 `index_non_java_sources`（bool，默认 `false`）：默认不再索引 Kotlin/Scala/Shell，只索引 `.java`、配置文件（`.yml/.yaml/.properties/.env`）与 `pom.xml`/`build.gradle`/`build.gradle.kts`。需要时在 `config.yaml` 设 `true`。
- `ProjectScope` 在 `respect_gitignore: true` 时默认追加排除 `**/innerdoc/**`、`**/tmp/**`、`**/temp/**`、`**/.tmp/**`；`respect_gitignore: false` 时这些默认排除不生效。
- 已有索引需完整 `reindex` 清理被排除文件；`search_code` 工作区文本扫描不受类型限制。

## 5. 升级回归清单（建议插件侧执行）

1. `npm test` 与包检查（插件工具数/协议测试如硬编码 33 需要更新为 34、25 改为 26）。
2. smoke：真实进程启动后调用 `detect_dead_code`（确认默认响应已含 `framework_usage[]` / `read_write_asymmetry[]`，且 schema 中没有 `include_framework_usage` / `include_read_write_asymmetry`）、`audit_config_tree`、`index_status`，检查顶层 `index_commit_line`（非 git 目录会省略）。
3. 替换 `vendor/java-code-indexer-2.7.0.jar` 并更新 `package.json` 版本/说明；运行真实进程 smoke。
