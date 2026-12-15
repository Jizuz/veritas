"""日级跑批 CLI（cron / 容器 entrypoint 调用）。

用法：
    python3 -B scripts/run_daily_eval.py                # 跑 T-1 日窗口
    python3 -B scripts/run_daily_eval.py --date 2026-12-14
    python3 -B scripts/run_daily_eval.py --sessions sid-1,sid-2 --force

退出码：0 成功（含空跑）；1 失败。
"""

import argparse
import asyncio
import sys
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from api.main import build_job  # noqa: E402
from offline_evaluator.config import get_settings  # noqa: E402


def parse_args():
    """解析命令行参数。"""
    parser = argparse.ArgumentParser(description="offline-evaluator 日级跑批")
    parser.add_argument("--date", default=None, help="评测日 YYYY-MM-DD（默认 T-1）")
    parser.add_argument("--sessions", default=None, help="指定会话（逗号分隔）")
    parser.add_argument("--force", action="store_true", help="忽略当日已评测跳过规则")
    return parser.parse_args()


async def main() -> int:
    """执行跑批。"""
    args = parse_args()
    settings = get_settings()
    job = build_job(settings)
    eval_date = date.fromisoformat(args.date) if args.date else None
    session_ids = (
        [item.strip() for item in args.sessions.split(",") if item.strip()]
        if args.sessions
        else None
    )
    report = await job.run(
        eval_date=eval_date, session_ids=session_ids, force=args.force
    )
    print(report.to_dict())
    return 0


if __name__ == "__main__":
    try:
        sys.exit(asyncio.run(main()))
    except Exception as exc:  # 失败即非零退出（交由 cron/编排感知）
        print("eval run failed: %s" % exc, file=sys.stderr)
        sys.exit(1)
