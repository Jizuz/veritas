# 开发任务清单

<!-- 基于Proposal、Spec、Design评审完成后生成（design 含两轮评审修订，2026-12-07 用户确认"下一步"）；
任务粒度适合单PR，尽量小PR，避免大PR造成CR卡点；
每个任务尽量独立、可自测、可合并；
执行顺序 = 序号顺序（严格串行依赖，后置任务依赖前置交付）；
TDD 强制：每个任务先写失败测试（红）→ 最小实现（绿）→ 重构，测试不过不算完成。
-->

## 任务列表

| 序号 | 任务描述 | 关联spec | 优先级 | 预估工时 | 交付物 | 依赖任务 |
| ---- | -------- | -------- | ------ | -------- | ------ | -------- |
| 1 | 工程骨架与启动 fail-fast 自检：Maven 单模块 + SpringBoot 3.3.x + Java 17 + 全量依赖（nacos-discovery/sentinel/data-elasticsearch/data-redis/rocketmq-spring/actuator+prometheus/caffeine/simpleclient-parser）+ 三环境 profile + 启动自检链（Nacos→ES→Redis→RocketMQ 连通 + ES 模板/ILM + Topic 校验） | self-observability | P0 | 2d | 可启动工程 + 自检失败拒绝启动 | - |
| 2 | 公共基座：ApiResponse 统一包装 + 错误码（0/40001/40101/42901/50001）+ TraceIdFilter（MDC + X-Request-Id 透传）+ 全局异常处理 | metric-query | P0 | 0.5d | common 包 + 单测全绿 | 1 |
| 3 | 配置装配：VeritasProperties 绑定（scrape 开关/周期/超时、静态目标、label 白黑名单、单价表、security token、percentile-mapping、bulk 阈值、MQ 参数）+ Nacos 动态配置对接 | metric-collection | P0 | 1d | config 包 + 绑定单测 | 2 |
| 4 | 服务发现与目标注册表：Nacos 实例订阅 + 静态清单合并 + TargetRegistry + 实例 hash 分片 ShardSelector | metric-collection | P0 | 2d | discovery 包 + 分片单测 | 3 |
| 5 | Prometheus 文本解析器封装：官方 parser 接入 + label 白名单过滤（黑名单丢弃+计数）+ counter `_count`/`_sum` 拆分 + labels_hash + kind 判定 | metric-collection | P0 | 1.5d | scrape.parser + 解析单测 | 3 |
| 6 | 抓取器与健康状态机：HTTP 拉取 + 单目标独立超时（默认 5s）+ healthy/unhealthy 转移（连续 N 次失败/自动恢复） | metric-collection | P0 | 1d | scrape.Scraper + 超时隔离单测 | 4 |
| 7 | 差值计算器（核心正确性）：快照语义——单调保护（旧采样丢弃）、counter 归零判定（差值记 0 推进）、首采、重复消费差值 0 | metric-collection | P0 | 1.5d | compute.DeltaCalculator + 全场景单测 | - |
| 8 | ES 初始化与 bulk 写入器：索引模板/ILM 幂等创建 + bulk 双阈值 flush（条数/时间）+ 确定性 `_id` + 失败重试 1 次进死信语义 + 内存队列上限背压 | metric-collection | P0 | 2.5d | store.es + Testcontainers ES 集成测试 | 1, 7 |
| 9 | Redis 快照存储与实时层：SnapshotStore（Hash 读/原子推进）+ RealtimeWriter（metrics:rt TTL 2min） | metric-collection | P0 | 1.5d | store.redis + Testcontainers Redis 集成测试 | 7 |
| 10 | MQ 生产者与 fallback 双路径：顺序消息投递（ShardingKey={app}\|{instance}\|{metric}\|{labels_hash}）+ 发送失败回退同步直写 + veritas_mq_fallback_total | metric-collection | P0 | 1.5d | mq.MetricProducer + fallback 单测 | 5 |
| 11 | 存储消费者（核心链路）：手动 ACK 闭环（读快照→差值→bulk 写 ES→刷新实时层→推进快照→ACK）+ 死信 Topic + lag 观测 + 背压暂停拉取 | metric-collection | P0 | 3d | mq.StoreConsumer + Testcontainers 全链集成测试 | 8, 9, 10 |
| 12 | 抓取调度器：30s 周期调度 + 分片过滤 + 单目标异常不中断主循环 + veritas.scrape.enabled 开关 | metric-collection | P0 | 1.5d | scrape.Scheduler + 双分片集成测试 | 6, 10 |
| 13 | 费用派生：单价表 Nacos 加载（校验拒绝生效）+ 消费内联派生（token 差值 × 单价 → cost_llm_total 同批 bulk）+ 费用对账 | llm-cost-derivation | P1 | 2d | compute.cost + 派生/对账单测 | 11 |
| 14 | 指标聚合查询 API：/api/metrics/query + 口径路由（sum/avg/max/count → ES 聚合）+ realtime 实时层直读 | metric-query | P1 | 2d | query.MetricQueryApi + 集成测试 | 11, 2 |
| 15 | 序列与分位数查询 API：/api/metrics/series + interval 聚合 + percentile 事件明细口径（mapping 配置路由 + ES percentiles）+ A2 对拍 | metric-query, event-detail-search | P1 | 2.5d | query.SeriesApi + 对拍用例 | 14 |
| 16 | 事件明细检索 API：/api/events/search + domain 路由（mon-{domain}-*）+ dims/trace_id 过滤 + 分页 + 只读空返回 | event-detail-search | P1 | 2d | query.EventSearchApi + 集成测试 | 14 |
| 17 | 防护链：Sentinel 限流（42901）+ ES 慢调用熔断降级（degraded=true）+ 系统自适应保护 + 时间窗上限校验 + 静态 token 鉴权 + Caffeine 缓存（30s，降级结果不缓存） | metric-query | P1 | 2.5d | query 防护层 + 降级链单测 | 14, 15, 16 |
| 18 | 自举指标与健康探针：全部 veritas_* 指标（采集/MQ/存储/查询/容量）+ 四组件 HealthIndicator + readiness/liveness 分离探针 | self-observability | P0 | 1.5d | 自举指标 + 探针集成测试 | 11, 14 |
| 19 | 优雅停机：SmartLifecycle 停机序列（停调度→生产 flush≤10s→消费排空≤30s→按序关闭）+ server.shutdown=graceful | metric-collection | P0 | 1.5d | 停机序列集成测试 | 12, 11 |
| 20 | 端到端验收：Testcontainers 全家桶（ES+Redis+RocketMQ+demo 桩）闭环套件 + 崩溃恢复/重复/乱序/fallback/死信用例 + 对拍三件套（A2 P99/费用对账/双写一致）+ A3 发现 + A9 零侵入 + 双实例分片 + 压测脚本 | 全部 | P1 | 3d | 验收测试套件 + 压测报告 | 1-19 |
| 21 | 部署工件：分层 Dockerfile（Temurin 17）+ logback 结构化 JSON 滚动（30 天 + ERROR 独立文件）+ K8s 清单（探针/滚动发布/反亲和）+ README 运行手册 | self-observability | P1 | 1.5d | 部署工件 + 镜像构建验证 | 18, 19 |

## 执行进度

- [x] 任务 1：工程骨架与启动 fail-fast 自检（Maven + Boot 3.3.4 + 全量依赖 + 三环境 profile + 自检链 + ES 模板/ILM Testcontainers 幂等）
- [x] 任务 2：公共基座（ApiResponse + 错误码 + TraceIdFilter + 全局异常处理）
- [x] 任务 3：配置装配（VeritasProperties 默认值/覆盖绑定 + Nacos config import 三环境）
- [x] 任务 4：服务发现与目标注册表（TargetRegistry + ShardSelector + Nacos 薄壳 + 装配 15 测试绿）
- [x] 任务 5：Prometheus 文本解析器（自研受控落地：官方 1.x 发布版无 parse API，回退 design 备选 A + 10 用例测试矩阵对冲）
- [x] 任务 6：抓取器与健康状态机（Scraper 独立超时/并行隔离 + TargetHealth 探测恢复 + veritas_scrape_* 五指标，13 用例绿）
- [x] 任务 7：差值计算器（快照语义六分支 + ts/v 相等边界 + histogram counter 语义 + gauge 三态，13 用例绿）
- [x] 任务 8：ES 初始化与 bulk 写入器（双阈值 + _id 幂等 + 背压，10 用例绿；模板/ILM 幂等初始化复用任务 1 EsBootstrap）
- [x] 任务 9：Redis 快照存储与实时层（metrics:last Hash {v,ts} 无 TTL + metrics:rt TTL 2min + 接口化复用，11 用例绿含 Testcontainers Redis）
- [x] 任务 10：MQ 生产者与 fallback 双路径（syncSendOrderly + ShardingKey + 直写 ObjectProvider 注入 + fallback 双计数，4 用例绿）
- [x] 任务 11：存储消费者（手动 ACK 闭环 + 死信 + lag；StorePipeline 双路径 + 消费者死信转发 + BackpressureController 接线 + MqLagSampler/RocketMQLagProbe + EsBulkWriter outstanding 水位，24 用例绿含 Testcontainers MQ+ES+Redis 全链：重复消费差值 0 / ACK 前崩溃重投幂等 / 毒消息进死信）
- [x] 任务 12：抓取调度器（分片过滤 + 开关；ScrapeScheduler SmartLifecycle 单线程 daemon 调度池 + runOnce 整轮 catch-all + veritas.scrape.enabled 热开关 + ScrapeConfig 接线 parser/scraper/health，11 用例绿含双实例/三实例扩容分片无重复不遗漏）
- [x] 任务 13：费用派生（单价表 + 内联派生 + 对账）
- [x] 任务 14：指标聚合查询 API
- [x] 任务 15：序列与分位数查询 API
- [x] 任务 16：事件明细检索 API
- [x] 任务 17：防护链（限流 + 熔断 + 鉴权 + 缓存）
- [x] 任务 18：自举指标与健康探针（QueryMetrics 双 reason 拒绝计数 + 缓存命中 FunctionCounter；EsCapacityMetrics 三水位 gauge 周期采样；ComponentHealthIndicator 四组件 → readiness 组分离探针，停 ES readiness 503 而 liveness 200；10 用例绿，全量回归 295 绿）
- [x] 任务 19：优雅停机（GracefulShutdownCoordinator SmartLifecycle 最高 phase：停调度 → producer-flush(10s) → consumer-drain(30s) → producer-close → es-bulk-flush → es-client-close → redis-close，每步异常隔离 + 超预算越步不无限阻塞；ShutdownConfig 全 ObjectProvider 装配缺组件降级 no-op；VeritasProperties.Shutdown 三预算 + yml 配置。9 用例绿（顺序记录器/幂等/lifecycle 契约/context close 驱动/慢步骤越步/装配序列/缺席降级），全量回归 304 绿。自测③消费中途 close → 留存 MQ → 重启补齐不重（Testcontainers 重启全链）由任务 20 e2e「崩溃恢复」用例覆盖）
- [ ] 任务 20：端到端验收（Testcontainers 全家桶 + 压测）
- [x] 任务 21：部署工件（Dockerfile + logback + K8s + README）——DeploymentArtifactsTest 15/15 绿（Dockerfile 分层/k8s 清单/README/logback 契约）；layertools 分层验证通过；宿主直跑 jar（Docker Hub 代理宕，镜像构建延后）dev profile 自检四组件全绿（nacos/ES/redis/rocketmq OK + all components ready）+ liveness/readiness 探针分离 UP + SIGTERM（docker stop 同语义）停机六步骤序列完整退出。**暴露并修复 3 个隐藏 P0**：①`@ConditionalOnBean` 对 starter auto-config bean 顺序敏感（jar 物理类序反转致 dev 启动炸）→ 3 处换 `@ConditionalOnProperty` 属性镜像条件（MqBootstrap/ObserveConfig.rocketmq/nacos）；②MqBootstrap 自检 `DefaultMQAdminExt` 无参构造 namesrv=null（selfcheck=true+MQ 组合从未真实执行）→ `@Value` 注入 + setNamesrvAddr；③logback pattern `%nopex` 吞掉全部异常堆栈 → `%ex` + 契约断言防回归。全量回归 319：唯一失败为新增断言对象错误（appender 引用 `${LOG_PATTERN}` 占位符），修正后契约测试 15/15 绿。探针 K8s 语义（kind/minikube）不具备 → 手动步骤已记录 README。

**总计约 37 人日**；关键路径：1→8→11→12→20（采集管道纵向打通优先，查询横向并行）。

### 任务细分说明
<!-- 每个任务 = 一个 PR；"自测要点"首条即 TDD 红阶段必须先写的失败测试 -->

- 任务1（工程骨架与自检）：
  - 要点：依赖版本以平台 BOM 对齐（SpringBoot 3.3.x + Spring Cloud Alibaba 对应版本）；rocketmq-spring 用 5.x 客户端兼容版；ES 用 ElasticsearchClient；启动自检为 ApplicationRunner 顺序校验（Nacos 注册 → ES ping + 模板/ILM 幂等创建 → Redis ping → RocketMQ 连通 + Topic 校验/自动创建），任一失败抛异常终止启动；三环境 profile + `veritas.*` 配置骨架 + `server.shutdown=graceful` 预置。
  - 自测要点：①红：`StartupSelfCheckTest`——mock 任一组件失败 → 断言启动抛异常（实现前必失败）；②绿：自检链全通过；③Testcontainers ES：模板/ILM 幂等（二次启动不报错）；④上下文加载冒烟（mock 四组件）。
- 任务2（公共基座）：
  - 要点：`ApiResponse<T>{code,msg,data,trace_id}`；错误码枚举（0/40001/40101/42901/50001）；TraceIdFilter 最高优先级（取 `X-Request-Id` 缺省生成，写 MDC + 回写响应头）；`@RestControllerAdvice` 统一异常映射（业务/参数校验/兜底 50001）。
  - 自测要点：①红：包装/异常映射单测先写（必失败）；②绿：实现；③MockMvc：带头/不带头 TraceId 两分支；④降级语义（code=0+degraded=true）由查询层负责，公共层只管错误码。
- 任务3（配置装配）：
  - 要点：`@ConfigurationProperties("veritas")` 分组嵌套（scrape/targets/labels/cost/security/query/bulk/mq）；Nacos 配置热更新（目标清单/单价表/限流阈值）；默认值对齐 design（30s/5s/50 QPS/2min TTL/10k 队列）；单价表校验独立方法（任务13 复用）。
  - 自测要点：①红：默认值绑定 + 非法值拒绝（周期 ≤0、size 越界）单测；②绿：实现；③热更新事件 → 属性刷新断言。
- 任务4（发现与分片）：
  - 要点：Nacos `NamingService.subscribe` 增量维护注册表；动态 + 静态清单合并去重；ShardSelector：`hash(app+instance) mod N`（N=本服务实例数）；实例列表变更窗口重叠由 `_id` 幂等兜底，不做协调机制（KISS）。
  - 自测要点：①红：分片结果稳定性单测（同列表重复计算不变）+ 实例数 1→2 重分配确定性断言；②绿：实现；③合并/下线剔除单测。
- 任务5（解析器封装）：
  - 要点：`TextFormat.parse004` 流式解析 → SeriesSample（ts/app/instance/metric/labels/value/kind/labels_hash）；`_count`/`_sum` 拆分；白名单（tool/provider/model/intent_kind/error_type/kind/result/layer/instance）+ 黑名单（uid/trace_id/session_id/mobile）丢弃计数；labels 按名 ASCII 序拼接再哈希（保证 hash 稳定）。
  - 自测要点：①红：标准/畸形（乱序行/缺 HELP/重复 metric）/黑名单计数/`_sum` 拆分单测；②绿：实现；③解析异常整轮丢弃计数（不外抛）。
- 任务6（抓取器）：
  - 要点：每目标独立超时（默认 5s）+ 独立提交（线程池隔离，单目标慢不拖整轮）；HealthState：连续 N 次（默认 3）失败 → unhealthy，每 M 轮探测恢复；`veritas_scrape_*` 指标本任务接齐。
  - 自测要点：①红：MockWebServer 慢响应 → 整轮耗时不受单目标拖累断言 + unhealthy/恢复状态机单测；②绿：实现。
- 任务7（差值计算器）：
  - 要点：纯函数 `delta(snapshot, sample) → {value, advance}`：无快照→首采不产增量（推进）；v>last 且 ts 新→差值；v≤last 且 ts 不新→乱序丢弃（不推进）；v<last 且 ts 新→归零（差值 0，推进）；gauge 直通。全链正确性核心，单测穷尽 design 快照推进保护矩阵。
  - 自测要点：①红：六分支 + 边界（ts 相等/v 相等/首采）单测先写全；②绿：全绿；③与 design §存储设计逐条对照。
- 任务8（ES init + bulk 写入器）：
  - 要点：IndexInitializer（template `mon-metric-template`：keyword 化 + `labels dynamic:false`；ILM 15 天；存在跳过）；EsBulkWriter：内存队列（上限 10k + 水位 gauge）+ 双阈值 flush + `_id=SHA-256(ts+app+instance+metric+labels_hash+kind)`；失败重试 1 次进死信语义；队列满触发背压回调（上层暂停拉取）。
  - 自测要点：①红：`_id` 稳定性（同输入同 id、字段序无关）+ 模板 JSON 断言（dynamic:false/keyword）；②绿：实现；③Testcontainers ES：幂等二次创建、bulk 可查、同 _id 覆盖；④背压单测（队列打满 → 回调触发）。
- 任务9（Redis 快照与实时层）：
  - 要点：`metrics:last:{app}:{instance}` Hash（field=`{metric}|{labels_hash}`，value=`{"v","ts"}`，无 TTL）；`metrics:rt:{app}:{metric}:{labels_hash}` TTL 2min；读写封装独立接口（消费端与 fallback 直写复用）。
  - 自测要点：①红：key/field 拼装 + TTL 断言；②绿：实现；③Testcontainers Redis：往返/结构/TTL 生效。
- 任务10（MQ 生产者）：
  - 要点：`syncSendOrderly`（Topic `veritas-metric-delta`）+ ShardingKey=`{app}|{instance}|{metric}|{labels_hash}`；消息体携带采样值 JSON；发送失败 → 本地直写服务（任务11 同款序列，本任务注入接口 stub）+ `veritas_mq_fallback_total` + WARN；逐轮判定自动回切。
  - 自测要点：①红：ShardingKey 拼装 + mock 发送异常 → 直写被调 + 计数 +1 断言；②绿：实现；③恢复回切（失败一次成功一次 → 走 MQ）。
- 任务11（存储消费者）：
  - 要点：`@RocketMQMessageListener`（顺序消费 + 手动 ACK）；消费序列：读快照 → DeltaCalculator → bulk 写 ES → 刷新实时层（失败仅 WARN 不阻断）→ 推进快照 → ACK；重试超限进 `veritas-metric-dlt` + `veritas_mq_dlt_total`；lag 定时采样；bulk 队列满暂停拉取/恢复。
  - 自测要点：①红：重复消费差值 0（同消息两投 → 第二次无 ES 文档）集成形态先写；②绿：实现；③Testcontainers（MQ+ES+Redis）：闭环 / 乱序单调保护 / 崩溃恢复（ACK 前中断 → 重投不丢不重，**关键**）/ 死信 / 背压。

- 任务12（抓取调度器）：
  - 要点：`ScheduledExecutorService` 固定周期 30s（配置化）；每轮：注册表快照 → 分片过滤 → 提交抓取 → 解析 → 投 MQ；单目标/单轮异常 catch-all 记日志计数，不中断下轮；`veritas.scrape.enabled=false` 热开关跳过整轮；调度池与消费/查询池隔离。
  - 自测要点：①红：开关关闭无抓取调用 + 单目标抛异常下轮仍执行（mock 抛出断言）；②绿：实现；③双分片上下文集成：目标无重叠。
- 任务13（费用派生）：
  - 要点：CostRatesLoader 监听 `veritas-cost-rates`（`{model,in_price,out_price}`）→ 校验失败拒绝生效沿用上一版 + ERROR；CostDeriver 消费内联：`cost = in_delta×in_price + out_delta×out_price` → `cost_llm_total{model}` 与 token 增量同批同窗口同 `_id` 体系 bulk；缺失记 0 + 计数。
  - 自测要点：①红：匹配/缺失记 0/校验拒绝三组单测 + 对账单测（窗内费用 == Σ(token 增量×单价) 重算还原）；②绿：实现；③集成：派生与 token 文档同窗落 ES。
- 任务14（指标聚合查询）：
  - 要点：参数校验（metric/from/to/agg 枚举、labels 多值、窗口 ≤15 天）→ Sentinel 入口 → 路由：`realtime=true` 或 ES 不可用 → Redis 实时层（degraded）；否则 ES 聚合（sum/avg/max/count）；响应五字段；缓存接口预留（任务17 接入）。
  - 自测要点：①红：参数/窗口 40001、非法 agg 拒绝单测；②绿：实现；③Testcontainers ES：四口径断言 + realtime 直读 + 停 ES 容器降级 degraded 断言。
- 任务15（序列与分位数）：
  - 要点：interval（1m/5m/1h/1d）date_histogram 聚合 points；`percentile` 指定 → percentile-mapping 配置路由事件索引（`mon-{domain}-*`）→ 耗时字段（duration_ms/first_token_ms）ES `percentiles` 聚合（A2 口径）；mapping 未命中 → 40001 明示。
  - 自测要点：①红：interval 枚举/组合校验单测；②绿：实现；③A2 对拍（预写事件明细 → API p99 vs 直接 ES percentiles 逐值一致）；④索引不存在 → 空序列不报错。
- 任务16（事件检索）：
  - 要点：domain 枚举路由 `mon-{domain}-*` 只读；range + trace_id 精确 + dims term 过滤；分页（默认 20 max 100，深分页限制）；`{total, items}`；索引不存在/无数据 → 空返回；窗口 ≤30 天。
  - 自测要点：①红：domain 非法/size>100/trace_id 过滤单测；②绿：实现；③集成：预写 mon-tool-* → 过滤/分页/total 断言 + 索引缺失空返回。
- 任务17（防护链）：
  - 要点：Sentinel 流控（两路径资源，QPS 50 配置化 → 42901）；ES 熔断（RT>1s 慢调用/异常比例 → 打开走实时层 degraded，半开切回）；系统自适应（CPU/Load/线程数）；token 鉴权拦截器（默认关，Bearer 40101，接口形态预留 OIDC）；Caffeine（1000/30s/key 五元组/仅非 realtime/degraded 不缓存）。
  - 自测要点：①红：限流触发 42901（QPS 调 1 打满）、熔断降级链（mock ES 超时 → degraded 走实时层）、degraded 不入缓存、token 两态；②绿：实现；③缓存命中集成（同参二连发 → ES 调用计数 1 次）。
- 任务18（自举指标与探针）：
  - 要点：指标清单逐项注册（采集 6 / 传输 4 / 存储+队列水位 / 费用 / 查询拒绝+命中率 / 容量水位）；RocketMQ/Nacos 无现成 indicator 则自写 ping 实现；`management.endpoint.health.probes.enabled` 分离探针；暴露收敛 `health,prometheus`。
  - 自测要点：①红：MeterRegistry 全部 `veritas_*` 名称存在性断言；②绿：实现；③**关键**：停 ES 容器 → readiness NOT_READY 且 liveness 仍 UP。
- 任务19（优雅停机）：
  - 要点：`SmartLifecycle`（高 phase）stop 序列：①停调度 → ②生产 flush（≤10s）→ ③消费排空（≤30s，超时停 listener 留存 MQ 重放）→ ④按序关 consumer/producer/ES/Redis；`spring.lifecycle.timeout-per-shutdown-phase` 配套。
  - 自测要点：①红：组件 close 顺序断言（顺序记录器）+ 超时不无限阻塞；②绿：实现；③集成：消费中途 context close → 排空或留存 MQ → 重启补齐不重。
- 任务20（端到端验收）：
  - 要点：Testcontainers 组合（ES+Redis+RocketMQ namesrv+broker GenericContainer 自组装 + demo /metrics 桩）；`e2e` tag 用例全集：A3 发现 / A9 零侵入 / 双实例分片 / 崩溃恢复 / 对拍三件套 / MQ 全语义；压测脚本（50 QPS 7 天窗口 P99<2s + ES 30s 轮吞吐）。
  - 自测要点：①红：闭环断言（ES 文档数 == 预期 series 数）先跑必失败；②绿：逐用例打通；③压测数据 + 验收记录归档 `docs/`。
- 任务21（部署工件）：
  - 要点：Dockerfile 分层（Temurin 17，非 root）；logback-spring.xml（JSON + 按天滚动 30 天 + ERROR 独立 appender）；K8s Deployment（探针路径/rollingUpdate maxUnavailable=0/podAntiAffinity/requests+limits）；README（本地 Testcontainers 全套/三环境/Topic 预建/上线 checklist 映射 design）。
  - 自测要点：①镜像构建 + 容器起服务自检全绿；②`docker stop` 实测停机四步序列日志；③探针 K8s 语义复核（kind/minikube 冒烟，条件不具备则记录手动步骤）。


## 单元测试要求

- **必须覆盖的场景**（按模块对照 design 测试方案）：
  - 正向：解析标准样本 / 差值正常分支 / 聚合四口径 / 费用单价命中 / 查询正常返回；
  - 分支：差值六分支（首采/正常/乱序/归零/重复/相等）、健康状态机两向、口径路由（realtime vs 快照、percentile vs 指标）、缓存命中/穿透、fallback 切换与回切；
  - 异常：抓取超时/失败隔离、解析畸形丢弃、MQ 发送失败、ES bulk 失败重试与死信、Redis 不可用不 ACK、ES 熔断降级链、全局异常兜底；
  - 幂等：`_id` 稳定性 + 同 _id 覆盖、重复消费差值 0、快照不回退、模板/ILM/Topic 二次创建幂等；
  - 边界：窗口上限（15 天/30 天）、size max 100、ts/v 相等、首采、队列水位 10k、停机预算超时（10s/30s）；
- **Mock 依赖方式**：
  - 单元层：纯逻辑（差值/解析/路由/费用）不 Mock 直接构造；边界类（HttpClient/MQTemplate/ESClient/RedisTemplate）Mockito mock 接口，HTTP 用 MockWebServer；
  - 集成层：Testcontainers 真实容器（ES 8.x / Redis 7 / RocketMQ 5 namesrv+broker 自组装 GenericContainer + demo 桩），**禁止** mock RocketMQ 语义做幂等/崩溃恢复类断言（会掩盖真实 ACK 语义缺陷）；
  - Python 脚本类工具（若用于对拍/压测辅助）一律 `python3 -B` 执行。

## 预检查清单（提CR前自检）

- [ ] CI 流水线全部绿色通过（单测 + Testcontainers 集成分层执行）
- [ ] 单元测试补充完成（红→绿过程可追溯，无跳过/注释掉的测试）
- [ ] 日志（结构化 JSON + trace_id）、埋点（veritas_* 全清单）、异常处理（观测失败不阻断）补齐
- [ ] 配置（Nacos 动态项 + 三环境 profile）、限流/熔断规则、探针暴露面同步
- [ ] 无数据库变更脚本（MySQL 不引入）；ES 模板/ILM/Topic 创建随启动幂等，已在 CR 层评审

## 上线准备清单

- [ ] RocketMQ 集群就绪 + Topic 预建（`veritas-metric-delta` / `veritas-metric-dlt`）或开启自动创建
- [ ] Nacos 配置提交（`veritas-cost-rates` 单价表 / 目标清单 / 限流熔断规则 / token 开关默认态）
- [ ] 回滚预案确认（停服务零业务影响 A9 用例通过 + `veritas.scrape.enabled=false` 停采止血演练）
- [ ] 告警订阅过渡（ERROR 日志关键字）就位——告警规则输入已固化自举指标（P6 后续）
- [ ] 测试回归完成（e2e 套件 + 压测达标：7 天窗口 P99 < 2s @50QPS）
- [ ] 灰度节奏按 design 上线步骤执行（demo+user-center → 动态全量 → 双实例分片验证）

## 任务备注

- **TDD 红线**：执行 `/opsx-apply` 时每任务先写失败测试并确认失败原因正确（缺实现而非语法/拼写错误），再写实现；勾选 `tasks.md` 前提是测试从红转绿；
- **串行依赖**：7（差值）无外部依赖可随时并行开工；10 依赖 5（解析产物定义）但直写路径实现依赖 11 的序列方法（接口 stub 过渡）；18/19 优先级 P0（生产加固与管道耦合，勿后置到收尾才做）；
- **RocketMQ Testcontainers**：无官方 module，用 GenericContainer 自组装（namesrv + broker 双容器 + 环境变量 NAMESRV_ADDR + broker.conf autoCreateTopicEnable），镜像 `apacherocketmq/rocketmq:5.x`；CI 中该组用例标记 `@Tag("mq")` 独立 profile 执行（拉镜像慢）；
- **外部依赖就绪时点**：dev 环境 RocketMQ/Nacos 由运维提供（上线步骤 1）；本地开发全程 Testcontainers，不依赖外部环境；
- **协同事项**（对齐 design）：ES 容量确认（HolaRAG 管理者）、MQ Topic 预建（集群运维）、user-center 首版纳管（接入侧）、API 契约冻结同步 veritas-web 团队；
- **不做的事**（防蔓延）：告警通道（P6）、OIDC（P3）、MySQL/Seata（P7，评估结论不引入）、触发线演练文档（P8）——均登记后续变更。

