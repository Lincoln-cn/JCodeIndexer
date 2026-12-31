# JCodeIndex 文档索引

JCodeIndex（Java Code Indexer）是面向 JVM 项目的本地结构化代码索引与影响分析服务，对 Java/Spring 提供路由、Bean、配置与审计等深度感知，并通过 MCP 暴露给 AI 编程助手。当前版本 3.9.1：`core` 档提供 6 个任务型 facade（含 3.7.0 的传递影响 `paths`、3.8.0 的最小测试选择 `tests`、3.8.1/3.8.2 的补丁与稳定性修复，以及 3.9.0 的配置到行为链路 `jcode_config mode:"chain"`），`full` 档提供 33/35 个底层工具。

## 推荐阅读

| 文档 | 内容 |
|------|------|
| [English README](../README.md) / [中文 README](../README.zh-CN.md) | 项目定位、当前能力、安装与快速开始 |
| [MCP 工具契约](reference/mcp-tools.md) | 6 个 facade 与 `full` 档底层工具的参数、返回字段与证据边界 |
| [CLI 参考](reference/cli.md) | 命令行选项与 `audit dead-code|config|half-wired|all` 离线审计子命令 |
| [配置参考](reference/configuration.md) | 完整配置示例、优先级与逐项说明 |
| [能力路线图](design/2026-12-26-capability-roadmap.md) | 2026-12-26 能力交接后的 C1–C12 与版本节奏（3.7.0 已交付 C1；3.8.0 已交付 C2，3.8.1 为 C2 补丁修复，3.8.2 为稳定性修复（#43–#46）；3.9.0 已交付 C3 配置到行为链路（#19）；3.10.0 为计划） |
| [变更记录](../CHANGELOG.md) | 各版本新增、修复与验证记录 |

## 历史设计文档

[快速入门](getting-started/index.md)、[设计文档索引](design/index.md) 与 [API 参考](api/index.md) 记录 3.0–3.2 阶段的架构与工具形态，部分命令与工具数量已经过时。当前契约以 [MCP 工具契约](reference/mcp-tools.md) 与 [变更记录](../CHANGELOG.md) 为准；[插件集成文档](plugin-integration-3.6.1.md) 记录 3.6.1 的 DSH 插件侧集成要点。
