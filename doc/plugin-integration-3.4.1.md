# 插件集成说明 · v3.4.1（控制面状态一致性 & 并发写修复）

适用版本：`java-code-indexer 3.4.1`（基线 3.4.0 的 `POST /v1/refresh` 策略刷新契约不变）。
面向：直接调用 JCodeIndex MCP 工具（`index_status`、`health`、`reindex`、`refresh`）或本地 HTTP 控制面（`GET /v1/status`、`GET /v1/overview`、`POST /v1/reindex`、`POST /v1/refresh`）的插件、面板与自动化脚本。
相关 issue：Lincoln-cn/JCodeIndexer #11（并发写 SQLite 事务竞态）、#12（刷新收尾窗口状态不一致）。

## 1. 修复内容速览

| Issue | 现象 | 根因 | 3.4.1 行为 |
|---|---|---|---|
| #11 | 自动索引进行中并发调用 `reindex` 偶发 `[SQLITE_BUSY] The database file is locked (cannot commit transaction - SQL statements in progress)`；后台 job 内 `[SQLITE_ERROR] ... (cannot start a transaction within a transaction)` | 进程内共享单个 JDBC `Connection`；读/写语句在线程上直接执行，`executeInTransaction` 只同步入口，`commit`/`rollback` 不在连接互斥内；事务失败后连接可能残留 `autoCommit=false`，下一次入口再 `setAutoCommit(false)` 触发嵌套事务错误 | 单连接访问由 `ReentrantLock` 串行化（语句从创建到 `close()` 持锁，事务全程持锁）；嵌套/重入事务直接拒绝；事务遇忙锁回滚后退避重试；后台 job 整体遇忙锁自动重跑，非忙锁错误不吞 |
| #12 | 刷新收尾窗口出现 `state:"fresh"` 同时 `indexing:true`/`refreshing:true`、`job.status:"running"` | 健康度缓存（约 3 秒 TTL）中的 `fresh` 不随 `indexing=true` 降级；`index_status` 先取健康度后选 job，元数据写完但 job 尚未 `succeed` 时 `isIndexing()==false` 而任务仍 `running` | `assess(indexing=true)` 对 `fresh` 快照仅对本次返回副本降级为 `stale`/`detection:"indexing"`（不污染缓存）；`index_status` 先确定 job 再对齐健康度，`state`/`indexing`/`refreshing` 同源；所有读取入口都不再返回矛盾组合 |

## 2. #12：状态契约（面向调用方）

约束：**只要索引正在被写入或存在活动（`queued`/`running`）的索引任务，任何状态接口都不会返回 `state:"fresh"`**；`indexing` 与 `refreshing` 恒等，并与 `state` 来自同一份评估快照。

典型状态组合（均来自 `index_status`、`GET /v1/status`、`GET /v1/overview` 的项目条目、`health.project_stats[]`、`list_projects` 以及查询结果附带的 `index` 戳）：

| 场景 | `state` | `indexing` | `refreshing` | `job.status`（存在时） |
|---|---|---|---|---|
| 后台索引/完整重建进行中（`fresh` 缓存会被降级为 `stale` + `detection:"indexing"`；若真实健康度本就是 `empty`/`unknown` 等非 fresh 状态则保留真实 state） | 非 `fresh`（通常 `stale`） | `true` | `true` | `queued` 或 `running` |
| 增量刷新/策略刷新进行中 | 非 `fresh`（通常 `stale`） | `true` | `true` | `queued` 或 `running` |
| 收尾窗口：元数据已写完、`Indexer.isIndexing()` 已为 `false`，但 job 尚未进入终态 | 非 `fresh`（`fresh` 缓存降级为 `stale` + `detection:"indexing"`） | `true` | `true` | `running` |
| 任务 `succeeded` 后的下一次读取（活动表尚未清理或已清理均可） | 若索引确实新鲜则为 `fresh`，否则按真实健康度返回（如 `stale`/`empty`） | `false` | `false` | `succeeded` |
| 任务 `failed` 后 | 按真实健康度评估 | `false` | `false` | `failed` |
| 无后台活动 | 按真实健康度评估（`fresh`/`stale`/`empty`/`unknown` 等） | `false` | `false` | 最近历史任务（若存在）或 `null` |

说明：

- `indexing` 的语义是「索引器正在写入，**或**存在排队/运行中的后台索引任务」；`refreshing` 为同一布尔值（为兼容 3.4.0 前的调用方保留）。
- `detection:"indexing"` 表示当前返回的 `stale` 只是为了表达「写入中、索引正被更新」，并不必然意味着索引内容已过期；任务进入终态后评估会自动收敛，**无需调用方触发重建**。
- `job.status` 是任务完成的**权威信号**：`running`（可能带重试等待文案）→ 终态 `succeeded` / `failed`。在终态前读到 `stale` + `refreshing:true` 属于预期，不是失败也不是需要人工干预。
- 读取路径的「降级」只作用于本次响应副本，不修改缓存。`assess(false)` 仍返回缓存中的真实健康度。内部保留的 `changed_paths` 不会通过状态接口暴露。

### 对插件/面板的建议（保持 3.4.0 的集成方式即可）

1. 轮询优先调用 `POST /v1/refresh`（或 MCP `refresh`）：进行中会返回 `already_running`（复用同一任务），不会重复排队；`stale`+`refreshing:true` 时同样如此。
2. 用 `job.status` 判断任务是否结束；结束后再读取 `state` 决定是否展示「索引过期」提示。不要用 `state != "fresh"` 作为任务完成或需要手动重建的依据。
3. 如果原有代码用 `indexing || refreshing` 判断忙碌，语义不变；新增约束只是不再出现 `state=="fresh"` 且二者为 `true` 的组合。
4. 无需新增字段、无需改请求/响应结构、无需改数据库或索引格式。

## 3. #11：并发写与忙锁行为（面向调用方）

- **串行化**：索引器写入、`reindex` 触发的重建、文件监听增量刷新、控制面维护（checkpoint/Truncate）都在同一份连接互斥下排队执行；并发调用 `reindex` 的 second-flight 仍由任务表复用（`running` 任务直接返回同一 job，不再启动第二个）。不会再出现 SQLite 事务报错。
- **事务内重试**：`executeInTransaction` 对 `SQLITE_BUSY`/`SQLITE_LOCKED`（错误码 5/6、SQLState、消息或异常链命中）在回滚并恢复 `autoCommit` 成功后自动退避重试，共最多尝试 3 次（退避 100 ms / 200 ms，期间持有连接锁）。非忙锁错误（含 schema/语法/约束错误）**立即失败且不被吞**；重试耗尽后抛出原始忙锁异常，并在 ERROR/WARN 日志中保留。已提交的事务不会被重跑。
- **后台 job 重试**：`reindex` 后台任务若整体因忙锁失败，会自动重跑至多 3 次（250 ms / 500 ms 退避），期间 `job.status` 仍为 `running`，`phase` 更新为 `等待数据库写锁重试（第 N/3 次）`；成功则正常 `succeeded`，重试耗尽或非忙锁错误才 `failed`，`error` 保留原始错误文案。
- **增量索引的忙锁**：增量刷新中单文件或元数据写入遇忙锁时，不再只记 `log.error` 后当成功继续（避免静默漏文件），而是向上抛出交由后台 job 重试；其他类型异常维持原有的逐文件容错。
- 调用方可观察到的变化：忙锁时 `reindex` / `refresh` 任务可能比此前更久才进入终态（最坏约 2 次退避 + 若干次事务退避，另加 SQLite `busy_timeout` 等待）。这是内部重试，不改变返回结构。请不要在任务仍 `running` 时重复提交（重复提交只会复用同一任务，且 `refresh` 在冷却期内会返回 `cooldown`）。
- 调用方必须保持「用后关闭 JDBC 语句」的既定约定：本版本中通过 `DatabaseManager.getConnection()` 取得的语句从创建到 `close()` 持有连接互斥锁；未关闭的语句会阻塞其他线程（`StorageService` 等现有代码均为 try-with-resources）。

## 4. 兼容性

- 索引格式版本、数据库 schema、MCP 工具清单（full 档 32/34、core 档 6 个 facade）与 `OutputShaper` 契约均不变。
- 控制面路由、认证、请求/响应字段不变；仅消除了 `fresh` 与 `indexing/refreshing`、`job.status:"running"` 同时出现的矛盾组合，以及并发写下的 SQLite 错误。
- 插件侧**无需修改代码**即可受益于修复；推荐的「轮询 `/v1/refresh`，以 `job.status` 终态为准」集成方式保持不变。

## 5. 验证记录（核心仓库）

- 全量测试：`mvn -o -q test`（JAVA_HOME=`D:\Java\eclipse-jdk-21.0.7.6`）——97 个测试类 / 735 个用例，0 failures、0 errors、0 skipped。
- 新增/增强用例：`DatabaseManagerTest` 16 个（新增 5：并发原始读写与写事务串行化、嵌套事务拒绝且外层存活、独立连接持写锁时退避重试成功、重试耗尽回滚且连接可继续使用、忙锁错误分类）；`IndexHealthAssessorTest` 13 个（新增 `assess(true)` 降级且不污染缓存）；`AutoRefreshMcpTest` 11 个（新增 running 收尾窗口一致性 + `succeedIncremental` 后立即收敛）；`StorageServiceTest` 20 个（修复泄漏语句，断言不变）。
- 发布资产与校验值见 GitHub Release `v3.4.1` 与 CHANGELOG。

## 6. 已知限制 / 未决风险

- 连接互斥是进程内 `ReentrantLock`。**跨进程**（另一个 CLI 进程或外部工具直接写同一个索引库）仍由 SQLite 文件锁与 `busy_timeout=5000` 兜底：在此期间写事务可能等待并触发内部重试，最坏情况下返回忙锁错误（这是正确报错而非数据损坏）。`reindex` job 的内部重试只覆盖本进程内的瞬态争用与可重试忙锁；跨进程长期持锁仍会导致 job `failed`，调用方可稍后重新提交。
- 语句代理的锁在语句 `close()` 时释放；若调用方泄漏语句（未关闭）将阻塞其他线程（属于调用约定违背，现有 main 代码已全部 try-with-resources）。跨线程关闭语句不会释放其他线程持有的锁，仅记录 ERROR。
- 受保护连接不支持通过 `unwrap`/强制转换为 `SQLiteConnection` 使用底层驱动特性；当前仓库无此用法。
- 若事务回调抛出 `Error`（非 `Exception`），事务状态恢复不在本次最小修复范围内，可能使该连接停留在未提交状态并在下一次写事务入口被显式拒绝；属于既有语义的边界情形，未在本次扩展。
