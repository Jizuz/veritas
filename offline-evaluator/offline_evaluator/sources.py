"""检索来源获取（HolaRAG 重检）——供幻觉判定对齐"检索原文"。

口径说明（design §9.2 + proposal 待确认问题 1）：
会话表**不存**当轮检索片段 → 只能"按原问题重检"。知识库更新后重检结果可能与
当轮不同（可复现性受限）→ 文档记 `retrieval_mode=recheck` 显式标注；
重检不可用 → `retrieval_mode=unavailable`，幻觉维度**跳过**（不臆断）。

合规：检索原文只在进程内存内用于断言对齐，**不落盘、不入库、不进评测文档**。
"""

import logging
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import httpx

logger = logging.getLogger("evaluator.sources")

MODE_RECHECK = "recheck"
MODE_UNAVAILABLE = "unavailable"
MODE_NOT_NEEDED = "not_needed"


@dataclass
class RetrievedSource:
    """一条检索命中（正文仅内存内使用）。"""

    chunk_id: str = ""
    doc_id: str = ""
    content: str = ""
    heading_path: str = ""
    score: float = 0.0


@dataclass
class RetrievalResult:
    """检索结果容器。"""

    mode: str = MODE_NOT_NEEDED
    chunks: List[RetrievedSource] = field(default_factory=list)
    degraded: bool = False

    @property
    def available(self) -> bool:
        """是否取得可用原文。"""
        return self.mode == MODE_RECHECK and bool(self.chunks)

    def as_context(self) -> str:
        """拼成判定上下文（带来源标识，便于模型对齐）。"""
        blocks = []
        for index, chunk in enumerate(self.chunks, start=1):
            blocks.append(
                "[来源%d] %s\n%s"
                % (index, chunk.heading_path or chunk.doc_id, chunk.content)
            )
        return "\n\n".join(blocks)


class SourceProvider:
    """HolaRAG 检索来源提供方。"""

    def __init__(
        self,
        base_url: str,
        retrieve_path: str = "/api/v1/retrieve",
        app_id: str = "offline-evaluator",
        top_k: int = 3,
        timeout: float = 10.0,
        client: Optional[httpx.AsyncClient] = None,
    ):
        self.base_url = base_url.rstrip("/")
        self.retrieve_path = retrieve_path
        self.app_id = app_id
        self.top_k = top_k
        self.timeout = timeout
        self._client = client

    def _ensure_client(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=self.timeout)
        return self._client

    def _headers(self) -> Dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.app_id:
            headers["X-App-Id"] = self.app_id
        return headers

    async def retrieve(self, query: str) -> RetrievalResult:
        """按原问题重检（失败/无配置 → unavailable，不抛异常）。"""
        if not self.base_url or not query.strip():
            return RetrievalResult(mode=MODE_UNAVAILABLE)
        payload = {"query": query, "topK": self.top_k}
        url = "%s%s" % (self.base_url, self.retrieve_path)
        try:
            client = self._ensure_client()
            response = await client.post(
                url, json=payload, headers=self._headers()
            )
            response.raise_for_status()
            data: Dict[str, Any] = response.json()
        except Exception as exc:
            logger.warning(
                "rag retrieve failed: %s",
                exc,
                extra={"event": "eval_rag_fail"},
            )
            return RetrievalResult(mode=MODE_UNAVAILABLE)

        chunks = []
        for item in data.get("chunks") or []:
            chunks.append(
                RetrievedSource(
                    chunk_id=str(item.get("chunkId") or ""),
                    doc_id=str(item.get("docId") or ""),
                    content=str(item.get("content") or ""),
                    heading_path=str(item.get("headingPath") or ""),
                    score=float(item.get("score") or 0.0),
                )
            )
        if not chunks:
            return RetrievalResult(mode=MODE_UNAVAILABLE)
        return RetrievalResult(
            mode=MODE_RECHECK,
            chunks=chunks,
            degraded=bool(data.get("degraded")),
        )

    async def aclose(self) -> None:
        """关闭底层连接。"""
        if self._client is not None:
            await self._client.aclose()
            self._client = None
