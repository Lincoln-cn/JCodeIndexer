# JCodeIndex 3.6.1 插件对接说明：把证据省略、父前缀与零结果游标说清楚

3.6.0 在 jairouter 的第二次复测中，配置 trace brief evidence、审计原因码与分档、路由 handler 元数据、否定性结论与 summary_only 总账均已生效。本轮只收尾三处反馈；不新增 facade、参数或配置键，不改变索引格式 4、数据库 schema、full 档契约或 `/v1/refresh`。插件 1.8.1 替换内置 JAR 并更新版本/说明，无需新增客户端逻辑。

## 1. `parent_prefix` 不再说成已命中子键

`jcode_config(mode:"trace", config_key:"…no-such-key")` 若只有父配置对象承接：

- answer 明确写“仅父键前缀承接：未精确命中该子键，未证明该叶子键存在”，并说明配置项/绑定均为父级关联，而不是“找到 1 条结果”。
- 仍保留父键绑定作为线索：`evidence[]` 带 `match_type:"parent_prefix"`、`note` 解释父键前缀承接；`report.summary.parent_prefix_only:true`。
- `bindings_by_match.parent_prefix` 计入承接数量，不宣称叶键存在。若同一结果还含 `exact` 或 `child_binding`，可正常计数，同时保留父前缀承接的边界说明。

`match_type` 仍为 `exact` / `parent_prefix` / `child_binding`。`value_reads=0` 的静态 `@Value` 覆盖说明不变，不能推断配置或字段未使用。

## 2. brief evidence 的紧凑省略必须可见

`jcode_config(mode:"trace")` 同时返回配置项与命中绑定时，同一页面可能超过默认 5 条的 brief evidence 上限。3.6.1 保留紧凑上限，但不静默丢条：

- `evidence_truncated:true`、`evidence_total`（当前页可用证据总数）、`evidence_omitted`（省略条数）、`evidence_note`（说明省略哪些列表、省略数量及 `verbose:true` / `detail:"full"` 可看完整）；
- `report.summary.config_entries_returned` / `bindings_returned` 仍描述底层返回数量；`counts` 仍是可展开总账；
- `truncated` 仍只描述分页/结果字节截断，不把紧凑展示上限误报成数据截断；
- `verbose:true` 或 `detail:"full"` 保留完整的 `config_entries[]` 与 `bindings[]`（例如三条 YAML 配置、三条绑定均可读）。

## 3. `summary_only` / brief 的 cursor 只跟随主匹配集合

旧行为把所有列表的 `has_more` / `truncated` 合并：`jcode_audit(min_confidence:"high", summary_only:true)` 的候选总数为 0、过滤前 129，却因辅助诊断列表非空给出 `has_more:true` 与无法展开主候选的 `next.cursor`。3.6.1 起：

- `jcode_audit` 的候选（`total_candidates`、`dead_code` 等）是主集合；置信度/原因过滤后为 0 时 `has_more:false`、`next:null`、`truncated:false`。`filtered_out_candidates`、`uncertain_filtered_out` 等仍明确说明过滤数量；`framework_usage`、`read_write_asymmetry`、uncertain 仍保留在去掉 `summary_only` 的完整响应中供人工复核。
- `jcode_config(mode:"trace")` 的配置项与绑定共同构成主匹配集合；两者都按同一个合并 offset 分页，只有主集合确有下一页时才给 cursor。其他 facade 以各自主列表为准。
- `next.cursor` 仍绑定查询参数，可跨 summary_only / verbose / 分页投影；`summary_only` 的 `counts.note` 说明是否仍有主结果可展开，以及如何查看被过滤/诊断信息。

## 兼容性与验证

- 仅新增可选披露字段并修正文案、主集合分页；旧调用方仍按 `answer`、`evidence[].file/line`、`next.cursor` 消费。
- 核心全量离线 `mvn -o test`（JDK 21）：**757 tests，0 failures，0 errors，0 skipped，BUILD SUCCESS**；`CoreFacadeProfileTest` **16 tests** 通过，新增覆盖不存在子键的 parent_prefix 措辞、brief 5 条以上省略披露、verbose 完整 3 配置项+3 绑定、filter 后零候选无 cursor/truncated 以及小 `max_result_bytes` 不制造假 cursor。
- 发布产物由核心 3.6.1 源码经 `mvn -o package` 构建，随插件 `dsh-jcodeindex` **1.8.1** 分发；精确字节数、SHA-256 与真实进程验证见插件 CHANGELOG、基准报告与门禁。
- 直接以最终 3.6.1 JAR 对 jairouter 现有真实索引（`fresh` @ `78871b7d`，29,956 符号）做只读探针复核了三处收尾：不存在的 `…cache.redis.no-such-key-jcodeindex-check` 返回 `parent_prefix_only:true` 与“未证明该叶子键存在”；`jairouter.routing.tags-header` 的 3 配置项+3 绑定中 brief 返回 5 条并显式标注 `evidence_truncated:true/evidence_total:6/evidence_omitted:1`；`jcode_audit(min_confidence:"high", summary_only:true)` 返回 `total_candidates:0/all_candidates_total:129/filtered_out_candidates:129/has_more:false/next:null/truncated:false`。探针前后 `index.db` 的大小与修改时间未变；这是对真实数据的直接核验，不是独立 jairouter 开发 agent 的会话复测，仍需用户安排该复测；静态单测与 smoke 也不能代替真实模型采用率或任务成功率评测。
