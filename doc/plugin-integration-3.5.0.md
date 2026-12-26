# JCodeIndex 3.5.0 插件对接说明：从工作区/git diff 直达影响预检

## 背景

3.4.2 的度量与使用复盘表明，“能查到”与“愿意用、用得值”是两件事：模型往往已经知道当前工作区路径和 `git diff`，却还要先把它们翻译成配置别名、猜一个符号名，才能调用结构化影响分析。3.5.0 不增加 facade 数量，只降低这两个入口摩擦，并把静态分析的边界写在答案旁边。

## 1. `project` 接受工作区定位

解析优先级：

1. 精确的配置别名（保持原行为）。
2. 配置根目录的规范化绝对路径，或存在路径的真实路径（realpath）；Windows 下路径等价按平台规则处理。
3. 只在无法按根路径命中时，接受唯一的相对路径后缀（如 `service`、`team/gamma`）或唯一目录名。

- 仍然禁止缺失、`null`、空白 `project`（多项目模式返回 `PROJECT_REQUIRED`，单项目兼容）。
- 路径/目录/后缀命中唯一时规范化为配置别名；命中多个（同名目录、歧义后缀）或不存在时直接报错并给出候选，不回退到第一个项目。
- `index.project` 与 `index.project_root` 始终回传规范别名和真实根，调用方不需要自己拼路径。

## 2. `jcode_impact` `mode:"changes"`

入参：

- `mode:"changes"`（必填）。
- `project`（多项目必需；支持上一节的工作区定位）。
- `base`（可选，兼容 `since`；默认 `HEAD`）：对照该 commit/ref 的工作区改动。
- `limit`（可选，默认 6，范围 1–20）：最多聚焦多少个变更符号。**注意**：此模式下 `limit` 表示聚焦符号数，不是每类证据的分页大小。
- `summary_only` / `verbose` / `max_result_bytes`：沿用 facade 的紧凑输出与字节预算；`detail:"brief"` 等既有参数同 precheck。

行为：

1. 读取 `base` 对照的已跟踪改动，并合并未跟踪的非忽略文件；无有效 base/不是 git 仓库时明确报错，不会返回“没有影响”。
2. 文件分类：`.java/.kt/.scala` 源码（`src/test`、`test(s)` 路径归测试）、`.yml/.yaml/.properties/.xml/.gradle/.json/.toml` 等为配置，其余为其他；全部计入 `changes`/`counts`。纯 XML/SQL/资源变更不会凭空生成 Java 符号，`answer`/`risks` 会说明静态 Java 影响未覆盖它们。
3. 只读取变更源码文件在索引中的符号：每个文件取最多两个公开/受保护方法（没有则取其他普通方法），再取首个类型（优先顶层），按 `limit` 截断。
4. 对每个聚焦符号执行与 `precheck` 相同的引用、实现、相关测试三类静态摘要；受 `limit`/`summary_only`/字节预算约束。`changes` 聚焦范围外的符号不会被偷偷当成“无影响”。
5. 有界性：最多扫描 50 个变更源码文件；文件详情最多 15 行（`summary_only`）或 50 行；`truncated` 汇总文件截断、源码扫描截断与聚焦截断。`next` 恒为 `null`（本模式不分页）。
6. 空 diff、空索引、过期/刷新中索引、未索引源码、截断和仅配置改动均通过 `answer`、`risks[]`、`verify[]`、`next_steps[]` 和 `index` 诚实标注；`verify` 只给可执行复核线索，不是安全证明。

返回：`answer`、`counts`、`changes`（`base`、`files[]`、`files_returned`、`files_truncated`、`source_scan_limit`、`untracked_included`）、`impacts[]`、`risks[]`、`verify[]`、`next_steps[]`、`next:null`、`index`、`truncated`，以及可选 `evidence[]`（非 `summary_only`）与 `index_notice`。

## 3. 插件适配（1.7.0）

- 始终注入的路由规则携带当前工作区的配置别名，并新增 `jcode_impact(mode:"changes", summary_only:true)` 的时机：评审/提交前当前未提交 diff、改完后的验证；`precheck` 继续用于编辑前按符号预检。
- 规则仍只针对 Java/Spring、仅 core 档启用，别名经控制字符清洗并限长；路由规则估算 token ≤250、最长 1000 字符。
- 精确字面搜索/单文件已知文本仍用 grep/read；不重复查询 facade 已答复的问题；stale/empty/refreshing 不是安全证明；动态代理/反射等要复核。

## 4. 验证

- 定向：`McpProjectRequiredTest` 4、`ChangeImpactFacadeTest` 3、`ImpactPrecheckFacadeTest` 3，共 10 个用例通过；全量 `mvn -o -q test`：100 个测试报告、747 个用例全部通过（0 失败/错误/跳过）。
- 建议调用：`jcode_impact {"project":"<workspace alias>","mode":"changes","summary_only":true}` → 选 `impacts[]` 中优先项 → 需要时再 `references`/`implementations`/`tests` 或按 `verify[]` 运行测试。
