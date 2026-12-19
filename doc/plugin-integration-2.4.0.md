# JCodeIndex 2.4.0 核心侧完成报告与插件对接说明

> 日期：2026-12-19
> 范围：JCodeIndex 核心仓（`D:\IdeaProjects\JcodeIndex`）。
> 状态：核心侧改动只在本地工作区，**尚未 commit / push / 发布 GitHub Release / 更新原生二进制与 SHA-256 / 更新插件版本常量**。2.4.0 包含 2.2.0、2.3.0 的全部能力；此前契约见 [plugin-integration-2.2.0.md](plugin-integration-2.2.0.md)、[plugin-integration-2.3.0.md](plugin-integration-2.3.0.md)。
> 本地产物：`target/java-code-indexer-2.4.0.jar`（shaded；`java -jar target/java-code-indexer-2.4.0.jar --version` → `java-code-indexer v2.4.0`）。

---

## 1. 本轮针对用户反馈的修复与核对

用户反馈来自一次真实审计（jairouter 项目，2006 文件 / 30,589 符号 / 21,842 代码块，但索引混入 `.gitignore` 已忽略的 `innerdoc/` 与 shell 脚本；`detect_dead_code` 返回 4,641 行、几乎全为误报；某些工具输出过大）。

| 用户反馈 | 2.4.0 核心侧处理 |
|---|---|
| 索引范围与 `.gitignore` 不一致：`innerdoc/`、shell 脚本被索引；`find_references("ApiKeyService")` 被 `innerdoc/tmp/src_backup.java` 污染 | 新增统一作用域 `ProjectScope`：全量索引、增量索引、过期文件清理、`search_code` 工作区文本扫描共用同一套 `.gitignore`（根/嵌套、`!` 取反、锚定、仅目录、`.git/info/exclude`）+ 内置排除目录 + `exclude_patterns` 规则。默认 `respect_gitignore: true`；可在 `config.yaml` 显式关闭。升级后需 `reindex` 一次，旧符号会被清理。 |
| `config.yaml` 里配置了 `include_patterns`/`exclude_patterns` 也不生效；希望 `.sh` 等脚本可配置 | **已修复**：`ConfigLoader` 此前完全没有读取这两个键（只存在于 `Config` 字段）。现在从 `config.yaml`（YAML 列表或逗号/换行分隔字符串）读取 `include_patterns`、`exclude_patterns`、`respect_gitignore`。默认 `include_patterns` 现在包含 `.kt/.kts/.scala/.sc/.sh/.bash/.zsh/.ksh/.fish`（Java、YAML/Properties/.env、pom/build.gradle 保留）。`include_patterns` 只限制**进入索引**的文件，不限制 `search_code` 的文本扫描；`.gitignore` 与 `exclude_patterns` 则同时约束两者。 |
| `search_code` 默认 `source:"all"` 扫描整个工作区，不受 `.gitignore` 约束；文档/备份/脚本污染检索 | 工作区扫描现在默认服从 `.gitignore` 与 `exclude_patterns`（`include`/`exclude` 只能进一步收窄）；结果新增 `search_scope` 回显实际范围。`include_patterns` 仍不限制文本检索（这正是 2.3.0 “扩大检索范围”的目的：YAML/XML/Markdown/脚本即使不进索引也能被文本命中）。 |
| `detect_dead_code` 返回 4,641 行、几乎全是误报：`find_references` 为 0 的 `SecurityUtils.generateId()`、`ReactorTimeouts` 等其实被使用；record/DTO、Lombok、Jackson 字段、`@Bean`/`@Scheduled`/`@EventListener`/`@PostMapping` 回调、`@ConfigurationProperties` setter 全被列出 | **重写检测器**（见第 3 节）：非 Java、测试源、record/Lombok DTO/接口/枚举、`@Override`、框架入口与受管字段、注入字段默认排除；剩余候选再用索引内全部 `.java` 的纯文本出现次数交叉核对：>1 次视为“仍有使用证据”排除，仅 1 次才给 `high`；字段默认折叠（`include_fields: true` 才输出）。每个候选附 `confidence`、`reason`、`text_occurrences`；`excluded_by` 说明排除了多少、为何排除；`text_scan`/`coverage` 说明覆盖与边界。**结果仍是候选清单，不是确定性结论**。 |
| `find_conditional_beans` 不传 `config_overrides` 时一次返回 143 条 `unknown`，约 83 KB | 默认折叠 `unknown`：只返回 `present`/`absent` 的名单与 `beans[]` 明细，`unknown` 折叠为 `summary.unknown` / `unknown_total` 计数并附 `hint`；需要时传 `include_unknown: true` 展开名单与明细（`summary.unknown_expanded` 标示）。提示调用方配合 `config_overrides` 才能把 `@ConditionalOnProperty` 判成 `present`/`absent`。 |
| `detect_dead_code` 输出字段臃肿，压过有效结果 | 每项精简为 `name`、`qualified_name`、`kind`、`file`、`line`、`reason`、`confidence`、`text_occurrences`（字段项另带 `is_field`）；`summary` 给全量计数，`truncated` 为被 `limit` 截掉的数量。 |
| `index.db` 约 118 MB，但 `index.db-wal` 残留约 11.6 MB；重索引后 WAL 未合并回主库 | 全量索引与增量索引结束后调用 `PRAGMA wal_checkpoint(TRUNCATE)`（`DatabaseManager.checkpointWalTruncate()`，返回 `WalCheckpointResult(busy, logFrames, checkpointedFrames)`）。有其他连接在读时可能部分完成，仅记录日志、不影响索引结果。 |
| 工具描述/技能文档与实际行为不符 | 核心侧 `search_code`、`find_conditional_beans`、`detect_dead_code` 的 MCP 工具描述已同步更新；README、README.zh-CN、CHANGELOG 已更新。**插件侧 SKILL 加载报错 “loaded skill jcodeindex source must be a string” 属于插件实现问题，不在核心仓**（见第 5 节）。 |

---

## 2. 配置与作用域规则

`config.yaml` 新增/明确读取的键：

```yaml
respect_gitignore: true        # 默认 true；false 时不读取 .gitignore（仍排除内置目录与 exclude_patterns）
include_patterns:              # 仅限制进入索引的文件；不影响 search_code 文本扫描
  - "**/*.java"
  - "**/*.kt"
  - "**/*.kts"
  - "**/*.scala"
  - "**/*.sc"
  - "**/*.sh"
  - "**/*.bash"
  - "**/*.zsh"
  - "**/*.ksh"
  - "**/*.fish"
  - "**/*.yml"
  - "**/*.yaml"
  - "**/*.properties"
  - "**/*.env"
  - "**/pom.xml"
  - "**/build.gradle"
  - "**/build.gradle.kts"
exclude_patterns:              # 索引与 search_code 文本扫描都跳过（在 .gitignore 之后应用）
  - "**/target/**"
  - "**/build/**"
  - "**/.git/**"
  - "**/node_modules/**"
```

作用域应用顺序：内置排除目录（`target`、`build`、`.git`、`node_modules`、`.jindexer`、`.idea`）→ `.gitignore`（根与嵌套 `.gitignore`、`!` 取反、锚定、仅目录规则、`.git/info/exclude`）→ `exclude_patterns` →（仅索引）`include_patterns` → 请求级 `include`/`exclude`。

- 支持 YAML 列表，也支持逗号/换行分隔的字符串；非法类型会记录告警并忽略该键。
- 变更 `.gitignore` 或上述配置后需要 `reindex` 才会同步：全量重建时已变为被忽略的文件会从索引中删除；增量监听会跳过新进入排除范围的文件。
- 对 jairouter：默认规则会自动排除 `innerdoc/` 与未纳入 `include_patterns` 的 shell 脚本；若确实需要索引 shell，可保留默认包含模式；若需要把被忽略路径纳入，显式设 `respect_gitignore: false` 后重建。**不要指望 `find_references`/`get_call_graph`/`detect_dead_code` 看到被忽略文件中的用法**——它们只读索引。
- `search_code` 结果新增 `search_scope`：

```json
"search_scope": {
  "gitignore_applied": true,
  "config_exclude_patterns": ["**/target/**", "**/build/**", "**/.git/**", "**/node_modules/**"],
  "include_patterns_applied_to_text_scan": false,
  "note": "工作区文本检索（source=all/files）服从 .gitignore、内置排除目录与 exclude_patterns；include_patterns 只在索引构建时限制进入索引的文件，不限制文本检索覆盖的未索引文本类型。命中范围以 workspace_scan.truncated 为准，仍建议用 git grep 做最终核对。"
}
```

被 `.gitignore`/`exclude_patterns` 排除的文件不会出现在 `matches[]`，也不计入 `workspace_scan.files_scanned`。

---

## 3. `detect_dead_code` 新契约

参数：`limit`（默认 50，夹紧 1–500）、`include_fields`（默认 `false`）、多项目时 `project`。

输出：

```json
{
  "project": "jairouter",
  "summary": {
    "total_candidates": 164, "returned": 50, "truncated": 114, "include_fields": false,
    "high_confidence": 40, "medium_confidence": 124,
    "scanned_symbols": 30589, "java_unreferenced_symbols": 4621
  },
  "dead_code": [
    { "name": "orphanHelper", "qualified_name": "com.example.Orphan.orphanHelper", "kind": "METHOD",
      "file": "src/main/java/com/example/Orphan.java", "line": 12,
      "reason": "no_stored_references_and_single_text_occurrence",
      "confidence": "high", "text_occurrences": 1 }
  ],
  "total": 164,
  "excluded_by": { "non_java_source": 210, "test_source": 120, "record_dto": 38, "text_evidence_of_usage": 900 },
  "text_scan": { "performed": true, "files_scanned": 2006, "files_unreadable": 0, "complete": true },
  "coverage": "…",
  "notice": "detect_dead_code 返回的是降噪后的候选清单，不是确定性结论：…删除前必须人工复核。"
}
```

- `text_evidence_of_usage`：标识符（简单名）在索引内所有 `.java` 源码的纯文本中出现多于 1 次 → 视为仍被使用，**直接排除**（不再进入候选）。因为按简单名统计，常见短名（`get`、`run`、`value` 等）几乎总会被排除——结果偏高精度、非穷尽。
- `confidence`：`high` = 结构化引用为 0、文本扫描完整且仅出现 1 次；`medium` = 文本扫描缺失/不完整或无法确认唯一出现。`reason` 给出具体原因（`no_stored_references_and_single_text_occurrence`、`no_stored_references_text_scan_unavailable`、`no_stored_references_text_scan_incomplete_or_ambiguous`）。
- `excluded_by`（出现过的原因）：`non_java_source`、`test_source`、`interface_type`、`record_dto`、`enum_type`、`lombok_dto`、`framework_entrypoint`、`field_excluded_by_default`、`record_component`、`lombok_dto_field`、`framework_managed_field`、`injected_field`、`interface_constant`、`enum_field`、`main_method`、`override_method`、`record_accessor`、`record_method`、`interface_method`、`enum_method`、`lombok_class_method`、`framework_class_method`、`text_evidence_of_usage`。
- 字段默认折叠；`include_fields: true` 时字段项带 `is_field: true`，且仍会经过上面的排除与文本核对。
- 不覆盖：反射、动态代理、SpEL、注解/XML 装配、跨模块未索引调用方、被 `.gitignore`/排除范围屏蔽的调用方、生成代码。删除前必须 `git grep`（含 ignored 文件）或运行态复核。
- `summary.truncated` 是**数字**（被 `limit` 截掉的候选数），不是布尔；`summary.total_candidates` 是降噪后的全部候选数，`dead_code.length == min(limit, total_candidates)`。

---

## 4. 其他契约变化

### 4.1 `find_conditional_beans`

新增参数 `include_unknown`（默认 `false`）。默认响应：

```json
{
  "summary": { "total": 143, "present": 1, "absent": 0, "unknown": 142, "returned": 1, "truncated": 0, "unknown_expanded": false },
  "unknown": [], "unknown_total": 142, "unknown_folded": true,
  "hint": "unknown 明细已折叠（共 142 条）：传 include_unknown=true 可展开查看；先提供 config_overrides 假设配置（如 app.jwt.enabled=false）可让更多 @ConditionalOnProperty 条件变为 present/absent。",
  "beans": []
}
```

`include_unknown: true` 时 `unknown` 名单与 `beans[]` 中包含 unknown 明细（排序 absent → unknown → present），且 `unknown_expanded: true`、不再有 `unknown_folded`/`hint`。`present`/`absent` 名单最多 `limit` 个，`summary` 计数不受 `limit` 影响。

### 4.2 `search_code`

除 `search_scope` 外字段不变；被忽略/排除路径不再进入工作区扫描。工具描述与 README 已改为“默认服从 `.gitignore`”。

### 4.3 WAL checkpoint

- `DatabaseManager.checkpointWalTruncate()` 同步执行 `PRAGMA wal_checkpoint(TRUNCATE)`，返回 `WalCheckpointResult(boolean busy, int logFrames, int checkpointedFrames)`。
- `Indexer.index()` 与 `Indexer.incrementalReindex()` 结束后调用（`finally` 之后、锁释放前），失败只记录日志，不影响索引结果与状态。有多个进程同时打开数据库（例如插件面板的 CLI 进程并行索引）时可能 busy 部分完成。
- 这不能替代“只保留一个索引调度器”：插件侧仍应避免 CLI 子进程与 MCP 同时索引同一个库（2.2.0 报告的调度统一事项仍然适用）。

---

## 5. 插件侧（DSH 插件 agent）需要处理的事项

1. **升级与发布**：`runtime.js` 的 `JCODEINDEX_VERSION` → `2.4.0`；更新 Release 下载 URL、三平台原生包名、SHA-256、`check-package` 的 JAR 哈希/文件清单、smoke 工具数量。本地联调可把 `jarPath` 指向 `D:\IdeaProjects\JcodeIndex\target\java-code-indexer-2.4.0.jar`。核心尚未 commit / push / release，**在发布前不要把插件常量指向不存在的资产**。
2. **修复技能加载失败**：用户报告 `Error: loaded skill "jcodeindex" source must be a string`。核心仓不注册 DSH 技能；请在插件仓检查 `lib/index.js` 的技能注册：DSH 期望技能定义里的 `source` 是字符串，而插件当前传的是 `{ name, description, content }`（或 `content` 字段名不对），按 DSH 实际 schema 改为 `source: <字符串>` 后再验证 `skill jcodeindex` 可加载。
3. **模型提示词 / SKILL 更新**：
   - SSE（`.gitignore`）生效后，查被忽略目录（如 `innerdoc/`）的文本要说明“默认搜不到”；先检查 `search_scope.gitignore_applied`，必要时在 `config.yaml` 设 `respect_gitignore: false` 并 `reindex`。`include/exclude` 不能绕过 `.gitignore`。
   - `search_code` 的 `include_patterns` 只限制索引，文本命中 YAML/XML/Markdown/脚本属正常；结果看 `matches[]`、`workspace_scan.truncated`、`has_more`/`next_offset`、`search_scope`。
   - `detect_dead_code` 只是“降噪后的候选清单”：先看 `summary`/`excluded_by`/`text_scan`/`coverage`，`high` 也不代表可直接删除；不传 `include_fields: true` 时字段不在候选中。
   - `find_conditional_beans` 默认不含 `unknown` 明细；需要审计未知项时传 `include_unknown: true`，并尽量提供 `config_overrides`。
   - 旧索引（2.2.0 及更早建立）升级后需完整 `reindex` 一次：新增的配置绑定/条件/方法引用/新作用域数据不会由旧索引自动补齐。
4. **面板/展示（可选）**：面板可展示 WAL 文件大小与 checkpoint 状态；调度统一（面板重建走控制面 `/v1/reindex` + `/v1/status`，停止额外 CLI `--index` 子进程）仍是 2.2.0 报告的 P0，本轮未在核心侧改动。
5. **重新验证 jairouter**：升级后对 jairouter 执行完整 `reindex`（或在本地控制台触发），确认 `innerdoc/` 不再进入索引、`find_references("ApiKeyService")` 不再被 `innerdoc/tmp/src_backup.java` 污染、`detect_dead_code` 不再返回字段/DTO/框架入口；这些需要实际重跑旧索引后验证。

---

## 6. 验证记录

| 项目 | 命令 / 结果 |
|------|-------------|
| 编译 | `mvn -o -q compile -DskipTests` → exit 0 |
| 全量测试 | `mvn -o -q test` → exit 0；surefire 75 个套件、**585 个测试，0 failures / 0 errors / 0 skipped**（约 82 秒） |
| 新增测试 | `ProjectScopeTest`（5）、`IndexerScopeIntegrationTest`（3）、`WorkspaceSearchScopeTest`（2）、`McpDeadCodeTest`（2）、`DatabaseManagerTest` 新增 WAL checkpoint 测试（该类共 11） |
| 打包 / 版本 | 见文首“本地产物”；打包后以 `java -jar … --version` 校验 |

测试覆盖：`.gitignore`（目录/通配/锚定/嵌套/取反/`.git/info/exclude`）与 `exclude_patterns`/`include_patterns` 组合；全量/增量/清理对新作用域的执行；`search_code` 文本扫描服从 `.gitignore` 与 `exclude_patterns`、不受 `include_patterns` 限制及 `respect_gitignore:false` 的恢复；`detect_dead_code` 对 record/Lombok DTO/字段/框架入口/`@Override`/文本证据的降噪与 `include_fields`/`limit` 行为；`find_conditional_beans` 默认折叠与 `include_unknown: true` 展开；WAL checkpoint 结果。

---

## 7. 改动文件索引（2.4.0 相对 2.3.0）

- 新增：`src/main/java/com/sodlinken/jindexer/util/ProjectScope.java`
- 修改：
  - `src/main/java/com/sodlinken/jindexer/analysis/DeadCodeDetector.java`（重写检测、降噪、文本核对）
  - `src/main/java/com/sodlinken/jindexer/config/Config.java`（`respectGitignore`、默认 `includePatterns`）
  - `src/main/java/com/sodlinken/jindexer/config/ConfigLoader.java`（读取 `include_patterns`/`exclude_patterns`/`respect_gitignore`）
  - `src/main/java/com/sodlinken/jindexer/indexer/Indexer.java`（统一作用域、增量/清理过滤、WAL checkpoint）
  - `src/main/java/com/sodlinken/jindexer/search/CodeSearchEngine.java`（作用域接入工作区扫描，新增带 `Config` 的重载）
  - `src/main/java/com/sodlinken/jindexer/mcp/McpServer.java`（`callDetectDeadCode`、`find_conditional_beans` 折叠、`buildSearchResult` 的 `search_scope`、工具描述）
  - `src/main/java/com/sodlinken/jindexer/storage/DatabaseManager.java`（`checkpointWalTruncate()` / `WalCheckpointResult`）
  - `pom.xml`（2.4.0）、`CHANGELOG.md`、`README.md`、`README.zh-CN.md`、`doc/plugin-integration-2.4.0.md`（本文）
- 新增测试：`src/test/java/com/sodlinken/jindexer/util/ProjectScopeTest.java`、`src/test/java/com/sodlinken/jindexer/indexer/IndexerScopeIntegrationTest.java`、`src/test/java/com/sodlinken/jindexer/search/WorkspaceSearchScopeTest.java`、`src/test/java/com/sodlinken/jindexer/mcp/McpDeadCodeTest.java`；`src/test/java/com/sodlinken/jindexer/mcp/McpAuditFeatureTest.java`、`src/test/java/com/sodlinken/jindexer/storage/DatabaseManagerTest.java` 有更新。
- 2.2.0 / 2.3.0 的其余改动保持原样未回退。
