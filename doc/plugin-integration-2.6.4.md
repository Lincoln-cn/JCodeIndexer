# JCodeIndex 2.6.4 插件对接报告（给 DSH 插件侧 agent）

> 面向插件侧：2.6.4 是**纯性能修复版本**，不新增/删除/重命名任何 MCP 工具、字段、配置项或 HTTP 端点，不改变响应契约，也不升索引格式（仍为 `INDEX_FORMAT_VERSION = "4"`，`ast_usage_version = "1"`）。插件侧**无需改代码**即可获得提速；建议做的是把 vendored 核心 JAR 从 `2.6.3` 换成 `2.6.4`、升插件版本并跑一遍自带 smoke/测试。

## 1. 产物与验证

| 项 | 值 |
|---|---|
| 版本 | `2.6.4`（`pom.xml`、`--version`、manifest） |
| 核心产物 | `java-code-indexer-2.6.4.jar`（GitHub Release 资产，SHA-256 `b8f0982ce6ad72fc621987e79469d29d06042ffc7ae314f57e4f8e5a7f21f602`；校验文件 `checksums-2.6.4.sha256`；另有 Docker 镜像与原生镜像资产） |
| 升级动作 | 只需替换 vendored JAR；**不需要**完整 `reindex`，现有索引格式 4 数据库原地可用，启动时自动补建 `idx_symbols_name` |
| 全量测试 | `mvn -o -q test`：84 个测试类、633 个用例，0 失败 / 0 错误 / 0 跳过 |

## 2. 性能变化

| 场景（模型仓库，1967 个文件） | 优化前 | 优化后 |
|---|---|---|
| 完整索引详情写入 | 带诊断首 50 文件 ≈63 s（≈1.26 s/文件，1974 文件推算 >40 分钟） | 79.1 s 全量（≈40 ms/文件） |
| 完整索引总耗时 | >40 分钟（推算，带诊断） | **113.4 s**（扫描 7.9 s、哈希 0.6 s、解析 14.5 s、符号写入 11.2 s、详情写入 79.1 s、收尾 0.05 s） |
| 同库无变更增量索引 | — | **4.6 s**（含 JVM 启动墙钟 8.7 s） |

- 根因：旧代码对匹配不到的引用逐个调用 `searchSymbolsByName`（`LIKE '%query%'` 全表扫描 + 排序），并逐条 INSERT；解析本身只占约 13%，不是瓶颈。
- 修复：新增 `idx_symbols_name` 索引与精确等值查找 `findSymbolIdBySimpleName`（保持旧回退的 `CLASS → METHOD → FIELD → 其他` 优先级）；每文件缓存引用/被调方查找结果，改用 `insertReferences(List)` / `insertCalls(List)` 批量写入；`findSymbolsByFile` 每文件一次供注解、配置绑定、路由、Bean 依赖、测试映射复用。
- 语义不变：引用/调用/注解等表内容与旧版一致（`IndexLookupPerformanceTest` 与全量 633 个用例校验）；只有速度不同。

## 3. 日志与观测（新增）

- 每次 `index`/`reindex` 结束时，核心进程会输出一行汇总日志（stderr/logback）：
  `阶段耗时(ms): 扫描=… 哈希=… 解析=… 符号写入=… 详情写入=… 收尾=… 合计=…`
  插件无需解析它；如插件侧有日志采集，可在故障排查时展示。MCP 返回体（`reindex` job、`health`、`index_status`）字段不变。
- 逐文件诊断日志不输出。

## 4. 插件侧适配清单

1. 将 vendored `java-code-indexer-2.6.4.jar` 替换进插件 `vendor/`（建议用 `gh release download v2.6.4 --repo Lincoln-cn/JCodeIndexer --pattern java-code-indexer-2.6.4.jar` 获取，并核对 SHA-256），同步更新 `package.json` 版本（建议 `0.7.3`）与 README/CHANGELOG 中的核心版本号。
2. 运行 `node scripts/check-package.mjs`、`node scripts/smoke.mjs`（或仓库既有校验脚本）与测试；确认 MCP 握手 `serverInfo.version = 2.6.4`、33 个工具齐全。
3. 不需要改任何工具 schema、响应解析或索引迁移逻辑；已有索引直接可用。
4. 插件发布/打包时随附新 JAR 校验和（见 Release 资产 `checksums-2.6.4.sha256` 或 Release 正文中的 SHA-256）。
