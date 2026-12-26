# JCodeIndex 3.6.0 插件对接说明：证据可读、审计可分档、否定结论可解释

3.5.0 的 jairouter 实地反馈表明，六 facade 的任务入口、`answer`+`verify`、新鲜度与隐私边界已经顺手，但“线索”到“敢直接使用的结论”之间仍有摩擦。3.6.0 不新增 facade，不改索引格式与数据库 schema；只补足证据和语义，并保持旧参数、旧索引和 full 档兼容。

## 1. `jcode_config(mode:"trace")`：brief 不再丢绑定证据

- `evidence[]` 现在包含命中的配置绑定，字段包括 `file`、`line`、`field_path`、`matched_key`、`match_type`、`match_label`、`field_name`、`binding_type`、`owner_qualified_name`、`signature` 等。`field_path` 只在所属符号是 `FIELD` 时给出，等于该字段符号的完整限定名（如 `com.example.CacheProperties.redis`，不重复拼接字段名）；`Environment` 字面量读取点的所属符号是 `METHOD`，只给 `owner_qualified_name`（方法限定名），不伪造字段路径。brief 不返回底层完整 `bindings[]` 列表，但已命中的证据可见；`verbose:true` 仍可拿完整结果。
- `match_type` 的含义必须按字面使用：
  - `exact`：查询键与绑定键完全相同，是精确叶子键绑定。
  - `parent_prefix`：查询的是子键，实际绑定在父配置对象字段上（例如查 `a.b.c.enabled`，绑定字段是 `a.b.c`）。这是前缀承接线索，**不能据此断言叶子键有独立字段或会被读取**。
  - `child_binding`：查询父键，命中其下子键绑定。
- `report.summary` 提供 `bindings_by_match`、`config_entries_by_match`、`config_entries_returned`、`bindings_returned`。`answer` 直接给出命中类型分布，并在有字段绑定时附 `字段路径示例：<field_path>`。
- `value_reads` 只统计静态可解析的 `@Value("${...}")` 读取点。`value_reads=0` 时 `report.summary.value_reads_note` 与 answer 都注明：仅表示当前静态可解析范围内未发现读取点，不等于配置未被使用/未被读取；配置绑定也不等于字段一定被读取，仍需结合字段用法、grep 或运行态。`environment_reads` 另计。
- 父级承接示例：`config_key="demo.cache.redis.enabled"` 命中测试夹具 `CacheProperties` 的父级 `redis` 字段（`config_key="demo.cache.redis"`，字段路径 `com.example.CacheProperties.redis`）时，brief `evidence` 非空且 `match_type:"parent_prefix"`；`report.summary.value_reads==0` 时带上述说明。

## 2. `jcode_audit`：置信度可解释、可过滤、可分层

每个候选（包括展开的 uncertain）除原有 `confidence`、`confidence_reason` 外，新增：

| 字段 | 说明 |
|---|---|
| `reason_code` / `reason_label` | 稳定的机器原因码及中文释义（如 `public_api_no_internal_usage`、`ambiguous_usage`、`used_only_by_tests`、`text_mention_only`、`usage_index_incomplete`） |
| `review_priority` | 1 高信号优先、2 需确认、3 低信号/框架项 |
| `review_bucket` / `review_label` | 三档可操作分层：`likely_safe_to_delete`（高置信候选，删除前仍须按 verify 复核，不是自动删除保证）、`needs_review`（中置信）、`probably_still_used`（低置信、uncertain 或框架项） |

`report.summary`（以及 `summary_only:true` 时筛入 `counts` 的小型聚合）新增：

- `dead_code_by_reason`、`dead_code_reason_distribution[]`（`reason`、`label`、`count`、`share_pct`）：全部候选原因分布。
- `uncertain_by_reason`、`uncertain_top_reasons[]`（按数量降序、同数按键字典序，最多 5 项）、`uncertain_top_reason_share`（最高原因占比百分比，保留 1 位小数）。
- `filters`（实际生效的 `min_confidence`、可选 `reason`）、`all_candidates_total`、`filtered_out_candidates`、`uncertain_filtered_total`、`uncertain_filtered_out`。

过滤参数：

- `min_confidence`: `low`（默认，全部）/ `medium`（high+medium）/ `high`（仅 high）。非法值明确报错 `invalid_min_confidence: 仅支持 low、medium、high，收到 ...`。
- `reason`: 按稳定原因码精确过滤，例如 `reason:"public_api_no_internal_usage"` 或 `reason:"ambiguous_usage"`。可同时作用于候选与请求展开的 `uncertain`（须同时 `include_uncertain:true`）。
- `summary_only` 的筛选同样影响统计与 `has_more`；需要全量原始清单用原有 `export:true`（导出文件始终未过滤）。
- `jcode_audit(mode:"all", summary_only:true, include_uncertain:false)` 会返回分档原因汇总和 `uncertain_top_reasons`；仅说“全是中置信”时，可按 `reason_code` / `review_priority` 决定下钻对象。

## 3. `jcode_routes`：evidence 带齐路由身份

- `evidence[]` 字段：`http_method`、`full_path`（别名 `path`）、`base_path`、`method_path`、`controller`、`controller_qualified_name`、`java_method`、`handler`（全限定方法名）、`signature`、`parameters`（字符串数组）、`return_type`、`file`、`line`。
- `symbol` 优先为真正的 handler 方法全限定名，`kind` 为 `http_route`；旧索引/解析降级时若不能定位方法，`handler_resolved:false` 且 `note` 明示，不把 DTO/Controller 名伪装成方法。
- 索引侧 `api_routes.symbol_id` 新写入 handler 方法 id；旧索引里的 class symbol_id 通过文件符号行范围回退解析，无需立即重建即可读；重建后写入值正确。

## 4. 零结果与否定证据

以下为 facade 的统一行为，覆盖 `jcode_impact`、`jcode_routes`、`jcode_config`、`jcode_audit` 等返回列表的查询：

- 无命中且 `index.fresh=true`、`negative_claim_safe=true` / `ast_usage_complete=true` 时，`answer` 末尾直接写明：“索引 fresh 且 AST 用法信息完整（negative_claim_safe=true）：本次静态查询零命中，可作为否定证据；动态/反射/运行态仍需用 verify 命令复核。”
- 索引不新鲜时，answer 明示 `negative_claim_safe=false`，零结果不可靠，先查 `jcode_index(status)`；AST 不完整时同样不得作否定结论。即使可作否定证据，也只针对当前静态索引覆盖范围，动态代理、反射、模板、未索引模块仍需 verify 或运行态复核。
- `evidence:[]` 且非 summary_only 时附 `evidence_note`，说明是零命中、本次无 file:line 级证据，请结合 answer/verify/report，而不是让调用方把空数组当成“已证明不存在”。

## 5. `summary_only` 与 cursor

- `summary_only:true` 顶层**只**包含：`answer`、`counts`、`verify`、`next`、`index`、可选 `index_notice`、`truncated`、`expanded:false`、`detail_omitted:true`。不返回 `evidence`、`report`、底层列表或 `pagination`。
- `counts` 是“可展开总账”而非页内计数：`total` 是匹配总数（或底层数值，如引用数），`returned:0`、`expanded:false`、`has_more` 表示是否还有明细可展开、`total_scope:"matched_results"`、`note` 解释如何展开；`truncated` 表示可展开/字节预算造成的截断，而非已返回行被截断。`truncated`/`pagination` 不再出现在 counts。此变更按反馈修正旧版 `summary_only.counts.returned=11,truncated=124` 的误导语义；依赖旧内部计数的调用方应改用 `total/has_more/truncated`。
- `next.cursor` 绑定 facade 名与规范化查询条件哈希。`summary_only`、`verbose`、`detail`、`fields`、`max_result_bytes`、`limit`、`page_size`、`offset`、`cursor` 属于投影/分页控制，不参与查询哈希：`summary_only` 返回的 cursor 去掉 `summary_only` 后从同一 offset 展开第一页；`brief` 翻到下一页/切换 `verbose` 可复用 cursor，不会跳过或重复页。
- 修改 `project`、`name`、`config_key`、`mode`、筛选条件等真正查询条件后复用 cursor，返回明确错误 `cursor 与当前工具或查询条件不匹配，请去掉 cursor 重新查询`（不是空结果）；malformed/不可解码 cursor 同样明确报错。

## 6. 状态文案

`index_commit_line` 的脏文件部分统一语义：

- 无工作区摘要（非 git 或旧索引摘要为 null）：`无脏文件摘要（不适用或未知）`，不输出 `? 个`。
- 有摘要哈希但脏文件计数为 null：`脏文件数未知/摘要 <digest>`。
- 正常：`脏文件 N 个/摘要 <digest>`（N 可为 0）。

## 7. 兼容性与升级

- 新增字段/参数全部向后兼容；既有 `limit`、`cursor`、`verify`、`index`、`negative_claim_safe`、`summary_only` 用法保留，仅修正 summary_only 的误导内部计数和 `? 个` 文案。
- `api_routes.symbol_id` 语义变化只影响新写入/重建索引；旧索引读取兼容。未新增索引格式版本或 schema 迁移。
- `full` 档底层工具保持原有契约；插件 core 档六个 facade 工具名与 `/v1/refresh` 控制面不变。
- 建议升级后对含路由/配置绑定的项目执行一次 `reindex`，以便新写入 handler symbol_id；仅靠旧索引时路由元数据可从文件符号回退获得，但 `api_routes.symbol_id` 仍可能是旧 class id。

## 8. 验收对应

| 反馈 | 3.6.0 验收 |
|---|---|
| P1 brief 丢失已命中的绑定证据 | 父级承接子键的 trace brief 返回非空 `evidence`（含 `file:line` + `field_path`），`match_type=parent_prefix`；精确命中为 `exact`；无读取时 `value_reads_note` 说明覆盖边界 |
| P1 审计不可解释/不可过滤 | 每个候选带稳定 `reason_code`、`reason_label`、`review_bucket`、`review_priority`、`confidence_reason`；summary/counts 有候选与 uncertain 原因分布、top 占比；`min_confidence`、`reason` 生效且非法置信度报明确错误 |
| P2 路由证据缺元数据 | evidence 带 `http_method`、`full_path`、`java_method`、`handler`、`signature`、`parameters`、`return_type`；同 Controller 的 GET/PUT 可由 method+path+handler 区分 |
| P2 否定结论需就地说明 | 零结果 answer 明确“可作为否定证据/不可靠”及 fresh/AST 完整性依据；stale 不声称可作否定证据 |
| P2 summary_only 语义对齐 | 只返回摘要信封；`counts.returned=0`、`expanded=false`、`has_more/total` 明确是可展开账本，并带 `note` 与体积上限约束 |
| P3 状态与 cursor | 未知脏文件数不再输出 `? 个`；`evidence:[]` 有 `evidence_note`；`summary_only→展开` 与 `brief→verbose` 的光标切换可复用，改查询条件返回明确不匹配错误 |

## 9. 验证

- 新增/扩充 `CoreFacadeProfileTest`（23 个用例）：config trace brief 的父键承接证据、完整字段路径不重复、`Environment` 读取点不伪造字段路径与 `value_reads=0` 说明；audit 过滤/原因分布/三档/非法参数；routes 新索引 handler symbol 与 evidence 元数据；summary_only 信封和计数语义；cursor 在 summary_only/verbose 切换与查询变化时的行为；零结果 answer 的 fresh/stale/不完整分支；脏文件数未知文案。
- 核心全量 `mvn -o test`（JDK 21）：`Tests run: 755, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS`；随版本发布的 jar 由 `mvn -o package` 构建。
- 插件侧 1.8.0 已捆绑本核心 jar、更新 SKILL/参考契约/面板提示口径与回归测试并完成最终门禁：`npm test` 141/141、`node scripts/check-package.mjs` 156 项通过、真实内置进程 `npm run smoke` 全通过、基准以最终 JAR 重测；供 jairouter 开发 agent 进行真实复测。真实任务采用率/正确率收益需在现场复测中衡量，本版只保证静态契约与可解释性。
