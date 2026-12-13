# event-detail-search Specification

## Purpose
TBD - created by archiving change add-metrics-server. Update Purpose after archive.
## Requirements
### Requirement: 事件明细多域检索
系统 SHALL 对七类监控事件域（请求/工具调用/LLM 调用/审计投影/反馈/检索/评测）提供维度过滤 + trace_id 精确检索 + 时间倒序分页服务，支撑三向关联排障。

#### Scenario: 正向检索链路
- **WHEN** 通过鉴权的检索请求携带 domain / 时间窗 / 维度过滤 / 分页参数
- **THEN** 按事件域路由索引前缀，应用过滤后按时间倒序返回事件列表（含 trace_id）
- **AND** 返回统一响应包装

#### Scenario: 索引不存在或无数据
- **WHEN** 目标事件域索引不存在或过滤后无匹配数据
- **THEN** 返回空列表与 total=0，不报错

