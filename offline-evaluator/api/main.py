"""offline-evaluator HTTP 接入层。

- `POST /eval/run`：手动触发（回放指定日期/会话）；
- `GET /eval/runs`：最近跑批记录；
- `GET /healthz`：健康检查（依赖可用性）；
- 日级调度：APScheduler 按 `EVAL_CRON` 触发（T+1 日窗口）。

响应统一 `{code, msg, data, trace_id}`（对齐平台接口信封惯例）。
"""

import logging
import uuid
from contextlib import asynccontextmanager
from datetime import date
from typing import Any, Dict, List, Optional

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from offline_evaluator.config import Settings, get_settings
from offline_evaluator.job import EvaluationJob
from offline_evaluator.judges import JudgeSet
from offline_evaluator.llm import LlmClient
from offline_evaluator.lock import build_lock
from offline_evaluator.sampling import Sampler
from offline_evaluator.sources import SourceProvider
from offline_evaluator.writer import EvalWriter

logger = logging.getLogger("evaluator.api")

# 最近跑批记录（内存，重启即丢——够用：跑批记录只作运维观测）
RUN_HISTORY: List[Dict[str, Any]] = []
MAX_HISTORY = 50


class RunRequest(BaseModel):
    """手动触发参数。"""

    eval_date: Optional[str] = Field(
        None, description="评测日（YYYY-MM-DD，默认 T-1）"
    )
    session_ids: Optional[List[str]] = Field(
        None, description="指定会话（不给则按采样策略自动采样）"
    )
    force: bool = Field(False, description="是否忽略当日已评测跳过规则")
    sample_size: Optional[int] = Field(None, description="覆盖最大会话数")


def _parse_date(raw: Optional[str]) -> Optional[date]:
    """解析日期（非法 → 40001）。"""
    if not raw:
        return None
    try:
        return date.fromisoformat(raw.strip())
    except ValueError as exc:
        raise HTTPException(
            status_code=400,
            detail={
                "code": 40001,
                "msg": "参数非法: 字段 [eval_date] 须为 YYYY-MM-DD",
            },
        ) from exc


def build_job(settings: Settings) -> EvaluationJob:
    """装配跑批执行体（外部依赖在此集中构造，便于替换与测试）。"""
    from sqlalchemy import create_engine

    settings.require("ES_HOST", "FEEDBACK_HASH_SALT")
    database_uri = settings.database_uri()
    if not database_uri:
        raise RuntimeError(
            "缺少业务库连接串：请配置 DATABASE_URI 或 MYSQL_HOST/MYSQL_DB"
        )
    engine = create_engine(database_uri, pool_pre_ping=True)

    es_client = None
    try:
        from elasticsearch import Elasticsearch

        es_client = Elasticsearch(
            settings.ES_HOST,
            basic_auth=(
                (settings.ES_USER, settings.ES_PASSWORD)
                if settings.ES_USER
                else None
            ),
            request_timeout=settings.ES_REQUEST_TIMEOUT_SECONDS,
        )
    except ImportError:
        logger.error(
            "elasticsearch 客户端未安装，评测结论无法落库",
            extra={"event": "eval_es_missing"},
        )

    llm = LlmClient(
        base_url=settings.LLM_PROXY_BASE_URL,
        model=settings.LLM_MODEL_CODE,
        token=settings.LLM_PROXY_TOKEN,
        service_identity=settings.LLM_SERVICE_IDENTITY,
        timeout=settings.LLM_TIMEOUT_SECONDS,
        temperature=settings.LLM_TEMPERATURE,
        max_retries=settings.LLM_MAX_RETRIES,
    )
    sources = SourceProvider(
        base_url=settings.RAG_BASE_URL,
        retrieve_path=settings.RAG_RETRIEVE_PATH,
        app_id=settings.RAG_APP_ID,
        top_k=settings.RAG_TOP_K,
        timeout=settings.RAG_TIMEOUT_SECONDS,
    )
    sampler = Sampler(
        engine=engine,
        es_client=es_client,
        feedback_index_prefix=settings.ES_FEEDBACK_INDEX_PREFIX,
        feedback_weight_ratio=settings.EVAL_FEEDBACK_WEIGHT_RATIO,
    )
    judges = JudgeSet(
        llm=llm,
        sources=sources,
        prompt_version=settings.EVAL_JUDGE_PROMPT_VERSION,
        reason_max_len=settings.EVAL_REASON_MAX_LEN,
        enabled={
            "accuracy": settings.EVAL_JUDGE_ACCURACY,
            "hallucination": settings.EVAL_JUDGE_HALLUCINATION,
            "explainability": settings.EVAL_JUDGE_EXPLAINABILITY,
            "goal_deviation": settings.EVAL_JUDGE_GOAL_DEVIATION,
            "tool_selection": settings.EVAL_JUDGE_TOOL_SELECTION,
        },
    )
    writer = EvalWriter(es_client=es_client, index_prefix=settings.ES_INDEX_PREFIX)
    run_lock = build_lock(
        settings.EVAL_LOCK_ENABLED,
        settings.EVAL_REDIS_HOST,
        settings.EVAL_REDIS_PORT,
        settings.EVAL_REDIS_PASSWORD,
    )
    return EvaluationJob(
        sampler=sampler,
        judges=judges,
        writer=writer,
        run_lock=run_lock,
        lock_key=settings.EVAL_LOCK_KEY,
        lock_ttl_seconds=settings.EVAL_LOCK_TTL_SECONDS,
        max_sessions=settings.EVAL_SAMPLE_SIZE,
        max_llm_calls=settings.EVAL_MAX_LLM_CALLS,
        session_timeout=settings.EVAL_SESSION_TIMEOUT_SECONDS,
        concurrency=settings.EVAL_MAX_CONCURRENCY,
        hash_salt=settings.FEEDBACK_HASH_SALT,
        judge_model=settings.LLM_MODEL_CODE,
        prompt_version=settings.EVAL_JUDGE_PROMPT_VERSION,
        es_client=es_client,
    )


@asynccontextmanager
async def lifespan(app: FastAPI):
    """启动装配（调度 + 跑批执行体）。"""
    settings = get_settings()
    app.state.settings = settings
    try:
        app.state.job = build_job(settings)
    except Exception as exc:
        logger.error(
            "eval job init failed: %s",
            exc,
            extra={"event": "eval_init_fail"},
        )
        app.state.job = None
    app_state_holder.job = app.state.job

    scheduler = None
    if app.state.job is not None:
        try:
            from apscheduler.schedulers.background import BackgroundScheduler
            from apscheduler.triggers.cron import CronTrigger

            scheduler = BackgroundScheduler(timezone="UTC")
            parts = settings.EVAL_CRON.split()
            trigger = CronTrigger(
                minute=parts[0],
                hour=parts[1],
                day=parts[2],
                month=parts[3],
                day_of_week=parts[4],
            )
            scheduler.add_trigger(
                trigger,
                _daily_run,
                id="daily-eval",
                max_instances=1,
                coalesce=True,
            )
            scheduler.start()
            app.state.scheduler = scheduler
            logger.info(
                "daily eval scheduler started: %s", settings.EVAL_CRON
            )
        except Exception as exc:
            logger.error(
                "eval scheduler start failed: %s",
                exc,
                extra={"event": "eval_scheduler_fail"},
            )
    yield
    if scheduler is not None:
        scheduler.shutdown(wait=False)


async def _daily_run() -> None:
    """日级跑批（T+1 日窗口）。"""
    job = getattr(app_state_holder, "job", None)
    if job is None:
        logger.error("eval job unavailable, skip daily run")
        return
    try:
        report = await job.run()
        RUN_HISTORY.insert(0, report.to_dict())
        del RUN_HISTORY[MAX_HISTORY:]
    except Exception as exc:
        logger.error(
            "daily eval run failed: %s",
            exc,
            extra={"event": "eval_daily_fail"},
        )


# 调度回调需要访问 app 状态：用模块级持有者（启动时赋值）
class _AppStateHolder:
    job: Any = None


app_state_holder = _AppStateHolder()

app = FastAPI(
    title="offline-evaluator",
    version="0.1.0",
    description="离线评测器（日级跑批）：采样会话 → 多路判定 → ES mon-eval-*",
    lifespan=lifespan,
)


@app.post("/eval/run")
async def run_eval(request: RunRequest):
    """手动触发评测（回放指定日期/会话）。"""
    # 参数校验先于就绪校验（非法参数即 40001，不被 503 掩盖）
    eval_date = _parse_date(request.eval_date)
    job = app_state_holder.job
    if job is None:
        raise HTTPException(
            status_code=503,
            detail={"code": 50001, "msg": "评测器未就绪（装配失败）"},
        )
    if request.sample_size:
        job.max_sessions = min(job.max_sessions, request.sample_size)
    try:
        report = await job.run(
            eval_date=eval_date,
            session_ids=request.session_ids,
            force=request.force,
        )
    except Exception as exc:
        logger.error(
            "manual eval run failed: %s",
            exc,
            extra={"event": "eval_manual_fail"},
        )
        raise HTTPException(
            status_code=503,
            detail={"code": 50001, "msg": "跑批失败：%s" % exc},
        ) from exc
    payload = report.to_dict()
    RUN_HISTORY.insert(0, payload)
    del RUN_HISTORY[MAX_HISTORY:]
    if report.locked_out:
        # 让位：已有跑批在执行（防成本翻倍）——不重试，等下一次窗口
        raise HTTPException(
            status_code=409,
            detail={"code": 40901, "msg": "已有跑批在执行，本次让位"},
        )
    return {"code": 0, "msg": "ok", "data": payload, "trace_id": uuid.uuid4().hex}


@app.get("/eval/runs")
async def list_runs():
    """最近跑批记录。"""
    return {
        "code": 0,
        "msg": "ok",
        "data": {"items": list(RUN_HISTORY)},
        "trace_id": uuid.uuid4().hex,
    }


@app.get("/healthz")
async def healthz():
    """健康检查（依赖可用性）。"""
    job = app_state_holder.job
    return {
        "code": 0,
        "msg": "ok",
        "data": {
            "status": "UP" if job is not None else "DOWN",
            "ready": job is not None,
        },
        "trace_id": uuid.uuid4().hex,
    }
