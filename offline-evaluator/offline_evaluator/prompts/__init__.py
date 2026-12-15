"""版本化 judge prompt（口径评审即冻结，design R10）。

目录约定：`evaluator/prompts/{version}/{dimension}.md`；
升级口径 = 新增版本目录 + 改 `EVAL_JUDGE_PROMPT_VERSION`（历史结论保留原版本标记）。
"""

from pathlib import Path

PROMPTS_DIR = Path(__file__).resolve().parent


def load_prompt(version: str, dimension: str) -> str:
    """载入指定版本的判定 prompt（不存在抛错——口径缺失即失败，不静默降级）。"""
    path = PROMPTS_DIR / version / ("%s.md" % dimension)
    if not path.exists():
        raise FileNotFoundError("判定 prompt 不存在: %s" % path)
    return path.read_text(encoding="utf-8")
