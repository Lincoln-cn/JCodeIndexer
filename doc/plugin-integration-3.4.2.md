# JCodeIndex 3.4.2 插件对接说明：项目作用域、小增量等待与改动前预检

## 背景

真实会话度量显示：80 次主动提示只有 2 次被采纳；计划/评审型对话倾向使用已有上下文与原生
`read/grep`，原因是路由规则偏事后、提示过宽且不带项目名，同时多项目 MCP 服务在缺省 `project`
时静默选择第一个项目，容易把另一个仓库的查询结果误当成当前工作区事实。修复原则是把入口前移、
让每个建议自包含，并在影响分析前给一次紧凑的静态预检，而不是增加更多提示。

## 3.4.2 契约

1. **多项目必须显式指定 project**
   - 受影响：`jcode_impact/jcode_routes/jcode_beans/jcode_config/jcode_audit/jcode_index` 等业务 facade 及
     full 档旧查询工具。多项目模式下缺失、`null`、空字符串或纯空白 `project` 均失败，错误含
     `PROJECT_REQUIRED` 与可用项目列表；不推断工作区，不回落到第一个项目。
   - 单项目模式省略 `project` 的兼容行为保留；`list_projects`、`health` 等管理类工具无需项目。
   - 工具 schema/参数说明已改为“多项目必需”；插件在主动引导、提示和技能中必须传当前工作区对应的 project。
2. **小增量首查的有限等待**
   - 仅 core 档业务 facade 入口触发自动刷新、模式为增量且可计算的变更路径为 1–8 个文件时，本次查询最多
     等待任务完成 3 秒（`DEFAULT_CORE_INCREMENTAL_WAIT_MS`；内部等待硬上限 30 秒）。
   - 成功：失效健康度缓存后重新生成结果，本次响应直接 `fresh`、无 `index_notice`，包含刷新后的新代码。
   - 超时/失败/大改动/全量/空索引：仍立即返回（最多已等 3 秒）非阻塞视图，保留 latest-safe 结果并标明
     `stale` 或 `refreshing`、`job_id`、`refresh_status` 与 `index_notice`；任务不取消、不重复提交。
   - 15 秒自动刷新冷却、single-flight、full 档旧工具的非阻塞语义不变；`index.fresh` 与
     `negative_claim_safe` 等可信度标记照常用于负面结论前检查。
3. **`jcode_impact` 新增 `mode:"precheck"`**
   - 入参：`name`（必填，符号/接口/类名），`limit`（三类列表各自摘要上限），`max_result_bytes`，
     `summary_only`，`project`；兼容 facade 的 `verbose/detail`。
   - 出参：`answer`、`references`、`implementations`、`related_tests`（各带计数与截断摘要）、`risks[]`、
     `verify[]`、`next_steps[]`、`counts`、`report`、`index`、`truncated`、`next:null`。
     `summary_only:true` 只保留可行动摘要，不返回大列表。
   - 语义：静态索引线索，不是运行态证明。动态代理/反射/运行态装配、未索引模块、空结果或索引不新鲜/
     不安全时明确降级为风险/待验证项，不能据此宣称“无影响”或直接删除。

## 插件适配

- 主动提示的范围限定到结构性问题（路由注解、Spring 配置绑定/读取、Bean 注入、接口实现、多文件引用等）；
  每个建议带 `project` 与 `summary_only:true`，不提示普通 DTO/单文件读或纯字面搜索。
- 路由规则前移覆盖“计划、修改前、评审、代码问答”：先 `jcode_index` 看范围/新鲜度，改动前
  `jcode_impact {"mode":"precheck","name":"...","summary_only":true}`；再按需下钻。单文件查找仍用原生工具。
- 指标 v1.6.0 新增按 facade/触因的提示转化与 facade 错误/无证据诊断；旧计数不退化为“0 机会/0 漏报”。
- `hintCooldownTurns` 保持基础值 3；新增 `hintAdaptiveCooldown`（默认 true）、`hintCooldownStep`（1）、
  `hintMaxCooldownTurns`（默认基础×4）。连续未采纳会线性退避，采纳或调用任意 facade 且无待转化提示后清零。

## 核心侧验证

- `ImpactPrecheckFacadeTest`、`McpProjectRequiredTest` 与扩充后的 `AutoRefreshMcpTest` 定向 27 个用例通过；
  全量 `mvn -o test` 退出 0。详细发布资产哈希/字节数由 3.4.2 GitHub Release 的 CI 产物确定，插件包门禁应
  校验实际发布资产，不复用旧 3.4.1 的哈希或字节数。
