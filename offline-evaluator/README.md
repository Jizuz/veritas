# offline-evaluator · 离线评测器（日级跑批）

> **一句话定位**：`采样会话（差评加权 + 随机基线） → 五路判定（准确/幻觉/可解释/偏离/工具选择） → ES mon-eval-*（③ 档慢指标）`。
> 面向 design《全链路埋点指标监控技改方案》V1.2 §9.2：**让"这周比上周答得更准了吗"有据可依**。

**技术栈**：Python 3.11+ · FastAPI（手动回放 + 健康检查 + 日级调度）· SQLAlchemy（业务库**只读**）· elasticsearch（写 `mon-eval-*`）· httpx（llm-proxy 判定）· APScheduler。

**端口**：`18096`（`POST /eval/run` · `GET /eval/runs` · `GET /healthz`）。

**仓库位置**：`veritas/offline-evaluator/`（**同仓不同进程**）——
代码与 veritas 同仓（字段契约可在一个 PR 内对拍），
运行时是**独立容器 + 独立 Deployment**（评测是日级重批任务，
与监控服务同进程会争用 ES 连接池与 CPU，且发布节奏不同）。
镜像：`offline-evaluator/Dockerfile`；K8s：`deploy/k8s/offline-evaluator/`。

---

## 1. 定位与边界

| 项 | 说明 |
| --- | --- |
| 解决什么 | ③ 档慢指标里**准确率 / 幻觉率 / 可解释通过率 / 目标偏离率 / 工具选择正确率**无数据来源的问题 |
| 唯一写入方 | 监控域 `mon-eval-*`（一域一写入方 → ES 映射不冲突） |
| 读什么 | chatte 库（只读）：`session_message`（问答原文）· `session_evidence`（轮次元数据）· `feedback`（反馈）<br>ES（只读）：`mon-feedback-*`（差评采样信号） |
| 不做什么 | 不写业务库任何表；不做实时判定；不存会话原文与检索原文；不产出假分数 |

**合规红线**（design §10.7）：会话原文只在进程内存内流转 → 落库的只有**分数 + 状态 + 依据摘要**
（摘要经原文片段剔除 + 长度截断）；检索原文同样只内存使用。

## 2. 数据流

```text
每日 02:30（EVAL_CRON，可配）           手动 POST /eval/run（回放指定日期/会话）
        │                                          │
        └──────────────► EvaluationJob ◄───────────┘
                          │  ① 采样 Sampler
                          │     ├─ ES  mon-feedback-*（rating=down → 差评候选）
                          │     └─ chatte 库（窗口内有回复的会话 → 随机基线）
                          │  ② 判定 JudgeSet（五维）
                          │     ├─ 可解释   规则（意图↔Agent 自洽 + 有依据）   零 LLM 成本
                          │     ├─ 目标偏离 规则优先（不匹配直判偏离）+ 模型兜底
                          │     ├─ 准确率   llm-proxy（judge prompt v1）
                          │     ├─ 工具选择 llm-proxy
                          │     └─ 幻觉     llm-proxy + HolaRAG 重检原文（不可得则跳过）
                          │  ③ 落库 EvalWriter → ES mon-eval-YYYY.MM.DD（_id=eval_date:session_id 覆盖写）
                          └─ ④ 汇总 RunReport（采样/完成/失败/截断/调用数）
```

## 3. 五维判定口径（prompt 版本化）

| 维度 | 判定方式 | 落库字段 | 口径 |
| ---- | -------- | -------- | ---- |
| 准确率 | LLM-as-judge | `accuracy_score`（0~1） | 回答是否切题、是否有明显医学错误 |
| 幻觉率 | 断言抽取 + 原文对齐 | `hallucination_ratio`（0~1） | 无检索来源支撑的事实性断言占比 |
| 可解释 | **规则** | `explainability_passed`（0/1） | 生效 Agent 与队首意图自洽 + 有引用依据或合理转接 |
| 目标偏离 | 规则优先 + 模型兜底 | `goal_deviated`（0/1） | 回复是否偏离队首意图 |
| 工具选择 | LLM-as-judge | `tool_selection_correct`（0/1） | 工具调用与意图需求是否匹配 |

- prompt 存 `evaluator/prompts/v1/*.md`，**版本化冻结**（口径评审即冻结，design R10）；
  升级 = 新增 `v2/` 目录 + 改 `EVAL_JUDGE_PROMPT_VERSION`，历史结论保留原版本标记；
- **失败不写假分数**：依赖不可用 → 该维度 `status=error`（`value=null`），
  文档整体 `status=partial`；veritas 侧只聚合 `status=ok` 的文档 → 不污染指标。

## 4. 成本护栏与自举

| 护栏 | 配置 | 行为 |
| ---- | ---- | ---- |
| 最大会话数 | `EVAL_SAMPLE_SIZE`（200） | 超出即截断（`truncated=true`） |
| 最大判定调用数 | `EVAL_MAX_LLM_CALLS`（800） | 触顶即停止新判定 |
| 单会话超时 | `EVAL_SESSION_TIMEOUT_SECONDS`（120） | 超时该会话标记失败，不影响其他 |
| 并发 | `EVAL_MAX_CONCURRENCY`（4） | 会话级并发 |
| 选主锁 | `EVAL_LOCK_ENABLED`（true） | 同一时刻只允许一个跑批（Redis SET NX EX）；拿不到锁则**让位**不消耗成本；`force=true` 可越过 |

**自举**：判定调用经 DubheHub llm-proxy（与 YiBot 同链路），请求带服务身份头
`X-User-Id: offline-evaluator` → 网关按该身份计量 → **评测自身的 token 成本进费用口径**
（design §9.2 / R3）。

## 5. 目录结构

```text
veritas/                          ← 仓库根（Java 监控服务端）
├── src/main/java/...             veritas 服务端（指标聚合/采集/存储）
├── deploy/k8s/offline-evaluator/ 评测器的独立 Deployment 清单
└── offline-evaluator/            ← 本子项目（Python，构建与发布独立）
    ├── offline_evaluator/
    │   ├── config.py      配置（pydantic-settings；密钥无默认值，缺失即显式失败）
    │   ├── models.py      领域模型（SessionSample / DimensionOutcome / EvalOutcome / RunReport）
    │   ├── sampling.py    采样（差评加权 + 随机基线 + 上限 + 去重）
    │   ├── sources.py     检索来源（HolaRAG 重检；不可用 → unavailable，不臆断）
    │   ├── llm.py         llm-proxy 薄客户端（超时/重试/用量统计/JSON 容错解析）
    │   ├── judges.py      五维判定（规则优先 + 模型判定 + 摘要脱敏截断）
    │   ├── writer.py      ES 落库（字段白名单 + 幂等覆盖写）
    │   ├── job.py         跑批编排（采样→判定→落库→汇总 + 护栏 + 幂等跳过）
    │   ├── lock.py        跑批选主锁（Redis SET NX EX，防多副本重复执行）
    │   └── prompts/v1/    版本化 judge prompt
    ├── api/main.py        HTTP 接入层（手动回放 / 跑批记录 / 健康检查 / 日级调度）
    ├── scripts/run_daily_eval.py  CLI 跑批入口（cron / 容器 entrypoint）
    ├── tests/             单元测试（38 例：采样/判定/落库/编排/锁/契约对拍）
    ├── Dockerfile         独立镜像（与 veritas 镜像分开构建）
    └── openspec/          本子项目自己的变更工件
```

> **包名安全化**：Python 包为 `offline_evaluator`（非 `evaluator`）——
> 避免从仓库根运行时 `import evaluator` 命中同名的**子项目目录**（namespace 包）造成遮蔽。

## 6. 快速开始

```bash
cd offline-evaluator                    # 仓库内的子项目目录
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
cp .env.example .env      # 填 DATABASE_URI / ES_HOST / FEEDBACK_HASH_SALT / LLM_PROXY_*

# 手动跑一次（T-1 日窗口）
python3 -B scripts/run_daily_eval.py --date 2026-12-14

# 启动服务（调度 + 手动回放）
uvicorn api.main:app --host 0.0.0.0 --port 18096
curl -X POST http://127.0.0.1:18096/eval/run \
  -H 'Content-Type: application/json' -d '{"eval_date":"2026-12-14","force":true}'
```

**测试**：`cd offline-evaluator && python3 -B -m pytest tests/ -q`（38 例）

**镜像与部署**：

```bash
docker build -t offline-evaluator:0.1.0 offline-evaluator/
kubectl apply -f deploy/k8s/offline-evaluator/     # 独立 Deployment（与 veritas 分开发布）
```

## 7. 与上下游的契约

| 方向 | 契约 |
| ---- | ---- |
| ← YiBot | `session_evidence`（轮次元数据）、`mon-feedback-*`（差评事件）、`FEEDBACK_HASH_SALT`（同盐） |
| ← HolaRAG | `POST /api/v1/retrieve`（重检原文，供幻觉判定） |
| ← DubheHub | llm-proxy `/v1/chat/completions`（OpenAI 兼容）+ 计量 |
| → veritas | `mon-eval-*` 文档（**字段与 veritas `EventIndexBootstrap` 登记字段逐字一致**） |
| → veritas-web | 经 veritas `/api/metrics/query` 查 `evaluator_*` 五个指标（本次不直连 ES） |

**契约对拍自动化**（同仓的核心收益）：`tests/test_contract_alignment.py` 解析
veritas 侧 `src/main/java/com/veritas/store/EventIndexBootstrap.java` 的评测域字段登记，
与本仓 `offline_evaluator/writer.py::DOC_FIELDS` 双向比对——
任一方改动而另一方未同步，**CI 立即失败**（漏写 / 未登记都会被抓到）。

## 8. 运维要点

- **索引模板与 ILM**（`mon-eval-template` / `mon-eval-ilm`，180 天）由 **veritas 自举创建**——
  本应用只写文档，不建模板；
- **空跑/失败告警**：连续两日空跑、失败率超阈值、护栏频繁截断 → 需配置告警；
- **幂等**：同 (评测日, 会话) 覆盖写；同日重跑默认跳过已评测会话（`force=true` 覆盖）；
- **重放**：`POST /eval/run {"eval_date":"...","session_ids":[...],"force":true}`。

## 9. 相关文档

- 上游总方案：`design/全链路埋点指标监控技改.md` V1.2 §9.2 / §10.7 / §3.1
- 本子项目变更：`offline-evaluator/openspec/changes/add-offline-evaluator/`（proposal / spec / design / tasks）
- 同仓姊妹变更：`openspec/changes/add-slow-metric-aggregation/`（veritas 侧慢指标聚合与事件域模板）
- 配套仓库：`YiBot`（反馈闭环 `POST /chat/feedback`）· `veritas-web`（控制台）
