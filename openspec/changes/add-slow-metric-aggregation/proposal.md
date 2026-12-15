# 提案：veritas 事件域索引模板补齐与慢指标聚合（③档指标落地）

## 背景动因

1. **业务痛点**：③ 档慢指标（满意度 / 答案准确率 / 幻觉率 / 可解释通过率 / 目标偏离率 /
   工具选择正确率）在 veritas 里**没有任何落点**——`/api/metrics/query` 只聚合
   `mon-metric-*` 增量文档，而慢指标的原始事实（评测结果、反馈事件）将落在
   `mon-eval-*` / `mon-feedback-*` 两类事件索引里，**口径无处固化**。
   前端 veritas-web 的业务效果页至今只有在线代理信号与占位卡（且占位卡的指标名
   `yibot_answer_quality_score` / `yibot_hallucination_rate` 与指标字典
   `evaluator_answer_accuracy` / `evaluator_hallucination_rate` **口径不一致**）。
2. **需求来源**：design/全链路埋点指标监控技改.md V1.2 §9.1/§9.2 规定反馈与评测分别
   写 `mon-feedback-*`（ILM 90 天）与 `mon-eval-*`（ILM 180 天）；§8.1 要求"索引规划与
   计算口径"由 veritas 固化；§11 验收断言 A6/A7 依赖这两类索引可查可聚合。
3. **为什么现在落地**：
   - **写入方已就位**：YiBot 侧 `POST /chat/feedback` 已交付（chatte 库 `feedback` 表 +
     `mon-feedback-*` 脱敏投影），offline-evaluator 即将交付 `mon-eval-*` 写入；
   - **读侧有缺口会直接坏事**：`EsBootstrap` 当前**只**为 `mon-metric-*` 建模板与 ILM——
     反馈/评测文档落库将走 ES 动态映射（字段类型随写入方实现漂移），且**没有任何 ILM**
     → 索引永不删除，与 design §8.1 的分层留存（反馈 90d / 评测 180d）直接冲突，
     在共享 ES 实例上构成容量风险（design R1/R2）；
   - 口径若不现在收口，前端必然各自写聚合逻辑（违背"口径固化在服务端，前端零口径逻辑"）。
4. **不做会怎样**：反馈与评测文档持续无结构、无留存策略地涌入共享 ES；
   T+1 慢指标卡片无法出数，③档指标永久空转，A6/A7 不可验收。

## 当前现状

- **veritas 已具备**：`EventDomain` 七域枚举（request/tool/llm/audit/**feedback**/rag/**eval**）
  与 `/api/events/search` 读侧路由（索引无数据时正常空返回）；`EventSearchService`
  支持 `mon-{domain}-*` 前缀检索；指标聚合 API `/api/metrics/query`
  （metric + from/to + agg + labels + realtime）已稳定运行于 `mon-metric-*`。
- **veritas 缺三样**：
  1. **事件域索引模板与 ILM**：`EsBootstrap` 仅创建 `mon-metric-template` + `mon-metric-ilm`
     （15 天）；事件域七类索引**无模板、无 ILM**；
  2. **慢指标聚合口径**：无注册表、无聚合分支——`evaluator_*` / `feedback_satisfaction_*`
     类指标名在 `/api/metrics/query` 上查不到（走 `mon-metric-*` 恒空返回）；
  3. **维度过滤口径**：慢指标的维度（intent_kind / agent / target / sample_source）
     落在事件文档顶层字段，与指标 `labels` map 语义不同，缺少统一映射说明。
- **上游约束（不可偏离）**：design §8.1 两条计算口径（计数/均值类对指标增量文档聚合，
  分位数类一律对事件明细 percentiles——**慢指标为"均值类"，须对事件明细做 avg**）、
  §8.1 分层留存（反馈 90 天 / 评测 180 天 / 其余 30 天）、§10.1 label 高基数黑名单、
  §10.3 存储三域前缀隔离、§5.1 职责四"聚合查询 API（口径固化）"。

## 目标与非目标

✅ 本次目标（可验证、本次必须落地）

- **事件域索引模板与 ILM 补齐**：为七类事件域创建 `mon-{domain}-template`（显式字段映射）
  与 `mon-{domain}-ilm`（留存策略：request/tool/llm/audit/rag 30 天、feedback 90 天、
  eval 180 天），启动时幂等自举（复用 EsBootstrap 的 PUT 语义）。
- **慢指标注册表与聚合分支**：`/api/metrics/query` 在 metric 命中慢指标注册表时，
  改走对应事件索引的聚合（avg/sum/max/count），**同一入口、同一响应信封**，
  前端零改动即可查 ③ 档指标。
- **维度过滤口径固化**：慢指标的 `labels` 键显式映射到事件文档维度字段
  （intent_kind / agent / target / rating / sample_source / judge_prompt_version），
  未登记键一律 40001 拒绝（防口径漂移与高基数钻取）。
- **单元测试**：模板/ILM 生成（域名、留存天数、映射字段）、注册表解析、聚合分支路由、
  空数据空返回、非慢指标回归不受影响。

❌ 非目标（明确本次不做，控制范围蔓延，后续迭代）

- **写入方**：YiBot 反馈投影、offline-evaluator 评测结果写入（各仓独立变更）——
  本次只负责读侧与索引结构，**不引入任何写入依赖**。
- **前端接线**：veritas-web 业务效果页 T+1 卡片（指标名对齐 + 取数）——前端仓库后续变更；
  本次冻结指标名与维度口径供其消费。
- **慢指标的分位数/趋势**：③ 档指标只出 T+1 均值与占比，**不做**趋势分位数——
  按 design §3.1 面板分层铁律，慢指标只放日报位。
- **告警与订阅**：慢指标阈值告警（后续可基于本 API 接入）。
- **事件明细检索语义的变更**：`/api/events/search` 契约零改动。

## 能力清单

### 新增能力

- `slow-metric-aggregation`：③ 档慢指标（评测五维 + 反馈满意度）的聚合查询能力——
  按指标名路由到事件明细索引，以均值/占比口径固化输出。

### 修改已有能力

- `event-detail-search`：事件域索引模板与 ILM 由服务端自举创建（写入方不再各自建索引结构），
  读侧契约不变。

## 纳入范围 / 排除范围

### 纳入范围

- `EventIndexBootstrap`（七域模板 + ILM，启动自检链路内幂等创建）。
- `SlowMetricRegistry`（指标名 → 索引 / 值字段 / 默认聚合 / 允许维度键）。
- `MetricQueryService` 慢指标分支（含维度过滤、空数据空返回、realtime 拒绝）。
- 配置项（各域留存天数可配置，默认对齐 design §8.1）。
- 单元测试。

### 排除范围

- 事件写入方实现、veritas-web 前端、告警规则、时序库迁移（触发线后）。

## 依赖项

- **上游设计文档**：`design/全链路埋点指标监控技改.md` V1.2 §8.1 / §3.1 / §10。
- **ES 实例**：HolaRAG 复用实例 8.13（`mon-*` 前缀隔离 + ILM 能力已由
  `mon-metric-ilm` 验证可用）。
- **写入方时序**：YiBot `POST /chat/feedback`（已交付）→ `mon-feedback-*`；
  offline-evaluator（进行中）→ `mon-eval-*`。
- **下游消费方**：veritas-web 业务效果页 T+1 卡片（后续变更）。

## 待确认问题

1. **慢指标是否需要"最新值"语义**：`feedback_satisfaction_score` 取窗口均值（本周平均满意度）
   还是"最近一次 T+1 批次的值"（上周五那次）？本提案按**窗口均值**实现（与
   "计数/均值类对事件明细聚合"的口径一致），如需"最新批次"另设参数。
2. **评测样本量不足时的展示口径**：单日样本 < N 条时是否隐藏卡片（避免 1 条样本的均值误导）？
   本提案不在服务端做阈值判定（口径归前端/veritas-web），仅在响应中给出命中文档数——
   **建议服务端返回样本量供前端判定**。
3. **判失败（judge 报错）的样本是否计入分母**：本提案按**不计入**（只聚合 status=ok 的文档），
   避免失败样本稀释指标——需与评测器的 status 字段口径对齐。
4. **ILM 留存天数是否全部可配**：本提案允许配置（默认对齐 design），但**不建议**随意上调
   feedback/eval（共享 ES 容量敏感）。

## 初步风险预判

- **模板与写入方字段冲突**：事件域模板显式映射，若写入方写入未登记字段 → 动态映射补充
  （`dynamic: true`）或被拒（`dynamic: false`）。本提案采用**单写入方纪律**
  （一域一写入方：feedback←YiBot，eval←offline-evaluator），模板只登记该域的权威字段，
  未登记字段按动态映射处理并记 WARNING。
- **ILM 误删活跃索引**：留存天数配置过小会提前删除当日索引——ILM 的 delete 阶段按索引
  写入时间计算，模板级 ILM 对滚动索引安全；配置项默认对齐 design 并在文档标注。
- **慢指标被当实时指标读**：慢指标本质 T+1，若前端把它放在实时位会造成误读——
  本次在服务端显式拒绝 `realtime=true` 的慢指标查询（40001），并在响应中带 `tier=3` 提示位。
- **查询放大**：慢指标聚合要扫事件明细（反馈 90 天 / 评测 180 天）——时间窗上限沿用
  事件检索的 30 天，缓存沿用现有 Caffeine（TTL 见 QueryConfig）。

## 验收信号

- **索引自举**：veritas 启动后 `GET /_index_template/mon-eval-template` 与
  `GET /_ilm/policy/mon-eval-ilm` 存在，feedback 域留存 90 天、eval 域 180 天。
- **慢指标可查**：`GET /api/metrics/query?metric=evaluator_answer_accuracy&agg=avg&from=&to=`
  在有评测数据时返回数值，无数据时 `value=null` 且 `code=0`。
- **维度过滤**：`labels=intent_kind=education` 只聚合该意图的评测文档。
- **回归不破**：`/api/metrics/query` 对既有 ①② 档指标行为完全不变（现有测试全绿）。
- **口径可对拍**：慢指标 avg 与手工 `GET mon-eval-*/_search` 的 avg 聚合一致。
