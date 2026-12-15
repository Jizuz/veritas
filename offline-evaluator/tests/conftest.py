"""测试夹具：内存 sqlite（业务库只读镜像）+ 假 ES / 假 LLM / 假检索。"""

import sys
from datetime import datetime, timedelta
from pathlib import Path

import pytest
from sqlalchemy import create_engine, text
from sqlalchemy.pool import StaticPool

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from offline_evaluator.llm import LlmReply  # noqa: E402


@pytest.fixture
def engine():
    """内存 sqlite（session / session_message / session_evidence 三表）。"""
    engine = create_engine(
        "sqlite:///:memory:",
        connect_args={"check_same_thread": False},
        poolclass=StaticPool,
    )
    with engine.begin() as connection:
        connection.execute(
            text(
                """
                CREATE TABLE session (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id VARCHAR(64) NOT NULL UNIQUE,
                    user_id VARCHAR(64) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    create_time DATETIME NOT NULL,
                    last_active_time DATETIME NOT NULL,
                    close_time DATETIME
                )
                """
            )
        )
        connection.execute(
            text(
                """
                CREATE TABLE session_message (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id VARCHAR(64) NOT NULL,
                    type INTEGER,
                    content TEXT,
                    create_time DATETIME NOT NULL
                )
                """
            )
        )
        connection.execute(
            text(
                """
                CREATE TABLE session_evidence (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id VARCHAR(64) NOT NULL,
                    turn_index INTEGER NOT NULL,
                    agent VARCHAR(32) NOT NULL,
                    intent_kind VARCHAR(16),
                    tool_names VARCHAR(255),
                    source_count INTEGER NOT NULL DEFAULT 0,
                    kb_no_hit BOOLEAN NOT NULL DEFAULT 0,
                    trace_id VARCHAR(64),
                    duration_ms INTEGER,
                    create_time DATETIME NOT NULL,
                    update_time DATETIME NOT NULL
                )
                """
            )
        )
    yield engine
    engine.dispose()


@pytest.fixture
def seeded(engine):
    """写入两条会话：一条差评（教育科普）、一条普通（闲聊）。"""
    base = datetime(2026, 12, 14, 10, 0, 0)
    with engine.begin() as connection:
        for index, (session_id, question, answer, agent, intent) in enumerate(
            [
                ("sid-a", "高血压要忌口吗", "建议低盐饮食。", "education_agent", "education"),
                ("sid-b", "你好", "您好，很高兴为您服务。", "chat_agent", "chat"),
            ]
        ):
            connection.execute(
                text(
                    "INSERT INTO session (session_id, user_id, status, create_time,"
                    " last_active_time) VALUES (:sid, :uid, 'active', :ct, :ct)"
                ),
                {"sid": session_id, "uid": str(10 + index), "ct": base},
            )
            connection.execute(
                text(
                    "INSERT INTO session_message (session_id, type, content, create_time)"
                    " VALUES (:sid, 0, :q, :ct)"
                ),
                {"sid": session_id, "q": question, "ct": base},
            )
            connection.execute(
                text(
                    "INSERT INTO session_message (session_id, type, content, create_time)"
                    " VALUES (:sid, 1, :a, :ct2)"
                ),
                {"sid": session_id, "a": answer, "ct2": base + timedelta(minutes=1)},
            )
            connection.execute(
                text(
                    "INSERT INTO session_evidence (session_id, turn_index, agent,"
                    " intent_kind, tool_names, source_count, kb_no_hit, create_time,"
                    " update_time) VALUES (:sid, 1, :agent, :intent, :tools, :sc,"
                    " 0, :ct, :ct)"
                ),
                {
                    "sid": session_id,
                    "agent": agent,
                    "intent": intent,
                    "tools": (
                        "search_knowledge_base"
                        if agent == "education_agent"
                        else None
                    ),
                    "sc": 2 if agent == "education_agent" else 0,
                    "ct": base,
                },
            )
    return engine


class FakeEsClient:
    """假 ES 客户端（记录查询与写入）。"""

    def __init__(self, feedback_sessions=None):
        self.docs = []
        self.queries = []
        self.feedback_sessions = feedback_sessions or []
        self.fail_write = False

    def search(self, index=None, query=None, size=None, source=None):
        """检索：只对反馈域返回差评会话，其余返回空。"""
        self.queries.append({"index": index, "query": query})
        hits = []
        if index and index.startswith("mon-feedback"):
            for session_id in self.feedback_sessions:
                hits.append(
                    {
                        "_source": {
                            "session_id": session_id,
                            "ts": int(
                                datetime(2026, 12, 14, 11, 0).timestamp() * 1000
                            ),
                        }
                    }
                )
        return {"hits": {"hits": hits, "total": {"value": len(hits)}}}

    def index(self, index=None, id=None, document=None):  # noqa: A002
        """写入（覆盖写）。"""
        if self.fail_write:
            raise RuntimeError("es down")
        self.docs.append((index, id, document))
        return {"result": "created"}


class FakeLlm:
    """假判定模型（按 prompt 内容返回预置 JSON）。"""

    def __init__(self, responses=None):
        self.responses = responses or {}
        self.call_count = 0
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.calls = []

    async def complete(self, system_prompt, user_prompt):
        """返回预置响应（按 prompt 关键字匹配）。"""
        self.call_count += 1
        self.calls.append((system_prompt, user_prompt))
        for keyword, payload in self.responses.items():
            if keyword in system_prompt:
                if isinstance(payload, Exception):
                    return None
                return LlmReply(content=payload)
        return LlmReply(content="{}")

    async def aclose(self):
        """无连接。"""
        return None


class FakeSources:
    """假检索来源。"""

    def __init__(self, available=True, chunks=None):
        self.available = available
        self.chunks = chunks or []
        self.queries = []

    async def retrieve(self, query):
        """返回预置检索结果。"""
        self.queries.append(query)
        if not self.available:
            from offline_evaluator.sources import RetrievalResult

            return RetrievalResult(mode="unavailable")
        from offline_evaluator.sources import RetrievalResult, RetrievedSource

        return RetrievalResult(
            mode="recheck",
            chunks=[
                RetrievedSource(
                    chunk_id="c1",
                    doc_id="d1",
                    content="高血压患者应限制钠盐摄入。",
                    heading_path="心血管/高血压",
                )
            ],
        )

    async def aclose(self):
        """无连接。"""
        return None
