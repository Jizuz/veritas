"""跑批编排（采样 → 判定 → 落库 → 汇总）。

- **成本护栏**：最大会话数 / 最大判定调用数 / 单会话超时（design R3）；
- **幂等**：同 (评测日, 会话) 覆盖写；同日重跑默认跳过已评测会话（force 覆盖）；
- **失败语义**：数据源/存储不可用 → 跑批失败（不产出半份数据）；
  判定维度失败 → 该维度标记 error，其余维度照常（文档 status=partial）。
"""

import asyncio
import hashlib
import logging
import uuid
from datetime import date, datetime, timedelta
from typing import Any, Dict, List, Optional, Sequence

from offline_evaluator.judges import JudgeSet
from offline_evaluator.models import (
    DIM_ACCURACY,
    DIM_EXPLAINABILITY,
    DIM_GOAL_DEVIATION,
    DIM_HALLUCINATION,
    DIM_TOOL_SELECTION,
    STATUS_ERROR,
    STATUS_OK,
    EvalOutcome,
    RunReport,
    SessionSample,
)
from offline_evaluator.lock import NullRunLock, RunLock
from offline_evaluator.sampling import Sampler
from offline_evaluator.writer import EvalWriter

logger = logging.getLogger("evaluator.job")

_DIMENSIONS = (
    DIM_ACCURACY,
    DIM_HALLUCINATION,
    DIM_EXPLAINABILITY,
    DIM_GOAL_DEVIATION,
    DIM_TOOL_SELECTION,
)


class EvaluationJob:
    """一次跑批的执行体。"""

    def __init__(
        self,
        sampler: Sampler,
        judges: JudgeSet,
        writer: EvalWriter,
        max_sessions: int = 200,
        max_llm_calls: int = 800,
        session_timeout: float = 120.0,
        concurrency: int = 4,
        hash_salt: str = "",
        judge_model: str = "",
        prompt_version: str = "v1",
        es_client: Any = None,
        run_lock: Optional[RunLock] = None,
        lock_key: str = "veritas:eval:run-lock",
        lock_ttl_seconds: int = 7200,
    ):
        self.sampler = sampler
        self.judges = judges
        self.writer = writer
        self.max_sessions = max_sessions
        self.max_llm_calls = max_llm_calls
        self.session_timeout = session_timeout
        self.concurrency = max(1, concurrency)
        self.hash_salt = hash_salt
        self.judge_model = judge_model
        self.prompt_version = prompt_version
        self.es_client = es_client
        self.run_lock = run_lock or NullRunLock()
        self.lock_key = lock_key
        self.lock_ttl_seconds = lock_ttl_seconds

    # ---------------- 入口 ----------------

    async def run(
        self,
        eval_date: Optional[date] = None,
        session_ids: Optional[Sequence[str]] = None,
        force: bool = False,
    ) -> RunReport:
        """执行一次跑批。"""
        target = eval_date or (date.today() - timedelta(days=1))
        report = RunReport(
            run_id=uuid.uuid4().hex,
            eval_date=target.isoformat(),
            started_at=datetime.now(),
        )
        # 选主锁：同一时刻只允许一个跑批（防多副本/重复触发导致成本翻倍）
        if not force:
            acquired = await self.run_lock.acquire(
                self.lock_key, self.lock_ttl_seconds
            )
            if not acquired:
                report.skipped = report.sampled
                report.locked_out = True
                report.truncated_reason = "已有跑批在执行（选主锁未获取），本次让位"
                report.finished_at = datetime.now()
                logger.info(
                    "eval run yielded to another run",
                    extra={"event": "eval_run_locked_out"},
                )
                return report
        try:
            return await self._run_locked(target, session_ids, force, report)
        finally:
            if not force:
                await self.run_lock.release(self.lock_key)

    async def _run_locked(
        self,
        target: date,
        session_ids: Optional[Sequence[str]],
        force: bool,
        report: RunReport,
    ) -> RunReport:
        """持锁执行跑批主体。"""
        try:
            samples = await asyncio.to_thread(
                self._collect_samples, target, session_ids
            )
        except Exception as exc:
            logger.error(
                "eval sampling failed: %s",
                exc,
                extra={"event": "eval_sampling_fail"},
            )
            raise
        report.sampled = len(samples)

        if not force:
            done = await asyncio.to_thread(
                self._already_evaluated, target
            )
            if done:
                samples = [item for item in samples if item.session_id not in done]

        semaphore = asyncio.Semaphore(self.concurrency)
        llm_budget_hit = False

        async def run_one(sample: SessionSample) -> Optional[EvalOutcome]:
            nonlocal llm_budget_hit
            if llm_budget_hit:
                return None
            async with semaphore:
                try:
                    return await asyncio.wait_for(
                        self._evaluate(sample, target),
                        timeout=self.session_timeout,
                    )
                except asyncio.TimeoutError:
                    logger.warning(
                        "eval session timeout",
                        extra={
                            "event": "eval_session_timeout",
                            "session_id": sample.session_id,
                        },
                    )
                    return None
                except Exception as exc:
                    logger.error(
                        "eval session failed: %s",
                        exc,
                        extra={
                            "event": "eval_session_fail",
                            "session_id": sample.session_id,
                        },
                    )
                    return None

        results = await asyncio.gather(
            *[run_one(sample) for sample in samples]
        )
        for outcome in results:
            if outcome is None:
                report.failed += 1
                continue
            if outcome.status == STATUS_ERROR:
                report.failed += 1
                continue
            if not self.writer.write(outcome):
                raise RuntimeError("评测结论落库失败：存储不可用")
            report.evaluated += 1
            report.doc_ids.append(outcome.doc_id)

        if self.judges.llm.call_count >= self.max_llm_calls:
            report.truncated = True
            report.truncated_reason = "达到最大判定调用数上限(%d)" % self.max_llm_calls
            llm_budget_hit = True
        report.llm_calls = self.judges.llm.call_count
        report.finished_at = datetime.now()
        logger.info(
            "eval run finished: %s",
            report.to_dict(),
            extra={"event": "eval_run_finish"},
        )
        return report

    # ---------------- 内部 ----------------

    def _collect_samples(
        self,
        eval_date: date,
        session_ids: Optional[Sequence[str]],
    ) -> List[SessionSample]:
        """采样（指定会话优先，否则按采样策略）。"""
        if session_ids:
            samples = self._load_specific(list(session_ids), eval_date)
            limit = self.max_sessions
            return samples[:limit]
        samples, truncated = self.sampler.sample(eval_date, self.max_sessions)
        if truncated:
            logger.info(
                "eval sampling truncated by limit",
                extra={"event": "eval_sampling_truncated"},
            )
        return samples

    def _load_specific(
        self, session_ids: List[str], eval_date: date
    ) -> List[SessionSample]:
        """按指定会话列表取样本（手动回放）。"""
        start, end = self.sampler.window(eval_date)
        sessions = self.sampler.load_sessions(start, end)
        evidence = self.sampler.load_evidence(session_ids)
        samples: List[SessionSample] = []
        for session_id in session_ids:
            item = sessions.get(session_id)
            if not item or not item.get("answer"):
                continue
            meta = evidence.get(session_id, {})
            samples.append(
                SessionSample(
                    session_id=session_id,
                    user_id=str(item.get("user_id") or ""),
                    question=item.get("question") or "",
                    answer=item.get("answer") or "",
                    intent_kind=meta.get("intent_kind"),
                    agent=meta.get("agent"),
                    tool_names=list(meta.get("tool_names") or []),
                    source_count=int(meta.get("source_count") or 0),
                    kb_no_hit=bool(meta.get("kb_no_hit")),
                    created_at=item.get("created_at"),
                )
            )
        return samples

    def _already_evaluated(self, eval_date: date) -> set:
        """已评测的会话集合（幂等跳过；ES 不可用则不跳过）。"""
        if self.es_client is None:
            return set()
        try:
            response = self.es_client.search(
                index="%s-*" % self.writer.index_prefix,
                query={"term": {"eval_date": eval_date.isoformat()}},
                size=1000,
                source=["session_id"],
            )
        except Exception as exc:
            logger.warning(
                "eval idempotency check failed: %s",
                exc,
                extra={"event": "eval_idempotency_fail"},
            )
            return set()
        done = set()
        for hit in (response.get("hits") or {}).get("hits") or []:
            source = hit.get("_source") or {}
            if source.get("session_id"):
                done.add(source["session_id"])
        return done

    def _hash_user(self, user_id: str) -> str:
        """uid 加盐哈希（与 YiBot 反馈投影同盐）。"""
        return hashlib.sha256(
            ("%s%s" % (user_id or "", self.hash_salt)).encode("utf-8")
        ).hexdigest()[:16]

    async def _evaluate(
        self, sample: SessionSample, eval_date: date
    ) -> EvalOutcome:
        """评测单个会话（产出可落库的结论）。"""
        started = datetime.now()
        outcomes = await self.judges.evaluate(sample)
        dimensions = {
            name: value
            for name, value in outcomes.items()
            if not name.startswith("_")
        }
        outcome = EvalOutcome(
            eval_date=eval_date.isoformat(),
            session_id=sample.session_id,
            user_hash=self._hash_user(sample.user_id),
            sample_source=sample.sample_source,
            intent_kind=sample.intent_kind,
            agent=sample.agent,
            judge_model=self.judge_model,
            judge_prompt_version=self.prompt_version,
            dimensions=dimensions,
            duration_ms=int(
                (datetime.now() - started).total_seconds() * 1000
            ),
        )
        outcome.status = outcome.overall_status()
        outcome.retrieval_mode = "not_needed"
        retrieval_outcome = outcomes.get("_retrieval_mode")
        if retrieval_outcome is not None and retrieval_outcome.reason:
            outcome.retrieval_mode = retrieval_outcome.reason
        return outcome
