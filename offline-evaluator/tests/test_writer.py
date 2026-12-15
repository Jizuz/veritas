"""评测结论落库测试（字段白名单 + 幂等 + 无原文）。"""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from conftest import FakeEsClient  # noqa: E402
from offline_evaluator.models import (  # noqa: E402
    DIM_ACCURACY,
    DIM_EXPLAINABILITY,
    DimensionOutcome,
    EvalOutcome,
    STATUS_OK,
)
from offline_evaluator.writer import DOC_FIELDS, EvalWriter  # noqa: E402


def _outcome(**overrides):
    payload = {
        "eval_date": "2026-12-14",
        "session_id": "sid-a",
        "user_hash": "abc123",
        "sample_source": "feedback_down",
        "intent_kind": "education",
        "agent": "education_agent",
        "judge_model": "med-chat",
        "judge_prompt_version": "v1",
        "status": STATUS_OK,
        "dimensions": {
            DIM_ACCURACY: DimensionOutcome(
                DIM_ACCURACY, status=STATUS_OK, value=0.9, reason="正确"
            ),
            DIM_EXPLAINABILITY: DimensionOutcome(
                DIM_EXPLAINABILITY,
                status=STATUS_OK,
                value=1.0,
                passed=True,
                reason="自洽",
            ),
        },
        "duration_ms": 1200,
    }
    payload.update(overrides)
    return EvalOutcome(**payload)


def test_document_contains_only_whitelisted_fields():
    writer = EvalWriter(es_client=FakeEsClient())
    document = writer.build_document(_outcome())
    assert set(document) == set(DOC_FIELDS)


def test_document_never_contains_raw_content():
    writer = EvalWriter(es_client=FakeEsClient())
    document = writer.build_document(_outcome())
    assert "高血压要忌口吗" not in str(document)
    assert "建议低盐饮食" not in str(document)
    assert "content" not in document
    assert "answer" not in document


def test_numeric_fields_reflect_dimension_outcomes():
    writer = EvalWriter(es_client=FakeEsClient())
    document = writer.build_document(_outcome())
    assert document["accuracy_score"] == 0.9
    assert document["explainability_passed"] == 1
    assert document["hallucination_ratio"] is None  # 未完成 → 不写假分数


def test_doc_id_is_stable_per_day_and_session():
    writer = EvalWriter(es_client=FakeEsClient())
    outcome = _outcome()
    assert outcome.doc_id == "2026-12-14:sid-a"


def test_write_is_idempotent_by_doc_id():
    client = FakeEsClient()
    writer = EvalWriter(es_client=client)
    outcome = _outcome()
    assert writer.write(outcome) is True
    assert writer.write(outcome) is True
    ids = [item[1] for item in client.docs]
    assert ids == ["2026-12-14:sid-a", "2026-12-14:sid-a"]


def test_write_failure_is_swallowed():
    client = FakeEsClient()
    client.fail_write = True
    writer = EvalWriter(es_client=client)
    assert writer.write(_outcome()) is False


def test_index_name_is_daily_rolled():
    from datetime import datetime

    writer = EvalWriter(es_client=FakeEsClient())
    assert writer.index_name(datetime(2026, 12, 14)) == "mon-eval-2026.12.14"
