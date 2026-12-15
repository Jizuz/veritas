# 技术方案：veritas 事件域索引模板补齐与慢指标聚合

> 关联规格：`specs/slow-metric-aggregation/spec.md`
> 上游约束：`design/全链路埋点指标监控技改.md` V1.2 §3.1 / §8.1 / §10

## 1. 方案总览

```text
                    ┌──────────────── veritas :18095 ─────────────────┐
                    │                                                 │
  ①索引结构自举     │  EsBootstrap(mon-metric-*)                     │
                    │  EventIndexBootstrap(mon-{domain}-template/ilm) │  ← 本次新增
                    │                                                 │
  ②读侧口径固化     │  /api/metrics/query                            │
                    │    ├─ metric ∈ 慢指标注册表 → SlowMetricRegistry │
                    │    │    → ES 事件索引 avg/sum/max/count         │  ← 本次新增
                    │    └─ 否则 → mon-metric-* 增量文档聚合（不变）  │
                    │                                                 │
  ③写入方（各仓）    │  YiBot ──▶ mon-feedback-*（单写入方）          │
                    │  offline-evaluator ──▶ mon-eval-*（单写入方）  │
                    └─────────────────────────────────────────────────┘
```

## 2. 索引模板与 ILM（EventIndexBootstrap）

### 2.1 域与留存（design §8.1）

| 域 | 索引前缀 | 留存 | 写入方（单写入方纪律） |
| -- | -------- | ---- | ---------------------- |
| request | `mon-request-*` | 30d | 审计投影转发器 / 网关 |
| tool | `mon-tool-*` | 30d | 审计投影转发器 |
| llm | `mon-llm-*` | 30d | 日志采集器 |
| audit | `mon-audit-*` | 30d | 审计投影转发器 |
| rag | `mon-rag-*` | 30d | HolaRAG |
| **feedback** | `mon-feedback-*` | **90d** | **YiBot**（本仓无写入） |
| **eval** | `mon-eval-*` | **180d** | **offline-evaluator** |

留存天数**可配置**（`veritas.store.event.retention-days.*`，默认对齐上表），
但 feedback/eval 上调需评估共享 ES 容量（design R1）。

### 2.2 模板与 ILM 的创建方式

- 复用 `EsBootstrap` 的机制：启动自检链路里**幂等** `PUT /_index_template/{name}`
  与 `PUT /_ilm/policy/{name}`（PUT 语义天然幂等，二次启动不报错）。
- 命名：`mon-{domain}-template` / `mon-{domain}-ilm`（与既有 `mon-metric-template`
  / `mon-metric-ilm` 同构，便于运维识别）。
- ILM 结构与 `mon-metric-ilm` 一致（hot 设优先级 + delete 阶段按天数删除），
  `index.lifecycle.name` 由模板 settings 指向对应策略。

### 2.3 映射策略（dynamic + 显式登记）

- **显式登记**：每域登记其权威字段（见 §2.4），类型固定 → 聚合口径稳定、不随写入方实现漂移。
- **dynamic: true（默认）**：未登记字段按动态映射补充——**不**因写入方新增字段而写入失败
  （监控域不应因旁路字段让写入方报错）；代价是动态映射可能产生字段爆炸，
  故对**高危字段名**（uid/trace_id/session_id/mobile 之外的自由文本）约定写入方不得携带。
  > 备选：dynamic: strict（拒绝未登记字段）——更严，但会让写入方因新增字段整批失败，
  > 与"观测失败不阻断业务"相悖，故**不采用**。
- **单写入方纪律**：一域一写入方是映射不冲突的前提（feedback 只由 YiBot 写，
  eval 只由 offline-evaluator 写）——写入方在本仓的契约中明示。

### 2.4 登记字段（节选）

**feedback 域**（写入方 YiBot，字段以 YiBot `FeedbackProjection.build_document` 为准）：

| 字段 | 类型 | 说明 |
| ---- | ---- | ---- |
| ts | date | 事件时间（epoch millis） |
| event | keyword | 固定 `chat_feedback` |
| app | keyword | 固定 `yibot` |
| session_id | keyword | 会话标识（事件明细允许高基数，不进指标 label） |
| user_hash | keyword | uid 加盐哈希（前 16 位） |
| target | keyword | `message` / `session` |
| rating | keyword | `up` / `down` |
| score | integer | 1~5（会话级） |
| like | integer | 0/1（rating=up → 1，其余 0）——点赞率聚合字段 |
| tags | keyword | 维度标签数组 |
| agent | keyword | 生效 Agent |
| intent_kind | keyword | 队首意图 |
| result | keyword | `up` / `down` / `neutral` |
| trace_id | keyword | 链路标识 |

**eval 域**（写入方 offline-evaluator）：

| 字段 | 类型 | 说明 |
| ---- | ---- | ---- |
| ts | date | 事件时间 |
| event | keyword | 固定 `eval_result` |
| app | keyword | 固定 `offline-evaluator` |
| eval_date | keyword | 评测日（T-1） |
| session_id | keyword | 被评测会话 |
| user_hash | keyword | 用户哈希 |
| intent_kind | keyword | 队首意图 |
| agent | keyword | 生效 Agent |
| sample_source | keyword | `feedback_down` / `random` |
| judge_model | keyword | 判定所用模型别名 |
| judge_prompt_version | keyword | 判定 prompt 版本（防口径漂移可追溯） |
| status | keyword | `ok` / `error` / `skipped` |
| accuracy_score | double | 准确率判定分（0~1） |
| hallucination_ratio | double | 幻觉判定（无依据断言占比 0~1） |
| explainability_passed | integer | 可解释通过（1/0） |
| goal_deviated | integer | 目标偏离（1/0） |
| tool_selection_correct | integer | 工具选择正确（1/0） |

> **数值字段设计**：布尔判定一律存 0/1 整数 → avg 直接得到"占比"，
> 无需在聚合侧做 bool→double 转换（避免口径歧义）。

## 3. 慢指标注册表（SlowMetricRegistry）

```java
/** 慢指标口径登记：指标名 → 索引 / 值字段 / 默认聚合 / 允许维度键。 */
public record SlowMetric(String metric, String indexPattern, String valueField,
                          Agg defaultAgg, Set<String> dimensionKeys) {}
```

| 指标名 | 索引 | 值字段 | 默认聚合 | 允许维度 |
| ------ | ---- | ------ | -------- | -------- |
| `evaluator_answer_accuracy` | `mon-eval-*` | `accuracy_score` | avg | intent_kind / agent / sample_source / judge_prompt_version / eval_date |
| `evaluator_hallucination_rate` | `mon-eval-*` | `hallucination_ratio` | avg | 同上 |
| `evaluator_explainability_pass_rate` | `mon-eval-*` | `explainability_passed` | avg | 同上 |
| `evaluator_goal_deviation_rate` | `mon-eval-*` | `goal_deviated` | avg | 同上 |
| `evaluator_tool_selection_accuracy` | `mon-eval-*` | `tool_selection_correct` | avg | 同上 |
| `feedback_satisfaction_score` | `mon-feedback-*` | `score` | avg | intent_kind / agent / target / rating / tags |
| `feedback_like_rate` | `mon-feedback-*` | `like` | avg | intent_kind / agent / target / rating / tags |

**规则**：
- 注册表是**静态**的（代码内常量）：口径唯一、可评审、可回归；
- 维度键**白名单**：不在白名单的键 → 40001（防高基数钻取与口径漂移）；
- 未登记的指标名 → 走既有 `mon-metric-*` 路径（**行为完全不变**，灰度安全）。

## 4. 聚合分支（MetricQueryService）

```
aggregate(request)
  ├─ realtime=true ────────────────────► 既有实时层直读
  │      └─ 若 metric ∈ 慢指标 → 40001（慢指标无实时层）
  ├─ metric ∈ 慢指标注册表 ───────────► slowAggregate(request, spec)
  │      ├─ ES 查询：spec.indexPattern，size=0，trackTotalHits
  │      ├─ filter：ts 窗口 + status=ok（eval 域）+ 维度键 term 过滤
  │      ├─ agg：avg/sum/max（valueField）/ count（hits.total）
  │      └─ 返回 value + sample_size + tier=3
  └─ 否则 ─────────────────────────────► 既有 mon-metric-* 聚合（不变）
```

- **与既有链路的复用**：同一入口、同一 `MetricQueryResult` 包装、同一缓存
  （`QueryCacheKey` 五元组：metric/from/to/agg/labels）、同一 Sentinel 熔断与降级；
- **降级**：慢指标**无实时层可降级** → ES 不可用时返回 50001（与既有"未指明 app 无法降级"同理），
  但**不破坏**既有指标路径的降级行为；
- **eval 域 status 过滤**：只聚合 `status=ok` 的文档（失败样本不稀释指标）——
  与写入方约定的 status 字段语义对齐（待确认问题 3）。

## 5. 响应契约扩展

`MetricQueryResult` 增两个字段（向后兼容：新增字段，缺省 null/0）：

| 字段 | 类型 | 说明 |
| ---- | ---- | ---- |
| sample_size | long | 参与聚合的文档数（慢指标口径填充；指标口径为 0/null） |
| tier | int | 指标档位（慢指标恒 3；既有指标缺省 null） |

> 前端（veritas-web）据此可实现"样本量不足则隐藏卡片"（待确认问题 2），
> 且能识别"这是 T+1 指标，别放进实时位"。

## 6. 配置项

```yaml
veritas:
  store:
    event:
      retention-days:            # 事件域留存（默认对齐 design §8.1）
        request: 30
        tool: 30
        llm: 30
        audit: 30
        rag: 30
        feedback: 90
        eval: 180
```

- 配置绑定到 `VeritasProperties.Store.Event`（新增内部类），
- 保留天数非法（≤0）→ 启动自检失败（fail-fast，与既有"配置错误即启动失败"一致）。

## 7. 灰度与回滚

| 阶段 | 动作 | 回滚 |
| ---- | ---- | ------ |
| 1 | 部署（含 EventIndexBootstrap + 注册表） | 回滚镜像；已建模板/ILM 保留（无害） |
| 2 | 写入方上线（YiBot 反馈 → mon-feedback-*） | 关写入侧开关 |
| 3 | 前端开始查慢指标 | 前端隐藏卡片（服务端无副作用） |

- 慢指标分支**按指标名**生效——不注册即不生效（默认全走既有路径，零风险）；
- 回滚不需要清理索引（模板/ILM 幂等，残留不影响既有指标口径）。

## 8. 安全与边界

- 查询面防护链不变（内网 + 可选令牌 + Sentinel 限流 + ES 熔断 + Caffeine 缓存）；
- 慢指标文档不含对话原文与用户明文标识 → 聚合结果同样不外泄原文（design §10.2/§10.9）；
- 维度键白名单防止高基数钻取（uid/session_id 等**不得**作为维度键），
  违反 → 40001（与 §10.1 label 黑名单一致）；
- 写入面零改动（本仓不引入任何写入依赖，不与写入方耦合）。

## 9. 测试策略

| 层 | 测试 | 覆盖 |
| -- | ---- | ---- |
| 注册表 | `SlowMetricRegistryTest` | 指标名解析、未知指标返回空、维度白名单 |
| 聚合路由 | `MetricQueryServiceSlowTest` | 命中注册表走事件索引、未命中走原路径、realtime 拒绝、维度非法 40001、空数据空返回 |
| 索引自举 | `EventIndexBootstrapTest` | 七域模板/ILM 生成（域名、留存天数、登记字段）、幂等 PUT 语义 |
| 回归 | 既有 `MetricQueryServiceTest` 等 | 既有行为零变更（全绿） |

## 10. 备选方案与取舍

| 备选 | 结论 | 理由 |
| ---- | ---- | ---- |
| A1 慢指标单独开 `/api/metrics/slow` 端点 | **否决** | 前端两套取数逻辑，违背"同一入口"与口径统一；且 veritas-web 已有 `/api/metrics/query` 封装 |
| A2 由写入方（YiBot / 评测器）直接写 `mon-metric-*` 承载慢指标 | **否决** | ① `mon-metric-*` 是 veritas 自有增量域，混入外部写入破坏"veritas 独占写入"与差值幂等；② 日值累加会让 sum 口径失真 |
| A3 慢指标走 Redis 实时层 | **否决** | 慢指标本质 T+1，实时层语义（TTL 2min 最新值）不匹配 |
| A4 模板由各写入方自建 | **否决** | 多处维护 → 字段漂移与映射冲突；服务端自举是 design §8.1 的单一事实源 |
| A5 动态映射（dynamic: strict）拒绝未登记字段 | **否决** | 写入方新增旁路字段会导致整批写入失败，与"观测失败不阻断业务"相悖 |
| A6 服务端做样本量阈值判定（<N 隐藏） | **否决（本次）** | 阈值属展示口径，归前端；服务端只提供样本量 |

## 11. CR 阻断检查清单

- [ ] 既有查询行为**零变更**（既有单测全绿）
- [ ] 慢指标注册表为静态常量（口径唯一、可评审）
- [ ] 维度键白名单生效（非法键 40001）
- [ ] eval 域只聚合 `status=ok` 文档
- [ ] 模板/ILM 幂等创建（二次启动不报错）
- [ ] 留存天数与 design §8.1 一致且可配置
- [ ] 慢指标拒绝 realtime 直读（40001）
- [ ] 响应含 sample_size 与 tier（前端可判样本充足性与档位）
- [ ] 本仓**不引入任何写入依赖**（读侧变更边界清晰）
