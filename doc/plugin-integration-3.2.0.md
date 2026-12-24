# JCodeIndex 3.2.0 插件对接说明（dsh-jcodeindex）

3.2.0 是 3.1.0 之上的一次**规则校准 + 离线精度基准**版本（M3，精度基准与规则校准）。对插件 1.0.0 的对接面：**没有新增 MCP 工具、没有移除/改名任何字段、索引格式仍为 4、audit `report_schema_version` 仍为 1**。插件无需改代码即可继续工作；如需在 UI/摘要中反映校准后的归类，可参考本说明。3.1.0 的对接说明（`doc/plugin-integration-3.1.0.md`）继续有效。

---

## 1. 本次变更一览（与插件相关）

| 变更 | 类型 | 对插件的影响 |
|------|------|--------------|
| 死代码/不对称/配置规则校准（见 §2） | 行为变化（结果集合收紧） | 候选数量会减少或类别迁移；字段名与响应形状不变；仍应以 `type`/`reason`/`confidence` 做展示与跳转，不要对计数做硬编码 |
| `framework_usage` 新增 reason：`logback_xml_class`、`jackson_annotated_field`、`string_literal_mention`（uncertain）、`framework_usage` 仍为独立列表 | 只增枚举值 | 若插件 UI 有 reason→中文文案映射，请为这三个新值补充标签；未知 reason 建议原样显示 |
| **audit CLI**：`dead-code` 作用域新增收集 `framework_usage` findings，`summary.by_type.framework_usage`、`summary.framework_usage_total` | 只增可选键/类型 | 一键审计 UI 读取 `summary.by_type` 时可能出现新键 `framework_usage`；`findings[].type` 可能为 `framework_usage`（非死代码候选） |
| 基准与规则回归 `M3PrecisionBenchmarkTest`（2 用例）、`M3RuleCalibrationTest`（6 用例）、`scripts/benchmark/`、`doc/benchmark/3.2.0-precision.md` | 离线质量资产（不进入 jar 运行时路径） | 插件侧不需要调用/依赖；可用于发布验收复现 |

**兼容承诺**：`full` 档 32/34 个工具与 `core` 档 6 个 facade 的名称、字段、分页/游标、`index.refreshing`/`auto_refresh` 语义、`notice`/`index_notice` 机制、审计报告 schema 1 的结构与退出码（0/2/3/1）均不变。变化只体现为候选集合变小、符号移动到 `framework_usage` 或 `uncertain`（这是校准的目的：宁少勿滥）。

---

## 2. 规则校准摘要（插件 UI 可见变化）

### 2.1 `detect_dead_code` / audit `dead-code`

- **`framework_usage`（MCP 2.7.0 起、audit 3.2.0 起）**：正向框架/反射使用，`category: "framework_or_reflective_usage"`、`confidence: "high"`，**不是死代码候选**、不计入 `high_confidence`/`medium_confidence` 或 `total`（独立 `framework_usage_total`）；但 audit 的 `findings_total` 与 `summary.by_type.framework_usage` 会统计它们。
  - `logback_reflection_setter`：仅当 setter 对应属性出现在 `logback*.xml` 中实例化该类的元素属性子元素中（大小写/kebab 归一，如 `<queue-size>` ↔ `setQueueSize`）；class 元素没有属性子元素（旧式配置）时保留旧 `set*` 启发式；未配置的 `setX` 不再被排除。
  - `logback_xml_class`（新）：`logback*.xml` 里 `class="…"` 引用的类本身。
  - `jackson_accessor`：类带 Jackson 注解的 JavaBean 访问器（不变）。
  - `jackson_annotated_field`（新）：字段本身带 Jackson 注解，仅在 `include_fields=true`（MCP `detect_dead_code {include_fields:true}` 或 audit CLI `--include-fields`）时归入 `framework_usage`。
  - `injected_field`：`@Autowired`/`@Value`/`@Resource`/`@Inject` 字段注入（既有 reason，3.2.0 基准样本首次覆盖 `@Autowired`，同样只在 `include_fields=true` 口径下作为 `framework_usage` 输出；默认 `include_fields=false` 折叠字段）。
  - `lombok_generated_accessor`、`configuration_binding_accessor`、`persistence_accessor`、`record_accessor`：保持既有语义。
- **uncertain 新 reason `string_literal_mention`**：符号名只出现在普通字符串字面量或文本块中（例如日志消息/文档字符串），不再进入 `dead_code`（3.1.0 可能误报为 medium 候选）；`annotation_string_mention`/`text_mention_only`/`used_only_by_tests` 等既有 reason 不变。`text_occurrences` 语义不变（仍不含字符串/注释）。
- `confidence_reason` 为新 reason 提供说明文本。`dead_code[]` 项的字段、`evidence`、`verify_commands` 结构不变。

### 2.2 `read_write_asymmetry`（半接线）

- 只有名字以写动词前缀开头（`set/with/put/add/remove/delete/save/store/cache/publish/emit/send/handle/process/update/insert/upsert/append/register/…`，按驼峰/词边界大小写感知）的方法才归 **WRITE**；非写动词的 `void` 方法（如 `render()`）不归 WRITE 也不归 READ（不参与不对称判定），因此不再制造“只读不写”误报。
- owner 类带框架注解（Lombok、Jackson、`@ConfigurationProperties`、持久化 `@Entity`/`@Document` 等）时整类跳过不对称候选（其 getter/setter 由框架调用）。
- 列表字段、分页、`components_total`、`category`/`confidence`/`reason` 等结构与既有 `jcode_audit half_wired`/`audit half-wired` 输出不变；只是条目减少。

### 2.3 `audit_config_tree` / audit `config`

- **unbound 收紧**：绑定字段类型为容器（`Map`/`List`/`Set`/数组等）或嵌套 POJO（非 JDK 标量）时，该绑定键前缀下的 YAML 键视为可由 Binder 消费，不再报 `unbound_config_keys`（如 `bench.props.custom.dynamic-key`、`bench.nested.child.name`）。同时修正 `@ConfigurationProperties` 字段绑定键已含字段名时重复追加字段段的问题。
- **bound_but_unread 收紧**：绑定 owner 带 Lombok 注解（如 `@Data`，其生成方法会读取字段）时跳过，不再报（如 `LombokProps.token`）。
- 保留的 unbound/unread 仍是 **medium** 静态候选；`config_unbound`/`config_bound_but_unread` 字段结构与 `config_bound_but_unread_sample` 不变（注：audit 的 unread 标识仍是既有 `details.owner_qualified_name + "#" + field_name` 形态，未改动）。

---

## 3. audit CLI（一键审计 UI 调用）

命令行、参数、退出码、默认输出路径与 3.1.0 完全一致（见 [README.md](../README.md) 的 “Audit CLI” 章节与 [doc/plugin-integration-3.1.0.md](plugin-integration-3.1.0.md)）：

```text
java -jar java-code-indexer-3.2.0.jar audit dead-code|config|half-wired|all --project-root <p> --data-dir <d> --format md|json|both --out <dir> [--include-fields]
```

- 只读已存在索引，不启动 MCP stdio、不触发同步或后台索引；索引缺失/为空/legacy/证据不完整直接退出码 3（提示先 `--index` 或 MCP `initialize`/`reindex`）。退出码：`0` 成功、`2` 参数/配置错误、`3` 索引不可用、`1` 其他运行时错误（如写报告失败）。
- `report_schema_version: 1` 不变。**3.2.0 的增量**（均为可选/附加，不删不改既有键）：
  - `summary.by_type` 可能新增键 `framework_usage`（仅当作用域含 dead-code 时出现；`all`、`dead-code` 作用域）。
  - `summary.framework_usage_total`：dead-code 作用域内 `framework_usage` findings 总数（`all`/`dead-code` 时存在）。
  - `findings[]` 中 `type` 可能为 `"framework_usage"`：`name`/`qualified_name`/`file`/`line`/`confidence: "high"`/`reason`（如上枚举）/`verify_commands`/`evidence`/`details`（原始 MCP item）。**它们不是死代码候选**，`findings_total` 会统计它们，但 `summary.dead_code` 的计数、`by_type.dead_code`/`by_type.dead_code_uncertain` 与 high/medium 指标不包含它们。
  - 插件 UI 若按 `type` 统计，请单列 `framework_usage`（建议标签“框架/反射使用（非死代码候选）”），不要当作死代码候选展示或计入高置信死代码数。`findings_total` 现可能大于“死代码相关 findings 数”，如需只算死代码请用 `summary.dead_code.*` / `by_type.dead_code + by_type.dead_code_uncertain`。
  - 其余 `metadata`、`evidence`、`verify_commands`、`coverage`、`limits` 结构不变；`coverage.dead_code`/`half_wired` 的 `statement` 文本描述包含 3.2.0 校准说明（仅文案变化）。
- `--include-fields`（可选，3.1.0 已有）：只对 `dead-code`/`all` 的 dead-code 收集生效；启用后字段候选与字段级 `framework_usage`（`injected_field`、`jackson_annotated_field`）会出现在报告中。一键审计 UI 若沿用 3.1.0 调用方式（不带该参数）无需变更。

---

## 4. 精度基准（可选复现，不依赖插件）

- 入口：`scripts/benchmark/run-benchmark.ps1`（Windows PowerShell 5.1 或 PowerShell 7 均可；只用 `java -jar` 的 `index`/`audit` 子命令，离线、不启动 MCP、不联网）。参数：`-Jar`、`-WorkDir`、`-GroundTruth`。
- 固定样本 `scripts/benchmark/fixture/`（21 个文件：17 个生产 Java + 1 个测试 Java + `pom.xml` + `application.yml` + `logback.xml`）+ 人工标注 `scripts/benchmark/ground-truth.json`。
- 结果写入 `<WorkDir>/result.json`（确定性，无时间戳/绝对主机路径）；全部断言通过退出 0，否则 1。实跑数字、口径、覆盖与限制见 `doc/benchmark/3.2.0-precision.md`。

3.2.0 在固定样本上的实跑结论（`audit all` 默认口径）：

- dead-code `high` 候选精确率 **1.0000（4 TP / 0 FP）**；召回代理 **0.6667（4 TP / 2 FN / 6 真值）**（两个 FN 为设计上对 `@Data` 非访问器方法与 record 私有方法的整类保守排除，3.2.0 未放宽）。
- `framework_usage` 17 条（`logback_xml_class` 1、`logback_reflection_setter` 1、`lombok_generated_accessor` 5、`configuration_binding_accessor` 9、`jackson_accessor` 1）；另以 `--include-fields` 实跑断言 `bench.App.injectedProps` → `injected_field`、`bench.JacksonFieldOnly.aliasField` → `jackson_annotated_field`。`@Autowired` 字段注入示例位于 `bench.App.injectedProps`。
- `read_write_asymmetry` 1 条（真半接线 `bench.HalfWired`，3.1.0 为 6 条）；配置 `unbound` 2 条、`bound_but_unread` 2 条（3.1.0 为 4/3）。
- 兼容提示：3.1.0 的基线实跑（同一夹具）为 `findings_total=28`、`dead_code=10`（high 4 + medium 6）、`dead_code_uncertain=5`、`read_write_asymmetry=6`、`config_unbound=4`、`config_bound_but_unread=3`、无 `framework_usage` 类型。

**何时不该用**：样本是人工构造的最小回归集，不是真实仓库抽样；该数字不代表任意项目的精度/召回率。基准仅适合作为“修改规则后精度不回退”的回归门禁。

---

## 5. 已知限制 / 风险（插件侧提示）

- 静态规则仍不执行反射/SpEL/模板求值；Lombok/Jackson/Spring 归类来自注解与源码形态，不是运行态追踪。真实项目中复杂配置（自定义 `Converter`、`@ConstructorBinding`、`Environment` 动态拼接 key 等）仍可能漏报/误报。
- 规则收紧后可能“少报”真实问题：`audit_config_tree` 对容器/嵌套 POJO 键前缀的放宽可能漏掉真实未绑定子键；半接线对框架注解 owner 的整类跳过可能漏掉框架类中真实未接线的 setter。这是“宁少勿滥”的权衡，需人工结合 `verify_commands` 复核。
- `logback*.xml` 无法解析或 class 元素没有属性子元素时退回旧的 `set*` 启发式（偏保守，不会把已配置 setter 误报为死代码）。
- 插件的 `auto_refresh`/`index.refreshing`/`notice` 行为与 3.1.0 一致，未变。升级只需替换核心 jar（3.2.0）并核对本说明；无需数据库迁移或索引重建（索引格式仍为 4）。
