# MCP 工具与输出协议参考（3.8.x）

> 本文是 [README](../../README.zh-CN.md) 的详细参考附录：core 档 6 个 facade 的现行契约、full 档底层工具表与统一输出协议。新读者先看 README；本文与 README 或 [CHANGELOG.md](../../CHANGELOG.md) 冲突时，以 README / CHANGELOG 为准。
## MCP 工具（full 档 34 个；core 档 6 个任务型 facade）

> 下表为 full 档底层工具概览；core 档 6 个任务型 facade 的完整语义见下方。单项目模式 full 档注册 32 个工具（`list_projects` / `search_all_projects` 仅多项目模式）。

以 MCP 服务模式运行时，Java Code Indexer 提供以下工具：

### 核心档（core，3.0.0）：6 个 answer-first 任务型 facade

自 3.0.0 起，`tool_profile`（`config.yaml` 根级 `tool_profile` 或环境变量 `JINDEX_TOOL_PROFILE`）决定 MCP 暴露的工具面：

**3.3.0 核心 facade 的省 token 默认值（默认收紧，需要时显式放宽）：** facade 的 `limit` 默认降为 **5**（上限 200），brief 响应字节预算默认 `min(服务端 max_result_bytes, 12288)`——显式传 `max_result_bytes` 或 `detail=full`/`verbose=true` 可放宽（`jcode_impact` 的 `precheck`/`changes`/`paths`/`tests` 定制信封使用同一上限规则，`tests` 在字节预算超限时会逐条减页至至少 1 条）。所有 facade 都接受 `summary_only=true`，其现行字段与计数语义见下方 **3.6.1 / 3.7.0 / 3.8.0**。brief 响应带 `verify`（最多 2 条下一步命令：`git grep -n -F '<符号>'` 与 `read <文件>:<行号>`）；`index.fresh` / `index.negative_claim_safe`（重建中或过期时为 false）用于标注否定性结论是否可靠。`full` 档既有 32/34 个工具契约保持不变。

**3.6.1 证据优先与可解释审计（向后兼容；在 3.6.0 上的补丁澄清）：**
- `jcode_config` `trace`：brief 的 `evidence[]` 纳入命中的绑定，带 `file`、`line`、`field_path`、`matched_key`、`match_type`（`exact` / `parent_prefix` / `child_binding`）与可读 `note`；answer 与 `report.summary` 给出 `bindings_by_match`、`value_reads_note`，有字段绑定时 answer 直接附完整字段路径示例。`field_path` 是所属 `FIELD` 符号的完整限定名（如 `com.example.CacheProperties.redis`，不重复字段名）；`Environment` 读取点属于 `METHOD`，只给所属方法限定名，不伪造字段路径。`parent_prefix` 表示查询的是子键、绑定落在父配置对象上，**不是**该叶子键作为独立字段存在的证明。`value_reads=0` 只表示“当前静态可解析范围内未发现 `@Value` 读取点”，不等于配置无人使用或没有被读取。
- `jcode_audit`：每个候选有稳定 `reason_code` / `reason_label`、`review_priority`、`review_bucket`（高置信候选为 `likely_safe_to_delete`，删除前仍须按 verify 复核；中置信为 `needs_review`；低置信/uncertain/framework 为 `probably_still_used`）及人话 `confidence_reason`。`report.summary` / `counts` 含 dead code 与 uncertain 的原因分布、`uncertain_top_reasons`、`uncertain_top_reason_share`、实际过滤条件回显与被过滤数量。可传 `min_confidence: "medium"|"high"` 与/或 `reason: "<稳定原因码>"` 同时过滤候选和已展开的 uncertain；非法置信度返回 `invalid_min_confidence`。
- `jcode_routes`：路由证据带 `http_method`、`full_path`、`java_method`、`handler`、`controller`、`signature`、`parameters`、`return_type`；同一 Controller 的多条路由可按 handler 方法区分，不再共用请求 DTO/类名作为 `symbol`。重建索引后 `api_routes.symbol_id` 指向真正 handler 方法，查询侧仍兼容旧索引。
- 零结果 `answer` 直接写明能否作为否定证据及依据（索引 `fresh` 且 AST 用法信息完整）；索引过期或不完整时明确说明零结果不可靠，请先查 `jcode_index(status)`。
- `summary_only=true`：信封只含 `answer`、`counts`、`verify`、`next`、`index`（可选 `index_notice`）、`truncated`、`expanded:false`、`detail_omitted:true`，不返回 `evidence`、`report` 或明细列表。`counts.returned` 恒为 `0`、`expanded:false`，`has_more` 与 `total` 是“可展开匹配总数”账本，`note` 说明如何展开；`truncated`/`pagination` 不再作为“已返回行被截断”的内部计数出现。小型聚合分布和 `filters` 保留在 counts。`summary_only` 返回的 `next.cursor` 去掉 `summary_only` 后从同一 offset 展开；`summary_only`、`brief`↔`verbose` 等投影切换不使 cursor 失效，改动筛选条件仍返回明确的不匹配错误。`index_commit_line` 改用“无脏文件摘要（不适用或未知）”或“脏文件数未知/摘要 <digest>”，不再输出“? 个”。
- **3.6.1 补丁澄清**：仅由 `parent_prefix` 承接的 trace 结果明确写“未精确命中该子键，也未由子键绑定证实该叶子键存在”，仍保留父键绑定证据与 `parent_prefix_only:true`；不再以“找到”误导为已证实。brief 的 `evidence[]` 仍保留 5 条紧凑上限，但省略时显式给 `evidence_truncated:true`、`evidence_total`、`evidence_omitted`、`evidence_note` 与被省略的列表名，`verbose:true` / `detail:"full"` 保留完整的配置项与绑定列表；`truncated` 只表示分页/结果字节截断，不混同紧凑展示上限。`summary_only` / brief 的 `has_more`、`truncated` 与 `next.cursor` 只描述主匹配集合：`jcode_audit` 候选为 0 时不再因为辅助诊断列表（`framework_usage`、`read_write_asymmetry` 或 uncertain）非空而返回 cursor；被过滤候选看 `filtered_out_candidates` / `uncertain_filtered_out`，查看诊断信息请去掉 `summary_only`。`jcode_config(mode:"trace")` 将配置项与绑定作为一个匹配集合分页。

**3.7.0 传递影响与调用链（`jcode_impact` 新增 `mode:"paths"`，[#17](https://github.com/Lincoln-cn/JCodeIndexer/issues/17)）：**
- 参数：`mode:"paths"`；起点 `name`（方法限定名、唯一后缀、简单名或类名）或 `symbol_id`；`direction` = `callers`（默认，谁调用它）/ `callees`（它调用了谁）/ `both`；`depth` 0–5（默认 3，超过 5 截断到 5，负数返回错误）；`limit` 默认 5、上限 200（每页路径条数）；`cursor`、`summary_only`、`verbose`、`detail`、`max_result_bytes`、`fields`、`project` 沿用统一信封语义。
- 返回路径：`paths[]` 每项 `{root, symbol, depth, confidence, edges:[{from, to, kind, confidence, file, line}]}`；`root` 是起点限定名，`symbol` 是终点；`edges[]` 按 `callers`（叶子→根）或 `callees`（根→叶子）方向有序。`both` 两个方向分别展开。`evidence[]`（≤5 条）取本页各路径最靠近节点的调用点，每条为 `{file, line, symbol, kind:"impact_path", note}`；超过 5 条时带 `evidence_truncated`/`evidence_total`/`evidence_omitted`/`evidence_note`。
- 边类型与置信度：`direct_call`（`exact` = `callee_method` 完整限定名在索引中命中；`inferred` = 接收者 `scope` 是当前类的字段，按字段声明类型解析，含 `this` / `this.field`；`name_only` = 简单名唯一候选）；`interface_impl`（接口/抽象父类型方法 → 实现类/子类同名方法，`inferred`，按同名 + 参数类型匹配）；`override`（父类方法 → 子类重写，`inferred`，同上）。置信度取整条路径上最低的边：`exact` > `inferred` > `name_only`。
- 诊断：`cycles[]` 每项 `{symbols, edges}`（调用环/自调用终止遍历并记录）；`unresolved[]` 每项 `{from, name, reason, candidates, file, line}`，`reason` = `ambiguous` / `unresolved`，不静默断链；`risks[]` 为文本提示（仅 name_only 边、含 inferred 边、截断、索引非 fresh、静态边界等）；`entry_points[]`（仅 `callers` / `both`）把结果页可达节点归类为 `{kind, node, symbol, detail, file, line}`，`kind` 取 `http_route`（命中现有 `api_routes.symbol_id`，`detail` 为 `"METHOD path"`）、`scheduled`（`@Scheduled`/`@Schedules`）、`event_listener`（`@EventListener`/`@TransactionalEventListener`）、`messaging_listener`（`@KafkaListener`、`@RabbitListener`、`@JmsListener`、`@StreamListener`、`@ServiceActivator`、`@MessageMapping`、`@SubscribeMapping`）、`test`（`test_mappings` 关联测试类，`symbol` 为测试类名，`detail` 为 `"test_mappings:<mappingType>"`，`line` 为 0）；注解类的入口 `detail` 为 `@注解名`。
- 预算与截断：每次分析最多扩展 200 个节点；超过节点预算置 `node_budget_hit:true`，到达 `depth` 的节点置 `depth_limited:true`；仅 `depth_limited` 为真时顶层附 `boundary_nodes`（深度边界节点限定名的字符串数组）；`node_budget_hit` 不发节点列表，由 `counts`/`report`/`risks` 说明。分页截断、节点预算截断或 brief 字节预算截断时 `truncated:true` 并给出 `truncated_reason`（`limit` / `node_budget` / `depth_limit` / `byte_budget` 或空串）。`counts` 含 `total`、`returned`、`has_more`、`roots_count`、`paths_total`、`paths_returned`、`direction`、`depth`、`edges`、`exact_edges`、`inferred_edges`、`name_only_edges`、`unresolved`、`cycles`、`entry_points`、`boundary_nodes`、`node_budget`、`node_budget_hit`、`depth_limited`；`report` 含 `offset`、`limit`、`returned`、`total`、`has_more`、`next_offset`、`stop_reason`、`truncated_reason`、`node_budget_hit`、`depth_limited`、`boundary_nodes_count`、`cycles_total`、`unresolved_total`、`entry_points_total`。
- `summary_only=true` 返回统一摘要信封（`answer`、`counts`、`risks`、`verify`、`next`、`index`，`counts.returned=0`、`paths_returned=0`、`expanded:false`、`detail_omitted:true`），`next.cursor` 去掉 `summary_only` 后从同一 offset 展开同页；`verbose`/`detail` 参数按统一签名接受，但 `paths` 使用定制信封、不额外返回底层原始列表。`verify` 最多 2 条：起点解析为方法时给对方法简单名的 `git grep -n -F '<simpleName>'`，以及首个命中 evidence 的 `read <file>:<line>`。
- 边界：基于索引内 `calls` 表的名称级边与字段声明类型推断，**不启用** JavaParser 符号求解器；参数/局部变量/链式/表达式接收者不做类型解析；反射、动态代理、字符串/SpEL/配置驱动调用与容器事件总线不产生边；重载共用同一方法限定名节点；跨模块或未索引源码不在图内。零结果沿用 facade 的否定性结论策略（仅当索引 `fresh` 且 AST 用法完整时可作否定证据）；`paths` 是索引内有名调用的有界子图，不是完整调用图。

**3.8.0 最小测试选择（`jcode_impact mode:"tests"` 原地升级，破坏性变更，[#18](https://github.com/Lincoln-cn/JCodeIndexer/issues/18)）：**
- 输入：`name`（变更方法/类；方法限定名、唯一后缀、简单名或类名）与/或 `files[]`（相对路径；整文件视为改动），或由 `base`（默认 `HEAD`，此时与工作区含未跟踪新文件比较）与可选 `head`（给定时只比较两个提交的 diff）指定的 git diff。`depth` 0–5（默认 3，超过截到 5，负数报错）；`max_changes` 1–50（默认 20，超过截到 50）；`limit`（默认 5，上限 200）、`cursor`、`summary_only`、`verbose`、`detail`、`max_result_bytes`、`fields`、`project` 沿用统一信封语义。`files[]` 与 `name` 可同时给出（取并集）。行级定位用 `git diff -U0`，改动行与索引内方法行区间相交即命中；纯删除 hunk 或无法定位时按整文件保守处理；未跟踪新文件整文件为改动；超过 `max_changes` 截断并置 `changes_truncated`。
- **不再接受**旧 `tests` 参数 `class_name` / `symbol_name` / `interface_name` / `method_name` / `symbol_id`（非 null 即明确报错）与 `direction`（`tests` 固定沿调用者方向，从测试走向改动）；旧 `related_tests` 兼容字段移除。底层 `find_related_tests` 工具仍在 full 档保留，但 core facade 的 `tests` 自 3.8.0 起不再调用它。
- 强关联与弱候选：方法级改动沿与 `paths` 相同的有界调用图倒向（测试 → 被测方法）寻找 JUnit 测试；只识别 Java 方法上的 JUnit 4/5 测试注解 `@Test` / `@ParameterizedTest` / `@RepeatedTest` / `@TestFactory` / `@TestTemplate`。仅路径边最低置信度为 `exact` 或 `inferred` 的测试进入 `tests[]`；`name_only` 路径与测试类名 `NAME_PATTERN` 映射只进入 `weak_candidates[]`（不计入强关联，也不作为关联证据）。字段/类级改动不进调用图，只可能成为 `weak_candidates`（`name_pattern`）或 `no_test_found`。
- `tests[]` 每项 `{test, test_class, method, file, line, selector, bucket, confidence, depth, covers[]}`：`bucket` 取 `direct`（≤1 跳）或 `transitive`；`selector` 为 `testClass#method`；`covers[]` 每个被该测试覆盖的改动符号一项，含 `changed_symbol`、`bucket`、`confidence`、`depth`、`reason`（可读调用路径）与 `edges[]`（与 `paths` 同构的 `{from,to,kind,confidence,file,line}`）。排序：`direct` 先于 `transitive`，置信度高者先，`depth` 小者先，再按名称。
- `changes[]` 每项 `{symbol, kind, file, line, status}`（方法变更另有 `covered_by_tests`）；`status` 取 `covered`（至少一个强关联测试覆盖）/ `weak_only`（仅有弱候选）/ `no_test_found`。`weak_candidates[]` 两类：`bucket:"name_only_path"` 带 `test`、`test_class`、`method`、`file`、`line`、`changed_symbol`、`confidence:"name_only"`、`depth`、`reason`、`edges[]`；`bucket:"name_pattern"` 带 `test_class`、`source_class`、`mapping_type:"NAME_PATTERN"`、`file`（来自既有 `test_mappings` 映射表）。弱候选总数超过 200 截断（见 `counts.weak_candidates_total`，`truncated_reason:"weak_candidates_truncated"`）。
- `suggested_commands[]` 每项 `{tool, command, executed:false, covers_tests}`，仅是建议，从不执行：依据构建文件识别 Maven（`mvn -Dtest=Class#m1+m2,Class2#m3 test`）或 Gradle（`gradle test --tests "Class.method" ...`）；未识别构建工具时不生成命令并在 `risks` 说明；强关联测试超过 50 个时不生成单条命令并说明请按 `tests[].selector` 分批运行（每次 ≤50 个）。
- 零强关联时 `answer` 明确写「未发现与这些改动关联的测试，不能据此跳过测试。」；没有可分析的变更符号、或索引非 `fresh` 时同样明说，并说明判断仅基于索引内静态调用路径与测试名映射，不推断 MockMvc 路由字符串、配置键、Bean 名称等语义关联。`risks[]` 始终包含静态调用图、仅识别 JUnit 4/5 注解、不推断路由/配置键/Bean 名称、字段与类级改动不进调用图等边界文案；并视情况给出 `name_only` 数、`inferred` 边/覆盖数、变更截断、节点预算用尽、`depth` 截断、弱候选截断、索引非 fresh、无变更符号等提示及分析器 notes。
- `evidence[]`（≤5 条）取本页各强关联测试覆盖路径最靠近改动的调用点 `{file, line, symbol, kind:"impact_test_path", note}`；改动本身就是测试方法时使用测试自身位置（note 标注「变更的测试方法本身」）；超过 5 条带 `evidence_truncated` / `evidence_total` / `evidence_omitted` / `evidence_note`；为空带 `evidence_note`。`verify` 最多 2 条：首个方法改动的 `git grep -n -F '<simpleName>'` 与首个证据位置 `read <file>:<line>`。
- 分页、截断与摘要：`total = tests.size()`；默认每页 5 条、上限 200；brief 字节预算默认 `min(服务端 max_result_bytes, 12288)`（显式 `max_result_bytes` ≥1024 生效），可能把本页条数减到至少 1 条。`next.cursor` 绑定 facade 名与规范化查询参数哈希（`summary_only` / `verbose` / `detail` / `fields` 等展示参数不改变查询哈希）；`summary_only` 下 `counts.returned=0`、`tests_returned=0`、`weak_candidates_returned=0`，`has_more` 与 `total` 为强关联测试可展开总数；去掉 `summary_only` 后用同一 cursor 从同一 offset 展开同页。`truncated_reason` 优先级：`byte_budget` > `limit` > `changes_truncated` > `node_budget` > `depth_limit` > `weak_candidates_truncated` > 空串。`truncated` 为 true 当任一：还有下一页、字节预算截停、变更列表截断、节点预算用尽、深度边界或弱候选截断。
- `summary_only=true` 的信封字段：`answer`、`counts`、`risks`、`verify`、`next`、`index`（可选 `index_notice`）、`truncated`、`truncated_reason`、`expanded:false`、`detail_omitted:true`；不返回 `evidence` / `tests` / `changes` / `weak_candidates` / `suggested_commands` / `boundary_nodes` / `report`。`verbose:true` / `detail:"full"` 接受但不额外返回底层原始列表（`tests` 使用定制信封）。`counts` 字段：`total`、`returned`、`has_more`、`tests_total`、`tests_returned`、`direct`、`transitive`、`weak_candidates_total`、`weak_candidates_returned`、`changes_total`、`changes_listed`、`changes_truncated`、`covered_changes`、`weak_only_changes`、`uncovered_changes`、`depth_limited`、`node_budget`（200）、`node_budget_hit`、`boundary_nodes`。`report`（仅非摘要信封）：`offset`、`limit`、`returned`、`total`、`has_more`、`next_offset`、`stop_reason`（`limit` / `byte_budget` / `last_page`）、`truncated_reason`、`node_budget_hit`、`depth_limited`、`changes_total`、`changes_listed`、`changes_truncated`、`weak_candidates_total`、`suggested_commands_count`。
- 预算与边界：与 `paths` 共用每次分析最多扩展 200 个节点的预算与 `depth` 0–5；仅 `depth_limited` 为真时顶层附 `boundary_nodes`（深度边界节点限定名的字符串数组；`node_budget_hit` 时不发节点列表）；越界参数或已废弃参数返回 JSON-RPC 错误（message 以 `jcode_impact tests` 开头）。`tests` 是索引内静态调用路径 + 测试名映射给出的**建议**范围，不是测试执行器，也不是覆盖率报告；解析器不启用符号求解器，动态调用/反射/跨模块不在图内。

- `full`（默认）：下表的既有工具保持不变（单项目 32 个；多项目额外有 `list_projects` / `search_all_projects`，共 34 个）。full 档调用任何 `jcode_*` 返回 `tool_not_available_in_full_profile`。
- `core`：`tools/list` 只暴露 6 个任务型 facade；调用既有工具（包括 `search_code`）返回 `tool_not_available_in_core_profile`。

| Facade | `mode` | 底层工具 |
|---|---|---|
| `jcode_impact` | `references`（默认）/ `implementations` / `overrides` / `tests`（3.8.0 原地升级）/ `precheck` / `changes` / `paths`（3.7.0） | `find_references` / `find_implementations` / `find_overrides`（`tests`、`precheck`、`changes`、`paths` 为 facade 聚合模式；`tests` 自 3.8.0 起不再走 `find_related_tests`） |
| `jcode_routes` | 无 mode（列表/定位） | `find_api_routes` |
| `jcode_beans` | `dependencies`（默认）/ `dependents` / `conditional` / `by_annotation` | `get_bean_dependencies` / `get_bean_dependents` / `find_conditional_beans` / `find_by_annotation` |
| `jcode_config` | `trace`（默认）/ `bindings` / `audit` | `trace_config_key` / `find_config_bindings` / `audit_config_tree` |
| `jcode_audit` | `dead_code`（默认）/ `half_wired` / `all` | `detect_dead_code`（`half_wired` 额外附 `audit_config_tree` 未读字段计数） |
| `jcode_index` | `status`（默认）/ `reindex` | `index_status` / `reindex`（异步，返回 `job_id`） |

每个 facade 都接受 `limit`（默认 5，3.3.0 起）、不透明 `cursor`、`verbose`、`detail`（默认 `brief`，可选 `full`）、`max_result_bytes`、`fields` 与多项目 `project`；模式专属参数（`name`、`symbol_name`、`bean_name`、`config_key`、`http_method`、`include_uncertain`、`export` 等）与底层工具同名同义。

默认 `brief` 响应为固定信封：`answer`（一句话结论）、`evidence`（当前页最多 5 条 `{file,line,symbol,kind,note?}`）、`next`（`{"cursor":"…"}` 或 `null`）、`index`（`{state,commit,head,committed_line,refreshing?}`）、`truncated`（还有下一页或被字节预算截停时为 true）、`report`（`summary`/`total`/`pagination` 等摘要）。把 `next.cursor` 原样、配合**相同查询参数**回传即可取下一页；cursor 绑定 facade 名与规范化查询参数的哈希，换工具或改筛选条件会被拒绝。`verbose: true`（或 `detail: "full"`）在信封字段之外额外返回完整底层整形结果（列表、分页与 summary）。`jcode_audit` 的 `half_wired` 模式列出读写不对称组件，并在 `report` 附带 `config_bound_but_unread_total` 与最多 10 条样本。`jcode_index` 主要给 UI/自动化：`status` 把原始索引状态放进 `report`（同时带信封与 `index.committed_line`），`reindex` 异步返回 `job_id`。
| 工具 | 说明 |
|------|------|
| `find_symbol` | 按名称查找符号（类/方法/字段），支持 `*` 通配符 |
| `find_references` | 查找符号引用并给证据：索引格式 4 由 `symbol_usages` AST 用法在查询时解析，每条引用带 `ref_kind`、`receiver_type`、`arg_count`、`caller_symbol`、`resolution`（`exact`/`ambiguous`）、`basis` 与 `scope`（`production`/`test`）；重载按 receiver 类型与参数个数收窄。旧索引回退到名称级 `code_references`（`evidence_mode: "code_references"` + `notice`） |
| `get_call_graph` | 方法调用图 — 调用者、被调用者、或双向。支持 `filter`（all/project/jdk）和 `limit` 参数 |
| `search_code` | 搜索已索引符号/代码块 **与工作区文本文件**（默认 `source:"all"`，索引为空也能搜）：子串/通配/正则、`include`/`exclude`、`offset`/`limit` 分页、`file:line` + `column`、`scope`、`by_scope`、`sources`、`workspace_scan` 扫描统计 |
| `get_file_info` | 文件详情：符号（含 qualified_name）、代码块、调用关系 |
| `search_config` | 搜索配置文件（YAML / Properties / .env） |
| `find_dependencies` | 搜索项目依赖（Maven / Gradle） |
| `health` | 服务器健康检查，返回状态、统计信息与每个项目的索引就绪度（`state`、`indexing`、`notice`、`index_notice`），顶层含 `ready_projects` / `empty_projects` / `stale_projects` / `indexing_projects` |
| `list_projects` | 列出项目及其就绪度字段，顶层含 `ready` / `not_ready`（仅多项目模式） |
| `search_all_projects` | 与 `search_code` 同引擎、同结果结构的跨项目检索（多项目模式）；未就绪项目在自己条目上带 `index_notice`，单项目失败进入 `errors` |
| `find_implementations` | 查找接口的所有实现类 |
| `find_overrides` | 查找方法的所有重写 |
| `find_usages` | 查找字段的所有使用位置 |
| `find_annotations` | 查找符号的所有注解 |
| `find_by_annotation` | 查找带特定注解的符号 |
| `find_api_routes` | 查找 API 路由映射（URL → Controller 方法） |
| `find_route` | 根据 HTTP 方法 + URL 路径查找 Controller 方法 |
| `get_type_hierarchy` | 获取完整的类继承层次结构 |
| `get_bean_dependencies` | 查找 Bean 的依赖（它依赖哪些 Bean） |
| `get_bean_dependents` | 查找依赖该 Bean 的其他 Bean |
| `find_related_tests` | 查找与源代码相关的测试类（full 档底层工具；core facade 的 `jcode_impact mode:"tests"` 自 3.8.0 起改用独立测试选择分析器，不再调用此工具） |
| `reindex` | 在后台触发完整重建索引，立即返回 `status=accepted` 与 `job_id`（不会因全量索引耗时触发 MCP 超时）；任务对象的 `errors`/`warnings`/`ast_usage_pending_files` 报告 Java 解析错误、非 Java 告警与 AST 用法待重试文件 |
| `index_status` | 获取当前索引状态与统计信息；支持 `job_id`，返回新鲜度（`last_indexed_commit` / `head_commit` / `changed_files` / `state`）、AST 用法证据完整性（`ast_usage_version` / `ast_usage_expected_version` / `ast_usage_complete` / `ast_usage_pending_files` / `ast_usage_pending_sample`）与后台任务进度 |
| `search_symbols` | 高级符号搜索，支持类型/注解过滤 |
| `get_code_metrics` | 获取类的代码度量（代码行数、方法/字段数量） |
| `list_modules` | 列出自动发现的所有子模块（auto_discover 模式） |
| `find_bean_sources` | 查找 Bean 的定义位置（@Bean 方法） |
| `find_config_bindings` | 按前缀查找配置绑定：`@ConfigurationProperties` 字段、`@Value` 与 `Environment` 读取点 |
| `find_conditional_beans` | 列出带条件注解的 Bean 候选，按 `config_overrides` 静态评估 `@ConditionalOnProperty` → `present` / `absent` / `unknown`；默认把 `unknown` 折叠为计数，传 `include_unknown: true` 展开明细 |
| `trace_config_key` | 端到端追踪单个配置键：YAML/Properties/.env 定义 → 绑定字段 / `@Value` / `Environment` 读取点（`file:line`） |
| `complexity_report` | 获取代码复杂度报告（圈复杂度、认知复杂度） |
| `detect_dead_code` | 基于证据的审计报告：`dead_code[]` 只收录无正向且无歧义证据的符号；`uncertain[]`（默认折叠）收录歧义/仅测试/注解字符串/仅文本/仅自引用/索引不完整；**`framework_usage[]`（2.7.0 新增，始终返回）** 单列框架或反射使用（Logback XML setter、`@Autowired` 字段、record/Jackson/Lombok 访问器、配置绑定 setter），`category: "framework_or_reflective_usage"`、`confidence: "high"`、`reason` 为具体原因码；**`read_write_asymmetry[]`（始终返回）** 单列半接线组件。每项含 `confidence_reason`、`verify_commands` 与证据计数（`evidence.prod_refs`、`evidence.test_refs`、`evidence.last_test`）。支持 `include_uncertain`、`include_fields`、`export` 与统一输出参数 |
| `audit_config_tree` | 2.7.0 新增。配置树审计：`unbound_config_keys[]`（已定义但无任何 `@ConfigurationProperties`/`@Value`/`Environment` 消费的键）与 `bound_but_unread_fields[]`（已绑定但生产读取点为零的字段）。等价 `NoUnboundElementsBindHandler` 的静态版，限制见说明 |
| `find_circular_deps` | 检测类间的循环依赖 |

### 统一输出协议（分页、detail、字段投影）

26 个返回列表的 MCP 工具都经过同一个输出整形器（`OutputShaper`），调用方不需要为每个工具写分页逻辑。`search_code` 保留自己的 `offset`/`limit` 切片，只额外获得顶层 `pagination`；`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects` 与返回单个对象的 `find_route` 原样返回。

公共可选参数（会注入对应工具的 schema）：

| 参数 | 含义 |
|------|------|
| `offset` | 从 0 开始的起始位置，默认 `0`；非法或负数返回可读错误 `参数无效: offset …` |
| `limit` | 每页条数，按工具取默认值（多数为 20–50，`get_file_info` 200，`find_conditional_beans` 100）并钳制到 `max`；被钳制时返回 `limit_clamped: true`。`detect_dead_code` 上限为 500。非正数或非整数返回 `参数无效: limit …` |
| `detail` | `compact`（默认）把整形列表项中名为 `context`/`content` 的超长字符串截为 160 字符并标记 `context_truncated: true`，同时根据 `notice`/`coverage` 文本生成 `hint_codes`（`index_empty`、`legacy_index`、`indexing`、`coverage_limited`、`name_based_match`、`see_notice`）；`full` 返回原值且不生成 `hint_codes`。不作用于 `search_code` |
| `fields` | 字段白名单，可为字符串数组或逗号分隔字符串，如 `fields: "name,file,line,confidence"`。身份字段（`id`、`name`、`qualified_name`、`file`、`line`、`from_file`、`from_line`、`method`、`config_key`、`field_name`、`http_method`、`path`）始终保留；未知字段直接报 `invalid_fields: …` 并列出可用字段。不作用于 `search_code` |
| `max_result_bytes` | 投影后列表项的序列化 UTF-8 字节软上限；默认取 `config.yaml` 根级 `max_result_bytes`（未配置时 `32768`，加载时钳制到 `1024..524288`）。单次传参必须是 `1024..524288` 的整数，越界返回可读错误。每页每个列表至少返回一条，不会原地卡死。不作用于 `search_code` |

返回契约：

- **单列表工具**：顶层返回 `total`、`offset`、`limit`、`returned`、`has_more`、`next_offset`、`stop_reason`（被钳制时另含 `limit_clamped: true`）。`has_more` 为 `true` 时把 `next_offset` 作为下一次的 `offset`；最后一页 `has_more: false`、`next_offset: null`、`stop_reason: null`。否则 `stop_reason` 为 `limit`（按条数还有下一页）或 `byte_budget`（被 `max_result_bytes` 截停）。
- **多列表工具**：`get_call_graph`（`callers`/`callees`）、`detect_dead_code`（`dead_code`，展开时另有 `uncertain`、`framework_usage`、`read_write_asymmetry`）、`audit_config_tree`（`unbound_config_keys`/`bound_but_unread_fields`）、`trace_config_key`（`config_entries`/`bindings`）、`get_file_info`、`get_type_hierarchy` 顶层同样有上述字段；顶层 `next_offset` = `offset` + 仍有后续数据的列表中最小推进量，避免被字节预算截断的列表被跳过；顶层 `has_more` 表示任一列表还有后续，`stop_reason` 只要任一列表因预算截停即为 `byte_budget`，否则为 `limit`。此外还返回 `pagination: { <list>: { offset, limit, total, returned, has_more, next_offset, stop_reason } }`，每个 active 列表一项。
- `search_code` 的 `pagination { symbols, chunks, matches }` 含同样的分项字段，顶层另有 `has_more`、`stop_reason`、`limit_clamped`、`hint_codes`。
- `total` 保持工具原有语义：单列表为分页前完整结果条数；`get_call_graph` 为 callers + callees；`detect_dead_code` 为 `dead_code[]` 候选数（**不含** uncertain，其数量在 `summary.uncertain_total`）；其他多列表工具为 active 列表 `total` 之和。`pagination.<list>.total` 始终是该列表自身全量条数。
- `summary.returned`/`summary.truncated` 描述第一个列表（`detect_dead_code` 为 `dead_code`）的当前页：`truncated = max(0, total_candidates - offset - returned)`，即本页之外还未返回的 `dead_code[]` 候选数。`trace_config_key` 的 `config_entries_returned`/`bindings_returned` 按当前页重算。对 `detect_dead_code`，`total`、`summary.total_candidates`、`summary.returned`、`summary.truncated` 都只统计 `dead_code[]`；uncertain 使用独立的 `summary.uncertain_total`/`summary.uncertain_by_reason` 计数，展开时另有 `pagination.uncertain`。
- `detail` 与 `fields` 在分页之后生效，不改变 `total`/`returned`/`has_more`。
- `find_conditional_beans` 的 `present`/`absent`/`unknown` 名称数组按当前页 `beans[]` 重新生成；`summary.unknown_total`/`unknown_folded` 仍为全量计数。

### find_references 说明（AST 用法证据）

`find_references` 回答“这个方法、字段或类型在哪里被使用”。索引格式 4 起证据来自 `symbol_usages`：解析 Java 源码时由 `SymbolUsageExtractor` 逐文件写出的 AST 用法表；查询时由 `UsageResolver` 在内存中重算“这条用法是否指向该符号”，它不是预先固化的调用边。

- **目标选择**：传 `symbol_id` 精确定位符号（重载首选，`find_symbol` 结果中有 `id`）；或传 `symbol_name` 按简单名/全限定名的子串或 `*` 通配匹配。`symbols_matched[]` 列出所有匹配符号（`id/name/qualified_name/kind/file/line`），每条 `references[]` 带 `symbol_id` 与 `target`（目标全限定名）。一个名称命中多个重载时，每个被命中的符号分别列出其引用；歧义用法按重载分别计入。
- **引用字段**：`id`、`symbol_id`、`target`、`from_file`、`from_line`、`ref_kind`（`CALL`/`METHOD_REF`/`FIELD_ACCESS`/`NAME_USE`/`TYPE_USE`/`CTOR`/`ANNOTATION`）、`ref_name`、`qualifier`、`receiver_type`（能静态推断时的 receiver/owner 类型）、`arg_count`、`caller_symbol`（lambda 内的用法归属外层方法）、`context`、`resolution`（`exact`/`ambiguous`）、`ambiguous`、`basis`、`scope`（`production`/`test`）。
- **解析规则**：receiver 为 `this`/`super`/裸名时从外层类型及其父类/接口查找成员；类型明确的局部变量/字段/方法返回/类名 receiver 将候选收窄到该类型层次；再用参数个数区分重载。receiver 类型未知或属于索引外的外部类型时退化为“名称 + 参数个数”：唯一候选为 `exact`（`basis: "exact_by_unique_name"`），多个候选为 `ambiguous`（`basis: "same_name_multiple_candidates"`）。receiver 是项目内已知类型但其层次中不存在该成员时记为 `external`（`no_member_in_receiver_type_closure`），不制造同名歧义。
- **接口/父类分派展开（P2）**：当 receiver 解析到项目内类型且命中的是可覆盖方法时，解析器会把目标展开到所有已索引子类型（沿 `extends`/`implements` 传递，泛型父类名做归一化）中同名同参数个数的覆盖方法。展开后的这条用法对声明方法与每个覆盖方法都记为 `exact`，并在 `basis` 末尾追加 `subtype_dispatch`（如 `receiver_type+subtype_dispatch`）。正因如此，经接口类型 DI 字段或参数发出的调用（如 `Greeter greeter; greeter.greet("x")`）才能给 `GreeterImpl.greet` 提供使用证据。展开是静态启发式：子类型中同名同参数个数的方法被视作覆盖，子类型只包含索引内类型。`super` 限定调用（`super.ping()`/`super::ping`）在 receiver 解析之前单独处理，只指向父类型方法（`basis: "super_type"`），绝不会被子类覆盖方法分掉证据。未知或外部父类型被忽略而不报错。
- **顶层字段**：`symbols_matched[]`、`references[]`、`total`、`exact_count`、`ambiguous_count`、`unresolved_same_name_usages`、`usages_indexed`、`evidence_mode` 与 `notice`。格式 4 索引的 `evidence_mode` 为 `"symbol_usages"`。**`ambiguous` 不是已使用的证明**：它表示多个同名候选中至少一个可能接收该调用；只有 `exact` 是正向证据。
- **旧索引回退**：没有 `symbol_usages` 时回退到存储的名称级 `code_references`，返回 `evidence_mode: "code_references"` 与 `notice`；该模式无法区分重载，也不区分生产/测试，`symbol_name` 查询沿用其原有 `limit` 行为。
- **覆盖边界**：只覆盖已索引文件里静态可见的 Java 结构。反射、`MethodHandle`、动态代理/SpEL、字节码生成、指向外部 jar 的调用、被 gitignore/未索引路径中的用法，以及无法推断 receiver 类型的用法不可见或退化为名称级匹配（如上）。`unresolved_same_name_usages > 0` 时不能据此断言某符号未被使用。
- 分页使用下文统一输出协议的 `offset`/`limit`/`detail`/`fields`/`max_result_bytes`。

### get_call_graph 参数

```json
{
  "method_name": "com.example.Service.save",
  "direction": "both",           // "callers" | "callees" | "both"
  "filter": "project",           // "all" | "project" | "jdk"
  "limit": 50                    // 每个方向的最大返回数
}
```

### get_call_graph callee 类型推断

对于无法解析的方法调用，系统会自动推断其类型并返回 `type` 字段：

| type 值 | 说明 |
|---------|------|
| `JDK` | JDK 标准库方法 |
| `VARIABLE_METHOD` | 变量方法调用 |
| `STATIC_METHOD` | 静态方法调用 |
| `OPTIONAL` | Optional 操作 |
| `STREAM` | Stream 操作 |
| `RECORD_ACCESSOR` | Record 访问器 |
| `UNKNOWN` | 无法推断 |

### detect_dead_code 说明（摘要）

- 返回的是**候选清单**而非确定性结论，问题定义为“在已索引的 Java 源码里找不到任何正向使用证据的符号”。参数：`limit`（默认 50，上限 500）、`offset`、`include_fields`（默认 `false`）、`include_uncertain`（默认 `false`）、`export`（布尔，默认 `false`）、`detail`、`fields`、`max_result_bytes` 及多项目模式的 `project`。`framework_usage[]` 与 `read_write_asymmetry[]` 始终返回（随 `offset`/`limit` 分页），没有展开开关；只有 `uncertain[]` 由 `include_uncertain` 折叠。
- 两阶段：先按排除规则过滤无法由静态引用判定的符号并计入 `excluded_by`（非 Java 源码、测试源码、接口、record、enum、Lombok 类/合成访问器、`@Override`/结构 override、框架入口如 `@Bean`/`@Scheduled`/`@EventListener`/请求映射/`@KafkaListener` 等消息监听/`@Test` 与 JUnit 生命周期/AOP 等、`main`、注入/持久化/配置绑定字段、接口/枚举常量、record 组件/访问器、Lombok 字段等）；框架注解词表由 `analysis/FrameworkRules` 数据化管理（`Target` TYPE/METHOD/FIELD × `Category` FRAMEWORK/INJECTION/CONFIG_BOUND/PERSISTENCE/LOMBOK），新增框架覆盖只需加规则；类型级框架注解（`@Service`、`@Component`、`@Configuration`、`@SpringBootApplication`、`@Mapper`、`@Entity`、测试切片等）同样计入 `framework_entrypoint` 排除项。其余候选再评估四类证据来源（前三个彼此独立）：结构化引用 `code_references`、AST 用法 `symbol_usages`（查询时经 `UsageResolver` 解析：`exact` 为精确生产用法，`ambiguous` 为生产代码中的歧义用法）、旧调用边表 `calls`（仅当索引没有 `symbol_usages` 时参考）、**所有已索引 `.java` 源文件**的词法扫描：
  - **正向证据**（生产代码结构化引用，或精确解析到该符号的 AST 生产用法/精确生产调用边）→ 已使用，**直接剔除**，不进入任何列表也不计入 `excluded_by`。
  - **歧义证据**（生产代码中歧义的 AST 用法 `ambiguous_usage`，即多个同名候选可能接收或 receiver 未知且同名不唯一；仅测试引用/用法 `used_only_by_tests`；仅在注解字符串字面量中被提及的标识符 `annotation_string_mention`，如 `@Value("#{vault.refresh()}")`、`@PreAuthorize("@auth.check()")`，不做表达式求值，仅按名称匹配；仅在普通字符串字面量或文本块中被提及的标识符 `string_literal_mention`（3.2.0，如日志文本/文档字符串中的方法名；不做求值；覆盖文本块，不覆盖注释或 import）；仅词法文本提及 `text_mention_only`；仅自引用 `self_reference_only`）→ 进入独立的 `uncertain[]`，`confidence: "low"`，绝不混入 `dead_code[]`。`ambiguous_usage` 只在没有生产精确引用/用法时出现。`summary.uncertain_total`/`uncertain_by_reason` 始终为全量计数；`uncertain[]` 默认折叠不输出，`include_uncertain: true` 才展开。
  - **无任何正向/歧义证据**（无生产引用、无精确生产调用、无测试引用、无歧义调用、无文本提及）→ 才进入 `dead_code[]`。仅非 public/protected API（private/包级）且文本扫描完整时 `confidence: "high"`；public/protected 为 `medium`、`reason: "public_api_no_internal_usage"`；文本扫描缺失/不完整也降为 `medium`。不存在“确信未使用”类别。
- 文本扫描使用词法级标识符提取：先剥离注释、字符串、字符/文本块、import/package 语句与符号声明本身，剩余代码标识符只作为 `text_mention_only` 证据进入 `uncertain`，不再把候选直接排除。注解实参内的字符串字面量单独扫描并只作为更低优先级的 `annotation_string_mention` 线索（`text_occurrences` 不计数，`evidence.annotation_string_mentions` 计数）。3.2.0 起普通字符串字面量与文本块中的标识符单独扫描，只作为 `string_literal_mention` 进入 `uncertain`（`text_occurrences` 不计数）。字段默认折叠；`include_fields: true` 后才列为候选。
- 输出：`summary`（含 `total_candidates`、`uncertain_total`、`uncertain_by_reason`、`framework_usage_total`、`framework_usage_by_reason`、`read_write_asymmetry_total`、`high_confidence`、`medium_confidence`、`include_fields`、`include_uncertain`、`uncertain_expanded`、`usages_indexed`、`unresolved_usages`、`external_usages`、`usage_status`、`usage_evidence_complete`、`returned`、`truncated`、`scanned_symbols`、`java_unreferenced_symbols`）、`dead_code[]`、可选 `uncertain[]`、可选 `framework_usage[]`、可选 `read_write_asymmetry[]`、可选 `export`、`excluded_by`、`text_scan`、`coverage`、`notice`，证据不完整时另有 `warning`。`dead_code`/`uncertain`/`framework_usage` 每项含 `name`、`qualified_name`、`kind`、`file`、`line`、`reason`、`confidence`、`confidence_reason`（说明文字）、`category`、`text_occurrences`、`resolution_bases`、`verify_commands`、`evidence { exact_usages, ambiguous_usages, test_usages, prod_refs, test_refs, last_test, self_usages, annotation_string_mentions, unresolved_same_name_usages, resolution_bases, sample_locations }` 及字段候选的 `is_field: true`。`usages_indexed` 为参与判定的 AST 用法条数，`unresolved_usages` 为解析器未能解析的用法数，`external_usages` 为 receiver 属于外部/不可解析到项目代码的用法数。
- 旧索引（无 `symbol_usages`）回退到 `calls` 表与存储引用作为正向证据，`coverage`/`notice` 会说明；重建到格式 4 后才具备按 receiver 类型/参数个数精确化的证据。
- `coverage` 是说明性字符串，始终声明静态覆盖不完整：反射、动态代理、SpEL、模板引擎、生成代码、未索引模块/被 gitignore 的调用方均不可见；`summary.truncated` 是本页之外被分页截断的候选数量。删除任何代码前必须结合 `find_references`、调用图 `coverage`、包含 ignored 文件的 `git grep` 与运行态复核。
- **证据完整性门槛（2.6.3）**：判定前先检查 `usage_status`（优先级从高到低：`indexing` 后台索引进行中 / `ast_usage_missing` 缺少 `ast_usage_version` / `ast_usage_version_mismatch` 版本不符 / `ast_usage_pending_files` 存在失败的 Java 文件 / `complete`）。仅当 `usage_status: "complete"` 时才会输出 `dead_code[]` 候选；否则 `summary.usage_evidence_complete: false`、`dead_code[]` 为空，原本的候选全部进入默认折叠的 `uncertain[]`（`reason: "usage_index_incomplete"`、`confidence: "low"`），响应顶层附 `warning`，并使健康度缓存立即失效以便随后的 `index_status` 反映 stale。`summary` 新增 `usage_status`、`usage_evidence_complete`、`ast_usage_version`、`ast_usage_expected_version`、`ast_usage_pending_files`。仅 `symbol_usages` 为空不算证据缺失（健康项目可能确实没有任何用法）。
- **框架/反射使用单列 `framework_usage[]`（2.7.0，3.2.0 校准）**：被框架或反射使用的符号不再混在 `dead_code[]` 或 `uncertain[]` 里，而是进入始终返回的独立列表 `framework_usage[]`（随 `offset`/`limit` 分页，没有展开开关；全量计数在 `summary.framework_usage_total`）。每项 `category: "framework_or_reflective_usage"`、`confidence: "high"`（这是“正向的框架使用”归类，不是死代码候选），`reason` 为具体原因码：`logback_reflection_setter`（项目内 `logback*.xml` 中 `class="…"` 引用的工程类之 `setX` 方法；扫描跳过 `.git/target/build/out/dist/node_modules/.idea/.jindexer/innerdoc`，递归深度 12；**3.2.0 校准**：仅当实例化该类的 XML 元素声明了匹配的属性子元素，如 `<queue-size>` 对应 `setQueueSize`；无属性子元素的类沿用旧的按名启发式；未在 XML 配置的 `setX` 不再被排除，回落到普通证据规则）、`logback_xml_class`（3.2.0，`<appender>/<encoder>/<filter>/<layout>` 等 XML 中被引用的类自身）、`injected_field`（`@Autowired`/`@Value`/`@Resource`/`@Inject` 字段）、`record_accessor`（record 组件访问器）、`jackson_accessor`（类上带 `JACKSON_ANNOTATIONS` 中任一 Jackson 注解时的 JavaBean 访问器，如 `@JsonCreator`/`@JsonProperty`/`@JsonGetter`/`@JsonSetter`/`@JsonValue`/`@JsonAnyGetter`）、`jackson_annotated_field`（3.2.0，`include_fields=true` 时带 Jackson 注解的字段作为框架使用归类）、`lombok_generated_accessor`（`@Data`/`@Getter`/`@Setter`/`@Builder` 等 Lombok 类的 JavaBean 访问器）、`configuration_binding_accessor`（`@ConfigurationProperties` 类的 setter）、`persistence_accessor`（`@Entity`/`@Document` 等持久化类访问器）。条目与其他候选同构（同一套 evidence/verify_commands），**没有 `evidence.framework_usage_details` 字段**。
- **读写不对称报告 `read_write_asymmetry[]`（2.7.0，3.2.0 校准）**：新增 `ReadWriteAsymmetryAnalyzer`，对每个类的方法按名称与返回类型分角色：`WRITE_PREFIXES` 开头的方法（`set/with/put/add/remove/delete/save/store/cache/publish/emit/send/handle/process/update/insert/upsert/append/register/…`，完整列表见 `ReadWriteAsymmetryAnalyzer.WRITE_PREFIXES`）归为写入型；**3.2.0 校准**：不再把所有 `void` 方法视为写入型，只有以写入动词前缀开头的 void 方法才算，`render`、`run` 等非写动词 void 方法既不算写入也不算读取（避免展示型 void 方法掩盖真正的半接线写入方法）；`get*/is*/has*` 与 `find*/query*/list*/load*/read*/count*/…`（`READ_PREFIXES`）以及其他非 void 返回值方法默认归为读取型。调用数仅统计解析到该方法的 **`EXACT` 生产 `CALL` 用法**（自调用、歧义/未解析调用不计，测试文件调用单列 `test_calls`）。**3.2.0** 起 owner 类带框架注解（Lombok、Jackson、`@ConfigurationProperties`、持久化 `@Entity`/`@Document` 等）的类跳过。当类同时有两种角色、读取侧至少有 1 次生产调用、写入侧生产调用为 0 时进入 `read_write_asymmetry[]`：`class_name`、`qualified_name`、`file`、`line`、`category: "read_write_asymmetry"`、`confidence: "medium"`、`reason: "read_paths_called_but_write_paths_uncalled"`、`confidence_reason`（说明文字）、`write_prod_calls`、`read_prod_calls`、`write_test_calls`、`read_test_calls`、`write_methods`/`read_methods`（每项 `name`、`qualified_name`、`line`、`method_kind`（`WRITE`/`READ`）、`prod_calls`、`test_calls`、`prod_call_locations` 最多 5 处）、`verify_commands`。这是半接线组件的启发式线索（反射/框架回调/未索引模块不计入），必须结合 `verify_commands` 与运行态复核；始终返回在 `read_write_asymmetry[]`（随 `offset`/`limit` 分页，没有展开开关）；全量计数在 `summary.read_write_asymmetry_total`。
- **候选项直接给出生产/测试引用数（2.7.0）**：`dead_code[]`、`uncertain[]`、`framework_usage[]` 的每项在 `evidence` 内带 `prod_refs`（生产 `exact_usages + ambiguous_usages`）、`test_refs`（`test_usages`）、`last_test`（`sample_locations` 中第一条测试文件路径的 `"file:line"` 字符串，没有则为 `null`）；顶层带 `confidence_reason`（按 `reason` 映射的中文说明文字，不是枚举码）与 `verify_commands`（两条可直接执行的 `git grep -n -F '…'`，第二条限定 `'*.java'`）。`used_only_by_tests` 直接显示 `evidence.prod_refs: 0`、`evidence.test_refs: N`、`evidence.last_test: "…"`，不必再手工 `git grep`。`read_write_asymmetry[]` 用上一条列出的调用计数字段，不含 `evidence`、`prod_refs`/`test_refs`。
- **批量导出（2.7.0）**：`detect_dead_code` 新增 `export` 布尔参数（默认 `false`）。传 `true` 时把完整未截断报告（`dead_code`、`uncertain`、`framework_usage`、`read_write_asymmetry` 四个全量列表，以及 `summary`、`totals`、`excluded_by`、`usage_status`）写入项目根 `.jindexer/exports/dead-code-<yyyyMMdd-HHmmss-SSS>.json`，不受 `limit`/`include_*`/`max_result_bytes` 影响（四个列表均全量导出，不受折叠标志限制）；响应附 `export { file（绝对路径）, relative_path, bytes, lists（四个列表的全量条数）, hint }`，同时照常返回按预算整形的分页结果。导出失败时该字段为 `{ error: "export_failed: …" }`。日常仍然用 `offset`/`next_offset` 翻页。

**配置树审计 `audit_config_tree`（2.7.0）**：新增 `audit_config_tree` 工具（无额外专用参数，只用 `project` 与公共输出参数；`limit` 默认/钳制 50/200），总是计算并返回两个列表。`unbound_config_keys[]`：索引内配置源（YAML/Properties/.env）中存在、但与任何静态绑定都不匹配的键——匹配方向为“键等于已绑定键，或是某个已绑定键的前缀父容器”；绑定键来自 `@ConfigurationProperties` 前缀及其字段名（`prefix.<kebab-case field>`）、`@Value("${key}")` 与 `Environment` 字面量读取；键经 camelCase↔kebab-case 规范化（`.env` 下划线近似转点）后分组比较。每项：`key`、`normalized_key`、`value`、`config_type`（YAML/PROPERTIES/ENV）、`file`、`line`、`occurrences`、`locations`（最多 10 个 `file:line`）、`confidence: "medium"`、`reason: "no_static_binding_consumer"`、`confidence_reason`、`verify_commands`。`bound_but_unread_fields[]`：`binding_type == "ConfigurationProperties"` 的绑定字段中，生产代码零读取的项——既没有排除 getter/setter/构造器/同类访问器方法外的 `EXACT` 字段用法，也没有任何 `ref_name` 为 `getX`/`isX`/字段名的生产方法用法；每项：`config_key`、`normalized_key`、`field_name`、`binding_type`、`owner_class`、`owner_qualified_name`、`file`、`line`、`getter_names`、`field_prod_reads`、`getter_prod_calls`、`confidence: "medium"`、`reason: "bound_but_no_getter_or_field_read"`、`confidence_reason`、`verify_commands`。顶层 `summary { distinct_config_keys, bindings_total, configuration_properties_fields, unbound_config_keys_total, unbound_config_keys_returned, bound_but_unread_fields_total, bound_but_unread_fields_returned }`、`coverage`、`notice`。限制：不感知 `Binder`/整体 `Map`/`List` 绑定、`@ConfigurationPropertiesScan`/构造器绑定、第三方自动配置与常量拼接键；不覆盖反射、SpEL、模板、Lombok 生成方法体、未索引模块，`getter_prod_calls` 按方法名匹配而非接收者类型；所有结果均为 `medium` 置信候选，须用 `verify_commands` 与运行态复核。

**AST 用法版本与失败重试清单（2.6.3）**：每轮索引结束总是写入 `ast_usage_version`（期望值 `"1"`，表示已对当前全部 Java 文件**尝试**提取 AST 用法）；本轮仍解析/读取失败的 Java 文件（JSON 语法损坏、非法编码等）记入 `ast_usage_failed_files`（换行分隔相对路径）。后续增量/完整索引除哈希变化的文件外只重试该清单中的文件，不再整仓全量重解析；清单清空后恢复纯哈希增量。`IndexResult` 新增 `warnings` 与 `astUsagePendingFiles`，后台 `job` 新增 `warnings`、`ast_usage_pending_files`（`errors` 原本已有，现在包含 Java 解析器错误；非 Java 解析器错误进 `warnings`）。`index_status`/`health.project_stats[]`/`list_projects` 条目新增 `ast_usage_version`、`ast_usage_expected_version`、`ast_usage_complete`、`ast_usage_pending_files`、`ast_usage_pending_sample`；版本缺失报告 `state:"stale"`、`detection:"ast_usage_missing"`，版本不符或有待重试文件报告 `state:"stale"`、`detection:"ast_usage_incomplete"`。插件适配指引见 [`doc/plugin-integration-2.6.3.md`](../plugin-integration-2.6.3.md)，完整历史契约以 [CHANGELOG.md](../../CHANGELOG.md) 为准。

**索引新鲜度：提交与工作区摘要（2.7.0）**：索引完成时除 `last_indexed_commit` 外，还记录 `worktree_dirty_digest`（当前全部脏/未跟踪路径排序后的 SHA-256 前 16 位十六进制）与 `worktree_dirty_files`（脏条目数），由 `GitInfo.worktreeDirtyEntries`（`git status --porcelain=v1 --untracked-files=all`）与 `GitInfo.worktreeDigest` 计算。`index_status`/`health` 新增 `index_worktree_digest`、`current_worktree_digest`、`indexed_worktree_dirty_files`、`current_worktree_dirty_files`。记录的提交与当前 `HEAD` 不一致（切分支/合并/新提交）→ `state: "stale"`、消息说明落后于 git HEAD；同一 `HEAD` 但脏路径摘要变化 → `state: "stale"`、`detection: "worktree_changed"`。**`index_commit_line` 的返回位置**：带顶层 `project` 字段的普通查询工具结果顶层附带该行（“索引对应提交 <short> vs 当前 HEAD <short>”，`index_status` 在 git 工作区顶层也直接返回）；`health` 顶层不含这些 git 字段，它们在 `health.project_stats[]` 与 `health.index_notice` 内。状态/控制类工具（`health`、`index_status`、`list_projects`、`list_modules`、`reindex`、`search_all_projects`）不走通用 notice 装饰；非 git 目录省略这些字段。摘要只覆盖路径名，不覆盖文件内容；非 git 项目或空索引在评估时不执行 `git status`（避免大仓库/临时目录评估卡顿）。旧索引缺少这些字段时为 `null`，重跑一次 `reindex` 后生效。

### 索引范围与 `.gitignore`

全量/增量索引、过期文件清理与 `search_code` 工作区文本扫描共用同一范围：先排除内置目录（`target`、`build`、`.git`、`node_modules`、`.jindexer`、`.idea`），再服从 `.gitignore`（根与嵌套、`!` 取反、锚定与仅目录规则、`.git/info/exclude`），随后是 2.7.0 默认解析噪声排除（`innerdoc/**`、`tmp/**`、`temp/**`、`.tmp/**`，与 `.gitignore` 层一同在 `respect_gitignore: true` 时生效，索引与 `search_code` 工作区扫描都适用），再应用 `exclude_patterns`。`include_patterns` 只限制进入索引的文件，不限制 `search_code` 文本扫描；`search_scope` 字段回显实际生效的范围。

**非 Java 源文件默认不索引（2.7.0）**：默认只索引 `.java` 源文件、配置文件（`.yml`/`.yaml`/`.properties`/`.env`）与 `pom.xml`/`build.gradle`/`build.gradle.kts`。Kotlin/Scala/Shell 脚本（例如 vendored 的 `innerdoc/**` 下 shell 脚本）不再进入索引，也不会再产生失败解析项导致 AST 证据不完整。需要时在 `config.yaml` 设置 `index_non_java_sources: true` 恢复 Kotlin/Scala/Shell 索引；已有索引需完整 `reindex` 清理已索引的非 Java 文件。`search_code` 文本扫描不受源文件类型限制。配置变更或 `.gitignore` 变化后，索引内数据才会同步；结构工具（`find_references`、`get_call_graph`、`detect_dead_code` 等）看不到未索引文件中的用法。

**构建清单解析与列表分页（2.8.0）**：`find_dependencies` 只读取项目自身 `<dependencies>` 下的直接 Maven 依赖（不再混入 `<exclusions>`、`<dependencyManagement>`、插件与 profile），子模块未声明版本时正确回退到 `<parent>` 的版本，`${project.version}` 生效，同名 `artifactId` 多次出现各有准确行号。Gradle 解析支持旧式命名参数/闭包（`group = '…' name = '…' version = '…'`，可跨行），作用域按真实语义归类（`api`→`compile`、`runtimeOnly`→`runtime`、`compileOnly`/`kapt`/`annotationProcessor`→`provided`、`test*`→`test`），版本变量支持 `gradle.properties` 的点号键（如 `${gson.version}`），注释与普通字符串不再被当作依赖。多模块发现跳过父目录/`.` 目录/重复模块及非代码的 `include` 文本；`*.gradle.kts` 不再被 Kotlin 解析器重复处理。`search_config` 与 `find_dependencies` 的 `query` 把 `%`、`_`、`\` 按字面量匹配（`find_dependencies` 的 `query="*"` 仍表示全部），校验 `limit`/`config_type`/`dep_type`，并用 `limit`/`offset`/`next_offset` 翻页、`total` 返回真实 `COUNT(*)`。旧版平铺配置别名在同一小节下可共存（嵌套写法仍优先）；YAML 布尔位写未加引号的整数 `1`/`0` 会报 `config_error`，请写 `true`/`false`。

**配置解析修复与 Ant/Ivy 依赖（2.9.0，#8/#10）**：YAML 配置条目的 `line` 改为取每个嵌套叶子键自身映射节点的行号（此前同名叶子键可能取到文件中另一处的位置）。`.properties` 解析支持空白分隔（`key value`、`key = value`）、`#`/`!` 注释、奇数个尾部反斜杠表示的逻辑行续行、`\uXXXX`/`\n`/`\t`/`\r`/`\f` 转义与 UTF-8 BOM；值后面的 `#` 属于值的一部分（Java properties 没有行内注释）。`.env` 解析剥离小写 `export ` 前缀与未加引号值里前有空白的 ` #` 行内注释，同时保留带引号值与 `https://host/#frag` 这类 URL 中的 `#`。`find_dependencies` 新增解析 `ivy.xml` 与 `build.xml` 内联 Ivy `<dependency>` 元素（`dep_type: "IVY"`，`scope` 按 `conf` 启发式推断：`compile->default(compile)`→`compile`、`test`→`test`、`provided`/`system`→`provided`、`runtime`→`runtime`）。这是静态属性解析，不执行 Ant，`fileset`/`pathelement`/`file` 依赖不计入；Ant 多模块构建不会被自动发现，仅解析扫描根目录内模块。结果带 `notice` 说明这些限制；已有数据库就地迁移（`dependencies` 的 CHECK 约束加入 `'IVY'`），默认 `include_patterns` 追加 `**/build.xml`、`**/ivy.xml`。`build.xml`/`ivy.xml` 中未写 `org` 的依赖回退 Ivy `<info organisation>`；同一依赖在 `ivy.xml` 与 `build.xml` 重复出现会各计一行。

**扫描范围指纹（2.5.0）**：索引记录生效范围的 `scope_fingerprint`（`scope-v1:…`，包含 `include_patterns`、`exclude_patterns`、`respect_gitignore` 及实际生效的 `.gitignore` / `.git/info/exclude` 内容）；`index_status` / `health` 同时返回 `current_scope_fingerprint`。二者不一致时报告 `state:"stale"`、`detection:"scope_changed"` 并提示 `reindex` 全量重建——长驻进程也会重新读取配置并检测 `.gitignore` 变化。扫描范围配置非法（如 `include_patterns` 不是字符串列表）时报告 `state:"unknown"`、`detection:"config_error"`，沿用上一次有效范围直到修正。2.5.0 的索引格式为 `3`，缺少指纹的索引会被识别为 `legacy` / `stale`；**2.6.0 起索引格式版本升至 `4`**（新增 `symbol_usages` AST 用法表，旧库升级时自动 `CREATE TABLE IF NOT EXISTS` 建空表），所有 `index_format_version < 4` 的索引都识别为 `legacy`，需完整 `reindex` 一次才能补齐指纹与 AST 用法证据（增量索引不会回填；旧格式上 `find_references`/`detect_dead_code` 保持回退兼容并在 `notice` 说明）。

**WAL 维护与存储指标（2.5.0）**：全量索引/重建完成后自动尽力执行 `PRAGMA wal_checkpoint(TRUNCATE)`，回执在 `IndexResult.maintenance` 与 `index_status.maintenance.last`；增量索引不执行阻塞式 TRUNCATE，仅依赖 `wal_autocheckpoint=1000`。`index_status` 与 `health.project_stats[]` 新增 `storage`（`dbBytes`/`walBytes`/`shmBytes`/`totalBytes`/`pageSize`/`pageCount`/`freelistPages`/`freeBytesEstimate`）和 `maintenance`（`state`/`last`）。空闲时可调用 `POST /v1/maintenance`（body `{"action":"checkpoint_truncate","project":"<可选>"}`）手动整理 WAL；忙时立即返回 `409 project_busy`，回执 `status` 为 `done`/`partial`/`failed`。完整契约见 [CHANGELOG.md](../../CHANGELOG.md) 与 [插件集成文档](../plugin-integration-3.6.1.md)。

---
