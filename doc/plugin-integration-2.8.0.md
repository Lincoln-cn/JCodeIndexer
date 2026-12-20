# 插件对接说明 — JCodeIndex 2.8.0

日期：2026-12-20。2.8.0 是**依赖/构建清单解析与列表分页的缺陷修复版**，不新增 MCP 工具、不修改
`OutputShaper` 公共参数与结果字段、不升级索引格式（仍为 4）。插件侧通常只需替换 JAR 并把随包核心版本
更新为 `2.8.0`；以下行为变化需在文档/提示词中同步。

## 1. `find_dependencies`（Maven / Gradle）

- **Maven**：仅读取项目自身 `<dependencies>` 的直接 `<dependency>`。`<exclusions>`、`<dependencyManagement>`、
  `<build>` 插件依赖、`<profiles>` 中的依赖不再出现在结果里；重复的 `artifactId` 按出现顺序各自对应真实行号；
  子模块没有自身 `<version>` 时 `${project.version}` 回退到 `<parent>` 的版本（PR #1）。
- **Gradle**：支持旧式命名参数/闭包（`group = '…' name = '…' version = '…'`，可带括号、逗号分号、跨行）；
  作用域映射为 `api → compile`、`implementation → compile`（未列出的写法默认也是 `compile`）、
  `compileOnly / providedCompile / kapt / annotationProcessor → provided`、`runtimeOnly → runtime`、
  `testImplementation / testRuntimeOnly / testCompileOnly / testAnnotationProcessor / testCompile → test`；
  支持 `gradle.properties` 点号键
  （`${gson.version}`）与整词变量；注释行、普通字符串中的配置不再被当作依赖。`*.gradle.kts` 只由 Gradle
  解析器处理，不再进入 Kotlin 解析器。
- **多模块发现**：Maven 忽略 `.` 开头目录、`parent` 与重复 `<module>`；Gradle 忽略注释/字符串中的 `include`、
  缺失或越界目录、不以 `:` 开头的条目。

## 2. `search_config` / `find_dependencies` 分页与字面量匹配

- 结果现在按统一协议翻页：`limit`（单次页大小）、`offset`、`next_offset`、`has_more`、`total`。
  `total` 是独立 `COUNT(*)` 的真实总数，不随本次取回行数被截断；`limit <= 0` 报错。
- `query` 中的 `%`、`_`、`\` 按字面量匹配，不再充当 SQL 通配符。`find_dependencies` 的 `query="*"` 仍表示全部；
  `search_config` 的 `query=""` 匹配全部配置键。
- **注意**：`search_config` 的 `content` 字段是配置文件原文；同一文件中任一命中都会使该文件的所有配置条目
  出现在结果中（这是既有设计，不是 2.8.0 的变化）。按精确定位键时请用 `key` 判断。
- 工具参数非法时 MCP 层返回 JSON-RPC `error` 对象（`error.message` 含参数名），而不是 `result.isError`。
  插件侧的统一错误处理应已覆盖该形态。

## 3. 配置加载

- 旧版平铺别名（`indexing_threads`、`max_file_size_kb`、`watch_enabled` 等）同一小节下的多个键现在都能生效；
  嵌套写法仍优先于平铺别名。此前只有同小节最后一个平铺键生效。
- 严格类型校验：YAML 布尔位写未加引号的整数 `1`/`0` 不再是合法布尔，会抛 `config_error`；请写 `true`/`false`
  （或带引号的 `"yes"`/`"on"` 等可识别字符串）。环境变量 `INDEXER_THREADS` 等开关的宽松解析不变。

## 4. 版本与验收

- 版本：`2.8.0`；JAR：`java-code-indexer-2.8.0.jar`。
- 全量测试与校验和见发布页；插件侧无需修改工具调用代码，但建议在插件文档/技能说明中补充：`search_config`、
  `find_dependencies` 的分页语义（用 `next_offset` 续取），以及构建清单依赖解析的上述修正。
- 兼容性：2.7.0 引入的全部字段（`framework_usage`、`read_write_asymmetry`、`audit_config_tree`、
  `index_commit_line`、`export` 等）保持不变。
