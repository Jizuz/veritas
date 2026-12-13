# metric-query Specification

## Purpose
TBD - created by archiving change add-metrics-server. Update Purpose after archive.
## Requirements
### Requirement: 双口径聚合查询
系统 SHALL 将两套计算口径固化收口在服务端：计数/均值类对指标增量文档聚合，分位数类一律对事件明细做分位数聚合；gauge 实时类读实时层、趋势类读快照层分钟聚合。

#### Scenario: 正向查询链路
- **WHEN** 通过鉴权的查询请求携带口径 / 指标 / 维度 / 时间窗参数
- **THEN** 按口径路由至对应数据层聚合，返回统一响应包装（含 trace_id）

#### Scenario: 分位数口径指定
- **WHEN** 查询指定 percentile
- **THEN** 对事件明细索引做分位数聚合（A2 口径），不受 counter 增量文档影响

