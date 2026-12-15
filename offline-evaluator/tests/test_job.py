"""跑批编排测试（端到端 + 幂等跳过 + 失败语义 + 护栏）。"""

import asyncio
import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from conftest import FakeEsClient, FakeLlm, FakeSources  # noqa: E402
from offline_evaluator.job import EvaluationJob  # noqa: E402
from offline_evaluator.judges import JudgeSet  # noqa: E402
from offline_evaluator.sampling import Sampler  # noqa: E402
from offline_evaluator.writer import EvalWriter  # noqa: E402

EVAL_DATE = date(2026, 12, 14)

_RESPONSES = {
    "accuracy": '{"score": 0.85, "reason": "基本正确"}',
    "goal_deviation": '{"deviated": false, "reason": "紧扣首要诉求"}',
    "tool_selection": '{"correct": true, "reason": "调用恰当"}',
    "hallucination": '{"unsupported_ratio": 0.0, "reason": "无无支撑断言"}',
}


def _job(seeded, es_client, responses=None, **kwargs):
    llm = FakeLlm(responses if responses is not None else _RESPONSES)
    judges = JudgeSet(llm=llm, sources=FakeSources())
    sampler = Sampler(engine=seeded, es_client=es_client)
    writer = EvalWriter(es_client=es_client)
    defaults = dict(
        max_sessions=10,
        max_llm_calls=100,
        session_timeout=30.0,
        concurrency=2,
        hash_salt="test-salt",
        judge_model="med-chat",
        prompt_version="v1",
        es_client=es_client,
    )
    defaults.update(kwargs)
    return EvaluationJob(
        sampler=sampler, judges=judges, writer=writer, **defaults
    )


def test_run_produces_documents_and_report(seeded):
    client = FakeEsClient(feedback_sessions=["sid-a"])
    job = _job(seeded, client)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.sampled == 2
    assert report.evaluated == 2
    assert report.failed == 0
    assert len(report.doc_ids) == 2
    assert len(client.docs) == 2
    document = client.docs[0][2]
    assert document["eval_date"] == "2026-12-14"
    assert document["judge_prompt_version"] == "v1"
    assert document["status"] == "ok"


def test_documents_contain_no_raw_content(seeded):
    client = FakeEsClient()
    job = _job(seeded, client)

    asyncio.run(job.run(eval_date=EVAL_DATE))

    for _index, _doc_id, document in client.docs:
        assert "高血压要忌口吗" not in str(document)
        assert "建议低盐饮食" not in str(document)


def test_sample_size_limit_truncates(seeded):
    client = FakeEsClient()
    job = _job(seeded, client, max_sessions=1)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.sampled == 1
    assert report.evaluated == 1


def test_llm_call_budget_marks_truncated(seeded):
    client = FakeEsClient()
    job = _job(seeded, client, max_llm_calls=0)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.truncated is True
    assert "调用数" in report.truncated_reason


def test_dimension_failure_yields_partial_status(seeded):
    client = FakeEsClient()
    responses = dict(_RESPONSES)
    responses["accuracy"] = "非法输出"
    job = _job(seeded, client, responses=responses)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.evaluated == 2
    document = client.docs[0][2]
    assert document["status"] == "partial"
    assert document["accuracy_score"] is None


def test_storage_failure_raises(seeded):
    client = FakeEsClient()
    client.fail_write = True
    job = _job(seeded, client)

    try:
        asyncio.run(job.run(eval_date=EVAL_DATE))
        raise AssertionError("落库失败应抛错（不产出半份数据）")
    except RuntimeError as exc:
        assert "落库失败" in str(exc)


def test_specific_sessions_only(seeded):
    client = FakeEsClient()
    job = _job(seeded, client)

    report = asyncio.run(job.run(eval_date=EVAL_DATE, session_ids=["sid-b"]))

    assert report.sampled == 1
    assert report.evaluated == 1
    assert client.docs[0][2]["session_id"] == "sid-b"


class FakeLock:
    """假跑批锁（可控制是否拿到锁）。"""

    def __init__(self, acquired=True):
        self.acquired = acquired
        self.released = 0

    async def acquire(self, key, ttl_seconds):
        """按预设返回。"""
        return self.acquired

    async def release(self, key):
        """记录释放次数。"""
        self.released += 1


def test_lock_not_acquired_yields_without_cost(seeded):
    client = FakeEsClient()
    lock = FakeLock(acquired=False)
    job = _job(seeded, client, run_lock=lock)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.locked_out is True
    assert report.evaluated == 0
    assert client.docs == []          # 未做任何判定与写入
    assert lock.released == 0          # 未拿到锁不释放


def test_lock_acquired_and_released(seeded):
    client = FakeEsClient()
    lock = FakeLock(acquired=True)
    job = _job(seeded, client, run_lock=lock)

    report = asyncio.run(job.run(eval_date=EVAL_DATE))

    assert report.locked_out is False
    assert report.evaluated == 2
    assert lock.released == 1


def test_force_bypasses_lock(seeded):
    client = FakeEsClient()
    lock = FakeLock(acquired=False)
    job = _job(seeded, client, run_lock=lock)

    report = asyncio.run(job.run(eval_date=EVAL_DATE, force=True))

    assert report.locked_out is False
    assert report.evaluated == 2
