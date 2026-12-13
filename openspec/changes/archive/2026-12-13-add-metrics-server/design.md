# 技术方案：veritas 埋点指标服务端建设（add-metrics-server）

## 上下文

- **关联工件**：本变更 `proposal.md`（范围与边界）、5 个能力规格（`specs/metric-collection` / `metric-query` / `event-detail-search` / `llm-cost-derivation` / `self-observability`）；
- **上游设计**：《全链路埋点指标监控技改方案》V1.2（`design/全链路埋点指标监控技改.md`）——本方案为其 veritas 服务端部分的工程化落地，职责六件（§5.1）、指标字典（§3.2）、存储口径（§8.1/§8.2）、触发线（§8.4）、安全红线（§10）、验收断言（§11）以该文档为准；
- **基础设施约束**：ES（HolaRAG 复用实例，8.x，`mon-*` 前缀隔离 + ILM）、Redis（共享实例，`metrics:*` 键空间）、Nacos（服务发现 + 动态配置）、**RocketMQ 5.x 集群（增量传输管道，生产级可靠性依赖，design 评审第二轮确认引入）**；**MySQL 退出监控存储，本方案无任何 MySQL 表**；
- **既有平台约定**：统一响应包装 `{code,msg,data,trace_id}`；`X-Request-Id` 作为 trace_id 事实标准；对齐 user-center / mcp-servers 的 Java 17 + SpringBoot 3.3.4 版本线；
- **存量数据**：无（新仓库、平台未上线）。

> 技术栈说明：项目默认技术栈含 RocketMQ / Seata / MySQL / Sentinel。**design 评审两轮确认（2026-12-07）设计原则：考虑实际上线风险，该依赖的技术栈不能少，能考虑到的生产风险点尽量一次性加上**。按此原则实际选用：
> - **RocketMQ 本期引入（生产级可靠性依赖）**：增量传输管道 MQ 化——①消息持久化缓冲（进程重启/崩溃不丢在途数据，可重放）；②采集侧与 ES 写入解耦削峰；③重试/死信隔离语义标准化；④为告警事件、后续评测管道预留统一事件通道；
> - **MySQL 本期不引入（已评估，非裁剪）**：监控数据存储 ES+Redis（上游 §8.3 定稿"MySQL 退出监控存储"，时序数据入 MySQL 属反模式）；配置管理由 Nacos 动态配置承担；无其他适用场景——为引入而引入是纯部署负担，违反本次评审原则的本意（该依赖的不能少，不依赖的不能多）；
> - **Seata 本期不引入（已评估，非裁剪）**：AT 模式仅覆盖关系型数据库事务资源，本方案 ES/Redis/MQ 写入均不在其资源模型内，无事务可管；一致性由幂等 + 顺序消费 + 快照语义保证（见"一致性策略"）；未来引入 MySQL 业务表时再评估；
> - **Sentinel 引入（完整规则）**：查询 API 限流 + ES 慢调用熔断降级 + 系统自适应保护（见"限流、熔断、降级"）。

## 目标 & 非目标

✅ 技术目标
- SpringBoot 3.3.4 + Java 17 单体应用（服务名 `veritas`，端口 18095），Nacos 注册，多实例水平扩展；
- 抓取管道：Nacos 订阅 + 静态目标 → 周期抓取（默认 30s）→ 官方解析器 → 采样值投递 RocketMQ → 消费侧差值计算 → ES/Redis 双写，全链路 try/catch 包裹（观测失败不阻断）；
- 传输可靠性（上线风险一次性覆盖）：消息持久化缓冲（崩溃不丢、可重放）、顺序消息保差值链、手动 ACK、死信隔离与人工重放通道、MQ 不可用回退同步直写双路径、消费背压观测；
- 查询 API：两套口径固化（计数/均值走 `mon-metric-*`；分位数走事件明细 percentiles，映射表配置化）+ Caffeine 短 TTL 查询缓存；
- 一致性保障：消费侧"读快照→差值→写 ES→推进快照"原子序列 + ES 确定性 `_id` 写入幂等 + 实例 hash 分片（无重复抓取）+ 顺序消费单调保护；
- 自举：actuator + micrometer-registry-prometheus，被自身采集（含 MQ lag / 死信 / fallback 等管道健康指标）；
- 生产加固（本期一次性交付）：readiness/liveness 探针、优雅停机 flush、结构化滚动日志、三环境配置、启动 fail-fast 自检、容器化部署要求；
- 全链路配置化（ES endpoint / 目标清单 / 周期 / 单价表 / 限流阈值），满足触发线迁移"改配置不改代码"。

❌ 本次不做的技术改造
- 不引入时序库 / 监控前端；
- 不引入 MySQL 与 Seata（评估结论：无适用场景，见"技术栈说明"——出现真实场景时先修订上游再评估，登记优化点 P7）；
- 不实现 OIDC 统一鉴权（预留接口形态，本期可选静态 token——外部依赖用户中心 OIDC 未就绪）；
- 不做告警平台/Alertmanager 部署（proposal 排除范围；告警事件 Topic 与阈值规则输入本期预留）；
- 不做审计哈希链 / 事件写入方改造（只读消费）。

## 方案选型与对比

| 决策点 | 方案A | 方案B | 选型与理由 |
| --- | --- | --- | --- |
| 抓取调度与分片 | 自研：`@Scheduled` + Nacos 实例列表 hash 分片 | XXL-Job / ShedLock 分布式调度 | **选A**：分片语义可由服务发现实例列表推导（目标 hash 取模），无新增组件，与"多实例无重复抓取"需求天然匹配；B 引入调度组件违背零新增原则 |
| Prometheus 文本解析 | 自研正则解析 | Prometheus 官方 Java 客户端文本解析器（exposition formats） | **选B**：官方解析器覆盖 counter/gauge/histogram/summary 全类型与 escaping 规则；自研解析是高风险点（畸形文本、label 转义） |
| 上次快照存储 | 进程内存（重启丢失） | Redis Hash 持久化（`metrics:last:{app}:{instance}`） | **选B**：满足"实例重启后增量不重复不断档"；内存方案重启后首采全量误报为增量 |
| ES 写入幂等 | 随机 `_id` + 去重查询 | 确定性 `_id`（幂等键哈希）写入覆盖 | **选B**：同键重写天然幂等，无需去重查询；随机 `_id` 在重试/双抓场景必然产生重复文档 |
| 查询 API 形态 | Spring MVC 同步 REST | WebFlux 响应式 | **选A**：QPS 低（控制台 60s 轮询），同步栈与团队既有 Java 服务一致，调试与排障成本低 |
| 单价表管理 | application.yml 静态配置 | Nacos 动态配置（dataId 独立） | **选B**：单价变更热生效（failover 跟随无需重启），版本可追溯；待确认问题 3 的落地建议 |
| 限流组件 | Sentinel starter | Resilience4j / 自研并发限制 | **选A**：对齐项目默认技术栈（SpringCloud Alibaba 生态已在），规则可配置化 |
| 指标→事件域分位数映射 | 硬编码在代码 | 配置化映射表（含内置默认值） | **选B**：新指标/新事件域扩展不改代码，与"口径固化但可扩展"的规格要求一致 |
| 增量传输缓冲（上线风险评审新增） | 进程内存 bulk 缓冲 | RocketMQ 5.x 持久化消息缓冲（顺序消息 + 手动 ACK + 死信） | **选B**：A 在进程崩溃/重启时丢缓冲且无法重放；B 消息持久化可重放、削峰解耦、死信隔离，并为告警/评测事件通道复用奠基（评审原则：该依赖的技术栈不能少） |
| 差值计算位置（MQ 化配套决策） | 采集侧算差值后发送 | 消息携带**采样值**、消费侧算差值 | **选B**：异步化后若采集侧算差值、消费侧推进快照，两序分离会产生重复增量；消费侧统一"读快照→差值→写 ES→推进快照"在同一消费序列内闭环，重复消费时差值为 0/负自然丢弃，天然幂等 |
| 查询热点缓存 | 无（仅限流保护） | Caffeine 本地缓存（短 TTL） | **选B**：大盘 60s 轮询场景缓存命中率高，成本极低；本期一次性加上（原 P2 前移落地） |

## 架构设计

### 模块与调用链

```mermaid
flowchart LR
  subgraph T[抓取目标]
    A1[Nacos 注册服务<br/>user-center / mcp-servers / ...]
    A2[静态目标清单<br/>APISIX :19080 等]
  end
  subgraph V[veritas :18095 多实例]
    D1[服务发现订阅 Nacos]
    D2[目标注册表<br/>动态+静态合并]
    S[抓取调度器 30s<br/>实例hash分片]
    F[抓取器<br/>HTTP+单目标超时]
    P[文本解析器<br/>官方parser+label白名单]
    M[MQ 生产者<br/>采样值投递+fallback]
    WC[存储消费者<br/>读快照→差值→bulk写ES→推进快照→ACK]
    K[(快照存储<br/>Redis Hash)]
    X[费用派生器<br/>token增量×单价表]
    W[实时层刷新<br/>metrics:rt TTL 2min]
    Q[查询 API<br/>query/series/events]
    G[鉴权+Sentinel<br/>限流/熔断/系统保护]
    C2[查询缓存<br/>Caffeine 30s]
  end
  MQ((RocketMQ 5.x<br/>Topic: veritas-metric-delta<br/>顺序消息+死信Topic))
  E[(ES<br/>mon-metric-* / 事件索引)]
  R[(Redis)]
  U[veritas-web<br/>后续交付]
  A1 --> D1
  A2 --> D2
  D1 --> D2
  D2 --> S
  S --> F --> P --> M
  M -->|顺序消息| MQ
  M -.->|发送失败 回退直写| WC
  MQ --> WC
  WC <--> K
  WC -->|增量文档bulk| E
  WC -->|token增量派生| X
  X -->|cost_llm_total bulk| E
  WC --> W
  W -->|实时值| R
  U -->|REST 统一包装| Q
  Q --> G
  G --> C2
  C2 -->|口径路由聚合| E
  C2 -->|实时gauge| R
```

### 包结构（单 Maven 模块）

```
com.veritas
├── VeritasApplication          # 启动类（启动自检 fail-fast）
├── discovery                   # 服务发现订阅、静态目标合并、目标注册表、hash 分片
├── scrape                      # 调度器、抓取器（超时隔离）、官方解析器封装、label 白名单校验
├── mq                          # RocketMQ 生产者（采样值投递+fallback）、存储消费者（差值+双写+快照推进+ACK）、死信处理与重放
├── compute                     # 差值计算（消费侧调用：快照读取/单调保护/归零判定）、费用派生
├── store                       # ES bulk 双写、Redis 实时层、索引模板/ILM 初始化
├── query                       # 查询 API（口径路由、事件检索、分位数映射表、Caffeine 缓存）
├── common                      # 统一响应包装、错误码、trace_id、全局异常处理
└── config                      # 配置装配（目标清单、周期、单价表、限流、鉴权、mapping、MQ）
```

### 同步/异步拆分

- **采集侧（生产端）**：独立调度线程池（与查询 API 线程池隔离）；单目标抓取带独立超时（默认 5s），超时/失败按目标隔离，单目标异常不影响整轮调度；解析产物（采样值）立即投递 MQ，采集侧不落任何持久化状态；
- **传输层**：RocketMQ 顺序消息（ShardingKey = `{app}|{instance}|{metric}|{labels_hash}`，同 series FIFO 保差值链）；发送失败回退同步直写（见"异步流程设计"双路径）；
- **消费侧（存储端）**：独立消费线程池（`veritas-store-writer` 消费组，手动 ACK）；差值计算、ES bulk 写入、实时层刷新、快照推进、费用派生全部在消费序列内闭环；
- **查询 API**：同步 REST，经 Sentinel 限流 + Caffeine 短 TTL 缓存；
- **ES bulk 批量**：消费侧按条数/时间双阈值 flush（削峰），批间失败重试一次后进死信语义。

## 存储设计

### MySQL表变更
- **无**（MySQL 退出监控存储，上游 §8.3；无迁移脚本、无 DDL）。

### Redis缓存设计
| Key | 类型 | TTL | 用途 |
| --- | --- | --- | --- |
| `metrics:last:{app}:{instance}` | Hash（field=`{metric}\|{labels_hash}`，value=JSON `{v, ts}`） | 持久（无 TTL） | 上次采集快照——增量计算基线；实例重启后从 Redis 恢复，保证增量不重复不断档 |
| `metrics:rt:{app}:{metric}:{labels_hash}` | String（最新值） | 2 分钟 | 实时层——实时页秒级读（gauge 类为主），采集时同步刷新 |

- 写入策略（**消费侧统一执行**，与"一致性策略"原子序列对应）：读快照 → 差值计算 → 写 ES 增量文档**成功** → 刷新 `metrics:rt` 实时层 → 推进快照 → ACK；`metrics:rt` 刷新失败仅影响实时页（可容忍，下轮覆盖，不阻断 ACK）；
- 快照推进保护（防乱序/防回退）：**单调递增才推进**——采样值 ≤ 快照值且 ts 不新于快照 ts → 判定乱序旧采样，丢弃不写；采样值 < 快照值且 ts 更新 → 判定 counter 重置（应用重启归零），差值记 0（首采不产增量）并推进快照；
- 防护：写方仅 veritas（无穿透/击穿/雪崩场景）；键空间 `metrics:*` 独立前缀，规模 = 目标实例数 × series 数（触发线 5k series，容量可控）。

### ES 存储设计

**指标快照索引（写侧，本方案新建）**：`mon-metric-{yyyy.MM.dd}`（按日滚动）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `ts` | date | 抓取时刻（本轮调度时间戳，非解析时刻） |
| `app` | keyword | yibot/gateway/mcps/holay/uccenter/veritas |
| `instance` | keyword | 目标实例标识（ip:port） |
| `metric` | keyword | 指标名（含 `_count`/`_sum` 后缀拆分条目） |
| `labels` | object（显式 keyword 子字段，dynamic: false） | 白名单 label 扁平存储（labels.tool / labels.provider…） |
| `labels_hash` | keyword | label 有序拼接哈希（幂等键成分） |
| `kind` | keyword | counter_delta / gauge / histogram_count / histogram_sum |
| `value` | double | 增量值（counter）或即时值（gauge） |

- **幂等键**：`_id = SHA-256(ts + app + instance + metric + labels_hash + kind)`——重复抓取、写入重试、双实例边界期重叠均覆盖同一文档，天然去重；
- **index template** `mon-metric-template`（pattern `mon-metric-*`）+ **ILM** `mon-metric-ilm`（hot → delete，保留 15 天），启动时幂等创建（已存在则跳过）——待确认问题 5 落地：veritas 自动初始化（自举可用），与 HolaRAG 实例管理者协同确认容量后生效；
- **label 白名单校验**：解析侧按白名单（tool/provider/model/intent_kind/error_type/kind/result/layer/instance）过滤 label，黑名单（uid/trace_id/session_id/mobile）命中即丢弃该 label 并计数 `veritas_labels_dropped_total`（策略：丢弃 label 保留指标值，兼顾可观测与基数安全）。

**事件明细索引（读侧，只读映射）**：`mon-request-*` / `mon-tool-*` / `mon-llm-*` / `mon-audit-*` / `mon-feedback-*` / `mon-rag-*` / `mon-eval-*`——写入方为后续变更，本方案只做查询映射，字段约定：`ts` / `trace_id`(keyword) / 维度字段(keyword) / `duration_ms`(double，适用域)。索引不存在时查询正常空返回。

**分位数口径映射表（配置化 `veritas.query.percentile-mapping`）**：

| 指标名 | 事件索引前缀 | 耗时字段 |
| --- | --- | --- |
| `gateway_e2e_request_duration_seconds` | `mon-request-*` | duration_ms |
| `gateway_tool_call_duration_seconds` | `mon-tool-*` | duration_ms |
| `yibot_llm_inference_seconds` | `mon-llm-*` | duration_ms |
| `yibot_sse_first_token_seconds` | `mon-llm-*` | first_token_ms |
| `mon-rag-*` 检索耗时 | `mon-rag-*` | duration_ms |

（内置默认值按上游 §3.2 A 组字典，新增指标/事件域只加配置不改代码。）

## 接口契约

统一响应包装：`{code, msg, data, trace_id}`（`trace_id` 取 `X-Request-Id`，缺省自生成并回写响应头）。

| 接口 | 方法 | 入参 | 出参（data） |
| --- | --- | --- | --- |
| `/api/metrics/query` | GET | `metric`(必)、`from`/`to`(必)、`agg`(sum/avg/max/count)、`labels`(可选 k=v 多值)、`realtime`(bool，走实时层) | `{metric, agg, from, to, value, degraded}` |
| `/api/metrics/series` | GET | `metric`(必)、`from`/`to`(必)、`interval`(1m/5m/1h/1d)、`labels`、`percentile`(p50/p90/p99——指定则走事件明细口径) | `{metric, interval, points:[{ts,value}], degraded}` |
| `/api/events/search` | GET | `domain`(request/tool/llm/audit/feedback/rag/eval 必)、`from`/`to`、`trace_id`、`dims`(k=v)、`page`/`size`(默认 20，max 100) | `{total, items:[{ts, trace_id, dims..., duration_ms}]}` |

**错误码（定稿）**：`0` 成功；`40001` 参数非法（msg 指明字段）；`40101` 未授权（token 校验失败）；`42901` 限流保护；`50001` 存储不可用。降级（实时层兜底）不报错：`code=0` + `data.degraded=true`。

**鉴权（待确认问题 2 落地）**：起步静态 Bearer token——`veritas.security.token.enabled`（默认 false，纯内网）+ `veritas.security.token.value`（Nacos 配置）；鉴权拦截器形态预留后续替换为用户中心 OIDC 的接口。

**自身端点**：`/actuator/prometheus`、`/actuator/health`（聚合 ES/Redis/RocketMQ/Nacos）+ `/actuator/health/readiness` / `/actuator/health/liveness`（分离探针，内网隔离，`management.endpoints.web.exposure.include` 收敛暴露面）。

**兼容策略**：响应 data 内新增字段向后兼容；错误码只增不改义；`/api/metrics/*` 路径结构本期冻结。

## 异步流程设计（RocketMQ 5.x）

- **Topic 划分**：
  - `veritas-metric-delta`：主链路（采样值消息，顺序消息）；
  - `veritas-metric-dlt`：死信（消费重试超限的消息隔离，供观测与人工重放）；
  - `veritas-alert-event`：告警事件通道**预留**（本期不投递，命名占位避免后续冲突）；
- **消息体**：`{ts, app, instance, metric, labels, value, kind}`——携带**采样值**（非差值），差值计算统一在消费侧（选型理由见"方案选型与对比"）；
- **顺序语义**：顺序消息，ShardingKey = `{app}|{instance}|{metric}|{labels_hash}`——同 series FIFO 保证差值链正确；跨 series 天然并行；顺序异常（极端场景乱序）由快照单调保护兜底（乱序旧采样丢弃）；
- **消费语义**：消费组 `veritas-store-writer`，**手动 ACK**——读快照 → 差值 → bulk 写 ES → 刷新实时层 → 推进快照，链路成功才 ACK；任一持久化环节失败不 ACK，由 MQ 按默认策略重投（重试至上限进入死信 Topic + `veritas_mq_dlt_total` 计数）；
- **重复消费防护**：MQ 至少一次投递语义下，重复消费时快照已推进 → 差值为 0（丢弃不写）或负（乱序丢弃）——天然幂等，无需去重表；
- **双路径降级（fallback）**：MQ 发送失败（集群不可用/发送超时）→ 该轮采样**回退同步直写路径**（生产者进程内直接执行消费侧同款存储序列，兼容低吞吐），`veritas_mq_fallback_total` 计数 + WARN 日志；MQ 恢复后自动切回（按发送结果逐轮判定，无需人工干预）；
- **消费背压**：消费 lag（`veritas_mq_lag` gauge）自举可见；lag 持续超过阈值（默认 3 轮采集量，约 90s）→ 背压计数 + WARN；消费侧内存 bulk 队列设上限（防 MQ 消费洪峰打爆 ES），超限暂停拉取；
- **崩溃恢复**：进程崩溃/重启 → MQ 未 ACK 消息重投 → 消费序列重放（差值基于持久化快照重算）→ 增量**不丢不重**；
- **优雅停机序列**：`SIGTERM` → ①停止抓取调度（不再产新消息）→ ②生产者 flush（在途发送等待完成，上限 10s）→ ③等待消费者排空在途消息（上限 30s，未排空消息留在 MQ 由重启后重放）→ ④按序关闭消费者/生产者/ES client/Redis——Spring `server.shutdown=graceful` + MQ listener container 顺序销毁；超时强杀兜底（数据由 MQ 持久化保证不丢）。

## 分布式事务 & 一致性策略

- **不引入 Seata（评估结论）**：AT 模式仅覆盖关系型数据库事务资源，本方案 ES/Redis/RocketMQ 写入均不在其资源模型内，无事务可管；一致性由以下**四重设计**保证：
  1. **消费侧原子序列 + 快照语义**：读快照 → 差值（单调保护 + counter 归零判定）→ 写 ES → 推进快照，在同一消费序列内闭环，且成功才 ACK——任何环节失败整体重放，无中间态泄漏；
  2. **确定性 `_id` 幂等**：同键重写覆盖，重试/重放/双抓/重复消费均不产生重复文档；
  3. **分片防重**：目标（app+instance）hash 取模到 veritas 实例，实例列表变更的重分配窗口期即使短暂重叠，由 ② 幂等与 ① 差值归零兜底；
  4. **MQ 可靠性传输**：消息持久化 + 顺序消息（ShardingKey 保差值链）+ 手动 ACK + 死信隔离——进程崩溃后消息重放、快照未推进的采样自动补差，**不丢不重**；
- **费用派生一致性**：派生在消费序列内联执行（token 差值产出后即时 × 单价累加派生值，与增量同批 bulk 写入），费用与 token 增量同窗口同 `_id` 体系，天然对账一致；
- **最终一致对账**：①口径对拍（P99 vs 手工 percentiles，A2）；②费用对账（时间窗费用 = token 增量 × 当时单价重算还原）；③双写一致（实时层 vs 快照层最新值）——三项均纳入测试方案固定用例。

## 限流、熔断、降级（Sentinel）

- **查询 API 限流**：`/api/metrics/**` 与 `/api/events/**` QPS 阈值配置化（默认 50，Nacos 规则可调），超限返回 `42901`；
- **ES 慢调用熔断**：查询链路对 ES 调用配置熔断规则（慢调用比例 RT>1s 或异常比例超阈值）——熔断打开期间查询自动降级实时层（`degraded=true`），半开探测恢复后切回快照层；
- **系统自适应保护**：Sentinel SystemRule（CPU 使用率 / Load / 总线程数阈值，配置化）——超限拒绝新查询（`42901`），保证进程存活优先于可服务性；
- **大窗口保护**：查询时间窗上限校验（指标 15 天 / 事件 30 天），超出拒绝并提示；
- **抓取侧降级**：目标不可达 → 标记不健康（连续 N 次失败进入 unhealthy，恢复后自动复抓）；解析失败 → 丢弃该轮并计数；**任何抓取/解析/发送异常均不中断调度主循环**；
- **MQ 双路径降级**：发送失败回退同步直写（见"异步流程设计"）；消费失败重试至上限进死信隔离（不阻塞后续消息消费）；
- **查询降级链**：Caffeine 缓存命中 → ES 快照层 → Redis 实时层兜底（`degraded=true`）→ 两层均不可用 `50001`；
- **热点防护**：Caffeine 短 TTL 缓存 + QPS 限流双层覆盖（大盘 60s 轮询的重复窗口查询直接命中缓存）。

## 生产级加固设计（本期一次性交付，上线风险前置覆盖）

| 加固项 | 设计 |
| --- | --- |
| **健康探针** | `/actuator/health` 聚合 ES / Redis / RocketMQ / Nacos 四组件 HealthIndicator；**readiness / liveness 分离**（`/actuator/health/readiness`、`/actuator/health/liveness`）——readiness NOT_READY 时摘除流量（新实例就绪校验、依赖故障时不接查询流量），liveness 只反映进程存活（依赖故障不触发重启雪崩） |
| **启动 fail-fast 自检** | 启动序列：Nacos 注册连通 → ES 连通 + 模板/ILM 幂等创建 → Redis 连通 → RocketMQ 连通 + Topic 校验（`veritas-metric-delta` / `veritas-metric-dlt`，不存在则自动创建或预建）——任一失败拒绝启动（部署侧即时感知，避免"半瘫实例"上线） |
| **优雅停机** | 见"异步流程设计"停机序列（停调度 → flush → 排空 → 按序关闭）；`server.shutdown=graceful` + 停机总预算 30s，超时强杀由 MQ 持久化兜底不丢数据 |
| **日志生产化** | logback 结构化 JSON + trace_id（MDC 全链路贯穿采集/消费/查询三线程域，`X-Request-Id` 透传）+ 按天滚动保留 30 天 + ERROR 单独告警文件（对接既有日志订阅关键字） |
| **配置管理** | 本地 `application.yml` 基线 + Nacos 动态配置（目标清单 / 抓取周期 / 单价表 / 限流与熔断规则 / 各开关）+ 三环境 profile（dev / test / prod）；敏感项（token）经 Nacos 加密配置，不入仓库 |
| **查询缓存** | Caffeine：`maximumSize=1000`、`expireAfterWrite=30s`（对齐大盘 60s 轮询）；缓存 key = `metric+from+to+agg+labels+percentile`；仅缓存非 `realtime` 查询；降级结果（`degraded=true`）不缓存 |
| **写入背压** | 消费侧内存 bulk 队列上限（默认 10k 条）——超限暂停 MQ 拉取（消息积压在 Broker，`veritas_mq_lag` 观测），防 ES 抖动时内存膨胀；ES bulk 失败重试 1 次后进死信语义 |
| **部署要求** | 容器化镜像（Temurin 17 + 分层 Dockerfile）；JVM `-Xmx` 与 series 规模匹配（初始 1g）；K8s requests/limits + 多实例跨节点反亲和（分片高可用）；滚动发布（readiness 探针保证实例就绪后再接流量，配合优雅停机零中断） |
| **安全面收敛** | `/actuator/*` 仅暴露 health/prometheus（内网）；查询 API 可选静态 token；`/metrics` 目标端点内网可达性由部署网络策略保障（上游红线 §10） |
| **容量自检** | ES 磁盘水位 70%/80%、series 基数、MQ lag、bulk 队列水位全部入自举指标（A11）——触发线数据（§8.4）常态化采集，迁移决策有据可依 |

## 数据迁移 & 灰度策略

- **无存量数据迁移**（新仓库、无历史包袱，无 DDL / 双写切换）；
- **灰度节奏（目标清单即放量开关）**：
  1. 单实例部署 → 静态目标仅含验证用 demo 服务 + user-center（已就绪）→ 验证 A3 自动发现 / A2 口径对拍 / 自举；
  2. 开启 Nacos 动态发现全量纳管（各系统 `/metrics` 就绪一个纳管一个，节奏由接入侧控制）；
  3. APISIX 等静态目标按网关插件开启节奏加入清单；
  4. 双实例部署验证分片与幂等（A 系验收）；
- **配置开关**：抓取总开关（`veritas.scrape.enabled`，紧急止血可停采集不影响查询已有数据）、鉴权开关、派生开关；
- **全量判定**：上游验收断言 A2/A3/A9/A11 服务端侧全部通过 + 抓取成功率稳定 ≥ 99%（自举大盘观测 3 天）。

## 风险点、降级、回滚方案

> 回滚总原则：veritas 是独立新服务、业务系统零依赖（A9）——**任何等级风险的第一回滚动作都是"停服务/回退部署版本"，业务面零影响**。

| 风险 | 影响等级 | 降级方案 | 回滚方式 |
| --- | --- | --- | --- |
| ES 容量/IO 竞争（监控域与 HolaRAG 业务检索同实例） | 高 | ILM 15 天 + bulk 削峰 + 消费背压（队列上限暂停拉取）+ 磁盘水位 70%/80% 自检可见；触发线（水位 75%+ 或检索 P99 劣化 20%+）后 `mon-*` 迁独立实例——**改 ES endpoint 配置**，埋点零改动 | 停采集（`veritas.scrape.enabled=false`）止血 → 数据保留；迁移后配置切换恢复 |
| RocketMQ 集群不可用（新增依赖） | 中 | 双路径降级：发送失败回退同步直写（吞吐降但功能可用）+ `veritas_mq_fallback_total` 计数观测 | MQ 恢复后自动切回；紧急可停采集 |
| 多实例重复抓取导致增量翻倍 | 中 | 实例 hash 分片 + 确定性 `_id` 覆盖 + 消费侧差值归零兜底（三层防护） | 回退单实例运行 |
| 实例崩溃/重启后增量断档或重复 | 中 | MQ 未 ACK 消息重放 + 快照 Redis 持久化 + 差值重算（消费侧原子序列，不丢不重） | 无需回滚（自愈语义）；异常场景可清 `metrics:last:*` 重建基线（丢失一轮增量） |
| 消费积压（ES 抖动 → MQ lag 增长） | 中 | `veritas_mq_lag` 观测 + 背压暂停拉取 + 死信隔离；lag 超阈值告警计数 | ES 恢复后自然消化（消息持久化不丢）；极端可临时下调抓取周期 |
| 查询大窗口拖慢 ES | 中 | Caffeine 缓存 + Sentinel QPS 限流 + ES 熔断降级实时层 + 时间窗上限校验 | 关闭查询 API（限流阈值调 0），采集不受影响 |
| 单价表配置错误（费用口径错） | 低 | 加载校验（非负/数值/无重复键）失败拒绝生效、沿用上一版；单价缺失记 0 + 缺失计数 | 回退 Nacos 配置历史版本 |
| label 基数失控 | 低 | 白名单过滤 + 黑名单丢弃计数 + 基数水位自检 | 收紧白名单配置（热生效） |
| Redis 不可用 | 中 | 快照读写失败 → 消费侧本条消息不 ACK（重试），MQ 承压缓冲；实时层缺失（实时页降级） | Redis 恢复后消费重试自动续采（快照基线仍在） |
| veritas 自身缺陷（OOM/泄漏） | 低 | 独立进程、线程池隔离、系统自适应保护（超载拒绝新请求保活）；自举大盘可见 | 停服/回退版本，业务零影响 |

## 监控、日志、告警

- **自举指标（Micrometer → `/actuator/prometheus` → 被自身采集，app=veritas）**：
  - 采集：`veritas_scrape_success_total`（按目标）、`veritas_scrape_failures_total`、`veritas_scrape_duration_seconds`、`veritas_parse_failures_total`、`veritas_labels_dropped_total`、`veritas_targets_healthy`（gauge）；
  - 传输（MQ）：`veritas_mq_send_failures_total`、`veritas_mq_fallback_total`（降级直写计数）、`veritas_mq_lag`（gauge，消费积压）、`veritas_mq_dlt_total`（死信计数）；
  - 存储：`veritas_es_bulk_failures_total`、`veritas_es_bulk_lag`、bulk 队列水位；费用：`veritas_cost_rates_missing_total`；
  - 查询：`http_server_requests_seconds`（自带）+ 限流/熔断拒绝计数 + 缓存命中率；
  - 存储水位：索引大小/文档量/磁盘水位入自家查询（A11）；
- **日志**：结构化 JSON + 按天滚动（保留 30 天）+ 全链路 trace_id（MDC 贯穿采集/消费/查询三线程域）；观测类异常一律 WARN/DEBUG 不阻断；ERROR 级单独文件对接既有日志订阅；
- **告警**：本期不做告警通道——水位阈值（70% 提示/80% 强警）、抓取成功率、MQ lag、死信增长、`mon-*` 断流等**阈值已全部固化为自举指标**（告警规则的完整输入），通道延用日志关键字订阅过渡，登记优化点 P6；

## 测试方案

- **单元测试覆盖**：解析器（标准/畸形/HELP-缺失样本）、差值计算（正常差值/counter 归零/乱序旧采样丢弃/重复消费差值 0）、label 白名单过滤、费用派生（单价匹配/缺失记 0/配置校验拒绝）、口径路由（sum/avg → 指标索引；percentile → 事件索引）、错误码与响应包装、分片 hash 一致性、快照单调推进逻辑、fallback 路径切换判定；
- **集成测试**（Testcontainers：ES + Redis + RocketMQ 真实容器 + demo `/metrics` 桩服务）：
  - 采集→MQ→消费→双写→查询闭环；
  - 幂等：同消息重复消费/同轮重放 → 增量文档数不变（差值 0 丢弃）；
  - 乱序消费：乱序注入采样 → 快照不回退、差值正确（单调保护）；
  - 崩溃恢复：消费中途 kill 进程 → 重启后 MQ 重放 → 增量不丢不重（**关键用例**）；
  - counter 归零：注入 value 回落 + ts 更新 → 差值记 0 + 快照推进；
  - 死信：持续 ES 写失败 → 消息进 DLT + `veritas_mq_dlt_total` 计数；
  - fallback：停 RocketMQ 容器 → 同步直写路径生效 → 恢复后自动切回；
  - 背压：ES 停止 → bulk 队列超限 → 拉取暂停 + lag 增长观测；
  - 优雅停机：SIGTERM → 在途消息排空/留存 MQ → 停机预算内退出；
  - 分片：双实例模拟 → 目标无重叠；
  - ILM/模板/Topic 幂等创建与启动 fail-fast 自检；
  - readiness/liveness 探针：依赖故障时 readiness NOT_READY、liveness 仍 UP；
- **压测要求**：查询 API 常规窗口（7 天）P99 < 2s（50 QPS 稳态，含缓存命中率验证）；ES bulk 写入吞吐满足 30s×全部目标采样量（按 5k series 上限）；MQ 顺序消息吞吐验证；
- **对拍校验（固定用例）**：①P99 对拍（API vs 手工 ES percentiles，A2）；②费用对账（token×单价重算还原）；③双写一致（Redis `metrics:rt` vs ES 最新 value）；
- **TDD 约定**：任务执行遵循红-绿-重构（先失败测试后实现，见 tasks 约束）。

## CR评审检查清单（blocker / 建议项，直接用于PR评审）

🔴 阻断项（不满足不能合并）
- 增量幂等：确定性 `_id`（ts+app+instance+metric+labels_hash+kind）是否严格实现；消息携带采样值、差值在消费侧计算的语义是否正确落地；
- MQ 消费语义：手动 ACK 边界（读快照→差值→写 ES→实时层→推进快照全链成功才 ACK）、顺序消息 ShardingKey 正确性、重复/乱序消费的差值保护（单调推进 + 归零判定）是否有测试覆盖；
- 并发场景：多实例分片 hash 稳定；消费侧 bulk 缓冲并发 flush 线程安全（无脏写/丢失）；背压上限生效；
- 优雅停机：停机序列（停调度→flush→排空→按序关闭）是否保证在途消息不丢（留在 MQ 可重放）；fallback 双路径切换是否有测试；
- 回滚逻辑：停采集开关 / 停服务是否确实零业务影响（A9 用例通过）；
- 敏感数据：label 黑名单（uid/trace_id/session_id/mobile）过滤是否有单测覆盖；事件检索只读、不落对话/检索原文；
- 限流熔断：查询 API Sentinel 规则（限流/ES 熔断/系统保护）与时间窗上限校验是否齐全；抓取超时隔离是否防止单目标拖垮整轮；
- ES 索引：`mon-metric-*` 查询字段（app/metric/labels.*/kind）是否全 keyword 索引化、`labels` 是否 `dynamic: false`（防高基数字段注入与慢查询）；bulk 批量是否避免单条写；
- 生产加固：启动 fail-fast 自检、readiness/liveness 分离探针、健康聚合（ES/Redis/MQ/Nacos）是否完备；
- 内网隔离：`/actuator/*` 暴露面收敛、查询 API 鉴权开关默认态正确；
- 观测失败不阻断：抓取/解析/发送/消费/派生路径是否全部 try/catch 包裹且有对应测试。

🟡 优化建议项（不阻塞合并，登记issue后续迭代）
- 抓取线程池参数、bulk 条数/间隔阈值的调优（压测后回归）；
- 实时层 TTL（2min）与大盘轮询节奏匹配性复核；
- 热点指标查询缓存（当前由限流覆盖）；
- OIDC 鉴权升级预留的接口形态确认；
- 触发线演练文档（A13）与容量估算表（§2.4）补全。

## 生产级优化点登记（后续版本迭代）

> 依据 design 评审两轮意见（2026-12-07）固化。**第二轮评审原则："该依赖的技术栈不能少、生产风险点尽量一次性加全"——P1（RocketMQ）与 P2（查询缓存）已前移纳入本期设计**；其余为外部依赖未就绪、触发线机制或范围外功能，保留后续迭代。

| 编号 | 优化点 | 状态 / 引入触发条件 | 影响能力 | 优先级建议 |
| --- | --- | --- | --- | --- |
| P1 | RocketMQ 事件总线（增量传输管道 MQ 化 + 告警/评测事件通道复用） | ✅ **已纳入本期**（第二轮评审前移；告警事件 Topic `veritas-alert-event` 预留） | metric-collection / self-observability | 已落地 |
| P2 | 热点指标查询缓存（Caffeine 短 TTL） | ✅ **已纳入本期**（见"生产级加固设计"） | metric-query | 已落地 |
| P3 | OIDC 统一鉴权替换静态 Bearer token（拦截器接口已预留） | 外部依赖：用户中心 OIDC 上线 / API 对外暴露需求 | metric-query / event-detail-search | 中 |
| P4 | 独立 ES 实例 / 时序库迁移（上游 §8.4 触发线，改 endpoint 配置零代码切换） | 触发线：series > 5k；ES 磁盘水位 75%+；HolaRAG 检索 P99 劣化 20%+（水位数据已常态化自检） | 全部 | 高（触发线常备） |
| P5 | 抓取线程池 / bulk 双阈值 / 实时层 TTL / 消费并发参数调优 | 全量上线压测回归后统一校准 | metric-collection / metric-query | 中 |
| P6 | 告警通道建设（Alertmanager / 规则引擎；全部阈值已固化为自举指标） | 平台告警需求立项（proposal 排除范围，需走新变更） | self-observability | 中 |
| P7 | MySQL / Seata 如出现真实场景（配置管理库 / 跨资源事务），先修订上游 §8.3 并走新变更 | 出现真实业务场景时 | — | 低（当前无场景） |
| P8 | 触发线演练文档（A13）与容量估算表（上游 §2.4）补全 | 全量上线后首个迭代 | 全部 | 中 |

## 上线步骤

1. **基础设施与配置先行**：RocketMQ 5.x 集群就绪（Topic 预建：`veritas-metric-delta` / `veritas-metric-dlt`，或开启自动创建）；Nacos 注册（服务名 `veritas`）与动态配置（单价表 `veritas-cost-rates`、限流/熔断规则、目标清单）就位；ES 索引模板/ILM 随首次启动自动初始化（与 HolaRAG 实例管理者完成容量确认）；
2. **部署自检**：首次部署验证启动 fail-fast 自检全绿（Nacos/ES/Redis/RocketMQ 四组件连通 + 模板/ILM/Topic 就绪）+ readiness/liveness 探针接入负载均衡（就绪后接流量）；
3. **灰度放量**：单实例部署，静态目标仅 demo + user-center → 验证 A3（自动发现 ≤2min）/ A2（口径对拍）/ A11（自举，含 MQ lag/死信/fallback 指标）→ 通过后开启动态发现全量纳管 → APISIX 等静态目标按接入侧节奏加入 → 双实例部署验证分片（滚动发布验证优雅停机零中断）；
4. **全量上线**：全部就绪目标纳管，抓取成功率 ≥ 99% 稳定 3 天；
5. **上线后观测窗口**：自举大盘持续观测（ES 水位 / bulk 失败 / MQ lag / 死信 / 目标健康 / 限流拒绝），触发线指标（series 数、ES 水位、HolaRAG 检索 P99）纳入周度巡检。

## 方案备注

- **待确认问题闭环情况（proposal 5 条，design 评审已确认 2026-12-07）**：①范围切分——确认按本仓库仅交付服务端执行；②鉴权——静态 Bearer token（默认关）+ 拦截器预留 OIDC（优化点 P3）；③单价表——Nacos 动态配置 `veritas-cost-rates`，初始值随配置版本评审（币种口径待业务定）；④静态目标——首版仅 APISIX :19080 + 验证 demo；⑤ES 初始化——veritas 启动幂等自动创建，协同要求已登记；
- **design 评审记录**：
  - 第一轮（2026-12-07）：快照推进语义与 `_id` 幂等键按当前设计执行；平台技术栈许可范围放开；生产级优化点登记后续迭代；
  - **第二轮（2026-12-07，当前版本）**：确立"考虑实际上线风险、该依赖的技术栈不能少、生产风险点一次性加全"原则——**RocketMQ 纳入本期**（增量传输管道 MQ 化，P1 前移落地）、**Caffeine 查询缓存纳入本期**（P2 前移落地）、新增"生产级加固设计"章节（健康探针/启动自检/优雅停机/日志/配置/背压/部署要求/安全收敛/容量自检）、限流熔断升级为完整规则（ES 熔断+系统自适应保护）；MySQL/Seata 经评估无适用场景不引入（评估结论见"技术栈说明"，登记 P7）；
- **与上游方案的偏离说明**：上游 §1.3"起步不引入 MQ"经用户评审决策覆盖（生产可靠性优先，RocketMQ 本期引入）；其余职责、口径、红线、验收断言全部遵循上游定稿；
- **与上游方案的细化点**（上游未指定、本方案补充）：确定性 `_id` 幂等键、Redis Hash 快照持久化、消息携带采样值 + 消费侧差值语义、顺序消息 ShardingKey、快照单调推进与归零判定、MQ 双路径 fallback、死信 Topic、`metrics:rt` 实时层键结构、`kind` 字段枚举、分位数口径映射表、错误码编号、Caffeine 缓存、Sentinel 完整规则、bulk 双阈值与消费背压；
- **协同事项**：HolaRAG 实例管理者（ES 容量/隔离/ILM 确认）、RocketMQ 集群运维方（集群就绪与 Topic 预建）、user-center 侧（首版抓取目标）、后续 veritas-web 团队（API 契约冻结对齐）；
- **触发线预留**（上游 §8.4）：ES 迁移=改 endpoint 配置；时序库接管=替换采集端，应用埋点零改动——全部配置项已预留。