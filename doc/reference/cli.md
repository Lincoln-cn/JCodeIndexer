# CLI 参考（3.6.x）

> 本文是 [README](../../README.zh-CN.md) 的详细参考附录，对应当前 3.6.x 的 CLI 与离线审计子命令。示例中的版本号请替换为实际使用的版本；历史契约以 [CHANGELOG.md](../../CHANGELOG.md) 为准。

```
java -jar java-code-indexer-VERSION.jar [options]

Options:
  --project-root <path>   Java 项目根目录（默认：当前目录）
  --data-dir <path>       索引数据目录（默认：.jindexer）
  --init                  仅初始化数据库 schema
  --index                 运行索引器（提取符号/引用/调用关系）
  --status                显示索引统计信息
  --search <query>        直接搜索（无需启动 MCP 服务）
  --version               显示版本号
  --help, -h              显示帮助

不带参数 → 启动 MCP 服务（stdio）。
```

### 审计 CLI（audit，3.1.0；3.2.0 扩展）

`audit` 子命令离线运行静态审计，不启动 MCP stdio 服务、不依赖模型会话；它复用 MCP 工具同一服务层与现有 handler（`detect_dead_code`、`audit_config_tree`、`ReadWriteAsymmetryAnalyzer` 等）。它只读取已存在的索引数据库（`<data-dir>/index.db`），不会创建索引也不会触发任何索引构建。

```
java -jar java-code-indexer-3.2.0.jar audit <dead-code|config|half-wired|all> [选项]

选项:
  --project-root <dir>    项目根目录（默认：当前目录；必须已存在）
  --data-dir <dir>        包含 index.db 的数据目录（默认：<project>/.jindexer）
  --format <md|json|both> 报告格式。默认：all → both；其他审计类型 → json
  --out <dir>             报告输出目录（默认：<project>/.jindexer/reports）
  --include-fields        仅死代码审计：把字段也纳入候选（等价 MCP detect_dead_code include_fields=true）
  --help, -h              显示帮助
```

示例：

```powershell
# 死代码 JSON 报告，写到默认目录（<project>/.jindexer/reports/<ts>-dead-code.json）
java -jar java-code-indexer-3.2.0.jar audit dead-code --project-root D:\work\my-app

# 全部审计，同时生成 Markdown 与 JSON，指定输出目录
java -jar java-code-indexer-3.2.0.jar audit all --project-root D:\work\my-app --data-dir D:\work\my-app\.jindexer --format both --out D:\work\reports

# 配置审计，只生成 Markdown
java -jar java-code-indexer-3.2.0.jar audit config --project-root D:\work\my-app --format md
```

审计类型与 MCP 结果对应关系：`dead-code` = `dead_code`（确定为候选的条目）+ `dead_code_uncertain` + `framework_usage`（3.2.0 新增的正向框架/反射使用归类，永不作为死代码候选）；`half-wired` = `read_write_asymmetry` 组件；`config` = `config_unbound` + `config_bound_but_unread`；`all` = dead-code + half-wired + config。不确定条目总是展开（等价 `include_uncertain=true`）；死代码审计默认遵循 `detect_dead_code` 的 `include_fields=false`，可用 `--include-fields` 打开。所有列出的行（含正向的 `framework_usage`）都计入 `findings_total` 与 `by_type`，同时 `summary.framework_usage_total` 单独再给一次计数；`framework_usage` 永不属于死代码候选集合。

报告文件命名为 `<out>/<yyyyMMdd-HHmmss-SSS>-<kind>.{json,md}`（本地时间戳；同时输出两种格式时共用同一前缀）。成功时 stdout 打印一行 JSON 回执 `{ok:true, exit_code:0, kind, format, report_schema_version, files:[...], findings_total, message:""}`，其中 `files` 是已写出的报告绝对路径。失败时 stderr 打印 `[audit] <原因>`（参数错误时附带用法），且非 Markdown 输出时 stdout 还会打印失败回执 `{ok:false, exit_code, error:"index_unavailable"|"audit_failed", message}`。

退出码：

| 退出码 | 含义 |
|--------|------|
| `0` | 报告生成成功 |
| `2` | 参数错误：未知/缺少审计类型、未知参数、选项缺值、非法 `--format`、`--project-root` 不存在，或配置无效（`ConfigException`） |
| `3` | 索引不可用：数据库不存在、索引为空、索引为旧格式（legacy）、AST 用法证据不完整，或无法评估索引状态。不生成报告；错误信息提示先运行 `java -jar java-code-indexer-3.2.0.jar --project-root <dir> --data-dir <dir> --index`（或通过 MCP `initialize`/`reindex`） |
| `1` | 其他运行时错误（例如写报告失败） |

报告 schema（JSON，`report_schema_version: 1`）：

- `metadata` — `tool_version`、`generated_at`（ISO-8601 UTC）、`project_root`、`data_dir`、`git {commit, dirty, dirty_digest, dirty_files}`、`index {state, detection, message, ...}`（索引健康度评估，去掉变更路径列表）。
- `summary` — `findings_total`（列出发现的总数，包含正向的 `framework_usage` 归类，它们不是死代码候选）、`by_type {dead_code, dead_code_uncertain, framework_usage, read_write_asymmetry, config_unbound, config_bound_but_unread}`（只填充本次范围内的类型），以及各审计明细：`dead_code`（MCP `detect_dead_code` 的 summary）、`framework_usage_total`（3.2.0）、`half_wired {components_total}`、`config`（MCP `audit_config_tree` 的 summary）。
- `findings[]` — `{id, type, name, qualified_name, file, line, confidence, reason, verify_commands[], evidence[], details}`；每条候选/目标一项，原始 MCP 条目完整保存在 `details` 中。
- `evidence[]` — 扁平的 `{finding_id, type, file, line, role, location}`，`location` 为 `file:line`（`role` 如 `definition`、`usage_sample`、`write_method`、`read_method`、`prod_call`、`occurrence`）。
- `verify_commands[]` — 汇总所有 finding 的核实命令，去重保序。
- `coverage` — 本次范围内各项：`dead_code {statement, include_fields, include_uncertain, usage_evidence_complete, usages_indexed, ast_usage_version, usage_status}`、`half_wired {statement}`、`config {statement}`（3.2.0 在 `dead_code`/`half_wired` 的 statement 中注明校准后的规则）。
- `limits[]` — 覆盖范围限制与注意事项（始终包含“静态候选不是证明”；索引为 stale 时给出提示）。审计是静态分析：反射、动态代理、SpEL/EL、模板、生成代码与未索引的外部调用方不在覆盖范围内，删除或修改前必须逐条核实。

Markdown 报告包含相同数据，章节为 `摘要`、`发现`、`证据表（file:line）`、`核实命令（全部去重）`、`coverage（覆盖范围）`、`limits（限制）`。stale 索引仍可审计，报告会在 `limits` 中注明状态；建议先 `reindex` 再重新生成。

---
