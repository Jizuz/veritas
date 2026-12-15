"""跨语契约对拍（mono-repo 的核心收益：字段白名单与 ES 模板登记**同 PR 可见**）。

veritas 侧 `EventIndexBootstrap` 登记的评测域字段（显式映射）
必须与本仓 `offline_evaluator/writer.py::DOC_FIELDS` **逐字一致**——
任一方改动而另一方未同步，本用例立即失败（CI 拦截口径漂移）。
"""

import re
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from offline_evaluator.writer import DOC_FIELDS  # noqa: E402

# 评测域字段的类型约定（与 veritas 侧模板登记一致）
EXPECTED_TYPES = {
    "eval_date": "keyword",
    "session_id": "keyword",
    "user_hash": "keyword",
    "intent_kind": "keyword",
    "agent": "keyword",
    "sample_source": "keyword",
    "judge_model": "keyword",
    "judge_prompt_version": "keyword",
    "status": "keyword",
    "retrieval_mode": "keyword",
    "dimension_status": "keyword",
    "reasons": "text",
    "accuracy_score": "double",
    "hallucination_ratio": "double",
    "explainability_passed": "integer",
    "goal_deviated": "integer",
    "tool_selection_correct": "integer",
    "duration_ms": "long",
}


def _repo_root() -> Path:
    """向上定位 veritas 仓库根（evaluator 是其子目录）。"""
    for parent in Path(__file__).resolve().parents:
        if (parent / "src" / "main" / "java").is_dir():
            return parent
    raise AssertionError("未找到 veritas 仓库根目录")


def _java_eval_fields() -> dict:
    """解析 EventIndexBootstrap 中登记的评测域字段（name → type）。"""
    source = (
        _repo_root()
        / "src/main/java/com/veritas/store/EventIndexBootstrap.java"
    ).read_text(encoding="utf-8")
    match = re.search(
        r"map\.put\(EventDomain\.EVAL,\s*fields\((.*?)\)\);", source, re.DOTALL
    )
    assert match, "未在 EventIndexBootstrap 中找到评测域字段登记"
    body = match.group(1)
    pairs = re.findall(r'"([a-z_]+)",\s*"([a-z]+)"', body)
    return {name: kind for name, kind in pairs}


# 事件域公共字段（veritas 模板对所有域统一登记，不在评测域字段块内）
COMMON_FIELDS = {"ts", "event", "app", "trace_id"}


def test_java_registered_fields_match_writer_whitelist():
    """veritas 登记字段 ≡ 评测文档白名单（评测域字段 + 公共字段）。"""
    java_eval = set(_java_eval_fields())
    python_fields = set(DOC_FIELDS)
    # ① veritas 登记的评测域字段，评测器必须全部写入（漏写 → 该列恒空）
    missing = sorted(java_eval - python_fields)
    assert not missing, "评测文档缺少 veritas 已登记字段: %s" % missing
    # ② 评测器写入的字段必须在 veritas 登记（否则退化为动态映射 → 类型漂移）
    extra = sorted(python_fields - java_eval - COMMON_FIELDS)
    assert not extra, "评测文档含未在 veritas 登记的字段: %s" % extra


def test_java_registered_types_match_expectations():
    """字段类型约定（数值/布尔判定字段的类型决定聚合口径）。"""
    java_fields = _java_eval_fields()
    for name, kind in EXPECTED_TYPES.items():
        assert java_fields.get(name) == kind, (
            "字段 [%s] 类型应为 %s，实际 %s" % (name, kind, java_fields.get(name))
        )


def test_common_event_fields_registered():
    """事件域公共字段（ts/event/app/trace_id）由模板统一登记。"""
    source = (
        _repo_root()
        / "src/main/java/com/veritas/store/EventIndexBootstrap.java"
    ).read_text(encoding="utf-8")
    for field in ("ts", "event", "app", "trace_id"):
        # 模板 JSON 在 Java 文本块内构造，字段名带转义引号
        assert '\\"%s\\"' % field in source, "公共字段 [%s] 未登记" % field
