# 开发任务清单

> 关联：`proposal.md` / `design.md` / `specs/offline-evaluator/spec.md`
> 顺序遵循先测后绿；拆分为 5 个可独立评审合并的 PR 切片

## 任务列表

| 序号 | 任务描述 | 关联spec | 优先级 | 预估工时 | 交付物 | 依赖任务 |
| ---- | -------- | -------- | ------ | -------- | ------ | -------- |
| 1 | 工程骨架 + 配置 + 领域模型 | offline-evaluator | P0 | 2h | `evaluator/{config,models}.py` + `.env.example` + 单测 | - |
| 2 | 采样器（差评加权 + 随机基线 + 护栏） | offline-evaluator | P0 | 3h | `evaluator/sampling.py` + 单测 | 1 |
| 3 | 判定器五维 + 版本化 prompt + LLM 客户端 | offline-evaluator | P0 | 5h | `evaluator/{judges,llm,sources}.py` + `prompts/v1/*` + 单测 | 1 |
| 4 | ES 落库器 + 跑批编排 | offline-evaluator | P0 | 4h | `evaluator/{writer,job}.py` + 单测 | 2,3 |
| 5 | 调度 + 手动回放 API + 文档 | offline-evaluator | P1 | 3h | `api/main.py` + `scripts/run_daily_eval.py` + README | 4 |
| 6 | 选主锁（防多副本重复执行） | offline-evaluator | P0 | 1.5h | `offline_evaluator/lock.py` + 配置 + 单测 | 4 |
| 7 | 跨语契约对拍（并入 veritas 仓后） | offline-evaluator | P0 | 1h | `tests/test_contract_alignment.py` | 4 |
| 8 | 独立镜像与 K8s 清单 | offline-evaluator | P1 | 1h | `offline-evaluator/Dockerfile` + `deploy/k8s/offline-evaluator/` | 5 |

### 任务细分说明

- **任务 1（骨架 + 配置 + 模型）**
  - 要点：`Settings`（pydantic-settings，密钥无默认值）；领域模型
    `SessionSample` / `DimensionOutcome` / `EvalOutcome` / `RunReport`；
    统一日志（结构化 JSON + trace_id，借鉴 YiBot `core/logging.py` 惯例但不直接依赖）。
  - 自测要点：默认配置生效；密钥缺失时使用点显式失败。

- **任务 2（采样器）**
  - 要点：读 `mon-feedback-*` 取差评会话；读 chatte 库取窗口内有回复的会话；
    差评优先 + 随机补齐；总量上限截断；去重；样本来源标记。
  - 自测要点：差评优先；无差评时全随机；超上限截断；同一会话只出现一次。

- **任务 3（判定器 + prompt + LLM 客户端）**
  - 要点：
    - `llm.py`：llm-proxy OpenAI 兼容薄客户端（httpx）；超时/有限重试/用量累计；
      判定调用携带服务身份（计量归属）；
    - `prompts/v1/*.md`：四份判定 prompt（准确/幻觉/偏离/工具选择）+ 版本头；
    - `judges.py`：
      - 可解释 = 规则（意图↔Agent 自洽 + 依据存在）；
      - 目标偏离 = 规则优先（不匹配直接判偏离）+ LLM 兜底；
      - 准确/工具选择/幻觉 = LLM 判定（JSON 输出，解析容错：抽取首个 JSON 块）；
      - 依赖不可用 → 该维度 status=error（不写分数）；
      - 摘要长度截断 + 原文片段剔除；
    - `sources.py`：HolaRAG 重检（不可用 → unavailable）。
  - 自测要点：规则判定分支正确；LLM 输出非法 JSON 时维度标记 error；
    不可用不写分数；摘要截断生效。

- **任务 4（落库 + 编排）**
  - 要点：
    - `writer.py`：文档字段白名单（与 veritas 登记字段逐字一致）；`_id=eval_date:session_id`；
      覆盖写幂等；
    - `job.py`：编排（采样→逐会话判定→落库→汇总）；并发信号量；护栏（会话数/调用数/超时）；
      同日重入拒绝；已评测跳过（force 覆盖）；失败语义（整批失败 vs 维度降级）。
  - 自测要点：端到端（mock 外部）；护栏截断标记；重复跑批覆盖不重复；
    存储失败 → 整批失败；文档字段集合断言 + 无原文断言。

- **任务 5（调度 + API + 文档）**
  - 要点：`api/main.py`（`POST /eval/run` 手动触发 + `GET /eval/runs` 跑批记录 +
      `GET /healthz`）；APScheduler 日级调度（cron 可配）；`scripts/run_daily_eval.py` CLI；
      README（架构、配置、口径、运维手册）。
  - 自测要点：手动触发参数校验（非法日期 → 40001）；重入拒绝；健康检查。

## 单元测试要求

- 必须覆盖：采样配比/上限/去重、五维判定分支、LLM 解析容错、依赖不可用标记、
  文档字段白名单与无原文、幂等覆盖、护栏截断、失败语义、配置校验。
- Mock 方式：LLM/检索/ES/业务库全部以协议级假实现注入（无网络）。

## 预检查清单（提 CR 前自检）

- [ ] CI 绿色（`python3 -B -m pytest`）
- [ ] 字段与 veritas 登记字段逐字一致（对拍脚本或单测断言）
- [ ] 日志不含原文（人工抽查 + 单测）
- [ ] 密钥无默认值
- [ ] 护栏三项生效
- [ ] prompt 版本化且版本写入文档

## 上线准备清单

- [ ] 索引模板与 ILM 确认（veritas 侧 `mon-eval-template` / `mon-eval-ilm`）
- [ ] 配置变更提交（模型别名 / 样本量 / 盐）
- [ ] 回滚方案（停调度 / 停容器）
- [ ] 告警配置（连续空跑 / 失败率 / 频繁截断）
- [ ] 与 veritas-web 的指标名对拍（口径确认）

## 任务备注

- **评审阻塞项**：proposal 的待确认问题 1（幻觉重检口径）与 2（可解释规则来源）
  需在实现前定稿——影响 `sources.py` 与 `judges.py` 的实现口径。
- **协同**：veritas 侧字段登记与本仓字段白名单**必须同步**——并入 veritas 仓后，
  该约束由 `tests/test_contract_alignment.py` 在 CI 强制（不再靠人工约定）。
- **仓库形态**：本应用代码位于 veritas 仓 `offline-evaluator/` 子项目（同仓不同进程）——
  任务 6/7/8 是并仓后追加的（选主锁、契约对拍、独立镜像与 K8s 清单）。
