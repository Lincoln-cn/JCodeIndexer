# 插件对接说明 — JCodeIndex 2.9.0

日期：2026-12-20。2.9.0 是**配置解析修复（#8）与 Ant/Ivy 依赖支持（#10）**的版本，不新增 MCP 工具，不修改
`OutputShaper` 公共参数与结果字段契约，不升级索引格式（仍为 4）。

## 1. 必须同步的内容

- 随包核心 JAR 更新为 `java-code-indexer-2.9.0.jar`，核心版本号改为 `2.9.0`。
- 若插件/技能文档里列举了 `find_dependencies` 的 `dep_type` 取值，请从 `POM | GRADLE` 更新为 `POM | GRADLE | IVY`，并说明：
  - `IVY` 来自 `ivy.xml` 与 `build.xml` 内联 Ivy `<dependency org/name/rev|revConstraint|version/conf/classifier>` 的**静态属性解析**；
  - 不执行 Ant，`fileset`/`pathelement`/`file` 依赖不计入；Ant 多模块构建不自动发现（仅扫描根内模块）；
  - `scope` 按 `conf` 启发式推断：`test`→`test`、`provided`/`system`→`provided`、`runtime`→`runtime`、其余→`compile`；`ivy.xml` 缺 `org` 时回退 `<info organisation>`。
- 若插件测试对默认 `include_patterns`、索引文件计数或 `find_dependencies` 的 `dep_type` 白名单有硬编码，需要加入 `**/build.xml`、`**/ivy.xml` 与 `IVY`。

## 2. `find_dependencies` 返回变化（向后兼容）

- 原有字段不变；`dep_type` 现在可能为 `"IVY"`（旧库迁移后 `dependencies.type` 同样可为 IVY）。
- 当项目根存在 `build.xml`/`ivy.xml` 或索引中已有 IVY 依赖时，结果**新增 `notice` 字符串字段**说明 Ant 静态解析限制；`total == 0` 且无清单时也会有提示。`OutputShaper` 保留 `notice` 原样透传，插件摘要渲染可展示该字段。
- 根目录 `build.xml`（非 Ivy，仅有 `<dependency file="…">` 等）存在时提示出现但 `total` 可为 0，属于预期行为。
- 旧数据库首次打开时自动迁移 `dependencies` 表 CHECK 约束并重建索引，无需手工操作；迁移幂等。

## 3. 配置解析修复（无 schema/接口变化）

- YAML：`config_entries[].line` 现在精确指向每个嵌套叶子键自身的位置（此前同名叶子键可能串行）。
- `.properties`：支持 `=`/`:`/空白分隔、`#`/`!` 注释、奇数尾部反斜杠续行（行号取逻辑行起始行）、`\uXXXX` 等转义、UTF-8 BOM。值后的 `#` 仍属于值（Java Properties 无行内注释）。
- `.env`：剥离小写 `export ` 前缀；未加引号值的行内注释仅从前有空白的 `#` 开始，保留 `https://host/#frag`、`COLOR=#fff` 与引号内 `#`；空值得到 `""`。

## 4. 工具/接口不变

- MCP 工具仍为 34 个，`OutputShaper` 公共参数与分页语义不变。
- `search_config`/`find_dependencies` 的 `query` 字面量匹配、`limit`/`offset`/`total` 行为不变。
- 索引格式仍为 4；已有索引无需因本版本强制重建（但新增的 `build.xml`/`ivy.xml` 只有在重新索引相应文件后才会出现 IVY 依赖行；全量 `reindex` 最稳妥）。

## 5. 版本与验收

- 核心发布：`v2.9.0`（GitHub Release 资产 `java-code-indexer-2.9.0.jar` + `.sha256`）。
- 建议插件侧完成：替换 vendor JAR → 更新版本号/文档 → 运行插件单测与 `scripts/check-package.mjs` → 真实进程 smoke（至少调用一次 `find_dependencies`，Ant 夹具确认 `dep_type=IVY` 与 `notice`）→ 发布新插件版本（如 `0.8.0`）。
