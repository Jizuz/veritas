# self-observability Specification

## Purpose
TBD - created by archiving change add-metrics-server. Update Purpose after archive.
## Requirements
### Requirement: 监控自举
系统 SHALL 作为普通接入目标被自身采集能力周期抓取（与普通目标无差别处理，含分片规则），自身功能指标与运行时指标、索引容量信号入库对自家查询可见。

#### Scenario: 自举采集链路
- **WHEN** 自身注册服务发现并暴露标准指标端点
- **THEN** 被自身采集能力周期抓取，功能/运行时指标入库，大盘自检页可查询

#### Scenario: 容量水位可见
- **WHEN** 监控索引大小 / 文档量 / 磁盘水位变化
- **THEN** 容量信号纳入自家查询范围，供大盘自检页展示

