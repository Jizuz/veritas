"""采样器测试（差评加权 + 随机基线 + 上限 + 去重）。"""

import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from conftest import FakeEsClient  # noqa: E402
from offline_evaluator.sampling import Sampler  # noqa: E402

EVAL_DATE = date(2026, 12, 14)


def test_feedback_sessions_sampled_first(seeded):
    client = FakeEsClient(feedback_sessions=["sid-a"])
    sampler = Sampler(engine=seeded, es_client=client, feedback_weight_ratio=0.5)

    samples, truncated = sampler.sample(EVAL_DATE, limit=10)

    assert not truncated
    assert len(samples) == 2
    by_id = {item.session_id: item for item in samples}
    assert by_id["sid-a"].sample_source == "feedback_down"
    assert by_id["sid-b"].sample_source == "random"
    assert by_id["sid-a"].intent_kind == "education"
    assert by_id["sid-a"].agent == "education_agent"
    assert by_id["sid-a"].tool_names == ["search_knowledge_base"]
    assert by_id["sid-a"].source_count == 2


def test_no_feedback_falls_back_to_random(seeded):
    client = FakeEsClient(feedback_sessions=[])
    sampler = Sampler(engine=seeded, es_client=client)

    samples, _ = sampler.sample(EVAL_DATE, limit=10)

    assert len(samples) == 2
    assert all(item.sample_source == "random" for item in samples)


def test_limit_truncates_and_dedupes(seeded):
    client = FakeEsClient(feedback_sessions=["sid-a", "sid-a"])
    sampler = Sampler(engine=seeded, es_client=client)

    samples, truncated = sampler.sample(EVAL_DATE, limit=1)

    assert len(samples) == 1
    assert truncated
    assert len({item.session_id for item in samples}) == 1


def test_es_unavailable_does_not_break_sampling(seeded):
    class BrokenEs:
        def search(self, **kwargs):
            raise RuntimeError("es down")

    sampler = Sampler(engine=seeded, es_client=BrokenEs())

    samples, _ = sampler.sample(EVAL_DATE, limit=10)

    assert len(samples) == 2
    assert all(item.sample_source == "random" for item in samples)


def test_window_covers_one_day():
    start, end = Sampler.window(EVAL_DATE)
    assert (end - start).days == 1
    assert start.date() == EVAL_DATE
