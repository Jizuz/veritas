# 提案：veritas 埋点指标服务端建设（全链路埋点指标监控技改 · 第一落地步）

## 背景动因

1. **业务痛点**：平台六系统（YiBot / DubheHub 网关+控制面 / mcp-servers / HolaRAG / user-center / Chatte）各自积累了结构化埋点（YiBot JSON 事件日志、网关审计哈希链与 obs_trace 埋点、user-center EventLogger、HolaRAG 检索审计等），但散落在 JSON 日志与各系统内部——无统一汇聚、无可视化大盘、无统一指标字典；业务效果类问题（答案质量、幻觉、满意度）无量化口径，无法回答"这周比上周答得更准了吗"。
2. **需求来源**：《全链路埋点指标监控技改方案》V1.2（`design/全链路埋点指标监控技改.md`，2026-12-06 定稿；状态：埋点接入侧部分就绪 → veritas / veritas-web / offline-evaluator 待建）。veritas 是整套方案的数据枢纽：发现抓取 → 增量计算 → ES/Redis 双写 → 聚合查询 API → 费用派生，上游承接六系统 `/metrics` 端点与事件明细索引，下游服务 veritas-web 监控控制台与后续评测管道。
3. **为什么现在落地**：
   - 接入侧已部分就绪：user-center「新建即带」已落地（`/actuator/prometheus` 可抓 + EventLogger 事件），网关检测/埋点插件已上线；veritas 不建成，接入侧无处汇聚，控制台与评测管道全部空转；
   - 平台未上线、无生产数据包袱，监控体系与业务系统同节奏建设成本最低；
   - 推迟影响：指标持续依赖人工翻日志定位，多系统联调期问题定位效率随系统数量线性劣化，费用与容量决策持续缺乏数据支撑。

## 当前现状

- **埋点资产（上游数据源，本变更只消费不改造）**：
  - YiBot：埋点最厚实（`api_access` 入口事件已上线、llm-failover T1-T10 全量落地、token_meter 全调用点计量、multi-intent 编排事件、mcp_gateway `stats()` 观测）——`/metrics` 端点待建（YiBot 仓库后续变更）；
  - DubheHub 网关：审计哈希链 + `prompt_guard` / `obs_trace` / `async_mask_detector` 插件已上线；APISIX prometheus 插件待开启（走静态目标抓取）；
  - user-center：`/actuator/prometheus` 已可抓取（含 `http_server_requests_seconds`），EventLogger 事件就绪——F 组业务计数指标待补（user-center 仓库后续变更）；
  - mcp-servers / HolaRAG(rag-web)：actuator 已装配，补 Prometheus registry 即出 `/metrics`（各自仓库后续变更）；
  - 事件明细索引（`mon-request` / `mon-tool` / `mon-llm` / `mon-audit` / `mon-rag` 等）写入方为审计投影转发器与日志采集器（后续建设），本变更只做读侧。
- **基础设施（零新增重型组件，全部复用）**：ES（HolaRAG BM25 复用实例，监控域 `mon-*` 前缀隔离 + ILM 分层）、Redis（`metrics:*` 键空间）、Nacos（`dubhe-user-center` / mcp-servers 已注册，veritas 服务发现数据源）；MySQL 退出监控存储。
- **本仓库**：新仓库，仅 README 与上游技改方案文档，无存量代码、无存量数据。
- **上游设计约束（已定稿，落地时不可偏离）**：指标字典与命名规范（§3.2/§3.3，label 白名单/黑名单）、veritas 职责六件（§5.1）、存储设计与计算口径两条（§8.1/§8.2）、触发线与迁移路径（§8.4）、安全红线（§10）、验收断言（§11）。

## 目标与非目标

✅ 本次目标（可验证、本次必须落地）
- 建成 veritas 埋点指标服务端（Nacos + SpringBoot :18095，多实例可水平扩展），完整落地职责六件：发现抓取 / 增量计算 / ES+Redis 双写 / 聚合查询 API / 费用派生 / 自举；
- 固化两套计算口径并收口在服务端：计数/均值类对指标增量文档聚合，分位数类一律对事件明细做 percentiles 聚合；
- 接入契约生效：新应用"注册 Nacos + 暴露 /metrics"两步接入，自动发现并出数（≤2min）；
- 满足上游验收断言的服务端侧条目（A2 口径对拍 / A3 自动发现 / A11 自举 / A9 零业务侵入）。

❌ 非目标（明确本次不做，控制范围蔓延，后续迭代）
- veritas-web 监控控制台（React，独立仓库后续交付）；
- offline-evaluator 离线评测器与反馈闭环接口（后续变更）；
- 各业务系统埋点改造（YiBot `/metrics`、网关插件开启、mcp-servers / HolaRAG registry、user-center F 组指标——各业务仓库变更）；
- SkyWalking OAP/UI 部署与追踪 agent 挂载（部署侧工作）；
- 告警平台与时序库引入（触发线后迁移，本期仅配置化预留）；不动网关审计哈希链写入语义。

## 能力清单

### 新增能力
- `metric-collection`：指标统一采集——自动发现接入服务（Nacos 注册者 + 静态目标清单），周期抓取标准 `/metrics` 端点并解析，完成 counter 差值增量计算与 gauge 直采，指标数据双写入库（快照 + 实时值）；新应用两步接入即自动纳入；
- `metric-query`：指标聚合查询——对汇聚指标提供聚合查询服务（计数/均值/分位数两类固化口径），支撑五类指标（链路性能/工具决策/可靠性/成本安全/业务效果代理信号）大盘与趋势查询，实时层与分钟层两层精度；
- `event-detail-search`：事件明细检索——对事件明细（请求/工具调用/LLM 调用/审计/反馈/检索/评测）提供维度过滤与 trace_id 检索，支撑图表下钻与三向关联跳转；
- `llm-cost-derivation`：LLM 费用派生——基于 token 消耗增量与可配置单价表派生费用指标，单价随模型切换自动跟随 failover 链；
- `self-observability`：监控自举——veritas 自身作为普通接入目标被自己采集，监控系统的健康与开销在自家大盘可见。

### 修改已有能力
- 无（新仓库首个变更，`openspec/specs/` 尚无既有能力）。

## 纳入范围 / 排除范围

### 纳入范围
- veritas 服务端应用（SpringBoot 3 + Java 17，Nacos 注册 :18095，多实例水平扩展）；
- 服务发现与抓取：Nacos 订阅 + 静态目标清单 + 周期拉取（默认 30s）+ Prometheus 文本协议解析；
- 增量传输管道（RocketMQ 5.x：采样值顺序消息投递、消费侧差值计算、手动 ACK、死信隔离、MQ 不可用回退同步直写双路径）——生产级可靠性保障（design 评审第二轮引入）；
- 增量计算与双写：ES `mon-metric-*`（增量文档按日滚动、幂等去重）+ Redis `metrics:*` 实时层（TTL 2min）；
- 聚合查询 API（`/api/metrics/query`、`/api/metrics/series`、`/api/events/search`）、口径固化与统一响应包装（`{code,msg,data,trace_id}`）；
- 费用派生（`cost_llm_total`，provider 单价表配置化）；
- 自举（自身 Micrometer 指标 + Nacos 注册被自抓）；
- 多实例抓取分片（实例 hash 分片，无重复抓取）与 ES 写入幂等；
- ES 索引模板 / ILM 策略初始化（指标 15 天保留）与 Redis 键空间约定；
- 全链路配置化（ES endpoint / Nacos / 抓取周期 / 单价表 / 静态目标清单——为触发线迁移预留零成本切换）；
- 单元测试 + 集成测试（口径对拍、自动发现、增量幂等用例）。

### 排除范围
- veritas-web 监控控制台（React :5175，独立仓库）；
- offline-evaluator（日级评测任务）与 YiBot `POST /chat/feedback` 反馈接口；
- 六系统埋点改造与事件索引写入方（审计投影转发器、Filebeat/Vector 日志采集——本变更只做事件索引读侧，索引暂无数据时查询 API 需正常空返回）；
- SkyWalking OAP/UI（`sw-*` 域）部署、各系统 agent 挂载与 trace_id 对齐实施；
- 告警平台、Alertmanager、告警规则（延用日志关键字订阅）；
- 触发线后的存储迁移实施（独立 ES / VictoriaMetrics——本期仅配置化预留）；
- Grafana（可选运维 Explore 工具，非正式交付物）。

## 依赖项

- **上游设计文档**：`design/全链路埋点指标监控技改.md` V1.2——本变更为其在 veritas 仓库的落地，指标字典、存储口径、验收断言以该文档为准；
- **基础设施**：ES（HolaRAG 复用实例；`mon-*` 前缀隔离与 ILM 需协同实例管理者确认容量与隔离）、Redis（共享实例）、Nacos（服务发现 + 动态配置）、RocketMQ 5.x 集群（增量传输管道，生产级可靠性依赖——design 评审第二轮确认引入）；
- **抓取目标就绪度（不阻塞开发，阻塞端到端验收）**：user-center `/actuator/prometheus` 已可抓；APISIX prometheus 插件 / mcp-servers registry / YiBot `/metrics` 待各自仓库或配置侧就绪；开发期可用临时 Spring demo 服务验证自动发现（上游 A3 验证方式）；
- **事件明细索引（读侧依赖）**：`mon-request` / `mon-tool` / `mon-llm` / `mon-audit` / `mon-rag` / `mon-feedback` / `mon-eval` 索引结构按上游 §8.1 约定，写入方为后续变更；
- **下游消费方（后续交付）**：veritas-web（全部数据经 veritas 聚合 API，不直连 ES）。

## 待确认问题

1. **变更范围切分**：本变更仅交付 veritas 服务端（本仓库）；veritas-web / offline-evaluator / 六系统埋点改造 / SkyWalking 部署各自独立仓库后续变更——是否认可此切分？
2. **聚合 API 鉴权形态**：起步"内网访问 + 可选 token"，token 具体形式（静态 Bearer 即可，还是预留用户中心 OIDC 接入形态）需在规格阶段定稿；
3. **provider 单价表初始来源**：LLM 费用派生的单价初始值由谁维护、币种口径（建议配置文件维护、随版本评审，规格阶段定稿）；
4. **静态目标清单初始范围**：除 APISIX :19080 外，首版是否还有非 Nacos 注册者需要纳入；
5. **ES 索引初始化归属**：`mon-*` 索引模板 / ILM 由 veritas 启动时自动创建（推荐，自举可用），还是部署侧脚本统一执行——需与 HolaRAG 实例管理者对齐。

## 初步风险预判

- **ES 容量/IO 竞争**：监控域与 HolaRAG 业务检索同实例——前缀隔离 + ILM（指标 15 天）+ 水位告警 + 触发线迁移配置化（详细降级/回滚放 design）；
- **veritas 停摆影响面**：仅监控看板不可用，业务链路零侵入（观测失败不阻断业务铁律，需测试验证）；
- **多实例一致性**：重复抓取导致增量重复统计（分片 + 幂等去重 + 消费侧差值归零三层防护）；实例重启后上次快照丢失导致增量断档（快照 Redis 持久化 + MQ 消息重放，方案见 design）；
- **新增依赖风险**：RocketMQ 集群可用性影响采集吞吐（双路径降级：发送失败回退同步直写，详细方案放 design）；
- **抓取目标抖动**：单个目标不可达影响整体采集节奏（失败隔离与健康标记，详细方案放 design）；
- **label 基数失控**：高基数 label（uid/trace_id/session_id/mobile）进入指标面导致基数爆炸（解析侧白名单约束）。

## 验收信号

- **口径对拍（A2）**：聚合 API 的 P50/P90/P99 与手工对事件明细 ES `percentiles` 聚合结果一致（对拍脚本）；
- **自动发现（A3）**：临时 Spring demo 服务注册 Nacos + 暴露 `/metrics` → ≤2min 出现在抓取目标并有指标数据；
- **增量正确**：counter 类指标区间聚合与手工对拍一致；重复抓取 / 实例重启不产生重复增量（幂等验证）；
- **双写一致**：ES `mon-metric-*` 与 Redis `metrics:*` 最新值一致（同步窗口内）；
- **费用派生**：构造已知 token 增量 + 单价表，`cost_llm_total` 数值正确，provider 切换后单价自动跟随；
- **自举（A11 服务端侧）**：veritas 自身 JVM/HTTP 指标可经自家聚合 API 查询到；
- **零业务侵入（A9 服务端侧）**：停止 veritas，被抓取业务系统无任何报错、业务回归全绿；
- **多实例分片**：双实例部署无重复抓取、无重复增量文档。