# JCodeIndex 3.3.0 — 插件对接说明（AI 采用率：降 token 与提高准确度）

发布日期：2026-12-25。核心变更只在 core 档 6 个 `jcode_*` 任务型 facade；full 档 32/34 个工具契约与 `search_code` 保持完全兼容。

## 变更摘要

| 能力 | 3.2.0 | 3.3.0 |
|---|---|---|
| facade 默认 `limit` | 10 | **5**（上限 200 不变） |
| brief 默认字节预算 | 服务端 `max_result_bytes` | `min(服务端 max_result_bytes, 12288)`；显式传 `max_result_bytes` 或 `detail=full`/`verbose=true` 可放宽 |
| 先计数后下钻 | 无 | 新参数 `summary_only=true` |
| 下一步核实 | `evidence[]` | 新增顶层 `verify[]`（最多 2 条 `git grep -n -F '<符号>'` / `read <file>:<line>`） |
| 索引导航 | `index.state/refreshing` | 新增布尔 `index.fresh`、`index.negative_claim_safe`（仅 `state=="fresh"` 且未在重建时为 true） |
| 否定性结论护栏 | 仅 `index_notice` | 非 fresh 时 facade `answer` 追加「零结果与未使用类结论不可靠」；fresh 且 `references` 的 `total==0` 时追加证据模式与「ambiguous/unresolved 不能当未使用，请用 verify 复核」 |

## `summary_only=true` 响应（6 个 facade 通用，`jcode_index` 透传原结果）

```json
{
  "answer": "找到 15 条引用（用 next.cursor 继续）。",
  "counts": {
    "total": 15, "returned": 5, "has_more": true,
    "summary": { "...": "底层 summary 的标量字段（如 exact_count/ambiguous_count/uncertain_total）" },
    "pagination": { "...": "多列表工具时原样附带" }
  },
  "verify": ["git grep -n -F 'helper'", "read src/main/java/com/example/Demo.java:12"],
  "next": { "cursor": "<opaque>" },
  "index": {
    "state": "fresh", "refreshing": false, "fresh": true, "negative_claim_safe": true,
    "commit": "1a319f5...", "head": "1a319f5...", "committed_line": "索引对应提交 1a319f5 vs 当前 HEAD 1a319f5（一致）"
  },
  "truncated": true
}
```

- 不返回 `evidence`、`report`、列表项；`next` 在无更多数据时为显式 `null`（facade Gson 保留 null）。
- 统计来源：底层 `OutputShaper` 的 `total`/`returned`/`has_more`/`summary` 与主列表条数；`counts.summary` 只拷贝标量值。
- `verify` 的第二条来自 `evidence[0]` 的 `file:line`（完整模式无 evidence 时可能只有 grep 一条，甚至为空数组）。

## 插件侧行动项（v1.3.0）

1. **路由 guidance / SKILL.md**：结构性问题优先用 facade → 默认 brief 或 `summary_only=true` 先看 `counts`/`answer`，需要明细再传 `limit`/`max_result_bytes`/`detail=full`；同一查询已由 facade 返回 evidence/answer 时不要重复 grep/read；`verify[]` 命令只在索引非 `fresh`、`total==0` 或证据不足时执行；字面量/单文件已知文本直接 grep/read。
2. **本地采用度量（lib/metrics.js）**：按每次工具调用结果文本的 UTF-8 字节数累计 `jcodeBytes` / `jcodeBytesByTool`（并在 totals/snapshot 输出），统计 `summaryOnlyCalls`，以及 `nativeFollowup`（同一 agent 最近 3 次调用内出现过 jcode 后又发起 native grep/read 的次数）。
3. **原生运行时**：内置核心切换为 3.3.0；原生下载资产可继续固定 3.2.0（与内置版本解耦），但客户端/文档/check-package/smoke 的版本断言需按新版本更新。

## 验证（核心侧）

- 定向：`FacadeTokenEconomyTest`（默认页 5、`summary_only` 无 evidence/report、`counts.total/has_more`、`verify` 的 git grep、`index.fresh`、零引用 answer 含证据模式）2/2 通过；`CoreFacadeProfileTest` 6/6 通过。
- 全量：见发布时 CI/本地 surefire 汇总与 GitHub Release 资产校验；离线 `mvn -o -q test` 结果以发布说明为准。
