# 开发任务清单

> 关联：`proposal.md` / `design.md` / `specs/slow-metric-aggregation/spec.md`
> 顺序遵循先测后绿（红 → 绿 → 重构）；拆分为 3 个可独立评审合并的 PR 切片

## 任务列表

| 序号 | 任务描述 | 关联spec | 优先级 | 预估工时 | 交付物 | 依赖任务 |
| ---- | -------- | -------- | ------ | -------- | ------ | -------- |
| 1 | 事件域索引模板与 ILM 自举（七域） | slow-metric-aggregation, event-detail-search | P0 | 3h | `EventIndexBootstrap` + `VeritasProperties.Store.Event` + 单测 | - |
| 2 | 慢指标注册表 + 聚合分支 | slow-metric-aggregation | P0 | 4h | `SlowMetricRegistry` + `MetricQueryService` 分支 + `MetricQueryResult` 扩展 + 单测 | 1 |
| 3 | 回归与契约文档 | 全部 | P0 | 1h | 测试报告 + README 契约段落 | 1,2 |

### 任务细分说明

- **任务 1（事件域索引模板与 ILM）**
  - 要点：
    - 新增 `EventIndexBootstrap`（`@Component @Order(3)`，接在 `EsBootstrap` 之后）；
    - 七域映射表：域名 → 索引前缀 / 留存天数 / 登记字段；
    - 幂等创建：`PUT /_index_template/mon-{domain}-template` +
      `PUT /_ilm/policy/mon-{domain}-ilm`（复用 EsBootstrap 的原生 JSON 写法）；
    - `VeritasProperties` 增 `store.event.retention-days.*`（默认 30/30/30/30/30/90/180）；
    - 留存天数非法 → 启动自检失败（fail-fast）。
  - 自测要点：七域模板与 ILM 各生成一次；留存天数正确；二次执行不报错；
    非法留存天数被拒。

- **任务 2（慢指标注册表 + 聚合分支）**
  - 要点：
    - `SlowMetricRegistry`：静态注册表（7 个指标），未登记返回空；
    - `MetricQueryService.aggregate` 分支：realtime 命中慢指标 → 40001；
      metric 命中注册表 → `slowAggregate`；否则走原路径；
    - `slowAggregate`：ES 事件索引查询（size=0 + trackTotalHits），
      filter = ts 窗口 +（eval 域）status=ok + 维度键 term；
      agg = avg/sum/max(valueField)/count(hits.total)；
    - `MetricQueryResult` 增 `sample_size`（long）与 `tier`（Integer，缺省 null）；
    - 维度键不在白名单 → 40001（指明非法键 + 允许清单）；
    - 空数据 → value=null、sample_size=0、code=0。
  - 自测要点：命中注册表走事件索引（断言 ES 请求的索引与过滤条件）；未命中走原路径；
    realtime 拒绝；非法维度 40001；空数据空返回；既有单测全绿。

- **任务 3（回归与文档）**
  - 要点：`mvn test` 全绿；README 补"慢指标聚合"契约段落（指标名 + 维度键 + 样本量语义）。

## 单元测试要求

- 必须覆盖：注册表命中/未命中、聚合分支路由、维度白名单、realtime 拒绝、
  空数据空返回、eval status 过滤、模板/ILM 生成与幂等、非法配置 fail-fast。
- Mock 方式：ES 客户端 mock（断言索引与 filter 构造）；不引入真实 ES（Testcontainers 可选）。

## 预检查清单（提 CR 前自检）

- [ ] CI 流水线全部绿色通过（`mvn test`）
- [ ] 既有查询行为零变更（既有单测全绿）
- [ ] 模板/ILM 幂等（二次启动无副作用）
- [ ] 留存天数与 design §8.1 一致
- [ ] 维度白名单生效
- [ ] 响应含 sample_size / tier

## 上线准备清单

- [ ] 索引模板与 ILM 创建后核验（`GET /_index_template/mon-eval-template`）
- [ ] 配置变更提交（留存天数）
- [ ] 回滚方案确认（回滚镜像即恢复；残留模板无害）
- [ ] 告警规则确认（慢指标查询失败率、空返回比例）

## 任务备注

- **上游依赖**：写入方（YiBot 反馈投影已交付；offline-evaluator 进行中）——
  本变更**不阻塞**其开发，但端到端验收（A6/A7）需写入方先产出数据。
- **待确认问题**（见 proposal）：最新值 vs 窗口均值语义、样本量阈值归属、
  失败样本是否计入分母、留存天数是否全部可配。
