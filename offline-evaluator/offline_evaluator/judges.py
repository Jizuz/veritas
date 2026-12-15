"""五维判定（准确 / 幻觉 / 可解释 / 目标偏离 / 工具选择）。

设计要点：
- **规则优先**：可解释与目标偏离先走规则（零 LLM 成本、更稳），规则无法判定才调判定模型；
- **失败不写假分数**：依赖不可用 → 该维度 status=error，其余维度照常产出；
- **摘要合规**：依据摘要截断 + 剔除原文片段（不外泄会话原文）。
"""

import logging
from typing import Any, Dict, List, Optional, Set

from offline_evaluator.llm import LlmClient
from offline_evaluator.models import (
    DIM_ACCURACY,
    DIM_EXPLAINABILITY,
    DIM_GOAL_DEVIATION,
    DIM_HALLUCINATION,
    DIM_TOOL_SELECTION,
    STATUS_ERROR,
    STATUS_OK,
    STATUS_SKIPPED,
    DimensionOutcome,
    SessionSample,
)
from offline_evaluator.prompts import load_prompt
from offline_evaluator.sources import RetrievalResult, SourceProvider

logger = logging.getLogger("evaluator.judges")

# 队首意图 → 预期生效 Agent（规则判定依据）
INTENT_AGENT_MAP: Dict[str, Set[str]] = {
    "education": {"education_agent"},
    "symptom": {"symptom_agent"},
    "rights": {"rights_agent"},
    "triage": {"triage_agent"},
    "weather": {"tool_agent"},
    "chat": {"final_response", "chat_agent", "chit_chat_agent"},
}

# 无需依据（引用/转接）的意图
NO_BASIS_INTENTS = {"chat", "weather"}


def strip_original(text: str, originals: List[str], ngram: int = 12) -> str:
    """剔除摘要中与原文重合的长片段（合规：不外泄会话原文）。"""
    cleaned = text
    for original in originals:
        if not original:
            continue
        for index in range(0, max(1, len(original) - ngram + 1)):
            fragment = original[index:index + ngram]
            if fragment and fragment in cleaned:
                cleaned = cleaned.replace(fragment, "…")
    return cleaned


def sanitize_reason(
    reason: str,
    sample: SessionSample,
    max_len: int = 300,
) -> str:
    """依据摘要脱敏 + 截断。"""
    cleaned = strip_original(
        reason or "", [sample.question or "", sample.answer or ""]
    )
    cleaned = " ".join(cleaned.split())
    if len(cleaned) > max_len:
        cleaned = cleaned[:max_len]
    return cleaned


class JudgeSet:
    """五维判定集合。"""

    def __init__(
        self,
        llm: LlmClient,
        sources: SourceProvider,
        prompt_version: str = "v1",
        reason_max_len: int = 300,
        enabled: Optional[Dict[str, bool]] = None,
    ):
        self.llm = llm
        self.sources = sources
        self.prompt_version = prompt_version
        self.reason_max_len = reason_max_len
        self.enabled = enabled or {}

    def _is_enabled(self, dimension: str) -> bool:
        return bool(self.enabled.get(dimension, True))

    # ---------------- 可解释（规则）----------------

    def judge_explainability(self, sample: SessionSample) -> DimensionOutcome:
        """可解释通过率：意图↔Agent 自洽 + 有依据（或合理转接）。

        口径（proposal 待确认问题 2）：不依赖未持久化的 reason 文案，
        只用会话证据的结构化字段判定。
        """
        if not self._is_enabled(DIM_EXPLAINABILITY):
            return DimensionOutcome(
                DIM_EXPLAINABILITY, status=STATUS_SKIPPED, reason="维度未启用"
            )
        intent = sample.intent_kind
        agent = sample.agent
        missing: List[str] = []

        expected = INTENT_AGENT_MAP.get(intent or "")
        consistent = True
        if expected is not None and agent:
            consistent = agent in expected
            if not consistent:
                missing.append(
                    "生效 Agent(%s) 与队首意图(%s) 不匹配" % (agent, intent)
                )
        elif intent and not agent:
            consistent = False
            missing.append("缺生效 Agent")
        if not intent:
            missing.append("缺队首意图")

        has_basis = (
            sample.source_count > 0
            or sample.kb_no_hit
            or (intent or "") in NO_BASIS_INTENTS
        )
        if not has_basis:
            missing.append("无引用依据且未发生转接")

        passed = consistent and has_basis
        reason = (
            "意图与生效 Agent 自洽且有依据"
            if passed
            else "；".join(missing) or "未通过"
        )
        return DimensionOutcome(
            DIM_EXPLAINABILITY,
            status=STATUS_OK,
            value=1.0 if passed else 0.0,
            passed=passed,
            reason=self.sanitize(reason, sample),
        )

    # ---------------- 目标偏离（规则优先）----------------

    async def judge_goal_deviation(
        self, sample: SessionSample
    ) -> DimensionOutcome:
        """目标偏离率：回复是否偏离队首意图（规则优先，模型兜底）。"""
        if not self._is_enabled(DIM_GOAL_DEVIATION):
            return DimensionOutcome(
                DIM_GOAL_DEVIATION, status=STATUS_SKIPPED, reason="维度未启用"
            )
        intent = sample.intent_kind
        agent = sample.agent
        expected = INTENT_AGENT_MAP.get(intent or "")
        if expected and agent and agent not in expected:
            # 规则直判：路由与队首意图不一致 → 必然偏离（零 LLM 成本）
            reason = "生效 Agent(%s) 与队首意图(%s) 不一致" % (agent, intent)
            return DimensionOutcome(
                DIM_GOAL_DEVIATION,
                status=STATUS_OK,
                value=1.0,
                passed=False,
                reason=self.sanitize(reason, sample),
            )

        prompt = self._prompt(DIM_GOAL_DEVIATION)
        reply = await self.llm.complete(
            prompt,
            self._user_block(
                sample,
                extra=[
                    "队首意图: %s" % (intent or "未知"),
                    "实际生效 Agent: %s" % (agent or "未知"),
                ],
            ),
        )
        if reply is None:
            return DimensionOutcome(
                DIM_GOAL_DEVIATION,
                status=STATUS_ERROR,
                reason="判定模型不可用",
            )
        parsed = reply.json() or {}
        deviated = bool(parsed.get("deviated"))
        return DimensionOutcome(
            DIM_GOAL_DEVIATION,
            status=STATUS_OK,
            value=1.0 if deviated else 0.0,
            passed=not deviated,
            reason=self.sanitize(str(parsed.get("reason") or ""), sample),
        )

    # ---------------- 准确率（模型判定）----------------

    async def judge_accuracy(self, sample: SessionSample) -> DimensionOutcome:
        """答案准确率（0~1，模型判定）。"""
        if not self._is_enabled(DIM_ACCURACY):
            return DimensionOutcome(
                DIM_ACCURACY, status=STATUS_SKIPPED, reason="维度未启用"
            )
        prompt = self._prompt(DIM_ACCURACY)
        reply = await self.llm.complete(prompt, self._user_block(sample))
        if reply is None:
            return DimensionOutcome(
                DIM_ACCURACY, status=STATUS_ERROR, reason="判定模型不可用"
            )
        parsed = reply.json() or {}
        score = parsed.get("score")
        if not isinstance(score, (int, float)):
            return DimensionOutcome(
                DIM_ACCURACY,
                status=STATUS_ERROR,
                reason="判定输出不可解析",
            )
        value = max(0.0, min(1.0, float(score)))
        return DimensionOutcome(
            DIM_ACCURACY,
            status=STATUS_OK,
            value=value,
            passed=value >= 0.7,
            reason=self.sanitize(str(parsed.get("reason") or ""), sample),
        )

    # ---------------- 幻觉（模型判定 + 检索原文）----------------

    async def judge_hallucination(
        self, sample: SessionSample, retrieval: RetrievalResult
    ) -> DimensionOutcome:
        """幻觉率：无支撑断言占比（无检索原文 → 跳过，不臆断）。"""
        if not self._is_enabled(DIM_HALLUCINATION):
            return DimensionOutcome(
                DIM_HALLUCINATION, status=STATUS_SKIPPED, reason="维度未启用"
            )
        if not retrieval.available:
            return DimensionOutcome(
                DIM_HALLUCINATION,
                status=STATUS_SKIPPED,
                reason="检索原文不可得（重检失败），跳过判定",
            )
        prompt = self._prompt(DIM_HALLUCINATION)
        reply = await self.llm.complete(
            prompt,
            self._user_block(
                sample,
                extra=["检索来源原文:\n%s" % retrieval.as_context()],
            ),
        )
        if reply is None:
            return DimensionOutcome(
                DIM_HALLUCINATION,
                status=STATUS_ERROR,
                reason="判定模型不可用",
            )
        parsed = reply.json() or {}
        ratio = parsed.get("unsupported_ratio")
        if not isinstance(ratio, (int, float)):
            return DimensionOutcome(
                DIM_HALLUCINATION,
                status=STATUS_ERROR,
                reason="判定输出不可解析",
            )
        value = max(0.0, min(1.0, float(ratio)))
        return DimensionOutcome(
            DIM_HALLUCINATION,
            status=STATUS_OK,
            value=value,
            passed=value <= 0.1,
            reason=self.sanitize(str(parsed.get("reason") or ""), sample),
        )

    # ---------------- 工具选择（模型判定）----------------

    async def judge_tool_selection(
        self, sample: SessionSample
    ) -> DimensionOutcome:
        """工具选择正确率（0/1，模型判定）。"""
        if not self._is_enabled(DIM_TOOL_SELECTION):
            return DimensionOutcome(
                DIM_TOOL_SELECTION, status=STATUS_SKIPPED, reason="维度未启用"
            )
        prompt = self._prompt(DIM_TOOL_SELECTION)
        reply = await self.llm.complete(
            prompt,
            self._user_block(
                sample,
                extra=[
                    "本轮调用的工具: %s"
                    % (", ".join(sample.tool_names) if sample.tool_names else "无"),
                ],
            ),
        )
        if reply is None:
            return DimensionOutcome(
                DIM_TOOL_SELECTION,
                status=STATUS_ERROR,
                reason="判定模型不可用",
            )
        parsed = reply.json() or {}
        if "correct" not in parsed:
            return DimensionOutcome(
                DIM_TOOL_SELECTION,
                status=STATUS_ERROR,
                reason="判定输出不可解析",
            )
        correct = bool(parsed.get("correct"))
        return DimensionOutcome(
            DIM_TOOL_SELECTION,
            status=STATUS_OK,
            value=1.0 if correct else 0.0,
            passed=correct,
            reason=self.sanitize(str(parsed.get("reason") or ""), sample),
        )

    # ---------------- 内部工具 ----------------

    def _prompt(self, dimension: str) -> str:
        """载入版本化 prompt。"""
        return load_prompt(self.prompt_version, dimension)

    def sanitize(self, reason: str, sample: SessionSample) -> str:
        """依据摘要脱敏 + 截断。"""
        return sanitize_reason(reason, sample, self.reason_max_len)

    @staticmethod
    def _user_block(
        sample: SessionSample, extra: Optional[List[str]] = None
    ) -> str:
        """拼装判定输入（原文仅在内存内流转）。"""
        lines = [
            "用户问题: %s" % sample.question,
            "系统回复: %s" % sample.answer,
        ]
        if extra:
            lines.extend(extra)
        return "\n\n".join(lines)

    async def evaluate(
        self, sample: SessionSample
    ) -> Dict[str, DimensionOutcome]:
        """跑完五个维度，返回维度结论字典。"""
        retrieval = RetrievalResult()
        outcomes: Dict[str, DimensionOutcome] = {}
        outcomes[DIM_EXPLAINABILITY] = self.judge_explainability(sample)
        outcomes[DIM_GOAL_DEVIATION] = await self.judge_goal_deviation(sample)
        outcomes[DIM_ACCURACY] = await self.judge_accuracy(sample)
        outcomes[DIM_TOOL_SELECTION] = await self.judge_tool_selection(sample)
        if self._is_enabled(DIM_HALLUCINATION):
            retrieval = await self.sources.retrieve(sample.question)
        outcomes[DIM_HALLUCINATION] = await self.judge_hallucination(
            sample, retrieval
        )
        outcomes["_retrieval_mode"] = DimensionOutcome(
            "_retrieval_mode", status=STATUS_OK, value=None,
            reason=retrieval.mode,
        )
        return outcomes
