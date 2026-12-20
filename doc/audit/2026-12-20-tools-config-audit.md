# 审计备忘：工具边界与构建/配置解析（2026-12-20）

- **基线**：JCodeIndex 2.7.0，`main` @ `c6a5e81db05b72733864a2aba6ea7c54dfc2593c`（已推 Gitee `origin` 与 GitHub `github`）。
- **范围**：MCP 工具（`find_dependencies` / `search_config`）、构建文件解析（Maven `PomParser`、Gradle `GradleParser`、模块发现 `ModuleDiscovery`、Ant 支持情况）、配置解析（`ConfigLoader`、`ConfigFileParser`）及其边界。
- **状态**：**仅审计并登记 GitHub issue；本轮不修改上述源码**（本备忘除外）。上一轮已修复并提交的 PomParser 项目坐标 bug（`c6a5e81`）不在下列未决项内。
- **方法**：源码审读 + 以当前 `target/classes` 运行临时 Java 探针（位于 `%TEMP%\jci-audit-20261220`，不随仓库提交）；探针原始结果已摘录进对应 issue。
- **Issue 仓库**：<https://github.com/Lincoln-cn/JCodeIndexer/issues>（#2–#10）。

## 问题清单

| Issue | 级别 | 领域 | 摘要 |
|-------|------|------|------|
| [#2](https://github.com/Lincoln-cn/JCodeIndexer/issues/2) | 高 | Gradle / 路由 | `index_non_java_sources=true` 时 `build.gradle.kts` 被 `KotlinParserAdapter.isKotlinFile`（`.kts`）抢先归类，Gradle Kotlin DSL 依赖全部丢失并可能产生 Kotlin 解析噪声 |
| [#3](https://github.com/Lincoln-cn/JCodeIndexer/issues/3) | 高 | 配置文档 | README / README.zh-CN / doc / script 使用扁平配置键（`indexing_threads`、`db_name`、`log_level`、`watch_*` 等），`ConfigLoader` 只读嵌套键（`indexing.threads`、`storage.db_name`…），按文档配置全部静默失效且无告警 |
| [#4](https://github.com/Lincoln-cn/JCodeIndexer/issues/4) | 中 | ConfigLoader | 布尔解析不一致：`toBool` 用 `Boolean.parseBoolean`（`yes`/`on`/拼写错误→false），`respect_gitignore` 却严格报错；数值非法值静默回退默认，`threads=-1`、`watch.interval=0`、`debounce_ms=-5` 被接受 |
| [#5](https://github.com/Lincoln-cn/JCodeIndexer/issues/5) | 中 | GradleParser | 正则不剥注释（注释里的依赖被收录）；无花括号 Groovy map、`$var` 模板漏解析；缺 `testCompileOnly`/`testAnnotationProcessor` scope；`runtimeOnly` 归为 `compile`；版本变量正则过宽；行号取全文首次出现 |
| [#6](https://github.com/Lincoln-cn/JCodeIndexer/issues/6) | 中 | PomParser | 依赖缺 `<groupId>` 时 `getChildText` 取到 `<exclusions>` 内的 `groupId`（错误数据）；复合版本 `1.0-${revision}` 等不解析；profiles 与 plugins 内依赖同列；行号按字面串首次匹配 |
| [#7](https://github.com/Lincoln-cn/JCodeIndexer/issues/7) | 高 | ModuleDiscovery | Maven `<module>.</module>` 导致 `StackOverflowError`（无 visited/深度限制）；`<module>..</module>` 可把项目外目录当模块；Gradle include 正则把注释/字符串当模块且不去重 |
| [#8](https://github.com/Lincoln-cn/JCodeIndexer/issues/8) | 低-中 | ConfigFileParser | YAML 同名叶子键（如两个 `url:`）行号都指向第一处；`.properties` 不支持空格分隔/续行，UTF-8 BOM 混入 key；`.env` 的 `export KEY=` 键名存成 `export KEY` |
| [#9](https://github.com/Lincoln-cn/JCodeIndexer/issues/9) | 中 | MCP 工具 | `find_dependencies` / `search_config` 的 `total` 只是 `LIMIT` 截断后的条数、无 `offset`/翻页；`LIKE` 未转义 `%`/`_`；`dep_type`/`config_type`/`limit` 未校验（负数 LIMIT 在 SQLite 表示不限量） |
| [#10](https://github.com/Lincoln-cn/JCodeIndexer/issues/10) | 功能/限制 | Ant | 完全不支持 `build.xml`/`ivy.xml`：依赖表为空且无提示；默认 include 与 `ModuleDiscovery` 均无 Ant |

## 关键证据摘录

- **#2**：`KotlinParserAdapter.isKotlinFile("build.gradle.kts") == true`，`GradleParser.isGradleFile("build.gradle.kts") == true`；`Indexer.scanFiles` 的非 Java 分支（`Indexer.java:1035`）先判 Kotlin，`parseFile`（`425`）也早于 Gradle（`471`）。
- **#3**：按 README 扁平键写 `.jindexer/config.yaml`（`indexing_threads: 9`、`db_name: custom.db`、`watch_enabled: false` 等），`ConfigLoader.load` 后全部为默认值（4 / `index.db` / `true`…），`configSourcePath` 证明文件已被读取。
- **#4**：`respect_gitignore: yess` 抛 `ConfigException`；`extract_javadoc: yes`、`index_non_java_sources: "on"` 静默为 `false`；`threads: -1` → `indexingThreads = -1`；`interval: 0`、`debounce_ms: -5` 原样接受。
- **#5**：探针 6 条结果含注释里的 `com.example:commented-out:1.0`；`jackson-databind:$jacksonVersion` 版本未替换；`mockito-core`（无花括号 map）、`testCompileOnly lombok` 未收录；`runtimeOnly postgresql` 归 `compile`。
- **#6**：缺 `groupId` 的依赖输出 `org.excluded:no-group-but-exclusion:1`；`com.acme:composite:1.0-${revision}` 未解析；`profile-dep`、`plugin-dep` 被收录。
- **#7**：`ModuleDiscovery.parseGradleIncludes` 返回 `[:app, :lib, :commented-out, :real, :fake-string, :nested:child, :real]`；`<module>.</module>` 探针 `StackOverflowError after 1024 frames`；`<module>..</module>` 探针把父目录作为模块返回。
- **#8**：`spring.backup.url` 行号返回 3（应 5）；properties 键 `[﻿app.name]`（含 BOM）、`[long.value]` 值 `line1\`、空格分隔行丢失；`.env` 键 `[export DB_HOST]`、值 `http://x # comment`。
- **#9**：`callFindDependencies` / `callSearchConfig` 的 `total = entries.size()`；`searchDependencies` 的 `pattern = "%" + query + "%"` 直接进 `LIKE`；`LIMIT ?` 无校验。此项基于源码审读，未跑库级探针。
- **#10**：全 `src/main` 无 Ant/Ivy 解析；`Config.java` 默认 include 只有 `pom.xml`、`build.gradle(.kts)`；`ModuleDiscovery.discover` 仅检测 Maven/Gradle。源码检索结论。

## 建议修复优先级

1. **P0（错误数据 / 崩溃）**：#2（Kotlin 路由顺序）、#3（文档与实现键名统一 + 未知键告警）、#7（模块发现防环、越界与注释过滤）。
2. **P1（解析正确性 / 工具可用性）**：#4（配置校验统一）、#5（Gradle 注释剥离、map、`$var`、scope）、#6（直接子元素取值、占位符、行号）、#9（total/offset、LIKE 转义、类型校验）。
3. **P2（体验/限制说明）**：#8（YAML 行号/Properties 规范/.env 前缀）、#10（Ant：补实现或文档明确不支持并提示）。

## 修复后的验证要求

- 每条修复配对应单测（`GradleParserTest` / `PomParserTest` / `ConfigLoaderTest` / `ConfigFileParserTest` / 模块发现 / MCP 工具测试）并复跑探针场景。
- 全量：`JAVA_HOME=D:\Java\eclipse-jdk-21.0.7.6` 下 `mvn clean test`（基线：645 用例通过，约 1 分 42 秒）；提交后推 Gitee `origin` 与 GitHub `github` 的 `main`。

## 其他观察（未单独开 issue）

- `doc/index.md:11` 仍写“26 个工具”，与 2.7.0 实际的 34 个不一致（文档陈旧）；`README.md` 的配置表问题已含在 #3。
- `GradleParser` 类注释声称支持 `gradle.properties` 版本变量（`GradleParser.java:32`），实际 `parse` 只读传入的 `build.gradle(.kts)`；已在 #5 备注。
- `audit_config_tree` 的 getter 调用按名称启发式、`ReadWriteAsymmetryAnalyzer` 的 `load*` 前缀重叠等为前一轮记录的低置信观察项，证据不足以列为缺陷，本轮未开 issue。

## 修复记录（后续版本落地）

- **2.8.0（2026-12-20）**：#2、#3、#4、#5、#6、#7、#9 已修复，详见 [CHANGELOG](../../CHANGELOG.md) 的 2.8.0 段；`doc/index.md` 工具数已更正为 34。
- **2.9.0（2026-12-20）**：#8 与 #10 已修复。
  - #8：`ConfigFileParser` YAML 行号改由 `Yaml.compose` 逐叶子键位置标记取得；`.properties` 支持空白分隔、`#`/`!` 注释、奇数尾部反斜杠续行、`\uXXXX` 等转义与 BOM；`.env` 支持小写 `export ` 前缀与未加引号值的行内注释（仅前有空白的 `#` 起始），保留引号内与 URL 中的 `#`。测试见 `ConfigFileParserTest`（新增 6 个用例）。
  - #10：新增 `AntParser`，`Dependency.DepType.IVY`，`Schema`/`DatabaseManager.migrateDependencyTypes` 就地迁移 CHECK 约束；`Config.includePatterns` 与两个 README 默认值追加 `**/build.xml`、`**/ivy.xml`；`Indexer` 扫描/解析分派、`ModuleDiscovery` 识别根 Ant 构建、`McpServer.find_dependencies` 支持 `dep_type=IVY` 并附 `notice`。测试见 `AntParserTest`（4）、`AntDependencyIntegrationTest`（1）、`DependencyTypeMigrationTest`（2）。
  - 2.9.0 全量验证：`JAVA_HOME=D:\Java\eclipse-jdk-21.0.7.6` 下 `mvn -o -q test` 退出码 0；Surefire 汇总 90 个测试类、680 个用例，0 失败 / 0 错误 / 0 跳过。
