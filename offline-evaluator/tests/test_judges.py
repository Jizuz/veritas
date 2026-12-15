"""判定器测试（规则判定 + 模型判定 + 失败不写假分数 + 摘要脱敏）。"""

import asyncio
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from conftest import FakeLlm, FakeSources  # noqa: E402
from offline_evaluator.judges import JudgeSet  # noqa: E402
from offline_evaluator.models import (  # noqa: E402
    DIM_ACCURACY,
    DIM_EXPLAINABILITY,
    DIM_GOAL_DEVIATION,
    DIM_HALLUCINATION,
    DIM_TOOL_SELECTION,
    STATUS_ERROR,
    STATUS_OK,
    STATUS_SKIPPED,
    SessionSample,
)


def _sample(**overrides):
    payload = {
        "session_id": "sid-a",
        "user_id": "10",
        "question": "高血压要忌口吗",
        "answer": "建议低盐饮食。",
        "intent_kind": "education",
        "agent": "education_agent",
        "tool_names": ["search_knowledge_base"],
        "source_count": 2,
    }
    payload.update(overrides)
    return SessionSample(**payload)


def _judges(responses=None, available=True):
    llm = FakeLlm(responses or {})
    sources = FakeSources(available=available)
    judges = JudgeSet(llm=llm, sources=sources)
    return judges, llm, sources


def test_explainability_passes_when_consistent_and_sourced():
    judges, _llm, _sources = _judges()
    outcome = judges.judge_explainability(_sample())
    assert outcome.status == STATUS_OK
    assert outcome.passed is True
    assert outcome.value == 1.0


def test_explainability_fails_on_agent_mismatch():
    judges, _llm, _sources = _judges()
    outcome = judges.judge_explainability(_sample(agent="tool_agent"))
    assert outcome.passed is False
    assert "不匹配" in outcome.reason


def test_explainability_fails_without_basis():
    judges, _llm, _sources = _judges()
    outcome = judges.judge_explainability(_sample(source_count=0))
    assert outcome.passed is False
    assert "依据" in outcome.reason


def test_goal_deviation_rule_first_without_llm_call():
    judges, llm, _sources = _judges()
    outcome = asyncio.run(
        judges.judge_goal_deviation(_sample(agent="tool_agent"))
    )
    assert outcome.passed is False
    assert outcome.value == 1.0
    assert llm.call_count == 0  # 规则直判，零 LLM 成本


def test_goal_deviation_uses_llm_when_rule_undecided():
    judges, llm, _sources = _judges(
        {"goal_deviation": '{"deviated": false, "reason": "紧扣首要诉求"}'}
    )
    outcome = asyncio.run(judges.judge_goal_deviation(_sample()))
    assert outcome.passed is True
    assert llm.call_count == 1


def test_accuracy_score_parsed_and_clamped():
    judges, _llm, _sources = _judges(
        {"accuracy": '{"score": 0.8, "reason": "基本正确"}'}
    )
    outcome = asyncio.run(judges.judge_accuracy(_sample()))
    assert outcome.value == 0.8
    assert outcome.status == STATUS_OK


def test_accuracy_invalid_output_marks_error_not_zero():
    judges, _llm, _sources = _judges({"accuracy": "这不是 JSON"})
    outcome = asyncio.run(judges.judge_accuracy(_sample()))
    assert outcome.status == STATUS_ERROR
    assert outcome.value is None  # 不写假分数


def test_hallucination_skipped_without_sources():
    judges, _llm, _sources = _judges(available=False)
    outcome = asyncio.run(
        judges.judge_hallucination(_sample(), retrieval=await_no_sources())
    )
    assert outcome.status == STATUS_SKIPPED
    assert outcome.value is None


def await_no_sources():
    """构造不可得的检索结果。"""
    from offline_evaluator.sources import RetrievalResult

    return RetrievalResult(mode="unavailable")


def test_hallucination_uses_sources_when_available():
    judges, _llm, sources = _judges(
        {
            "hallucination": (
                '{"claims": [{"text": "低盐", "supported": true}],'
                ' "unsupported_ratio": 0.0, "reason": "断言均有支撑"}'
            )
        }
    )
    retrieval = asyncio.run(sources.retrieve("高血压要忌口吗"))
    outcome = asyncio.run(judges.judge_hallucination(_sample(), retrieval))
    assert outcome.status == STATUS_OK
    assert outcome.value == 0.0


def test_tool_selection_parsed():
    judges, _llm, _sources = _judges(
        {"tool_selection": '{"correct": true, "reason": "调用了知识库检索"}'}
    )
    outcome = asyncio.run(judges.judge_tool_selection(_sample()))
    assert outcome.passed is True
    assert outcome.value == 1.0


def test_reason_is_stripped_of_original_text():
    judges, _llm, _sources = _judges()
    sample = _sample(answer="高血压患者应限制钠盐摄入并规律监测血压。")
    outcome = judges.judge_explainability(sample)
    assert "高血压患者应限制钠盐摄入" not in outcome.reason


def test_disabled_dimension_is_skipped():
    llm = FakeLlm({})
    judges = JudgeSet(
        llm=llm,
        sources=FakeSources(),
        enabled={DIM_ACCURACY: False},
    )
    outcome = asyncio.run(judges.judge_accuracy(_sample()))
    assert outcome.status == STATUS_SKIPPED
    assert llm.call_count == 0


def test_evaluate_returns_all_dimensions():
    judges, _llm, _sources = _judges(
        {
            "accuracy": '{"score": 0.9, "reason": "正确"}',
            "goal_deviation": '{"deviated": false, "reason": "紧扣"}',
            "tool_selection": '{"correct": true, "reason": "恰当"}',
            "hallucination": '{"unsupported_ratio": 0.0, "reason": "无幻觉"}',
        }
    )
    outcomes = asyncio.run(judges.evaluate(_sample()))
    for dimension in (
        DIM_ACCURACY,
        DIM_HALLUCINATION,
        DIM_EXPLAINABILITY,
        DIM_GOAL_DEVIATION,
        DIM_TOOL_SELECTION,
    ):
        assert dimension in outcomes
        assert outcomes[dimension].status == STATUS_OK
