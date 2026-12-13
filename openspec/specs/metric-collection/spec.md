# metric-collection Specification

## Purpose
TBD - created by archiving change add-metrics-server. Update Purpose after archive.
## Requirements
### Requirement: 指标统一采集管道
系统 SHALL 订阅服务发现自动发现接入应用（与静态目标合并为抓取目标列表），按周期拉取 `/metrics` 端点解析文本协议，counter 类计算区间增量、gauge 类直采最新值，分别写入快照层与实时层。

#### Scenario: 正向采集链路
- **WHEN** 服务注册中心出现新注册服务（含自身）
- **THEN** 并入抓取目标列表，按周期拉取并解析指标，增量写快照层、最新值刷新实时层
- **AND** token 类指标增量传递给费用派生能力

#### Scenario: 服务注销
- **WHEN** 已接入目标从服务发现注销
- **THEN** 从抓取目标列表移出，不再采集

