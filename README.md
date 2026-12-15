# veritas · 全链路埋点指标观测平台（服务端 · 离线评测 · 控制台）

> **一句话定位**：`发现抓取 → MQ 管道 → 增量计算 → ES/Redis 双写 → 聚合查询 → 费用派生`。
> 类 Prometheus 的 **Pull 式**指标采集（**接入契约 = Prometheus 文本协议**）+ 类 StatsD 的**增量语义**
> + 存储统一收敛 ES（复用 HolaRAG 既有实例，零新增重型组件）+ 自建查询 API 与控制台。

**本仓库承载两个应用，加上独立仓库的 veritas-web，共同构成平台观测面**：

| 组件 | 位置 | 形态 | 端口 | 一句话职责 |
|---|---|---|---|---|
| **veritas** | `src/`（仓库根，Maven） | Spring Boot 3.3.4 · Java 17 | `:6210` | 指标采集 / 增量计算 / ES·Redis 双写 / 聚合查询 API / 费用派生 / 事件检索 |
| **offline-evaluator** | `offline-evaluator/`（子目录，独立 venv） | Python 3.11+ · FastAPI | `:18096` | T+1 离线评测跑批（五维判定），产出 `mon-eval-*` 慢指标 |
| **veritas-web** | 独立仓库 `FRONT/veritas-web` | React 19 · Vite · TS | `:6175`（dev） | 监控控制台：五类大盘 + 事件下钻 + 三向关联（**不直连 ES**） |

**技术栈**：Spring Boot 3.3.4（Java 17）· Elasticsearch 8.13 · Redis 7 · RocketMQ 5 · Nacos · Micrometer ·
Sentinel · Caffeine · Testcontainers · FastAPI · SQLAlchemy（只读）· APScheduler · React 19 · TanStack Query · recharts。

**端口**：veritas `6210`（`/api/**` 查询面 + `/actuator/**` 自检面 + `/metrics` 自举面）·
offline-evaluator `18096`（`POST /eval/run` · `GET /eval/runs` · `GET /healthz`）· veritas-web `6175`（dev 同源代理 `/api` → `:6210`）。

---

<!-- platform-doc:begin -->
> 📐 **平台定位**：平台的**全链路观测服务端**——Prometheus 文本协议 **Pull** 采集 + StatsD **增量语义** + ES/Redis 双写 + 聚合查询 + 费用派生；**观测失败不阻断业务**，**慢指标（T+1）不冒充实时**。
> 🧭 **上下游**：上游 = 各应用 `/metrics`（Pull）+ 事件通道（网关审计 / YiBot 日志 / EventLogger / 检索审计）→ **本应用** → ES `:9200` / Redis `:6379` / RocketMQ `:9876` → veritas-web `:6175`
> 🔌 **端口**：`:6210`（Nacos `veritas`）· ES `:9200` · Redis `:6379` · RocketMQ `:9876`
> 📖 **平台全景**：[《万能医疗》· 平台技术架构总览](docs/万能医疗.md) ｜ 本应用：[§8 veritas · 观测体系](docs/万能医疗.md#sec-veritas) ｜ [§9.6 可观测体系](docs/万能医疗.md#sec-observability) ｜ [§13.1 端口表](docs/万能医疗.md#sec-ports)
> 🔗 **副本说明**：本仓 `docs/万能医疗.md` 为**同步副本**（唯一真源 `/Users/jizuz/WorkSpace/AI/万能医疗.md`，由 `AI/scripts/sync_platform_doc.py` 分发）——**请勿手改**，改动请改主文档后重新同步。
<!-- platform-doc:end -->

## 1. 功能定位

### 1.1 解决什么问题

平台六系统（YiBot / DubheHub 网关+控制面 / mcp-servers / HolaRAG / user-center / Chatte）的埋点
散落在 JSON 日志与各系统内部——无统一汇聚、无可视化大盘、无统一指标字典；业务效果类问题
（答案质量、幻觉、满意度）没有量化口径，无法回答「这周比上周答得更准了吗」。本平台以三条
数据流收敛（详见 `docs/全链路埋点指标监控技改.md`，本 README 为其代码现状的工程化摘要）：

- **① 指标流（Pull，30s）**：veritas 发现并抓取各应用 `/metrics`（Prometheus 文本协议），
  解析 → MQ → 增量计算 → ES/Redis 双写 → 聚合查询 API；
- **② 事件流（Push，复用既有通道）**：网关审计 / YiBot JSON 日志 / user-center EventLogger /
  HolaRAG 检索审计，经既有事件通道写 ES `mon-{domain}-*` 事件明细，veritas 只读检索，支撑下钻；
- **③ 慢流（T+1）**：offline-evaluator 日级跑批（采样 + 五维判定）产出 `mon-eval-*`，
  veritas 查询面按固化口径聚合为 `evaluator_*` 慢指标。

### 1.2 三组件协同全景

```mermaid
flowchart LR
    subgraph APPS["被观测应用"]
        Y["YiBot /metrics<br/>(待建)"]
        G["DubheHub APISIX /metrics<br/>(静态清单)"]
        U["user-center /metrics<br/>(已就绪)"]
        H["HolaRAG /metrics<br/>(待补 registry)"]
        V0["veritas 自身 /metrics<br/>(自举 ✅)"]
    end

    subgraph V["veritas :6210（多实例，Nacos 注册）"]
        DISC["发现抓取<br/>Nacos + 静态清单 + hash 分片"]
        PARSE["MetricParser<br/>白/黑名单 label"]
        MQP["MetricProducer → RocketMQ<br/>veritas-metric-delta"]
        PIPE["StorePipeline<br/>读快照→差值→双写"]
        COST["CostDeriver 费用派生"]
        API["查询面 /api/metrics/** /api/events/**<br/>鉴权→限流→熔断→缓存"]
    end

    EVT["② 事件流（既有通道，Push）<br/>网关审计 / YiBot 日志 / EventLogger / 检索审计"]
    OE["offline-evaluator :18096<br/>③ T+1 跑批：采样→五维判定"]

    ES[("ES :9200<br/>mon-metric-* (ILM 15d)<br/>mon-{七域}-* (30/90/180d)")]
    RD[("Redis :6379<br/>实时层 metrics:rt:* TTL 2m<br/>快照层")]
    RKT[("RocketMQ :9876<br/>delta + dlt")]

    VW["veritas-web :6175<br/>五类大盘 + 事件下钻<br/>60s 轮询"]

    APPS --> DISC --> PARSE --> MQP --> RKT --> PIPE
    MQP -. "发送失败降级直写" .-> PIPE
    PIPE --> ES & RD
    PIPE --> COST
    EVT --> ES
    OE --> ES
    RD --> API
    ES --> API --> VW
```

### 1.3 面板分层（指标三档速查）

| 层级 | tier | 频率 | 举例 | 产出方 |
|---|---|---|---|---|
| 实时核心 | 1 | 30s | QPS / 错误数 / Token 用量 / 安全拒绝 | veritas（① Pull） |
| 实时次级 | 2 | 30s | 重试 / 空结果 / 超时 / 会话恢复失败 | veritas（① Pull） |
| 慢指标 | 3 | **T+1** | 答案准确率 / 幻觉率 / 目标偏离率 / 满意度 | offline-evaluator（③ 跑批） |

veritas-web 卡片**按 tier 展示不同刷新预期**：tier 1/2 走 60s 轮询，tier 3 当日可能为空态
（T+1 数据次日 02:30 后可见）——**慢指标不冒充实时**是本平台的显式设计原则。

## 2. 设计特性

### 2.1 七条核心原则（来源：技改方案 §4.2）

| # | 原则 | 落地 |
|---|---|---|
| 1 | **观测失败绝不阻断业务** | 抓取降级 / MQ 死信 / 熔断 / 队列背压——观测链路故障仅打日志与自观测指标 |
| 2 | **延迟收敛** | MQ（背压隔离）→ bulk 缓冲（1000 条/5s）→ 探针分离（readiness 不代表查得到数据） |
| 3 | **口径唯一**（指标名 = 唯一主键） | `LabelsHash`（字段排序 + SHA-256）；慢指标口径固化在服务端 `SlowMetricRegistry` |
| 4 | **慢指标不冒充实时** | realtime 查询慢指标 → 40001 明确拒绝；前端 tier=3 卡片展示 T+1 语义 |
| 5 | **成本可推导** | token 增量 × 单价表（Nacos `veritas-cost-rates` 热刷新）→ `cost_llm_total` |
| 6 | **埋点后写** | Spring `MeterRegistry` 统一注入业务埋点；各应用埋点只加一次 veritas 聚合层 |
| 7 | **复用基础设施** | ES / Redis / RocketMQ / Nacos 均为平台既有实例，**不引入 Prom/ClickHouse** |

### 2.2 关键工程取舍

| 决策点 | 选择 | 理由 / 代价 |
|---|---|---|
| 指标库 | 自建（Pull + 增量语义 + ES 存储） | 平台已有 ES；避免新增 Prom + Alertmanager 运维面。**代价：本系统只有 6 个应用，自建值得；规模翻倍应换 Prom**（见 §10） |
| 文本协议 | 逐行状态机自研 `MetricParser` | micrometer-core 捆绑注册表语义（反注册触发 `[total]` 误报）；自研只解析不注册，行为可控 |
| 首采语义 | 首采丢弃（`kind=first`） | counter 首个值即累计值，误入即稀释聚合 |
| 聚合一致性 | ORDERLY 单线程 + 链路成功才 ACK | 乱序（如时钟漂移/`_shard=0`）丢弃不计入 delta |
| 存储写入 | MQ 为准，Producer 发送失败降级直写 | 管道不可用不丢 5 分钟数据 |
| 查询缓存 | Caffeine 1000 条 / 30s | 兜底抗 veritas-web 60s 轮询的周期性峰值 |

## 3. 流程细节

### 3.1 采集-存储全链路（时序）

```mermaid
sequenceDiagram
    autonumber
    participant SCH as ScrapeScheduler<br/>(30s tick)
    participant DIS as TargetRegistry<br/>(Nacos+静态合并)
    participant SRV as Scraper
    participant P as MetricParser
    participant M as MetricProducer
    participant C as StoreConsumer<br/>(ORDERLY)
    participant DP as DeltaCalculator
    participant W as EsBulkWriter
    participant R as RedisRealtimeWriter

    SCH->>DIS: 拉取就绪目标
    DIS->>DIS: 连续3次抓取失败摘除<br/>5s 单探恢复
    SCH->>SRV: 并发抓取 /metrics
    SRV-->>SCH: 文本（超时/重试内建）
    SRV->>P: 逐行状态机解析
    P->>P: label 白/黑名单过滤<br/>histogram/summary 拆分
    P->>M: ΔM 元数据 + 值
    M->>M: ShardingKey = app+metric+labels
    M->>C: 发 veritas-metric-delta
    Note over M,C: 发送失败→降级直写<br/>(观测不断流)
    C->>C: 拉前值快照（read-modify-write）
    C->>DP: 四场景判定
    alt kind=normal
        DP->>W: 增量文档 + 更新后值
        DP->>R: metrics:rt:* TTL 2m
        W-->>C: bulk 写 ES 成功
        R-->>C: 写 Redis 成功
        C->>C: ACK（链路成功才消费）
    else 首采/乱序/归零
        DP->>W: kind 落库不计 delta
    end
```

### 3.2 发现与抓取

- **目标来源**（`TargetRegistry`，30s 合并）：Nacos `veritas-servers` 服务发现（user-center
  / veritas 已注册）+ 静态清单 `veritas.discovery.static-targets`（DubheHub APISIX 尚无
  Nacos SDK，暂用静态 + 半年一改的端口固定）；**重名时静态优先**。
- **hash 分片**（`ShardSelector`）：所有实例对（app, instance）列表排序后取模，
  `me % total == i` 才抓——**多实例分摊负载且不重复抓**；实例列表为空时本机全接管
  （单机不瞎）；实例抖动仅影响边界 1 个分片。
- **健康摘除**（`TargetHealth`）：连续 3 次失败 → 摘出就绪集；5s 单探一次，一次成功即回归。
- **抓取容错**：超时/连接池/重试内建于 Scraper；抓取异常仅计 `scrape_errors_total`
  自观测指标，不抛断调度。

### 3.3 增量计算（`DeltaCalculator` 四场景）

| 场景 | 判定 | 处理 |
|---|---|---|
| 首采 | 快照无前值 | `kind=first` 落库，**delta=0**（counter 首值即累计值） |
| 正常 | `cur > prev` | `delta = cur - prev`，`kind=normal`，更新快照为 cur |
| 乱序/回退 | `cur <= prev` | `delta=0`，`kind=out_of_order`，**不更新快照**（防时钟漂移吞数据） |
| 归零 | `cur < prev` 且 cur 很小 | `delta=0`，`kind=reset`，更新快照为 cur |

> 快照语义：`read-modify-write`（读→算→写回更新后的值），保证下次差值以更新后值为基线。

### 3.4 MQ 管道与一致性

- **顺序性**：`MetricProducer` 以 `ShardingKey = app+metric+labels` 选队列，同 counter 恒落
  同队列；`StoreConsumer` ORDERLY 消费、**单线程处理**，天然保序。
- **精确一次（写入侧）**：ES 文档 `_id = SHA-256(ts+app+instance+metric+labels_hash+kind)`
  ——幂等写，重复投递不产生双倍 delta。
- **可靠性**：链路（ES bulk + Redis）成功才 ACK；失败按 RocketMQ 重试（默认 16 次），
  仍失败进死信 `veritas-metric-dlt`（死信仅积压不丢失，人工介入）。
- **背压**：`BackpressureController` 监控 bulk 队列（容量 10000），≥10000 suspend 拉取、
  <0.5 容量 resume——**存储抖动不会打爆 MQ 消费**。

### 3.5 存储面布局

| 层 | 索引 / Key | 留存 | 用途 |
|---|---|---|---|
| 增量明细 | `mon-metric-{app}-{yyyy.MM.dd}` | ILM 15 天 | 聚合查询数据源（增量文档） |
| 事件明细 · 五域 | `mon-{request/tool/llm/audit/rag}-*` | ILM 30 天 | 下钻 / 三向关联 |
| 事件明细 · 反馈 | `mon-feedback-*` | ILM 90 天 | 满意度口径 + 评测采样输入 |
| 事件明细 · 评测 | `mon-eval-*` | ILM 180 天 | 慢指标原始事实（回溯审计） |
| Redis 实时层 | `metrics:rt:*` | TTL 120s | 5 分钟窗口实时值（非 realtime 查询主路径） |
| Redis 快照层 | counter 前值 | — | DeltaCalculator 基线 |

- **索引自举**：`EsBootstrap`（`mon-metric-*` 模板 + ILM）+ `EventIndexBootstrap`
  （`@Order(3)`，七域事件模板 + ILM）启动时 `PUT`（幂等，二次启动无副作用）；
  留存天数非法 → **启动失败 fail-fast**。
- **映射策略**：各域显式登记权威字段（类型固定 → 聚合口径稳定），`dynamic=true`
  放行旁路字段（观测失败不阻断业务）；前提是**一域一写入方**纪律（见 §7）。

### 3.6 查询面与防护链

```
GET /api/metrics/query    单点聚合（sum/avg/max + percentile）
GET /api/metrics/series   时序桶聚合（interval + percentile，P99 按桶内直方图精确计算）
GET /api/events/search    七域事件检索（traceId / dims / 深分页 ≤ 10000）
```

防护链（逐层短路，越靠前越便宜）：

```
AuthInterceptor（静态 Token）
  → RateLimitInterceptor（Sentinel 50 QPS / IP）
    → ES 熔断（QueryMetrics 半开恢复）
      → Caffeine 查询缓存（1000 条 · 30s TTL）
        → CPU 阈值 0.8 熔断
```

**慢指标路由**（`MetricQueryService`）：

```mermaid
flowchart TD
    Q["GET /api/metrics/query?metric=&from=&to=&agg=&labels="] --> AUTH{AuthInterceptor<br/>静态 Token}
    AUTH -->|401 40101| R401["{code:40101}"]
    AUTH --> RL{Sentinel 限流}
    RL -->|429 42901| R429["{code:42901}"]
    RL --> M{metric 命中<br/>SlowMetricRegistry?}
    M -->|是| RT{source=realtime?}
    RT -->|是| R4k1["40001（慢指标不冒充实时）"]
    RT -->|否| SLOW["slowAggregate：ES 事件索引<br/>filter=ts+status=ok+维度白名单<br/>agg=avg(valueField)+sample_size"]
    M -->|否| FAST["原路径：mon-metric-* 聚合<br/>（缺省 agg=sum）"]
    SLOW --> CB{ES 熔断/缓存/CPU}
    FAST --> CB
    CB --> RSP["{code:0, data:{value, sample_size, tier}}"]
```

响应信封统一 `{code, msg, data, trace_id}`；业务错 40001（含维度白名单提示）、鉴权 40101、
限流 42901、内部 50001——错误码语义见技改方案 §5.2。

### 3.7 费用派生（`CostDeriver`）

- token 增量（`yibot_llm_tokens_total{kind=in|out}`）× 单价表 → 落成独立指标
  `cost_llm_total`（元）；
- 单价表 = Nacos 配置 `veritas-cost-rates`（JSON：model → kind → 元/1k tokens），
  **热刷新**（监听配置变更），无需重启；
- `kind=total` **跳过**——防「total = in + out」双计；派生发生在 store 管道内，
  与增量文档同批 bulk 落库（不增加额外往返）。

### 3.8 慢指标口径（服务端固化，`SlowMetricRegistry`）

| 指标 | 事件索引 | 值字段 | 缺省聚合 | 维度白名单 | 过滤 |
|---|---|---|---|---|---|
| `evaluator_answer_accuracy` | `mon-eval-*` | `accuracy_score` | avg | intent_kind / agent / sample_source / judge_prompt_version / eval_date | status=ok |
| `evaluator_hallucination_rate` | `mon-eval-*` | `hallucination_ratio` | avg | 同上 | status=ok |
| `evaluator_explainability_pass_rate` | `mon-eval-*` | `explainability_passed` | avg | 同上 | status=ok |
| `evaluator_goal_deviation_rate` | `mon-eval-*` | `goal_deviated` | avg | 同上 | status=ok |
| `evaluator_tool_selection_accuracy` | `mon-eval-*` | `tool_selection_correct` | avg | 同上 | status=ok |
| `feedback_satisfaction_score` | `mon-feedback-*` | `score` | avg | intent_kind / agent / target / rating / tags / result | — |
| `feedback_like_rate` | `mon-feedback-*` | `like` | avg | 同上 | — |

> 前端**零口径逻辑**——注册表是静态常量：可评审、可回归、口径不随运行时漂移；
> 未登记指标走 `mon-metric-*` 老路径（灰度安全）。

### 3.9 生命周期与自观测

- **启动自检**（`StartupSelfCheck`，fail-fast）：Nacos → ES → Redis → RocketMQ 逐项连通，
  任一失败**拒绝启动**（观测组件不全 = 半瞎，不如不启动暴露问题）；
- **探针分离**：readiness（自检全绿）≠ liveness（进程活着）——**readiness 不代表查得到数据**
  （ES 拉取最终一致，见 §9 注意点）；
- **优雅停机**（`GracefulShutdownCoordinator`，三预算共 50s）：停止抓取 10s → MQ 排空 30s →
  bulk flush 10s——**在途增量不因停机而丢**；
- **自举闭环**：veritas 启动即注册 Nacos + 暴露 Micrometer `/metrics`，被自身抓取
  （`scrape_errors_total` / `es_bulk_rejects_total` / `store_pipeline_lag` 等）；
- **配置树**：全部收敛 `veritas.*`（`VeritasProperties`），`application.yml` 含逐项注释，
  dev/test/prod 三 profile。

## 4. 代码结构

### 4.1 veritas（`src/main/java/com/veritas/`）

```
com/veritas/
├── common/     ApiResponse · BizException · GlobalExceptionHandler · TraceIdFilter · LabelsHash
├── config/     VeritasProperties · AuthInterceptor · RateLimitInterceptor ·
│               SentinelGuard/SentinelRules · StaticTokenVerifier · StartupSelfCheck · WebConfig
├── discovery/  NacosAppInstanceDiscoverer · TargetRegistry（合并） · ShardSelector（分片） ·
│               StandaloneClusterView（单机视图） · TargetHealth（摘除/恢复）
├── scrape/     ScrapeScheduler(30s) · Scraper（并发抓取+重试）
├── mq/         MetricProducer（ShardingKey 选队列 + 发送失败降级） · MetricDirectWriter
├── compute/    DeltaCalculator（四场景） · CostDeriver · PriceTable（Nacos 热刷新）
├── store/      StoreConsumer(ORDERLY) · EsBootstrap · EsBulkWriter · BackpressureController ·
│               EventIndexBootstrap(七域模板+ILM) · RedisRealtimeWriter · RedisSnapshotStore
├── query/      MetricQueryController/Series/Events · MetricQueryService · EventSearchService ·
│               EventDomain(七域) · QueryCache · QueryMetrics · SlowMetricRegistry
└── lifecycle/  GracefulShutdownCoordinator · GracefulShutdownLifecycle
```

**测试**（`src/test/`）：65 个测试文件，Testcontainers 起真实 ES/Redis/RocketMQ 跑集成
（`EsBulkWriterIntegrationTest` / `StoreConsumerIntegrationTest` / `ApiGuardIntegrationTest` /
`E2eVerificationTest` / `RedisStoreIntegrationTest`），`mvn test` 全绿（见 §9 Docker 内存要求）。

### 4.2 openspec（行为规格驱动）

```
openspec/
├── specs/     metric-collection · metric-query · event-detail-search ·
│              llm-cost-derivation · self-observability（五个已归档能力域）
└── changes/   add-slow-metric-aggregation（七域索引 ILM + 慢指标聚合，实现已合入）
               └── archive/2026-12-13-add-metrics-server
```

## 5. offline-evaluator（`offline-evaluator/`，T+1 离线评测器）

> **定位**：业务效果慢指标（③档）的唯一产出方。每日 02:30 跑 T-1 窗口：
> 采样会话 → 五维判定 → 写 ES `mon-eval-{date}`。**答案准确率/幻觉率不冒充实时**，
> 评测失败不写假分数（维度 `status=error`，其余维度照常产出）。

### 5.1 跑批流程

```mermaid
flowchart TD
    CRON["APScheduler / CLI<br/>02:30 cron · T-1 窗口"] --> LOCK{"Redis 选主锁<br/>veritas:eval:run-lock<br/>TTL 7200s"}
    LOCK -->|已锁| SKIP["跳过（多实例防重跑）"]
    LOCK -->|获锁| IDEM{"当日已评测?"}
    IDEM -->|是且无 force| SKIP2["跳过（_id 幂等：eval_date:session_id）"]
    IDEM -->|否| SAMP["Sampler（只读）<br/>差评层 50% + 随机层 50%<br/>硬上限 EVAL_SAMPLE_SIZE=200"]
    SAMP --> JUDGE["JudgeSet 五维判定<br/>并发 4 · 会话超时 120s"]
    JUDGE --> WRITE["writer → bulk ES mon-eval-*<br/>_id=eval_date:session_id 覆盖写"]
    WRITE --> OK["run report：ok/error/skipped 计数"]
    JUDGE -.->|LLM 不可用| ERR["status=error（不写假分数）"]
    JUDGE -.->|依据不可得| UNAV["status=unavailable（不臆断）"]
```

### 5.2 五维判定（`judges.py`）

| 维度 | 依据 | 方式 |
|---|---|---|
| 答案准确率 | HolaRAG 检索原文（重检） | LLM 判定模型 |
| 幻觉率 | HolaRAG 检索原文 | LLM 判定模型 |
| 可解释性 | 依据链路（引用完整性） | **规则优先**，规则不定才调 LLM |
| 目标偏离 | 队首意图 → 预期生效 Agent 映射表 | **纯规则**（零 LLM 成本） |
| 工具选择 | 依据链路 tool_names | LLM 判定模型 |

- **判定模型**：llm-proxy `/v1/chat/completions`（`X-User-Id: offline-evaluator` 计量自举），
  prompt 模板 `offline_evaluator/prompts/v1/*.md` **版本化冻结**（judge_prompt_version=v1）；
- **成本护栏**：`EVAL_SAMPLE_SIZE=200` / `EVAL_MAX_LLM_CALLS=800` / 并发 4 / 会话超时 120s
  ——超限即停，宁可少评不烧钱；
- **合规红线**：会话原文只在内存，落库只有分数 + 状态 + 依据摘要
  （`strip_original` 剔除与原文重合的 12-gram 片段 + 300 字截断）。

### 5.3 运行形态

- **API**（FastAPI `:18096`）：`POST /eval/run`（异步触发 + force）· `GET /eval/runs`
  （run 历史）· `GET /healthz`；
- **CLI 跑批**（cron / 容器 entrypoint）：
  `python3 -B scripts/run_daily_eval.py [--date YYYY-MM-DD] [--sessions s1,s2] [--force]`，
  退出码 0/1 交由编排感知；
- **业务库只读**：SQLAlchemy 只读连接 YiBot 业务库（session_message / session_evidence）；
  反馈事件只读 ES `mon-feedback-*`（差评优先采样）；
- **跑批选主锁**：每次跑批先取 Redis 锁（SET NX EX，`EVAL_LOCK_ENABLED`）——同一时刻只允许
  一个跑批，扩副本或重复触发**不导致判定成本翻倍**（design R3）；拿不到锁即**让位**
  （API 返回 40901），`force=true` 可显式越过；Redis 不可达时保守让位（不做无声双跑）。

### 5.4 与 veritas 的契约

- offline-evaluator 只写 `mon-eval-*`（**eval 域唯一写入方**）；
- 落库字段与 veritas `EventIndexBootstrap` 的 EVAL 域登记字段**逐字对齐**
  （`DOC_FIELDS` ↔ 常量表）——**同仓后由 `offline-evaluator/tests/test_contract_alignment.py`
  在 CI 双向强制**：veritas 登记了而评测器漏写、评测器写了而 veritas 未登记（退化为动态映射），
  任一方向漂移即测试失败；
- veritas `SlowMetricRegistry` 按固化口径聚合其产出 → 前端 `/biz` 页 tier=3 卡片。

## 6. veritas-web（独立仓库 `FRONT/veritas-web`，监控控制台）

> **定位**：三数据流的唯一消费面。**不直连 ES / Redis**——只调 veritas 查询 API，
> 口径零逻辑（慢指标口径固化在服务端）。查询失败显示 degraded（拿旧数据）而非空白。

### 6.1 页面结构（五页卡片 + 一页检索）

| 页 | 路由 | 数据源 | 卡片 |
|---|---|---|---|
| 性能 | `/perf` | ① series | 网关 QPS / P99 延迟 / 慢请求 |
| 工具与决策 | `/tools` | ① + ② drilldown | 调用总量 / 重试 / 错误 / 空结果 |
| 可靠性 | `/reliability` | ① + ② drilldown | 失败数 / 循环守卫 / 超时 / 降级 / 恢复失败 |
| 成本安全 | `/cost` | ①（含派生） | Token 用量 / LLM 费用 / 注入命中 / 敏感泄露 |
| 业务效果 | `/biz` | ③ + ① | ③档四卡（T+1，当日空态）+ 在线代理两卡 |
| 事件检索 | `/events` | ② | 七域过滤 / traceId 反查 / 分页 |

### 6.2 数据流与卡片状态机

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant C as 卡片 (60s 轮询)
    participant R as TanStack Query
    participant API as veritas :6210 /api/**

    U->>C: 打开大盘
    C->>R: useMetricsQuery(queryKey)
    R->>API: GET /api/metrics/query?...
    API-->>R: {code:0, data:{value,tier,sample_size}}
    R-->>C: 缓存（queryKey 含全部参数）
    Note over C: 失败→degraded 角标（展示旧值）<br/>轮询 retry=false（不打雪崩）
    U->>C: 点击卡片
    C->>R: useMetricSeries（趋势）
    R->>API: GET /api/metrics/series?interval=...
    U->>C: 点击「查看明细」
    C->>R: useEventsSearch（下钻）
    R->API: GET /api/events/search?domain=...
```

```mermaid
stateDiagram-v2
    [*] --> loading: 首次挂载
    loading --> error: 请求失败
    loading --> t1: 返回空 (tier 1/2)
    loading --> ok: 有数据
    t1 --> empty: 60s × 2 仍无数据
    t1 --> ok: 数据到达
    error --> degraded: 再次失败但有旧缓存
    degraded --> ok: 恢复成功
    empty --> ok: 数据补齐
    ok --> loading: 参数变化（queryKey 变）
```

> tier 3 卡片（/biz ③档）**跳过 t1 中间态**——T+1 数据当日为空是**正常语义**而非故障，
> 直接显示空态文案（「T+1 数据次日可见」），避免误导值班同学。

### 6.3 三向关联（故障定位）

点击趋势图异常点位 → 反查 traceId → **三向跳转**：SW 追踪
（`VITE_SW_TRACE_URL` 模板）· 应用日志检索（`VITE_LOG_SEARCH_URL` 模板，模板不可用时
降级纯文本 traceId 展示）· 网关审计（`/events?domain=audit&trace_id=` 内部跳转）。

### 6.4 架构分层

```
src/
├── api/        client.ts（getJson + Token 注入） · metrics.ts · events.ts（契约层）
├── hooks/      queries.ts（queryKey/queryOptions 纯函数 + useQuery 薄封装）
├── lib/        cardState.ts（状态机） · url.ts（模板） · format.ts
└── pages/      perf / tools / reliability / cost / biz / events（dashCards.ts 卡片配置）
```

**测试**：vitest + TestingLibrary，80 测 / 12 文件（npm run test）；oxlint
（npm run lint）；构建 `npm run build`（tsc -b && vite build，产物 190 kB gzip）。

## 7. 对接方式（接入指南）

### 7.1 指标接入（两步）

```mermaid
flowchart LR
    S1["① 应用暴露 /metrics<br/>Spring: MeterRegistry 直接用<br/>(无需引 veritas 依赖)"] --> S2["② 注册发现<br/>A. Nacos 注册（推荐，自动发现）<br/>B. 静态清单 veritas.discovery.static-targets"]
    S2 --> DONE["下一个 30s tick 开始抓取<br/>约 1 分钟后 /api 可查"]
```

**指标名规范**（技改方案 §3.2 指标字典——如 `{app}_{对象}_{维度}_total`）：

| 应用 | 前缀 | 举例 |
|---|---|---|
| YiBot | `yibot_` | `yibot_agent_failures_total` · `yibot_llm_tokens_total{kind=in/out}` |
| DubheHub 网关 | `gateway_` | `gateway_requests_total` · `gateway_denied_total` |
| mcp-servers | `mcp_` | `mcp_tool_calls_total` |
| HolaRAG | `rag_` | `rag_retrieval_latency_seconds` |
| user-center | `uc_` | `uc_logins_total` |

**Label 纪律**（`MetricParser` 强制，防高基数打爆 ES）：

- **白名单（9 个）**：`app` · `instance` · `metric` · `kind` · `model` · `tool` · `path`
  · `code` · `reason`；
- **黑名单（4 个）**：`trace_id` · `session_id` · `user_id` · `url`（高基数 / 合规敏感，
  出现在 label 会被剥除——明细走事件流不走指标流）。

### 7.2 事件接入（② Push 流，复用既有通道）

- 网关审计 → `mon-audit-*`；YiBot JSON 日志（Filebeat/脚本入 ES）→ `mon-request/tool/llm-*`；
  user-center EventLogger → `mon-feedback-*`；HolaRAG 检索审计 → `mon-rag-*`；
- **一域一写入方**纪律：`dynamic=true` 放行旁路字段的前提是单写入方
  （feedback ← YiBot 反馈闭环，eval ← offline-evaluator，多写入方会类型漂移）；
- 字段需在 `EventIndexBootstrap` 域登记表内（类型固定聚合口径才稳）。

### 7.3 查询 API 契约（冻结，veritas-web 已按此实现）

| 端点 | 关键参数 | 响应要点 |
|---|---|---|
| `GET /api/metrics/query` | `metric` · `from` · `to`（epoch 秒）· `agg`（sum/avg/max，缺省 sum；慢指标缺省 avg）· `labels`（k=v 逗号分隔）· `source`（realtime 走 Redis 2 分钟层） | `{value, sample_size, tier}`——慢指标带 sample_size（样本量）与 tier |
| `GET /api/metrics/series` | 上述 + `interval`（1m/5m/1h/1d，缺省自动）· `percentile`（50/95/99，P99 桶内直方图精确计算） | `{points: [{ts, value}]}` |
| `GET /api/events/search` | `domain`（七域必填）· `trace_id` · `dims`（k=v，可多个）· `page/size`（缺省 1/20，上限 100；深分页 ≤ 10000） | `{total, items[]}`（`_source` 原样透传） |

- **鉴权**：`Authorization: Bearer <token>`（静态 Token，`veritas.auth.token`，
  与 veritas-web `VITE_API_TOKEN` 对齐）；
- **响应信封**：`{code, msg, data, trace_id}`——code=0 成功；40001 业务错（含维度白名单
  提示）/ 40101 未鉴权 / 42901 限流 / 50001 内部错；
- **限流**：Sentinel 50 QPS / IP（测试 profile 放开）；**不要绕过信封**——
  veritas-web 的错误分支全部按 code 分派。

### 7.4 三组件对接矩阵

| 生产者 → 消费者 | 契约 | 同步点 |
|---|---|---|
| 各应用 → veritas | Prometheus 文本协议 + label 白/黑名单 | 指标字典（技改方案 §3.2） |
| 事件写入方 → veritas | 七域字段登记表 | `EventIndexBootstrap` 常量表 |
| offline-evaluator → veritas | `mon-eval-*` `DOC_FIELDS` | **两仓逐字对齐，改须同步评审** |
| veritas → veritas-web | 查询 API + 响应信封 + 错误码 | veritas-web `src/api/*` 契约层（后端冻结） |
| veritas → 三向关联 | 跳转 URL 模板 | veritas-web `VITE_SW_TRACE_URL` / `VITE_LOG_SEARCH_URL` 环境变量 |

### 7.5 接入生态现状（哪些应用还没接入）

| 应用 | 状态 | 缺口 |
|---|---|---|
| user-center | ✅ 已就绪 | — |
| veritas 自身 | ✅ 自举闭环 | — |
| DubheHub APISIX | ⚠️ 静态清单已抓 | Nacos SDK 缺失（静态兜底）；prometheus 插件联通待确认 |
| YiBot | ❌ `/metrics` 待建 | 最大缺口（40+ 核心指标源） |
| HolaRAG | ❌ registry 待补 | `rag_` 指标 + Nacos 注册 |
| mcp-servers | ❌ 待接入 | Spring Boot 直接加 `spring-boot-starter-actuator` 即可 |

## 8. 启动方式

### 8.1 前置依赖（本地）

Docker Desktop 运行中并已起平台中间件（端口对齐即可，具体见 `docs/万能医疗.md` §13.1）：
Nacos `:8848` · ES `:9200` · Redis `:6379` · RocketMQ `:9876`。

### 8.2 veritas（本仓库）

```bash
# 开发（dev profile：抓取 15s · 限流关闭 · 日志 DEBUG）
mvn spring-boot:run -Dspring-boot.run.profiles=dev

# 测试（Testcontainers 起真实中间件跑 65 个测试文件——需 Docker VM ≥ 6GB 内存）
mvn test

# e2e 验证（默认 surefire 排除 e2e 组，需显式放开；容器内起 ES + 双实例分片全链路）
mvn test -Dtest=E2eVerificationTest -Dsurefire.excludedGroups=none

# 打包（layertools 分层 jar）
mvn clean package
java -jar target/veritas-0.1.0-SNAPSHOT.jar --spring.profiles.active=prod

# 自检面
curl http://localhost:6210/actuator/health/readiness   # UP = 中间件全连通
curl http://localhost:6210/metrics | head              # 自举指标可被抓取
```

**profile 差异**：`dev`（抓取 15s / DEBUG / 限流关）· `test`（测试专用）·
`prod`（抓取 30s / INFO / 限流 50 QPS）。

**关键配置**（`application.yml`，全部 `veritas.*` 前缀）：

| 配置 | 缺省 | 说明 |
|---|---|---|
| `veritas.auth.token` | — | 查询面静态 Token（Bearer） |
| `veritas.scrape.interval` | 30s | 抓取周期（dev 15s） |
| `veritas.discovery.static-targets` | user-center · APISIX 清单 | 静态合并（重名静态优先） |
| `veritas.store.event.retention-days.*` | 30×5 / 90 / 180 | 七域留存（非法 → 启动失败） |
| `veritas.ratelimit.enabled` | true（dev false） | Sentinel 50 QPS/IP |

### 8.3 offline-evaluator

```bash
cd offline-evaluator
python3 -m venv .venv && source .venv/bin/activate
pip install -e ".[dev]"
cp .env.example .env        # 按需修改（业务库 / ES / llm-proxy / 护栏参数）

# 测试（44 个测试函数，含跨语契约对拍；python -B 强制不写字节码）
python3 -B -m pytest

# 形态 A：API 服务（含 APScheduler 02:30 定时）
uvicorn api.main:app --host 0.0.0.0 --port 18096

# 形态 B：CLI 立即跑批（cron / entrypoint）
python3 -B scripts/run_daily_eval.py                    # T-1 日
python3 -B scripts/run_daily_eval.py --date 2026-12-14 --force
```

**关键环境变量**（`.env`）：`EVAL_CRON`（缺省 02:30）· `EVAL_SAMPLE_SIZE=200` ·
`EVAL_MAX_LLM_CALLS=800` · `MYSQL_*`（业务库**只读**）· `ES_URL` · `LLM_PROXY_URL`——
完整清单见 `offline-evaluator/.env.example` 与 `offline-evaluator/README.md`。

### 8.4 veritas-web（独立仓库）

```bash
cd /Users/jizuz/WorkSpace/FRONT/veritas-web
npm install
echo 'VITE_DEV_PROXY_TARGET=http://127.0.0.1:6210' > .env.local   # dev 代理目标
npm run dev          # http://localhost:6175（/api 同源代理到 :6210，前缀保留）

npm run test         # vitest（80 测 / 12 文件）
npm run lint         # oxlint
npm run build        # 产物 dist/（静态托管或 K8s ConfigMap/nginx）
```

**环境变量**：`VITE_API_BASE_URL`（生产 API 地址，缺省同源）·
`VITE_DEV_PROXY_TARGET`（dev 代理目标）· `VITE_API_TOKEN`（Bearer）·
`VITE_SW_TRACE_URL` / `VITE_LOG_SEARCH_URL`（三向关联模板，含 `{traceId}` 占位）。

### 8.5 联调冒烟（三组件本地全链路）

```mermaid
flowchart LR
    A["1. 起中间件<br/>(ES/Redis/RocketMQ/Nacos)"] --> B["2. mvn spring-boot:run<br/>veritas :6210"]
    B --> C["3. npm run dev<br/>veritas-web :6175"]
    B --> D["4. uvicorn api.main:app<br/>offline-evaluator :18096"]
    C --> E["5. 打开 /perf 看到卡片 ok<br/>(veritas 自身指标已自举)"]
    D --> F["6. curl POST /eval/run<br/>次日 /biz 出现慢指标"]
```

验证要点：veritas 启动即自抓 → `/perf` 网关卡空态但 veritas 自身指标卡 ok；
触发评测跑批后 `GET /api/metrics/query?metric=evaluator_answer_accuracy&from=…&to=…`
返回 sample_size > 0。

### 8.6 容器与 K8s（veritas）

```bash
# 镜像（多阶段构建：layertools 分层 + 非 root uid 10001）
docker build -t veritas:0.1.0 .
docker run -p 6210:6210 --network host veritas:0.1.0

# K8s（deploy/k8s/：Deployment 2 副本 + Service + secret）
kubectl apply -f deploy/k8s/secret.yaml      # VERITAS_AUTH_TOKEN / ES / Redis / MQ / Nacos
kubectl apply -f deploy/k8s/deployment.yaml -f deploy/k8s/service.yaml
kubectl rollout status deploy/veritas
```

**offline-evaluator（同仓、独立镜像与独立 Deployment）**：

```bash
docker build -t offline-evaluator:0.1.0 offline-evaluator/
kubectl apply -f deploy/k8s/offline-evaluator/secret.yaml     # 业务库只读 / ES / 盐 / llm-proxy / Redis
kubectl apply -f deploy/k8s/offline-evaluator/deployment.yaml \
  -f deploy/k8s/offline-evaluator/service.yaml
kubectl rollout status deploy/offline-evaluator
```

> 部署清单细节（探针 / 资源 / 滚动策略）以 `deploy/k8s/**/*.yaml` 为准；
> offline-evaluator 为**单副本 + Redis 选主锁**（扩副本时锁保证同一时刻只有一个跑批）；
> veritas-web 的容器化尚未落地（见 §10）。

### 8.7 上线前检查清单（对照技改方案 §12.1）

| 项 | 验证方式 | 状态 |
|---|---|---|
| 抓取零错 | `GET /metrics` 中 `scrape_errors_total == 0` | 冒烟通过 |
| Redis 窗口值 = ES 增量 | 对齐同一 counter 5 分钟聚合 | 冒烟通过 |
| 同一 counter 唯一队列 | 队列消息 ShardingKey 一致性 | 单测覆盖 |
| 费用派生 total 不双计 | `cost_llm_total` ≈ (in+out) × 单价 | 单测覆盖 |
| ES 故障不丢数据 | 停 ES 5 分钟→恢复，查窗口值 | 集成测通过 |
| MQ 死信 | 停 ES > 重试 16 次，dlt 有消息 | 集成测通过 |
| 秒级启动自检 | 停 Nacos→启动失败退出 | 单测覆盖 |
| 集群防重 | 双实例同 counter 无重复增量 | 单测覆盖 |

## 9. 注意点（坑与纪律）

1. **Docker VM 内存**：`mvn test`（Testcontainers 起 ES + RocketMQ + Redis）需 Docker
   Desktop VM **≥ 6GB**；e2e 补绿与镜像构建冒烟是当前 TODO 未清项（`docs/TODO.md` 任务 20/21）。
2. **ES 拉取的最终一致**：readiness UP ≠ 立即可查——bulk 缓冲（≤5s）+ ES refresh（1s）
   造成秒级延迟；对账脚本别在写入后立刻查。
3. **`_shard=0` 通道**：Prometheus 文本协议的 `_shard` 行会让 counter 回退
   （`DeltaCalculator` 判为 reset）；对账时按 kind 过滤。
4. **静态 Token 不是长期方案**：`StaticTokenVerifier` 无过期/无轮换——内网过渡用，
   升级为签发式 JWT 见 §10。
5. **一域一写入方**：事件域 `dynamic=true` 的前提；两个写入方给同一字段写不同类型
   （如 `rating` keyword vs integer）→ 后写失败或聚合口径漂移。
6. **offline-evaluator 字段对齐**：`DOC_FIELDS` 与 `EventIndexBootstrap` EVAL 域常量表
   逐字对齐——**改动必须两仓同步**，否则 eval 域写入被映射冲突拒绝。
7. **慢指标 sample_size 语义**：avg 分母 = status=ok 的样本数（失败样本不稀释指标）；
   样本量太小时看卡片请同时看 sample_size（<30 置信度差）。
8. **Redis rt 层不是查询主路径**：`source=realtime` 仅供秒级大盘实验场景，缺省查询走 ES；
   rt 层 TTL 仅 120s，不可作历史数据源。
9. **veritas-web 别直连 ES**：前端只调 `/api/**`；直连会绕过鉴权/限流/熔断三层防护。
10. **`docs/万能医疗.md` 是同步副本**：请勿手改（见顶部副本说明）。

## 10. 不足与演进方向

**已知不足**（诚实清单，来源 `docs/TODO.md` 与技改方案 §12.2）：

- 上游缺口：YiBot `/metrics` 未建（最大缺口——40+ 核心指标空转）、HolaRAG Nacos 注册
  未补、DubheHub prometheus 插件联通未确认；
- 告警平台（本期内不做——指标先行、告警下期）；无 CI 流水线（测试靠本地 `mvn test`）；
- offline-evaluator / veritas-web 容器化未落地（无 Dockerfile / K8s 清单）；
- e2e 补绿与 docker build 镜像冒烟受阻于本地 Docker VM 内存（TODO 任务 20/21）；
- 静态 Token 鉴权无轮换；多租户 / 权限模型未做。

**演进方向**（对照技改方案触发线）：

| 方向 | 触发线 | 动作 |
|---|---|---|
| 引入 Prom + Alertmanager | 应用数 ≥ 12 / 稳定 > 3 个月 / 团队 ≥ 10 人 | 自建指标库退役，`/metrics` 契约不变（应用侧零改造） |
| 时序库 | 大盘加载 > 5s / 1 分钟 ES 查询（>100 万文档） | ES → 时序库（ClickHouse/Loki 评估） |
| 鉴权升级 | 开放给外部团队 | 静态 Token → 签发式（user-center SSO 集成） |
| 告警 | 本期不做 | 独立 alert 服务消费增量文档 |
| 长窗口下采样 | `mon-metric-*` 15 天 ILM 满 | 日/月级预聚合索引 |

## 11. 相关文档

- `docs/全链路埋点指标监控技改.md` —— **上游技改方案**（指标字典 §3.2 / 分层留存 §8.1 /
  接口契约 §5 / 覆盖 §10 / 上线清单 §12）
- `docs/万能医疗.md` —— 平台技术架构总览（§8 观测体系 · §9.6 可观测体系 · §13.1 端口表；
  同步副本勿手改）
- `docs/TODO.md` —— 平台待办（e2e 补绿 / docker 冒烟）
- `openspec/specs/` —— 五个能力域行为规格（收集 / 查询 / 事件检索 / 费用派生 / 自观测）
- `offline-evaluator/README.md` —— 评测器专述（模块 / 跑批 / 合规 / 测试）
- `FRONT/veritas-web`（独立仓库）—— 控制台专述（页面 / 状态机 / 环境变量 / 测试）

---

> **契约原则**：指标名即主键 · label 白/黑名单 · 响应信封 `{code,msg,data,trace_id}` ·
> 慢指标不冒充实时 · 观测失败不阻断业务。









