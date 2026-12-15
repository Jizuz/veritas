# 技术方案：offline-evaluator 离线评测器

> 关联规格：`specs/offline-evaluator/spec.md`
> 上游约束：design/全链路埋点指标监控技改.md V1.2 §9.2 / §10.7 / §3.1 / §3.2 / R3 / R10

## 1. 架构与数据流

```text
                     ┌──────────── offline-evaluator :18096（Python/FastAPI）────────────┐
 每日 02:30 调度 ────▶│  Scheduler（APScheduler，cron 可配）                             │
 手动 POST /eval/run ▶│  EvaluationJob（编排 + 成本护栏 + 幂等）                        │
                     │      │                                                          │
                     │      ├─① 采样 sampler（差评加权 + 随机基线）                      │
                     │      │     ├─ ES 读 mon-feedback-*（差评会话）                      │
                     │      │     └─ chatte 库读 session/session_message/session_evidence │
                     │      │                                                          │
                     │      ├─② 判定 judges（五维）                                      │
                     │      │     ├─ 准确率/偏离/工具选择 → llm-proxy（LLM-as-judge）      │
                     │      │     ├─ 幻觉 → 抽取断言 + HolaRAG 重检原文 → 对齐判定        │
                     │      │     └─ 可解释 → 规则校验（证据自洽性，零 LLM 成本）          │
                     │      │                                                          │
                     │      └─③ 落库 writer → ES mon-eval-YYYY.MM.DD（唯一写入方）         │
                     └──────────────────────────────────────────────────────────────────┘
                                     │ 计量（网关按服务身份归属 → 评测自身成本进费用口径）
                                     ▼
                              DubheHub llm-proxy :18090
```

## 2. 关键设计决策

### 2.0 仓库形态：同仓不同进程（选定方案 B）

| 维度 | 决策 | 理由 |
| ---- | ---- | ---- |
| 代码位置 | **veritas 仓 `offline-evaluator/` 子项目** | 字段契约（`DOC_FIELDS` ↔ `EventIndexBootstrap` 登记字段）**同 PR 可对拍**，跨仓约定升级为 CI 断言（`tests/test_contract_alignment.py`） |
| 运行时 | **独立容器 + 独立 Deployment**（`deploy/k8s/offline-evaluator/`） | 评测是日级重批（数百次判定调用），与监控服务端同进程会争用 ES 连接池/CPU；发布节奏不同（prompt 日级 vs 服务端周级） |
| 多副本安全 | **Redis 选主锁**（`offline_evaluator/lock.py`，SET NX EX） | 扩副本或重复触发时只有一个跑批执行——判定成本不翻倍（design R3） |
| 被否决 | 合进 veritas 进程（`@Scheduled`） | 需分布式锁 + 线程池隔离 + JDBC 依赖（veritas 当前无 MySQL 依赖，业务库原文读权限会扩张）+ prompt 发布耦合；收益仅"少一个 Deployment" |

### 2.1 语言与形态：Python + FastAPI + 独立定时任务

| 备选 | 结论 | 理由 |
| ---- | ---- | ---- |
| A1 Python（独立服务） | **采用** | 判定链路与 YiBot 同生态（同一 llm-proxy、同一 prompt 管理惯例）；薄客户端即可，无需引入 langchain 依赖 |
| A2 Java（Spring Boot） | 否决 | 判定逻辑以 prompt + 编排为主，Java 侧无生态优势；且与 YiBot 的 prompt 复用面变小 |
| A3 作为 YiBot 的一个子模块 | **否决** | 评测是**离线**任务，与在线对话进程同生命周期会把评测的 LLM 成本/超时风险带进业务链路（违反"观测失败不阻断业务"） |
| A4 作为 veritas 的模块 | 否决 | veritas 是指标服务端（读侧），评测是**写入方**；混在一起会破坏"veritas 独占指标写入"与单一职责 |

### 2.2 采样策略（差评加权 + 随机基线）

- **差评层**：读 `mon-feedback-*`（YiBot 写入）取窗口内 `rating=down` 的会话 → 差评候选池；
- **随机层**：读 chatte 库窗口内有 Agent 回复的会话 → 随机基线池；
- **配比**：`EVAL_FEEDBACK_WEIGHT_RATIO`（默认 0.5）——差评样本占比；
  差评不足时随机补齐（保证样本多样性，R9：反馈参与率低）；
- **上限**：`EVAL_SAMPLE_SIZE`（默认 200）——硬上限，超出截断；
- **去重**：同一会话只评一次（差评优先占位）。

### 2.3 五维判定口径（judge prompt 版本化）

| 维度 | 判定方式 | 输入 | 输出 | 依赖 |
| ---- | -------- | ---- | ---- | ---- |
| 准确率 accuracy | LLM-as-judge | 提问 + 回复 | 0~1 分数 + 依据摘要 | llm-proxy |
| 幻觉率 hallucination | 断言抽取 + 原文对齐 | 提问 + 回复 + 检索原文 | 无依据断言占比 0~1 + 依据摘要 | llm-proxy + HolaRAG |
| 可解释 explainability | **规则**（零 LLM 成本） | 队首意图 + 生效 Agent + 引用数 + 是否转接 | 通过/不通过 + 缺失项 | 无 |
| 目标偏离 goal_deviation | 规则优先 + LLM 兜底 | 队首意图 + 生效 Agent + 回复 | 偏离/未偏离 + 依据摘要 | llm-proxy（兜底时） |
| 工具选择 tool_selection | LLM-as-judge | 队首意图 + 工具调用记录 | 正确/错误 + 依据摘要 | llm-proxy |

- **可解释规则口径**（评审待确认问题 2）：生效 Agent 与队首意图**自洽**
  （意图 education ↔ 生效 education_agent 等映射一致），且（引用数 > 0 或发生转接或属
  闲聊/工具类意图）→ 通过；不自洽 → 不通过并列出缺失项。
- **幻觉口径**（评审待确认问题 1）：会话表不存当轮检索片段 → **重检**（按原问题调 HolaRAG）；
  文档记 `retrieval_mode=recheck`；重检不可用 → 该维度 `status=skipped`（**不臆断**）。
- **规则优先**：目标偏离先走规则（意图与实际 Agent 不匹配 → 直接判偏离，不调 LLM），
  规则无法判定时才调 LLM——省成本且更稳。

### 2.4 判定 prompt 版本化

- prompt 存 `evaluator/prompts/v1/{accuracy,hallucination,goal_deviation,tool_selection}.md`；
- 每份 prompt 头部声明 `version` 与 `口径摘要`（评审即冻结，R10）；
- 评测文档写 `judge_prompt_version` + `judge_model` → 指标可按版本回溯与对比；
- 升级口径 = 新增 `v2/` 目录 + 改配置 `EVAL_JUDGE_PROMPT_VERSION`（**不改历史结论**）。

### 2.5 产出文档（`mon-eval-*`）

- 索引：`mon-eval-YYYY.MM.DD`（按日滚动，与 veritas `EventDomain.EVAL` 前缀一致）；
- `_id` = `{eval_date}:{session_id}` → 同日重跑覆盖（幂等）；
- 字段（与 veritas `EventIndexBootstrap` 登记字段**逐一对齐**）：

| 字段 | 类型 | 说明 |
| ---- | ---- | ---- |
| ts | date | 事件时间 |
| event | keyword | `eval_result` |
| app | keyword | `offline-evaluator` |
| eval_date | keyword | 评测日（T-1） |
| session_id | keyword | 被评测会话 |
| user_hash | keyword | 用户哈希（与反馈事件同盐） |
| intent_kind | keyword | 队首意图 |
| agent | keyword | 生效 Agent |
| sample_source | keyword | `feedback_down` / `random` |
| judge_model | keyword | 判定模型别名 |
| judge_prompt_version | keyword | prompt 版本 |
| status | keyword | `ok` / `partial` / `error` / `skipped` |
| accuracy_score | double | 准确率 0~1 |
| hallucination_ratio | double | 无依据断言占比 0~1 |
| explainability_passed | integer | 1/0 |
| goal_deviated | integer | 1/0 |
| tool_selection_correct | integer | 1/0 |
| retrieval_mode | keyword | `recheck` / `unavailable` / `not_needed` |
| dimension_status | keyword | 各维度状态（逗号分隔的 key=status） |
| reasons | keyword | 判定依据摘要（截断 ≤300 字/维度；**不含原文**） |
| duration_ms | integer | 该会话判定耗时 |

> **字段对齐纪律**：veritas 侧 `EventIndexBootstrap` 显式登记上述字段（类型固定）——
> 两仓字段名必须**逐字一致**，改动需同步（单测断言字段集合）。

### 2.6 合规（design §10.7）

- 会话原文只在评测进程内存内流转 → **不落盘、不入库、不进 ES**；
- 检索原文同样只在内存内用于断言对齐 → **不落库**；
- 落库的只有分数、状态与**截断后的依据摘要**（摘要为判定模型生成的结论性文字，
  不复述原文；实现上对摘要做长度截断 + 原文片段剔除）；
- 评测文档不含用户明文标识（user_hash 加盐哈希）。

## 3. 模块划分

```
offline-evaluator/
offline-evaluator/            ← veritas 仓内子项目（构建与发布独立）
├── offline_evaluator/         ← Python 包（不叫 evaluator：避免与子项目目录同名遮蔽）
│   ├── config.py       配置（pydantic-settings；密钥无默认值）
│   ├── models.py       领域模型（SessionSample / DimensionOutcome / EvalOutcome / RunReport）
│   ├── sampling.py     采样（差评加权 + 随机基线 + 上限）
│   ├── sources.py      检索来源（HolaRAG 重检；不可用 → unavailable）
│   ├── judges.py       五维判定（规则 + LLM 判定编排）
│   ├── llm.py          llm-proxy 薄客户端（OpenAI 兼容；超时/重试/用量统计）
│   ├── writer.py       ES 写入（字段白名单 + 幂等覆盖写）
│   ├── job.py          跑批编排（采样→判定→落库→汇总 + 护栏 + 幂等跳过 + 选主锁）
│   ├── lock.py         跑批选主锁（Redis SET NX EX）
│   └── prompts/v1/     版本化 judge prompt
├── api/main.py         FastAPI（POST /eval/run、GET /eval/runs、GET /healthz）
├── scripts/run_daily_eval.py  CLI 跑批入口（cron / 容器 entrypoint）
├── tests/              单元测试（含跨语契约对拍）
├── Dockerfile          独立镜像
└── openspec/           本子项目自己的变更工件
```

## 4. 配置项

| 配置 | 默认 | 说明 |
| ---- | ---- | ---- |
| `EVAL_CRON` | `0 30 2 * * *` | 日级调度（分 时 日 月 周 年，UTC） |
| `EVAL_SAMPLE_SIZE` | 200 | 单次跑批最大会话数（成本护栏） |
| `EVAL_FEEDBACK_WEIGHT_RATIO` | 0.5 | 差评样本占比 |
| `EVAL_MAX_LLM_CALLS` | 800 | 单次跑批最大判定调用数 |
| `EVAL_MAX_CONCURRENCY` | 4 | 判定并发上限 |
| `EVAL_SESSION_TIMEOUT_SECONDS` | 120 | 单会话判定超时 |
| `EVAL_JUDGE_PROMPT_VERSION` | v1 | judge prompt 版本 |
| `EVAL_LOCK_ENABLED` | true | 跑批选主锁开关（防多副本重复执行） |
| `EVAL_REDIS_HOST/PORT/PASSWORD` | 127.0.0.1/6379/— | 选主锁的 Redis 地址 |
| `EVAL_LOCK_TTL_SECONDS` | 7200 | 锁 TTL（进程崩溃不留永久锁） |
| `LLM_MODEL_CODE` | med-chat | 判定模型别名（治理维度） |
| `LLM_SERVICE_IDENTITY` | offline-evaluator | 计量归属身份 |
| `FEEDBACK_HASH_SALT` | 空（必填） | uid 哈希盐（**须与 YiBot 一致**） |
| `RAG_BASE_URL` / `RAG_APP_ID` | — | 检索来源 |

## 5. 幂等、并发与失败语义

- **幂等**：同 (eval_date, session_id) 覆盖写；同日重跑默认跳过已评测会话（`force=true` 覆盖）；
- **并发**：会话级并发（`asyncio.Semaphore(EVAL_MAX_CONCURRENCY)`）；
  单会话失败不影响其他会话；
- **跑批重入**：同评测日已有跑批在执行 → 新的手动触发拒绝（避免重复成本）；
- **失败语义**：
  - 数据源/存储不可用 → 跑批失败（不产出半份数据）；
  - 判定维度依赖不可用 → 该维度 `status=error`，其余维度照常，文档 `status=partial`；
  - 全维度不可用 → 文档 `status=error`（veritas 侧只聚合 `status=ok` → 不污染指标）；
- **护栏**：达到最大会话数 → 截断（`truncated=true`）；达到最大调用数 → 停止新判定
  （已完成的照常落库）。

## 6. 灰度与回滚

| 阶段 | 动作 | 回滚 |
| ---- | ---- | ---- |
| 1 | 部署（不启用调度） | 停容器 |
| 2 | 手动触发单日窗口（样本 10）验证口径 | 停容器 |
| 3 | 开启日级调度（样本 50） | 关调度 |
| 4 | 放开样本量（默认 200） | 调小样本量 |

- 回滚**不需要**清理监控域文档（评测结论只增不删，ILM 180 天自然过期）；
- 判定 prompt 口径回滚 = 切回旧版本目录（历史结论保留各自版本标记）。

## 7. 安全与边界

- 业务库**只读**账号；ES 账号只需对 `mon-eval-*` 写、对 `mon-feedback-*` 读；
- 手动回放接口：内网 + 可选令牌（与监控域接口同口径）；
- 密钥（ES 口令 / llm-proxy 内部令牌）走环境变量，**无默认值**，使用点非空校验；
- 日志不打印会话原文与检索原文（只打标识与状态）；
- 判定调用的 prompt 内容不进日志（可能含原文片段）。

## 8. 测试策略

| 层 | 测试 | 覆盖 |
| -- | ---- | ---- |
| 契约对拍 | `test_contract_alignment.py` | 与 veritas `EventIndexBootstrap` 登记字段**双向比对**（漏写/未登记/类型漂移） |
| 选主锁 | `test_job.py` | 拿不到锁让位、正常释放、force 越过 |
| 采样 | `test_sampling.py` | 差评优先、配比、上限截断、无差评回退、去重 |
| 判定 | `test_judges.py` | 可解释规则、偏离规则优先、LLM 解析容错、依赖不可用标记、摘要截断 |
| 落库 | `test_writer.py` | 字段白名单、幂等覆盖、**无原文** |
| 编排 | `test_job.py` | 端到端（mock 外部）、护栏截断、失败语义、跑批汇总 |
| 配置 | `test_config.py` | 默认值、密钥非空校验 |

## 9. CR 阻断检查清单

- [ ] 评测文档字段与 veritas `EventIndexBootstrap` 登记字段**逐字一致**
  （由 `tests/test_contract_alignment.py` 在 CI 强制）
- [ ] 评测文档**不含**会话原文与检索原文（单测断言）
- [ ] 判定 prompt 版本化且版本号写入文档
- [ ] 成本护栏四项（会话数 / 调用数 / 超时 / 选主锁）全部生效
- [ ] 失败维度不写假分数（状态可区分）
- [ ] 业务库只读（无写操作代码路径）
- [ ] 密钥无默认值，配置缺失时显式失败（不静默降级）
- [ ] 同日重跑幂等（覆盖不重复）
- [ ] 摘要不含原文片段（实现层剔除 + 单测断言）
