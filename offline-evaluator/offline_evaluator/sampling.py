"""会话采样（差评加权 + 随机基线）。

- **差评层**：读监控域反馈事件（差评会话优先）——差评是最有信息量的样本（design §9.1）；
- **随机层**：窗口内有 Agent 回复的会话随机抽样——保证分布不被反馈偏差带偏，
  同时缓解"反馈参与率低"（design R9）；
- 差评不足时用随机补齐；总量受 `EVAL_SAMPLE_SIZE` 硬上限约束（成本护栏）。
"""

import logging
import random
from datetime import date, datetime, time, timedelta
from typing import Any, Dict, List, Optional, Tuple

from sqlalchemy import bindparam, text

from offline_evaluator.models import (
    SAMPLE_FEEDBACK_DOWN,
    SAMPLE_RANDOM,
    SessionSample,
)

logger = logging.getLogger("evaluator.sampling")

_MESSAGES_SQL = text(
    """
    SELECT sm.session_id AS session_id,
           s.user_id AS user_id,
           sm.type AS type,
           sm.content AS content,
           sm.create_time AS create_time
    FROM session_message sm
    JOIN session s ON s.session_id = sm.session_id
    WHERE sm.create_time >= :start AND sm.create_time < :end
    ORDER BY sm.session_id, sm.create_time
    """
)

_EVIDENCE_SQL = text(
    """
    SELECT session_id, turn_index, agent, intent_kind, tool_names,
           source_count, kb_no_hit
    FROM session_evidence
    WHERE session_id IN :session_ids
    ORDER BY session_id, turn_index
    """
).bindparams(bindparam("session_ids", expanding=True))


class Sampler:
    """会话采样器（业务库只读 + 反馈事件只读）。"""

    def __init__(
        self,
        engine: Any,
        es_client: Any = None,
        feedback_index_prefix: str = "mon-feedback",
        feedback_weight_ratio: float = 0.5,
    ):
        self.engine = engine
        self.es_client = es_client
        self.feedback_index_prefix = feedback_index_prefix
        self.feedback_weight_ratio = feedback_weight_ratio

    # ---------------- 窗口 ----------------

    @staticmethod
    def window(eval_date: date) -> Tuple[datetime, datetime]:
        """评测日窗口（当日 00:00 ~ 次日 00:00）。"""
        start = datetime.combine(eval_date, time.min)
        return start, start + timedelta(days=1)

    # ---------------- 反馈事件（差评层）----------------

    def feedback_down_sessions(
        self, start: datetime, end: datetime
    ) -> Dict[str, datetime]:
        """窗口内的差评会话 → 最近差评时间（ES 不可用则空集，不阻断）。"""
        if self.es_client is None:
            return {}
        try:
            response = self.es_client.search(
                index="%s-*" % self.feedback_index_prefix,
                query={
                    "bool": {
                        "filter": [
                            {
                                "range": {
                                    "ts": {
                                        "gte": int(start.timestamp() * 1000),
                                        "lt": int(end.timestamp() * 1000),
                                    }
                                }
                            },
                            {"term": {"rating": "down"}},
                        ]
                    }
                },
                size=1000,
                source=["session_id", "ts"],
            )
        except Exception as exc:
            logger.warning(
                "feedback sample query failed: %s",
                exc,
                extra={"event": "eval_feedback_query_fail"},
            )
            return {}
        sessions: Dict[str, datetime] = {}
        for hit in (response.get("hits") or {}).get("hits") or []:
            source = hit.get("_source") or {}
            session_id = source.get("session_id")
            if not session_id:
                continue
            ts = source.get("ts")
            moment = (
                datetime.fromtimestamp(ts / 1000.0) if ts else start
            )
            previous = sessions.get(session_id)
            if previous is None or moment > previous:
                sessions[session_id] = moment
        return sessions

    # ---------------- 业务库（随机层）----------------

    def load_sessions(
        self, start: datetime, end: datetime
    ) -> Dict[str, Dict[str, Any]]:
        """窗口内会话 → 问答与元数据（只读）。"""
        with self.engine.connect() as connection:
            rows = connection.execute(
                _MESSAGES_SQL, {"start": start, "end": end}
            ).mappings().all()
        sessions: Dict[str, Dict[str, Any]] = {}
        for row in rows:
            item = sessions.setdefault(
                row["session_id"],
                {
                    "user_id": row["user_id"],
                    "question": "",
                    "answer": "",
                    "created_at": None,
                },
            )
            if int(row["type"]) == 0:
                item["question"] = row["content"] or ""
            else:
                item["answer"] = row["content"] or ""
                item["created_at"] = row["create_time"]
        return sessions

    def load_evidence(
        self, session_ids: List[str]
    ) -> Dict[str, Dict[str, Any]]:
        """会话轮次证据（取每会话最后一轮）。"""
        if not session_ids:
            return {}
        with self.engine.connect() as connection:
            rows = connection.execute(
                _EVIDENCE_SQL, {"session_ids": session_ids}
            ).mappings().all()
        evidence: Dict[str, Dict[str, Any]] = {}
        for row in rows:
            tools = row["tool_names"] or ""
            evidence[row["session_id"]] = {
                "agent": row["agent"],
                "intent_kind": row["intent_kind"],
                "tool_names": [t for t in tools.split(",") if t],
                "source_count": int(row["source_count"] or 0),
                "kb_no_hit": bool(row["kb_no_hit"]),
            }
        return evidence

    # ---------------- 采样编排 ----------------

    def sample(
        self, eval_date: date, limit: int
    ) -> Tuple[List[SessionSample], bool]:
        """采样会话（差评优先 + 随机补齐）；返回（样本, 是否因上限截断）。"""
        start, end = self.window(eval_date)
        sessions = self.load_sessions(start, end)
        # 仅保留有 Agent 回复的会话（无可评测内容 → 不采样）
        candidates = {
            session_id: item
            for session_id, item in sessions.items()
            if item.get("answer")
        }
        feedback = self.feedback_down_sessions(start, end)
        feedback_ids = [
            session_id
            for session_id in sorted(
                feedback, key=lambda sid: feedback[sid], reverse=True
            )
            if session_id in candidates
        ]
        ratio = max(0.0, min(1.0, self.feedback_weight_ratio))
        feedback_quota = min(len(feedback_ids), int(limit * ratio))
        picked: List[str] = feedback_ids[:feedback_quota]

        random_ids = [
            session_id
            for session_id in candidates
            if session_id not in feedback_ids
        ]
        random.shuffle(random_ids)
        picked.extend(random_ids[: max(0, limit - len(picked))])

        truncated = len(picked) >= limit and (
            len(feedback_ids) > feedback_quota
            or len(random_ids) > max(0, limit - len(picked))
        )
        picked = picked[:limit]
        evidence = self.load_evidence(picked)

        samples: List[SessionSample] = []
        for session_id in picked:
            item = candidates[session_id]
            meta = evidence.get(session_id, {})
            samples.append(
                SessionSample(
                    session_id=session_id,
                    user_id=str(item.get("user_id") or ""),
                    question=item.get("question") or "",
                    answer=item.get("answer") or "",
                    sample_source=(
                        SAMPLE_FEEDBACK_DOWN
                        if session_id in feedback
                        else SAMPLE_RANDOM
                    ),
                    intent_kind=meta.get("intent_kind"),
                    agent=meta.get("agent"),
                    tool_names=list(meta.get("tool_names") or []),
                    source_count=int(meta.get("source_count") or 0),
                    kb_no_hit=bool(meta.get("kb_no_hit")),
                    created_at=item.get("created_at"),
                    feedback_id=None,
                )
            )
        return samples, truncated
