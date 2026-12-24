# AI 采用率改造路线图（2026-12-25）

状态：计划稿，待按里程碑推进。范围：核心 `JCodeIndex`（当前 2.9.0）与 DSH 插件 `dsh-jcodeindex`（当前 0.8.0）。

## 1. 目标与原则

目标：把 JCodeIndex 从“34 个等 AI 想起来的 MCP 工具”变成 Java/Spring 任务默认路径里低成本、高可信的一层；同时让 DSH 插件主动送达价值（自动索引、短提示、提示触发、一键审计报告）。

原则：
- 不与 grep/read 争“查一个定义/一段文本”；只做 grep 做不到或代价高的：影响面（带类型解析的引用）、路由、条件 Bean/Bean 依赖、配置绑定与配置树审计、死代码/半接线/框架使用归类等全局审计。
- 减少模型侧的选择成本、前置步骤与输出阅读成本；默认路径必须“短、快、可信”。
- 价值不全押在“模型主动调用工具”上：DSH 插件通过系统提示、自动注入、原生工具后置提示与 UI 一键审计主动送达。
- 不破坏现有 full 契约：新默认仅影响插件/新档位；高级用户可切回 full。
- 每个里程碑都要能独立测量、独立回滚；精度/基准与本地度量在 M3 收口，避免 scope creep。

## 2. 度量基线（M0 前置，不改默认行为）

- 选 3 个仓库：JCodeIndex 自身、model-router、一个真实 Spring 业务仓；固定 10 个任务脚本：改方法签名影响面、路由冲突、条件 Bean 缺失、新增/改名配置键、死代码审计、半接线组件审计、查实现/重写、找相关测试、读配置绑定、定位接口定义。
- 量化现状：34 个工具 schema 的注入 token（eager）、on-demand 下 `load_tools` 调用次数、Java 任务中 jcodeindex 调用/采纳次数、原生 grep/read 次数。
- 产出：基线报告（不提交敏感仓库数据）；之后每个里程碑复测同一脚本。
- 选做：插件先发 0.8.x 本地计数版，仅记录匿名计数，不上报。

## 3. 版本路线

| 里程碑 | 核心版本 | 插件版本 | 主题 | 预估工作量（单人） |
|---|---|---|---|---|
| M0 | 2.9.x（不变） | 0.8.x（可选 patch） | 基线度量 | 0.5–1 天 |
| M1 | **3.0.0** | **0.9.0** | 减量直达：core/full 档、6 个任务型工具、answer-first、默认 eager core、SKILL 瘦身 | 3–5 天 |
| M2 | **3.1.0** | **1.0.0** | 主动送达：自动刷新、audit CLI 报告、prompt 路由、agent 注入、post-execute 提示、一键审计 UI | 4–6 天 |
| M3 | **3.2.0** | **1.1.0** | 可信与度量：精度基准、本地采用率指标、默认值定稿 | 3–5 天 |

语义化兼容说明：核心 3.0.0 为“新一代默认体验”而升主版本，但 full 档位下原 34 个工具与输出契约保持兼容；低价值/同义工具在 3.x 保留给 full，不删除。插件 0.9.0 为预 1.0 过渡；1.0.0 表示主动送达体验完整。

## 4. M1 — 减量直达（核心 3.0.0 + 插件 0.9.0）

### 4.1 核心 3.0.0

1. **工具档案（ToolProfile）**
   - 新增 `mcp/tool profile` 概念：每个工具带 `core` / `full` 标签；`tools/list` 与 `tools/call` 都按当前档位过滤/拒绝。
   - 选择方式：环境变量 `JINDEX_TOOL_PROFILE=core|full`（名字以实现为准）；config 也支持；**核心默认 `full`**（兼容其他 MCP 客户端），DSH 插件传 `core`。
   - `core` 档只暴露 6 个任务型 facade（薄路由到现有 handler/storage 查询，不新增分析逻辑）：
     - `jcode_impact`：`mode=references(默认)|implementations|overrides|tests`；不默认暴露 get_call_graph。
     - `jcode_routes`：路由列表/定位。
     - `jcode_beans`：`mode=dependencies|dependents|conditional|by_annotation`。
     - `jcode_config`：`mode=trace|bindings|audit`。
     - `jcode_audit`：`mode=dead_code|half_wired|all`（dead_code 含 uncertain/framework/read-write 摘要；half_wired 为读写不对称 + 配置绑定未读）。
     - `jcode_index`：status/reindex（主要给 UI/自动化；模型可忽略）。
   - full 档维持现有 34 工具不变。
2. **answer-first 输出（只作用于 core facade 新工具）**
   - 固定响应信封：`answer`（≤3 句结论）、`evidence`（≤5 条 `{file,line,symbol,kind,note?}`）、`next`（`{tool,args}` / `{cursor}` / null）、`index`（fresh/commit/head 一行）、`truncated`、可选 `report`。
   - 默认 brief；`verbose:true` 或 `detail:"full"` 才返回底层完整整形结果。`max_result_bytes` 预算继续生效。
   - 分页统一为不透明 `cursor`（至少含 offset、工具名、查询摘要；下一轮原样回传），不再要求模型理解多列表 `next_offset` 语义。
3. **索引新鲜度自动戳**
   - facade 响应顶层统一带 `index: {state, commit, head, committed_line}`（复用 `IndexHealthAssessor`/`indexCommitLine`）；core 的自动刷新在 M2，但 3.0 的输出已统一带戳。
4. **测试与文档**
   - 单元：core 档工具清单（恰好 6 个，名字/描述/schema 快照）、full 档 34 个不变；facade 各 mode 复用现有 MCP 夹具断言 answer/evidence/next 结构；cursor 翻页无重复/漏项；schema token 预算测试。
   - 回归：全量 680+ 用例通过；旧 full 工具契约不变。
   - 文档：核心 README（中英）新增 Tool Profiles 章节、CHANGELOG 3.0.0、`doc/plugin-integration-3.0.0.md`。

### 4.2 插件 0.9.0

1. 配置：`toolLoading` 默认改 `eager`；新增 `toolProfile: 'core'|'full'` 默认 `core`。`full` 建议 `on-demand`（显式选择时尊重已保存配置）。启动 core 时注入 `JINDEX_TOOL_PROFILE=core`。
2. SKILL.md 瘦身：≤4,000 字符，含“6 个工具何时用/何时不用”口令表（改签名先 impact；Spring 路由→routes；条件装配→beans；配置键→config；死代码/半接线/体检→audit）、3 个极简示例、输出示例（answer/evidence/next）。原长文档移入 `docs/SKILL-REFERENCE.md`，SKILL 末尾一句“细节见该文档”。
3. 测试与门禁：更新工具数期望（单/多项目 core 档 6 个）、eager/on-demand 默认断言、旧配置迁移语义（缺 key 用新默认；显式旧值保留）；`check-package.mjs` token 守门；smoke 断言 initialize 后 tools/list=6、无 load_tools 步骤、facade 返回 answer/evidence/next/index。
4. 验收：新装即 6 工具在列；`tools/call` 任一核心工具直接可用；SKILL 字符数门禁；插件 npm test/check-package/smoke 全绿；发布插件 0.9.0。

## 5. M2 — 主动送达（核心 3.1.0 + 插件 1.0.0）

### 5.1 核心 3.1.0

1. **自动刷新**：在 MCP 工具调用入口检测 `IndexHealthAssessor` 的 stale/empty/legacy：启用 `auto_refresh`（新配置项，默认 true）时通过 `MaintenanceCoordinator`/`ReindexJob` 后台调度（单飞、带冷却；增量优先，仅 legacy/范围变化/无索引才全量）；当次调用立即返回并带 `index.state/refreshing:true`，绝不阻塞。已有 `auto_index_on_start` 保持。空/过期索引静态结果必须带 `notice`，不能只给空集合。
2. **audit CLI 子命令（不依赖模型会话）**：`java -jar … audit dead-code|config|half-wired|all --project-root <p> --data-dir <d> --format md|json --out <dir>`；复用服务层/现有 handler，生成 `report_schema_version: 1` 的稳定报告（元数据：commit、dirty digest、生成时间、索引状态；摘要计数；证据表 file:line；verify_commands；coverage/limits）。默认写到 `<project>/.jindexer/reports/<ts>-<kind>.{md,json}`；JSON 供 agent 读取，MD 供人读。退出码约定：0 成功、2 参数错误、3 索引不可用。
3. 测试：CLI 报告结构/内容快照；stale 自动触发任务并发去重；不阻塞计时断言；docs：核心 README audit 命令、CHANGELOG 3.1.0、plugin-integration-3.1.0。

### 5.2 插件 1.0.0

1. **会话自动预热与状态注入**：监听 `agent/created`，对 Java/Spring 工作区（pom/build.gradle/build.xml 或 `.java`）后台 ensure-index（调 core 工具/CLI）；完成或失败用 `agent.inject()` 注入一行（“JCodeIndex 已就绪 main@abc123 fresh”/“重建中，结构查询暂不完整”/失败原因）。非 Java 仓不注入、不启动索引。
2. **短路由规则**：`ctx.systemPrompt.section()` 在 Java 工作区且 core 档可用时注入 ≤250 tokens 的规则（只在 Java 任务时生效、工具名+触发场景+“单点查找用 grep/read”）；配置 `promptGuidance` 可关；unload 时正确注销。
3. **原生工具后置提示**：`tools/post-execute` 观察对 `.java`/`application*.yml|properties`/`pom.xml` 的原生 grep/read；符合“全仓引用/路由/配置/审计”形态时在结果末尾追加一行 hint（指明可调用工具，最多每 N 轮 1 条、可关、不改写原结果）；记录展示→调用转化。
4. **一键审计 UI**：Code Index 面板新增按钮/菜单：死代码审计、半接线组件、配置审计、全部；后台运行 core audit CLI 并显示进度，生成后在列表可打开报告（MD/JSON）；可选斜杠命令。报告目录 gitignore 处理。
5. 配置新增：`autoIndex`(true)、`proactiveHints`(true)、`promptGuidance`(true)、`reportsDir` 默认 `.jindexer/reports`；设置页与中英文 locale。
6. 测试：假 agent/工具事件下验证注入、hint 节流、非 Java 不触发、CLI 报告生成/打开、禁用开关；真实进程 smoke 增加“打开项目后自动收到就绪提示”和“一键审计生成报告”。
7. 验收：不调任何 MCP 工具时，插件仍完成自动索引并注入一行状态；一键审计生成报告；hint 触发下指标可测。

## 6. M3 — 可信与度量（核心 3.2.0 + 插件 1.1.0）

1. **精度基准**：新增 `scripts/benchmark/`（或 JUnit 标签化性能/基准任务）：在固定标注样本上度量 detect_dead_code（high 候选精确率、召回代理）、framework_usage 归类、read_write_asymmetry、audit_config_tree（unbound / bound_but_unread）。文档公开基准结果、coverage/limits 与“何时不该用”。按误报样本收紧规则（宁少勿滥；不确定项只进 uncertain/报告附录）。
2. **本地度量（不联网）**：插件内统计：每 session 各 jcode 工具调用数、eager/on-demand 模式、hint 展示→后续 3 轮内调用转化、工具结果→同文件 read 的采纳率、原生 grep/read 调用于目标仓（对比）、审计报告生成/打开数；设置页统计面板 + JSON 导出；可关闭。不看 tool 数量看采纳率。
3. **实验与定稿**：同 10 个任务脚本对比 core+eager vs on-demand/full；根据数据确认默认档位/提示频率/SKILL 长度；发布核心 3.2.0 + 插件 1.1.0；CHANGELOG/README/发布说明 + 基准报告。
4. 验收：基准报告可复现；本地统计面板数据可用；核心全量测试与插件门禁通过。

## 7. 风险与对策

- 隐藏工具是否影响兼容：full 档不变且为 core 默认；插件显式传 core；在 release notes 说明。
- eager 注入 token 变多：core 档只有 6 个短 schema，配 token 预算测试；full 继续 on-demand。
- 自动索引消耗 CPU/磁盘：单飞+冷却+增量优先+可关；在 UI 显示任务状态。
- 提示噪声/烦人：≤1 条/轮、只在 Java 任务、可关、hint 不阻塞不改写结果；数据不佳就调低或删除。
- DSH API 版本差异：实现前用 `cordis_inspect`/本机 dsh-doc 核对 systemPrompt/agent.inject/tools.post-execute 的实际方法签名；可选服务用 `inject` 包裹，失败不影响 MCP 可用。
- 静态分析精度风险：3.0/3.1 不扩分析面；3.2 只做精度校准与诚实标注；报告保留 coverage/limits 与验证命令。
- 报告落盘位置：统一 `.jindexer/reports/`，确保在 ProjectScope 忽略范围/插件 gitignore，避免被索引/提交。

## 8. 推进顺序与完成定义

1. 先做 M0 基线（token 测量、评测脚本、当前调用数据）。
2. M1 核心 3.0.0 → 测试/打包/发布 → 插件 0.9.0 适配并发布。
3. M2 核心 3.1.0 → 发布 → 插件 1.0.0 适配发布。
4. M3 基准数据 → 核心 3.2.0 → 插件 1.1.0。
每个阶段：全量测试通过、文档/CHANGELOG/plugin-integration 同步、GitHub Release/Range 资产核验、插件 `npm test`/`check-package`/smoke 通过、本地未提交内容随时可回滚。
