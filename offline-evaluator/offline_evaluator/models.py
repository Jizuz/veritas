"""领域模型（跑批与判定在进程内的数据结构）。

合规：会话原文只存在于 `SessionSample`（内存），
落库的只有 `EvalOutcome`（分数 + 状态 + 依据摘要）。
"""

from dataclasses import dataclass, field
from datetime import datetime
from typing import Any, Dict, List, Optional

# 样本来源
SAMPLE_FEEDBACK_DOWN = "feedback_down"
SAMPLE_RANDOM = "random"

# 维度状态
STATUS_OK = "ok"
STATUS_ERROR = "error"
STATUS_SKIPPED = "skipped"

# 维度名（与 veritas 慢指标注册表的值字段一一对应）
DIM_ACCURACY = "accuracy"
DIM_HALLUCINATION = "hallucination"
DIM_EXPLAINABILITY = "explainability"
DIM_GOAL_DEVIATION = "goal_deviation"
DIM_TOOL_SELECTION = "tool_selection"


@dataclass
class SessionSample:
    """一条待评测会话（原文仅在内存内流转）。"""

    session_id: str
    user_id: str
    question: str
    answer: str
    sample_source: str = SAMPLE_RANDOM
    intent_kind: Optional[str] = None
    agent: Optional[str] = None
    tool_names: List[str] = field(default_factory=list)
    source_count: int = 0
    kb_no_hit: bool = False
    created_at: Optional[datetime] = None
    feedback_id: Optional[int] = None


@dataclass
class DimensionOutcome:
    """单维度判定结论。"""

    dimension: str
    status: str = STATUS_OK
    value: Optional[float] = None
    passed: Optional[bool] = None
    reason: str = ""


@dataclass
class EvalOutcome:
    """一条会话的完整评测结论（可落库）。"""

    eval_date: str
    session_id: str
    user_hash: str
    sample_source: str
    intent_kind: Optional[str] = None
    agent: Optional[str] = None
    judge_model: str = ""
    judge_prompt_version: str = ""
    status: str = STATUS_OK
    retrieval_mode: str = "not_needed"
    dimensions: Dict[str, DimensionOutcome] = field(default_factory=dict)
    duration_ms: int = 0

    @property
    def doc_id(self) -> str:
        """文档标识（同日同会话覆盖写 → 幂等）。"""
        return "%s:%s" % (self.eval_date, self.session_id)

    def dimension(self, name: str) -> DimensionOutcome:
        """取维度结论（缺失 → skipped）。"""
        return self.dimensions.get(
            name, DimensionOutcome(dimension=name, status=STATUS_SKIPPED)
        )

    def value_of(self, name: str) -> Optional[float]:
        """取维度数值（未完成 → None，不写假分数）。"""
        outcome = self.dimension(name)
        if outcome.status != STATUS_OK:
            return None
        return outcome.value

    def passed_of(self, name: str) -> Optional[bool]:
        """取维度是否通过（未完成 → None）。"""
        outcome = self.dimension(name)
        if outcome.status != STATUS_OK:
            return None
        return outcome.passed

    def overall_status(self) -> str:
        """整体状态：全完成 ok / 部分完成 partial / 全失败 error。"""
        if not self.dimensions:
            return STATUS_ERROR
        statuses = {item.status for item in self.dimensions.values()}
        if statuses == {STATUS_OK}:
            return STATUS_OK
        if STATUS_OK in statuses:
            return "partial"
        return STATUS_ERROR


@dataclass
class RunReport:
    """一次跑批的汇总（写跑批记录 + 返回给调用方）。"""

    run_id: str
    eval_date: str
    sampled: int = 0
    evaluated: int = 0
    skipped: int = 0
    failed: int = 0
    truncated: bool = False
    truncated_reason: str = ""
    locked_out: bool = False
    llm_calls: int = 0
    doc_ids: List[str] = field(default_factory=list)
    started_at: Optional[datetime] = None
    finished_at: Optional[datetime] = None

    def to_dict(self) -> Dict[str, Any]:
        """可序列化字典。"""
        return {
            "run_id": self.run_id,
            "eval_date": self.eval_date,
            "sampled": self.sampled,
            "evaluated": self.evaluated,
            "skipped": self.skipped,
            "failed": self.failed,
            "truncated": self.truncated,
            "truncated_reason": self.truncated_reason,
            "locked_out": self.locked_out,
            "llm_calls": self.llm_calls,
            "doc_ids": list(self.doc_ids),
        }
