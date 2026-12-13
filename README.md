# veritas · 全链路埋点指标服务端

> **一句话定位**：`发现抓取 → MQ 管道 → 增量计算 → ES/Redis 双写 → 聚合查询 → 费用派生`。
> 类 Prometheus 的 Pull 式指标采集（**接入契约 = Prometheus 文本协议**）+ 类 StatsD 的增量语义
> + 存储统一收敛 ES（复用既有实例，零新增重型组件）+ 自建查询 API 与控制台（veritas-web，独立仓库）。

**技术栈**：Spring Boot 3.3.4（Java 17）· Elasticsearch 8.13 · Redis 7 · RocketMQ 5 · Nacos · Micrometer · Sentinel · Testcontainers。

**端口**：`18095`（HTTP：`/api/**` 查询面 + `/actuator/**` 自检面 + `/metrics` 自举面）。

---

## 1. 设计思路

平台六系统（YiBot / DubheHub 网关+控制面 / mcp-servers / HolaRAG / user-center / Chatte）的埋点
散落在 JSON 日志与各系统内部，无统一汇聚与大盘。veritas 以七条原则收敛（详见
`design/全链路埋点指标监控技改.md`，本 README 为其代码现状的工程化摘要）：

| # | 原则 | 落地 |
|---|------|------|
| 1 | **接入契约 = Prometheus 文本协议** | 所有应用只暴露标准 `/metrics`，与存储解耦——新应用零成本挂入 |
| 2 | **存储统一收敛 ES**（复用 HolaRAG 实例） | 指标快照 + 事件明细同实例、前缀隔离（`mon-*`），Redis 作实时缓存层，**MySQL 退出监控存储** |
| 3 | **现有事件优先指标化** | YiBot failover/降级事件、网关审计、user-center EventLogger、HolaRAG 检索审计均已存在——多为「事件 → 指标」搬运，不重造埋点 |
| 4 | **慢指标不冒充实时** | 答案准确率/满意度/幻觉率走反馈闭环 + 离线评测（T+1），实时面板只放在线代理信号 |
| 5 | **观测失败不阻断业务** | 停掉 veritas 业务链路全绿（验收 A9）；label 禁高基数（uid/trace_id 不入 label，进事件明细） |
| 6 | **多实例水平扩展** | Nacos 注册 + 抓取目标 hash 分片防重；查询 API 无状态 |
| 7 | **自举（Self-bootstrap）** | 自身 Micrometer `/metrics` + Nacos 注册 → 被自己抓取，监控系统的健康与开销在自家大盘可见 |

**数据面两条流 + 一条慢流**：

- **①指标（Pull，30s）**：veritas 发现并抓取各应用 `/metrics`；
- **②事件（Push，复用既有通道）**：网关审计 / YiBot JSON 日志 / EventLogger → ES `mon-{domain}-*` 事件明细，支撑下钻；
- **③慢指标（T+1）**：反馈闭环 + offline-evaluator（独立应用）产出 `mon-eval-*`。

## 2. 系统架构

```text
                      ┌──────────────── veritas :18095（多实例，Nacos 注册）────────────────┐
                      │                                                                      │
① Pull 指标流        │  ┌─────────┐ ┌────────┐ ┌──────────┐ ┌─────────────┐ ┌─────────────┐  │
YiBot /metrics ─────▶│  │discovery│▶│ scrape │▶│MetricParser│ │MetricProducer│▶│StoreConsumer │  │
网关  /metrics ─────▶│  │TargetReg│ │30s调度 │ │白名单+     │ │─MQ(delta)─▶  │ ORDERLY消费  │  │
mcp/ucenter ────────▶│  │分片过滤 │ │并行抓取│ │labels_hash│ │ ShardingKey  │ └──────┬──────┘  │
HolaRAG ────────────▶│  └─────────┘ └────────┘ └──────────┘ └─────────────┘        │         │
veritas 自身(自举)──▶│       ▲                                 发送失败降级：          ▼         │
                      │       │                                MetricDirectWriter ┌───────────┐   │
② 事件流(Push)       │  Nacos 拉取式发现                        进程内同步直写 ──▶ │StorePipeline│  │
网关审计/obs_trace ─▶│  (每轮 refresh)                                            │读快照→差值  │  │
YiBot JSON 日志 ────▶│                                                             │→双写→推快照 │  │
uccenter EventLogger▶│                                                             └─┬──────┬─┘  │
                      │                                ┌────────────────────────────┘      │     │
③ 慢流(T+1)          │                                ▼                                     ▼     │
offline-evaluator ──▶│  ES mon-metric-*（指标增量文档,ILM 15d）◀── EsBulkWriter        Redis   │
                      │  ES mon-{domain}-*（七域事件明细,下钻）      幂等 _id         metrics:rt:*│
                      │  ES mon-eval-*（评测,180d）                                   (TTL 2m)  │
                      │                                                             + 快照存储   │
                      │  CostDeriver：token 增量 × 单价表(Nacos 热更) → cost_llm_total            │
                      └──────────────────────────────────────────────────────────────────────┘
                                        ▲ REST：{code, msg, data, trace_id}
                                 veritas-web :5175（监控控制台）
                                 防护链：鉴权 → Sentinel 限流 → ES 熔断 → Caffeine 缓存
```

采集-存储全链路时序：

```mermaid
sequenceDiagram
    participant S as ScrapeScheduler(30s)
    participant R as TargetRegistry
    participant P as MetricParser
    participant Q as RocketMQ(delta topic)
    participant C as StoreConsumer(ORDERLY)
    participant D as StorePipeline
    participant E as ES / Redis
    S->>R: refresh()（Nacos 拉取 + 静态清单合并 + hash 分片过滤）
    S->>S: 并行抓取各目标 /metrics（单目标 5s 超时隔离）
    S->>P: 文本解析（状态机 + label 白名单 + labels_hash）
    S->>Q: 样本逐条投递（ShardingKey=同 series FIFO）
    Note over Q,C: 生产者发送失败 → MetricDirectWriter 进程内同步直写（降级不丢数）
    Q->>C: 顺序投递（重试 16 次仍失败 → 死信 veritas-metric-dlt）
    C->>D: 存储序列
    D->>E: ①读快照 ②DeltaCalculator 差值 ③EsBulkWriter 批量写(幂等 _id)
    D->>E: ④刷新实时层 metrics:rt:* ⑤CostDeriver 费用派生 ⑥推进快照
    Note over D: 任一环节失败不 ACK → MQ 重投重算（快照不推进保证幂等）
```


## 3. 目录结构（包职责）

```
src/main/java/com/veritas/
├── discovery/   目标发现：Nacos 拉取式发现 + 静态清单合并 + hash 分片 + 健康状态机
├── scrape/      抓取管道：30s 调度 + 并行抓取（单目标超时隔离）+ parser/（自研 Prometheus 文本解析器）
├── mq/          传输管道：MetricProducer → veritas-metric-delta → StoreConsumer(ORDERLY)
│                + BackpressureController（背压）+ MetricDirectWriter（直写降级）+ MqLagSampler（滞后观测）
├── compute/     增量计算：DeltaCalculator（差值纯函数）+ cost/（费用派生 + Nacos 单价表热更）
├── store/       双写：EsBootstrap/EsBulkWriter（模板+ILM+幂等 bulk）+ redis/（实时层 + 快照存储）
├── query/       查询面：/api/metrics/query|series + /api/events/search + 口径路由 + QueryCache
├── observe/     自观测：组件探针（readiness 组）+ QueryMetrics + EsCapacityMetrics
├── config/      装配：VeritasProperties + 鉴权/限流拦截器 + StartupSelfCheck(fail-fast)
├── lifecycle/   优雅停机：三预算编排（producer flush → consumer drain → close）
└── common/      ApiResponse 信封 + TraceIdFilter + ErrorCode + BizException
```

## 4. 核心实现与原理

### 4.1 发现与抓取

- **拉取式发现**：每轮抓取前 `TargetRegistry.refresh()`——分页遍历 Nacos 服务列表取健康实例，
  与静态清单（`veritas.scrape.targets`，格式 `app@host:port` 或 `host:port`）按 `instanceKey`
  合并去重（静态优先）。**非 Nacos 注册者（如 APISIX）走静态清单**。
- **hash 分片防重**（`ShardSelector`）：目标 `app|host:port` 的 `hashCode` 对**排序后**的
  veritas 实例列表取模（String.hashCode 跨实例规范一致）——所有实例判定一致，无重复抓取；
  实例列表为空退化全接管（**漏采优先于停采**）；Nacos 不可达同样全接管，重叠窗口由
  确定性 `_id` 与差值归零兜底。
- **健康状态机**（`TargetHealth`）：连续 3 次抓取失败 → unhealthy 摘除，每 5s 轮探测恢复；
  调度整轮 catch-all（`runOnceSafely`）——单目标/单轮异常绝不中断下一轮（采集停摆业务零感知）。
- **解析器自研**（`MetricParser`）：官方 client_java 1.x 只提供 write 方向 API，故按
  design 备选方案自研：逐行状态机 + label 转义解码 + **白名单过滤**（默认白 9：
  `tool/provider/model/intent_kind/error_type/kind/result/layer/instance`；黑 4：
  `uid/trace_id/session_id/mobile`——高基数一律拦截）+ histogram/summary 的
  `_bucket/_count/_sum` 拆分 + `labels_hash`。

### 4.2 增量计算（全链正确性核心）

`DeltaCalculator` 纯函数，消费侧原子序列「读快照 → 差值 → 写 ES → 推进快照」：

| 场景 | 处理 | 目的 |
|---|---|---|
| 首采（无快照） | counter **不产增量**仅建快照；gauge 直采出值 | 防全量误报为增量 |
| 乱序/重复（ts ≤ 快照 ts） | 整条丢弃，快照不回退 | 单调保护；重复消费差值归 0 的来源 |
| counter 归零（v < 快照且 ts 新） | 差值记 0，以当前值重建基线 | 实例重启口径 |
| 正常 | counter 差值 = v - last（相等记 0）；gauge 直采 | StatsD 风格增量语义 |

> 增量语义的红利：聚合侧只需简单 `sum/avg`——**counter 在写入侧已差值为「区间增量文档」**，
> 累计值语义由 Redis 实时层承载（口径分离）。

### 4.3 MQ 管道与一致性

- **顺序性**：`MetricProducer` 以 `app+metric+labels` 拼 ShardingKey 投 `veritas-metric-delta`
  → 同 series FIFO；`StoreConsumer` ORDERLY + 单线程，**链路成功才 ACK**（外抛 = NACK 重投）。
- **幂等去重**：ES 文档确定性 `_id = SHA-256(ts+app+instance+metric+labels_hash+kind)`——
  重复抓取/重投/直写与 MQ 双写重叠时天然覆盖。
- **死信**：重试超限（`reconsumeTimes ≥ 16`）→ 转发 `veritas-metric-dlt` + 
  `veritas_mq_dlt_total` 计数 + 吞掉异常返回成功（防顺序队列无限阻塞）。
- **背压**：`EsBulkWriter` 内存队列打满（默认 10000 条）→ `BackpressureController`
  suspend 消费者拉取；水位回落（< 0.5）resume——队列消化与消费限流闭环。
- **双路径降级**：MQ 发送失败 → `MetricDirectWriter` 在生产者进程内同步执行消费侧
  同款存储序列（低吞吐可容忍），**不丢数**。

### 4.4 存储双写

- **ES 指标面**（`EsBootstrap`/`EsBulkWriter`）：启动幂等创建 ILM 策略 `mon-metric-ilm`
  （**15 天删除**）与索引模板 `mon-metric-template`（匹配 `mon-metric-*`，显式字段映射
  `ts/app/instance/metric/labels/value/kind`，labels 白名单子字段 + `dynamic:false`，
  按日滚动 `mon-metric-yyyy.MM.dd`）。bulk 内存队列 + 双阈值（1000 条 / 5s）flush，
  失败重试 1 次后死信语义（计数 + ERROR）。
- **ES 事件面**：七域索引 `mon-{request|tool|llm|audit|feedback|rag|eval}-*`（按日滚动，
  TTL 分层 30d/90d/180d），由各应用事件通道写入（网关审计投影 / 日志采集器 / EventLogger），
  veritas 只读检索（`EventSearchService`：`ignoreUnavailable`，索引不存在不 404）。
- **Redis 实时层**（`RedisRealtimeWriter`）：`metrics:rt:{app}:{metric}:{labels_hash}`
  最新值，**TTL 2 分钟**（下轮 30s 采集周期内覆盖，过期兜底）；刷新失败仅影响实时页
  （可容忍，下轮覆盖，不阻断消费 ACK）。
- **Redis 快照层**（`RedisSnapshotStore`）：DeltaCalculator 的上次快照存储，多实例共享。

### 4.5 聚合查询 API（供 veritas-web）

| 端点 | 语义 | 口径要点 |
|---|---|---|
| `GET /api/metrics/query` | 单点聚合值（卡片/数字格） | `realtime=true` 走 Redis 实时层直读（秒级 gauge）；否则 ES 增量文档 `sum/avg/max/count` + label 过滤 + 时间窗；**降级链：ES 不可用 → 实时层可读则返回 + `degraded=true`（code=0 不报错）；两层均不可用 → 50001**；指标不存在 → `value=null` 正常空返回 |
| `GET /api/metrics/series` | 分桶时间序列（趋势图） | ① 指标口径：`date_histogram` 分桶 + 桶内 sum（counter 增量语义：桶内求和=区间增量）；② **分位数口径**（`percentile=p50/p90/p99`）：路由事件索引 `mon-{domain}-*` 耗时字段 ES percentiles 聚合（不做直方图桶插值）；空桶 value=null |
| `GET /api/events/search` | 事件明细检索（下钻） | 按事件域路由索引；时间窗 range + `trace_id` 精确 term + 低基数维度 term 过滤；时间倒序分页（`trackTotalHits` 精确 total；`size ≤ 100`、深分页 ≤ 10000）；**只读，不改写入方语义**（含网关审计哈希链） |

**防护链**（`/api/**` 四环，Nacos `veritas.yml` 热调）：

```
AuthInterceptor（静态 token，OIDC 就绪后换实现类零改动）
  → RateLimitInterceptor（Sentinel FlowRule 50 QPS，超限 42901，veritas_query_rejected_total{reason}）
  → ES 熔断（慢请求/错误比例熔断，time-window 10s）
  → Caffeine QueryCache（1000 条 · 30s）+ 系统自适应（CPU 0.8 触发拒绝）
```

**响应信封**（对齐平台惯例）：`{code, msg, data, trace_id}`——`TraceIdFilter` 读/生成
`X-Request-Id` 写 MDC 并回写响应头，请求结束清理（防线程复用串染）。错误码只增不改义
（40001 参数 / 40101 鉴权 / 42901 限流 / 50001 内部）。

### 4.6 费用派生（llm-cost-derivation）

`CostDeriver` 在消费序列内联执行：token 区间增量 × 当前生效单价 → 费用增量
`cost_llm_total`（快照层口径）。要点：

- 单价表 `PriceTableProvider`：Nacos dataId `veritas-cost-rates`（`veritas.cost.rates-data-id`），
  启动加载 + listener **热刷新**（变更下一派生周期生效，历史不追溯）；校验失败拒绝生效
  保持上一版；无 Nacos 空表降级（单价缺失计数兜底）；
- `kind=total` 跳过（prompt+completion 已分计，防双计）；单价缺失 → 费用记 0 + 
  `veritas_cost_price_missing_total{provider}`；`veritas.cost.enabled=false` 热开关整体跳过。

### 4.7 生命周期与自观测

- **启动 fail-fast 自检**（`StartupSelfCheck`）：按序 ping Nacos → ES → Redis → RocketMQ，
  任一失败**拒绝启动**（dev 可 `veritas.selfcheck.enabled=false` 跳过）。
- **探针分离**：readiness 聚合组件探针（`esStore/redis/rocketmq/nacos`，自写 ping 包装为
  HealthIndicator）——依赖故障摘流量不杀容器；liveness 仅进程存活态。
- **优雅停机**（`GracefulShutdownCoordinator` + `server.shutdown=graceful`）：三预算
  producer-flush 10s → consumer-drain 30s → close 10s，超时越步；未排空消息留 MQ 重放
  （快照未推进 → 重投重算，不双计）。抓取调度器 SmartLifecycle 高 phase 最先停。
- **自身指标**：`/metrics` 自举被抓取 + `veritas_mq_lag_total / veritas_mq_dlt_total /
  veritas_query_rejected_total` 等 + ES 容量水位（`EsCapacityMetrics`）——监控系统自身
  的健康与开销在自家大盘可见（验收 A11）。

## 5. 接入生态

### 5.1 已纳入/规划的应用

| 应用 | 技术栈 | 端口/服务名 | 接入现状（→ veritas 视角） |
|---|---|---|---|
| **user-center** | SpringBoot + Authorization Server | `dubhe-user-center`:18090 | ✅ **「新建即带」**：`/actuator/prometheus` + `micrometer-registry-prometheus` 已装配；`EventLogger` 事件 JSON 日志（`{event, trace_id, ts, dims}`，敏感掩码）已实现——Nacos 注册即被发现 |
| **mcp-servers** | Java 17 + Spring AI（MCP 薄转发） | `mcp-tool-server`:8090 | actuator 已装配（网关健康探活在用）；**待补**：prometheus registry + 打开 `spring.cloud.nacos.discovery.register-enabled`（当前 false）或走静态清单 |
| **HolaRAG** | Java 多模块 RAG（Qdrant+ES BM25 双路召回） | rag-web | rag-web actuator 已有；**待补** prometheus registry + java-agent；检索审计 `audit_query_log` 事件源已有 |
| **YiBot** | Python Agent（LangChain） | :8000 | 事件资产最厚实（JSON 日志 + trace_id + failover 全量事件）；**待建**：`prometheus_client` 起 `/metrics`（不经网关外暴，仅内网）+ `core/metrics.py` 指标注册中心 |
| **DubheHub** | APISIX 数据面 + dubhe-llm 控制面 | APISIX:19080 / 控制面:18082 | APISIX prometheus 插件（`lua_shared_dict: prometheus-metrics 128m` 已备）——**走静态目标清单**（非 Nacos 注册者）；审计事件经控制面投影入 `mon-audit-*` |
| **veritas 自身** | — | `veritas`:18095 | ✅ 自举：Micrometer `/metrics` + Nacos 注册被自己抓取 |
| offline-evaluator | 独立离线评测器 | — | 规划：T+1 产出 `mon-eval-*`（准确率/幻觉率/满意度等慢指标） |

### 5.2 新应用快速接入（两步，无需了解监控系统内部）

```mermaid
flowchart LR
    A[新应用] --> B{注册方式}
    B -- Spring 服务 --> C[Nacos 注册<br/>spring.application.name]
    B -- 非 Nacos 注册者<br/>APISIX/静态组件 --> D[veritas 静态清单<br/>veritas.scrape.targets<br/>app@host:port]
    C --> E[暴露 /metrics<br/>Prometheus 文本协议]
    D --> E
    E --> F[30s 内自动纳入抓取<br/>分片分配→增量计算→双写→大盘可见]
    G[事件类: 对齐 JSON schema<br/>event/trace_id/ts/dims → ES mon-域-*] -.-> F
```

1. **暴露 `/metrics`**（指标流）：
   - Java：`spring-boot-starter-actuator` + `micrometer-registry-prometheus`，
     `management.endpoints.web.exposure.include=health,prometheus`；
   - Python：`prometheus_client` 起内部 HTTP `/metrics`（仅内网可达，不经网关外暴）；
   - APISIX 等网关：prometheus 插件 export。
2. **注册目标**：
   - Spring 服务注册 Nacos（服务名 = `spring.application.name`）→ 每轮 refresh 自动发现
     （≤ 2 分钟生效）；
   - 非 Nacos 注册者进静态清单：`veritas.scrape.targets: "app@host:port,host2:port2"`

## 6. 系统启动

### 6.1 本地开发（dev profile，默认）

依赖组件（本地或容器）：ES `:9200` · Redis `:6379` · RocketMQ namesrv `:9876` · Nacos `:8848`（可选，缺席自动降级）。

```bash
./mvnw spring-boot:run                  # 或 package 后 java -jar

# 宿主 Redis 设了密码而 application-dev.yml 未绑 password 时（已知坑）：
java -jar target/veritas.jar \
  --spring.profiles.active=dev \
  --spring.data.redis.password=$REDIS_PASSWORD

# 组件任一未起 → 启动自检 fail-fast 拒绝启动（dev 可 --veritas.selfcheck.enabled=false 跳过）
```

环境变量（dev 全部带本地默认值）：`NACOS_ADDR / ES_URIS / REDIS_HOST / REDIS_PORT / ROCKETMQ_NAMESRV`。

> dev 已验证联调形态：`java -jar target/veritas.jar --spring.profiles.active=dev
> --spring.data.redis.password=123456`（启动约 36s，`/actuator/health/readiness` UP，
`/api/metrics/query` 与 `/api/events/search` 经 veritas-web `:5175` 代理返回业务信封）。

### 6.2 测试

```bash
./mvnw test                                    # 常规回归（默认排除 e2e 组）
./mvnw test -Dtest=E2eVerificationTest \
  -Dsurefire.excludedGroups=none -DargLine=-Xmx1024m   # e2e 全链验收
```

- 测试全走 **Testcontainers 真实容器**（ES/Redis/RocketMQ），无需外部环境；
- e2e 需拉起 4 容器 + 测试 JVM（合计 ~3GB），宿主内存余量 <4GB 建议先停无关容器
  （否则 ES 容器可能 `503 no_shard_available`）；
- 规模：62 个测试文件（逻辑纯函数单测 + 容器集成 + e2e 全链验收）。

### 6.3 三环境 profile

| profile | 用途 | 依赖地址来源 |
|---------|------|--------------|
| `dev` | 本地/开发（默认） | 环境变量带默认值（`127.0.0.1`），Nacos 可选 |
| `test` | 集成测试 | Testcontainers 动态端口注入，Nacos discovery 关闭 |
| `prod` | 生产（容器默认） | 全部经环境变量/Nacos 注入，敏感项不入仓库 |

### 6.4 关键配置（`application.yml`，可经 Nacos `veritas.yml` 热更新）

- `veritas.scrape.*`：周期 30s / 超时 5s / 静态目标清单 / 失败阈值 3 / `enabled` 热开关（止血）；
- `veritas.mq.*`：Topic `veritas-metric-delta` / 死信 `veritas-metric-dlt` / 消费组 `veritas-store-writer` / 队列容量 10000；
- `veritas.store.bulk.*`：1000 条 / 5s 双阈值 flush；
- `veritas.query.*`：限流 50 QPS → ES 熔断（max-rt 1s / 慢比例 0.5）→ Caffeine 1000·30s → 系统自适应 CPU 0.8；
- `veritas.cost.*`：`enabled` 热开关 + `rates-data-id: veritas-cost-rates`；
- `veritas.shutdown.*`：三预算 10s/30s/10s；
- `veritas.security.token.*`：静态 token（`enabled=false` 起步内网，OIDC 就绪后替换 TokenVerifier 实现即可）。

### 6.5 容器镜像与 K8s

```bash
docker build -t veritas:0.1.0 .               # 多阶段：maven builder + Temurin 17 JRE
                                              # 非 root(uid 10001)、Spring layers 分层、JAVA_OPTS 默认 -Xms512m -Xmx1g
cp deploy/k8s/secret.example.yaml deploy/k8s/secret.yaml   # 填真实值后
kubectl apply -f deploy/k8s/                    # Deployment 2 副本 + Service ClusterIP
```

容器环境变量：`SPRING_PROFILES_ACTIVE`（默认 prod）、`NACOS_ADDR / NACOS_NAMESPACE / ES_URIS /
REDIS_HOST / REDIS_PORT / REDIS_PASSWORD / ROCKETMQ_NAMESRV`。

日志：prod 结构化 JSON（stdout + `/var/log/veritas/` 按天滚动 30 天 + ERROR 独立文件）；dev/test 人读 pattern。

### 6.6 验证

```bash
curl http://127.0.0.1:18095/actuator/health/readiness    # {"status":"UP"}（esStore/redis/rocketmq/nacos 探针）
curl 'http://127.0.0.1:18095/api/metrics/query?metric=veritas_llm_rt_p50&from=..&to=..&agg=avg'
curl 'http://127.0.0.1:18095/api/events/search?domain=request&from=..&to=..&page=1&size=20'
# 均返回 {code:0, msg:success, data:..., trace_id:...}
```

---

**相关仓库**：`veritas-web`（监控控制台前端，独立仓库）· `design/全链路埋点指标监控技改.md`（总方案）
· `openspec/specs/`（五个能力域行为规格：metric-collection / metric-query / event-detail-search / llm-cost-derivation / self-observability）
· `docs/TODO.md`（待办）。

     （可经 Nacos `veritas.yml` 热更新）。

**接入契约规范**（`design/` §3.3）：

- 指标命名 `{app}_{语义}_{单位后缀}`（`_seconds/_total/_bytes`）；
- label **白名单**（低基数）：`tool/provider/model/intent_kind/error_type/kind/result/layer/instance`
  ——解析器按白名单过滤，名单外 label 直接丢弃；**黑名单**：`uid/trace_id/session_id/mobile`
  一律拦截（高基数进事件明细，走维度下钻）；
- `HELP/TYPE` 必填（解析依赖）；histogram 统一桶边界；
- 事件类接入：对齐事件 JSON schema `{event, trace_id, ts, dims...}` 写 ES 约定索引前缀
  `mon-{domain}-*`（YiBot 现有日志即范例，由日志采集器转发，应用代码零改动）。


