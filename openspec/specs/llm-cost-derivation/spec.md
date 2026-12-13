# llm-cost-derivation Specification

## Purpose
TBD - created by archiving change add-metrics-server. Update Purpose after archive.
## Requirements
### Requirement: token 增量费用派生
系统 SHALL 基于每轮采集的 token 类指标区间增量（按 provider/kind 维度）与当前生效单价表自动派生 LLM 费用指标，费用随模型切换自动跟随当前生效单价。

#### Scenario: 正向派生链路
- **WHEN** 一轮采集完成且 token 增量产出
- **THEN** 匹配 provider 当前单价，计算区间费用（增量 × 单价）累加至费用指标并入库
- **AND** 费用指标与采集指标同口径同存储，对查询能力可见

#### Scenario: 单价缺失或未配置
- **WHEN** 增量对应 provider 无单价记录
- **THEN** 该区间费用计为零并告警，不阻断采集链路

