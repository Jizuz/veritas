"""评测结论落库（监控域 mon-eval-*，本应用是**唯一写入方**）。

- 字段**白名单**硬编码：与 veritas `EventIndexBootstrap` 登记字段逐字一致；
- `_id = {eval_date}:{session_id}` → 同日重跑覆盖（幂等）；
- 合规：只写分数/状态/依据摘要——**不含**会话原文与检索原文。
"""

import logging
from datetime import datetime, timezone
from typing import Any, Dict, Optional

from offline_evaluator.models import (
    DIM_ACCURACY,
    DIM_EXPLAINABILITY,
    DIM_GOAL_DEVIATION,
    DIM_HALLUCINATION,
    DIM_TOOL_SELECTION,
    EvalOutcome,
)

logger = logging.getLogger("evaluator.writer")

# 文档字段白名单（顺序即写入顺序，便于人工核对）
DOC_FIELDS = (
    "ts",
    "event",
    "app",
    "eval_date",
    "session_id",
    "user_hash",
    "intent_kind",
    "agent",
    "sample_source",
    "judge_model",
    "judge_prompt_version",
    "status",
    "accuracy_score",
    "hallucination_ratio",
    "explainability_passed",
    "goal_deviated",
    "tool_selection_correct",
    "retrieval_mode",
    "dimension_status",
    "reasons",
    "duration_ms",
)

EVENT_NAME = "eval_result"
APP_NAME = "offline-evaluator"


class EvalWriter:
    """评测结论写入器。"""

    def __init__(self, es_client: Any, index_prefix: str = "mon-eval"):
        self.es_client = es_client
        self.index_prefix = index_prefix

    def index_name(self, when: Optional[datetime] = None) -> str:
        """按日滚动索引名（mon-eval-YYYY.MM.DD）。"""
        moment = when or datetime.now()
        return "%s-%s" % (self.index_prefix, moment.strftime("%Y.%m.%d"))

    def build_document(self, outcome: EvalOutcome) -> Dict[str, Any]:
        """构造评测文档（白名单字段）。"""
        dimensions = outcome.dimensions
        status_map = {
            name: item.status for name, item in dimensions.items()
            if not name.startswith("_")
        }
        reasons = {
            name: item.reason
            for name, item in dimensions.items()
            if not name.startswith("_") and item.reason
        }
        retrieval_mode = outcome.retrieval_mode
        retrieval_outcome = dimensions.get("_retrieval_mode")
        if retrieval_outcome is not None and retrieval_outcome.reason:
            retrieval_mode = retrieval_outcome.reason

        document = {
            "ts": int(datetime.now(timezone.utc).timestamp() * 1000),
            "event": EVENT_NAME,
            "app": APP_NAME,
            "eval_date": outcome.eval_date,
            "session_id": outcome.session_id,
            "user_hash": outcome.user_hash,
            "intent_kind": outcome.intent_kind,
            "agent": outcome.agent,
            "sample_source": outcome.sample_source,
            "judge_model": outcome.judge_model,
            "judge_prompt_version": outcome.judge_prompt_version,
            "status": outcome.status,
            "accuracy_score": outcome.value_of(DIM_ACCURACY),
            "hallucination_ratio": outcome.value_of(DIM_HALLUCINATION),
            "explainability_passed": outcome.passed_of(DIM_EXPLAINABILITY),
            "goal_deviated": outcome.passed_of(DIM_GOAL_DEVIATION),
            "tool_selection_correct": outcome.passed_of(DIM_TOOL_SELECTION),
            "retrieval_mode": retrieval_mode,
            "dimension_status": ",".join(
                "%s=%s" % (name, status) for name, status in sorted(status_map.items())
            ),
            "reasons": ",".join(
                "%s:%s" % (name, reasons[name]) for name in sorted(reasons)
            ),
            "duration_ms": outcome.duration_ms,
        }
        # 白名单收敛（防后续新增字段误入监控域）
        return {key: document[key] for key in DOC_FIELDS}

    def write(self, outcome: EvalOutcome) -> bool:
        """写入一条评测结论（失败只记日志，返回是否成功）。"""
        try:
            document = self.build_document(outcome)
            self.es_client.index(
                index=self.index_name(),
                id=outcome.doc_id,
                document=document,
            )
            return True
        except Exception as exc:
            logger.error(
                "eval write failed: %s",
                exc,
                extra={
                    "event": "eval_write_fail",
                    "session_id": outcome.session_id,
                },
            )
            return False
