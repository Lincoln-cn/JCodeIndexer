# JCodeIndex M3 精度基准（scripts/benchmark）

本目录是一套**可离线复现**的人工标注精度基准，用来衡量 JCodeIndex 静态审计在“真实误报形态”上的表现：

- `detect_dead_code` 的 `high` 候选精确率与召回代理（TP/FP/FN 与口径见下）；
- `framework_usage` 归类（Logback XML、Lombok、Jackson、`@Autowired` 字段注入、`@ConfigurationProperties` 绑定 setter/读取器）；
- `read_write_asymmetry`（半接线组件）；
- `audit_config_tree` 的 `unbound_config_keys` 与 `bound_but_unread_fields`。

报告结论与数字见 [doc/benchmark/3.2.0-precision.md](../../doc/benchmark/3.2.0-precision.md)。

## 目录结构

```
scripts/benchmark/
├─ README.md                本文件
├─ ground-truth.json        人工标注真值（期望集合 + 摘要数字）
├─ run-benchmark.ps1        可复现运行入口（Windows PowerShell 5.1 / PowerShell 7 均可）
└─ fixture/                 固定样本（21 个文件：18 个 Java + 1 个测试 + yml + logback.xml + pom.xml）
```

`fixture/` 是一个**不参与编译**的静态 Java 工程样本（真实项目里 `pom.xml`、Lombok、Spring、Jackson、Logback 依赖由 IDE/Maven 提供；JCodeIndex 只做源码解析，不需要依赖解析成功）。运行脚本时它会被复制到 `target/benchmark/work/<name>/project`，索引数据库、日志、报告都写在工作目录下，不会污染样本目录。

## 运行

前置：JDK 21、离线 Maven 可用（打包 `target/java-code-indexer-3.2.0.jar`），无需网络。

```powershell
$env:JAVA_HOME = 'D:\Java\eclipse-jdk-21.0.7.6'
D:\Programs Files\maven\apache-maven-3.9.11\bin\mvn.cmd -o -q -DskipTests package
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\benchmark\run-benchmark.ps1
```

脚本会：

1. 重建工作目录（默认 `target/benchmark/work/3.2.0`，可用 `-WorkDir` 改）：把 `fixture/` 复制到 `<work>/project`；
2. 运行 `java -jar <jar> index --project-root <work>/project --data-dir <work>/data` 建立临时索引（约 1–2 秒，写日志到 `<work>/logs/`）；
3. 运行 `java -jar <jar> audit all --project-root <work>/project --data-dir <work>/data --format json --out <work>/out`；
4. 额外运行 `java -jar <jar> audit dead-code --project-root <work>/project --data-dir <work>/data --format json --out <work>/out-fields --include-fields`，断言字段级框架使用面（`framework_usage_include_fields`：`bench.App.injectedProps` → `injected_field`；`bench.JacksonFieldOnly.aliasField` → `jackson_annotated_field` 由 JUnit `M3RuleCalibrationTest` 覆盖）；
5. 读取最新生成的 audit JSON 报告，与 `ground-truth.json` 逐项比对；
6. 把确定性结果写到 `<work>/result.json` 并打印摘要；**所有断言通过时退出码 0，否则 1**（不一致项打印为 `FAILED checks`）。

参数：

| 参数 | 默认值 | 说明 |
|------|--------|------|
| `-Jar <path>` | `target\java-code-indexer-3.2.0.jar` | 待测 jar；相对路径按仓库根解析。传入 `target\java-code-indexer-3.1.0.jar` 可做基线对比（此时预期断言会因缺少新规则而失败，这是基线的预期行为） |
| `-WorkDir <path>` | `target\benchmark\work\3.2.0` | 工作目录（会被清空重建：`project/`、`data/`、`out/`、`logs/`、`result.json`） |
| `-GroundTruth <path>` | `scripts\benchmark\ground-truth.json` | 人工标注真值文件 |

脚本只用 `java -jar` 的索引/审计子命令，**不启动 MCP stdio 服务器、不依赖模型会话、不联网**；对 jar 的唯一要求是能运行 `--version`、`index`、`audit all`。

## 结果文件 `result.json`

确定性输出（不含时间戳、主机路径）：同一 jar 与同一真值重复运行内容一致。字段：

```json
{
  "benchmark": "jcodeindex-m3-precision",
  "schema_version": 1,
  "jar": { "file": "java-code-indexer-3.2.0.jar", "sha256": "…", "version": "java-code-indexer v3.2.0" },
  "audit": { "findings_total": 35, "by_type": { "config_bound_but_unread": 2, "config_unbound": 2, "dead_code": 8, "dead_code_uncertain": 5, "framework_usage": 17, "read_write_asymmetry": 1 } },
  "dead_code": {
    "high_candidates": 4, "medium_candidates": 4, "truth_high_eligible": 6,
    "tp": 4, "fp": 0, "fn": 2, "precision": 1.0, "recall_proxy": 0.6667,
    "tp_symbols": ["…"], "fp_symbols": [], "fn_symbols": ["…"],
    "high_candidates_listed": ["…"], "medium_candidates_listed": ["…"],
    "uncertain": { "<qualified_name>": "<reason>" },
    "framework_usage": { "<qualified_name>": "<reason>" }
  },
  "read_write_asymmetry": ["bench.HalfWired"],
  "framework_usage_include_fields": { "bench.App.injectedProps": "injected_field" },
  "config_unbound": ["bench-typo.provider", "bench.unbound-key"],
  "config_bound_but_unread": ["bench.BenchProps.orphan#orphan", "bench.OrphanProps.token#token"],
  "checks": { "ok": true, "failures": [] }
}
```

原始 audit 报告在 `<work>\out\<yyyyMMdd-HHmmss-SSS>-all.json`（`report_schema_version: 1`，字段见 README 的 Audit CLI 章节），其 `metadata.index.state` 应为 `fresh`；`--include-fields` 的 dead-code 报告在 `<work>\out-fields\` 下。`framework_usage_include_fields` 是 `audit dead-code --include-fields` 结果中 `framework_usage` findings 的子集映射（`qualified_name → reason`），用来确认默认口径下被折叠的字段级框架使用面（`injected_field`、`jackson_annotated_field`）。`config_bound_but_unread` 的标识使用报告 `findings[].details.owner_qualified_name + "#" + field_name`（`owner_qualified_name` 沿用 3.1.0 起的字段限定名形态，如 `bench.BenchProps.orphan`；这是既有报告格式，3.2.0 未改动）。

## 度量口径

- **high 候选** = audit 报告中 `type == "dead_code"` 且 `confidence == "high"` 的符号集合（audit 只读一次索引，`dead_code` 列表即 `detect_dead_code` 的候选列表，默认 `include_fields=false`、`include_uncertain=true`）。
- **high_eligible_truth** = 人工判定“真正未被生产/测试/框架使用、且内部可见（private/package-private），按口径应可被 high 召回”的符号；本样本为 6 个：
  `bench.JacksonDto.internalHelper`、`bench.MentionSamples.realUnusedMethod`、`bench.RealDead.neverCalledPackagePrivate`、`bench.RealDead.neverCalledPrivate`、`bench.BenchDto.internalNote`、`bench.BenchRecord.hiddenHelper`。
- **TP** = high 候选 ∩ high_eligible_truth；**FP** = high 候选 − high_eligible_truth；**FN** = high_eligible_truth − high 候选。
- **precision** = TP / (TP + FP) = 4/4 = **1.0000**；**recall_proxy** = TP / (TP + FN) = 4/6 ≈ **0.6667**。
- 这里叫 **recall 代理**而不是召回率：真值只覆盖本样本内人工判定为“应可被 high 召回”的内部符号，不是整个 Java 生态的死代码全集；“真死但 public/protected”只可能进 `medium`（按规则最高置信度），不计入 high 召回分母，单列为 `medium_candidates_listed`。
- **medium / uncertain / framework_usage / read_write_asymmetry / config_*** 不进入 high 的 precision/recall，而是逐项做集合断言：
  - `framework_usage`：`{qualified_name: reason}` 映射完全相等；
  - `dead_code_uncertain`：`{qualified_name: reason}` 映射完全相等；
  - `read_write_asymmetry`：`qualified_name` 集合相等；
  - `config_unbound`：`details.normalized_key` 集合相等；
  - `config_bound_but_unread`：`details.owner_qualified_name + "#" + details.field_name` 集合相等；
  - `summary.by_type`、`findings_total`、`high_confidence`、`medium_confidence`、`half_wired.components_total` 与真值完全相等。

## 样本设计与覆盖的真实误报形态

| 样本文件 | 形态 | 期望（3.2.0） |
|----------|------|---------------|
| `BenchAppender.java` + `logback.xml` | Logback XML `class="bench.BenchAppender"` 反射实例化；`setPattern` 由 XML 元素属性调用；`setNotInXml` 不在 XML 中 | 类 → `framework_usage`（`logback_xml_class`）；`setPattern` → `framework_usage`（`logback_reflection_setter`）；`setNotInXml` → 不归框架，因 public 为 `dead_code` medium（`public_api_no_internal_usage`） |
| `JacksonDto.java` | `@JsonSerialize` 类；getter/setter 由 Jackson 调用；private `internalHelper` 真未用 | `getValue`/`setValue` → `framework_usage`（`jackson_accessor`）；`internalHelper` → high（TP） |
| `JacksonFieldOnly.java` | 仅字段带 `@JsonProperty`（无类级 Jackson 注解） | `aliasField` 若 `include_fields=true` 归 `framework_usage`（`jackson_annotated_field`），默认不列字段；样本类不出现在 high |
| `App.java` 的 `@Autowired` 字段 | `@Autowired private BenchProps injectedProps;`（生产代码无直接调用） | 默认口径（`include_fields=false`）折叠字段；`audit dead-code --include-fields` 时归 `framework_usage`（`injected_field`），不进入 `dead_code` 候选 |
| `BenchDto.java`（`@Data`） | Lombok 生成访问器的显式 getter/setter；类内 private 方法 | getter/setter → `framework_usage`（`lombok_generated_accessor`）；`internalNote` 被 `lombok_class_method` 保守排除 → 不报 high（FN，见“局限”） |
| `LombokView.java`（`@Data`） | 只调用 `getValue`，不直接调用 `setValue` | `setValue` → `framework_usage`（`lombok_generated_accessor`），不进入半接线/死代码 |
| `BenchRecord.java` | record 生成访问器；private `hiddenHelper` 真未用 | 访问器不归死代码；`hiddenHelper` 被 `record_method` 保守排除（FN） |
| `BenchProps.java` + `application.yml` | `@ConfigurationProperties`：`host` 被读取、`orphan` 从未读取、`custom` 是 `Map<String,String>` 由 `custom.dynamic-key` 消费 | getter/setter → `framework_usage`（`configuration_binding_accessor`）；`orphan` → `config_bound_but_unread`；`custom.dynamic-key` 不报 unbound |
| `NestedProps.java` / `NestedChild.java` | 嵌套配置对象 `bench.nested.child.name`；`NestedChild` 的访问器由 Binder 经嵌套路径调用 | `nested.child.name` 不报 unbound；`NestedProps.setChild`、`NestedChild.getName/setName` → `framework_usage`（`configuration_binding_accessor`） |
| `LombokProps.java`（`@Data` + `@ConfigurationProperties`） | 字段 `token` 未被生产源码读取，但 Lombok 生成的 equals/hashCode/toString 读取字段 | 不报 `bound_but_unread`（3.2.0 起跳过带 Lombok 注解的绑定 owner） |
| `OrphanProps.java` | `token` 已绑定、getter/setter 均无生产调用 | `config_bound_but_unread`（真） |
| `HalfWired.java` + `DashboardView.java` | 真半接线（`getState` 被调用、`setState` 未被调用）；`void render()` 是非写入动作方法 | 只有 `HalfWired` → `read_write_asymmetry`；`render` 不进入半接线（非写入 void 归 OTHER），但作为 public 方法仍为 `dead_code` medium |
| `RealDead.java` | 真未用类（public → medium）、private/package-private 方法（high）、private 未用字段（默认不列） | `neverCalledPrivate`/`neverCalledPackagePrivate` → high（TP）；类 → medium |
| `MentionSamples.java` | 注释提及、注解字符串提及、普通字符串字面量提及、真正未提及 | 类 → uncertain `text_mention_only`；`annotationOnlyMethod` → `annotation_string_mention`；`stringOnlyMethod` → `string_literal_mention`（3.2.0 新增，3.1.0 会误报为 high/medium 候选）；`realUnusedMethod` → high（TP）；仅注释中出现的名字没有符号声明，不进入符号级标注 |
| `TestOnly.java` + `TestOnlyTest.java` | 仅测试代码使用 | 类与方法 → uncertain `used_only_by_tests`，不进 `dead_code` |
| `application.yml` 其余键 | `bench.unbound-key`（无绑定）、`bench-typo.provider`（前缀拼写错误） | `config_unbound`（真） |

## 更新真值 / 新增样本

1. 修改或新增 `fixture/` 中的样本（保持样本**最小、可解释**；每个文件头注释写明它覆盖的形态）。
2. 人工先改 `ground-truth.json`（不要照抄工具输出——真值来自人工审查），再运行脚本看 `FAILED checks`：不一致要么是规则缺陷（改实现），要么是真值标错（改真值并在说明里写清理由）。
3. 规则或样本变更导致 `summary` 数字变化时，同步更新 `expected_summary` 与 `doc/benchmark/<version>-precision.md`。
4. 真值文件里的集合都按字符串排序存放；脚本比对时与顺序无关，因此增删条目只需保持 JSON 合法。
5. `checks.ok=false` 时 `result.json` 仍会写出，便于对比差异；不要把失败结果提交为“基准通过”。

## 何时不该用 / 已知限制

- **不是通用召回率评测**：21 个文件的合成样本只覆盖 M3 列出的误报形态，样本量小且为人工构造；precision=1.0 只说明“在该固定样本上 high 没有误报”，不代表任意真实仓库上 high 精确率都是 100%。不要在 release note 里把 `recall_proxy=0.6667` 当作全局死代码召回率。
- **FN 是设计上的保守**：`BenchDto.internalNote`（`@Data` 类的方法）与 `BenchRecord.hiddenHelper`（record 的方法）被整类排除；这是“宁少勿滥”的既有规则，不在 3.2.0 放宽。若要统计“所有死代码”，应把这两类排除作为单独口径评估。
- **规则是静态的、名称/形态级的**：不做反射求值、SpEL/模板求值、跨模块/未索引调用方分析；Lombok/Jackson/Spring 的判定来自注解与源码形态，不是运行态追踪。真实项目的 `@ConfigurationProperties` 自定义 `Converter`/`@ConstructorBinding`/`Environment` 动态 key 构造等可能仍造成误报或漏报。
- **只度量 `audit all` 的 JSON 输出**（等价于 MCP `jcode_audit all` 服务层结果），不覆盖分页、`export`、`detail`/`fields` 投影与 `index.refreshing` 等交互行为；这些由 JUnit 测试覆盖。
- **字段注入只在 `--include-fields` 口径下断言**：默认 `audit all` 使用 `include_fields=false`，字段候选被折叠；脚本额外运行 `audit dead-code --include-fields` 并比对 `framework_usage_include_fields`。`@Value`/`@Resource`/`@Inject` 与其它字段级注解未在本样本中单独设样，由既有单元测试覆盖。
- 修改 `fixture/` 后必须先重新生成/确认 `ground-truth.json` 与报告数字，否则断言会按预期失败（脚本退出码 1）。
