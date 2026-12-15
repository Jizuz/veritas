"""LLM 判定客户端（经 DubheHub llm-proxy，OpenAI 兼容）。

- 薄客户端：路由/容灾/限流/熔断/计量全在网关侧——本层只发请求；
- 计量归属：请求带服务身份头（`X-User-Id`）→ 评测调用自身进 token 计量与费用口径
  （design §9.2 自举要求）；
- 失败语义：判定失败由调用方按维度降级处理（不写假分数）。
"""

import json
import logging
import re
from dataclasses import dataclass
from typing import Any, Dict, Optional

import httpx

logger = logging.getLogger("evaluator.llm")

# 首个 JSON 对象（判定模型被要求只输出 JSON）
_JSON_BLOCK = re.compile(r"\{.*\}", re.DOTALL)


@dataclass
class LlmReply:
    """一次判定调用的结果。"""

    content: str
    prompt_tokens: int = 0
    completion_tokens: int = 0

    def json(self) -> Optional[Dict[str, Any]]:
        """解析 JSON 输出（容错：抽取首个 JSON 块；失败返回 None）。"""
        text = self.content.strip()
        if not text:
            return None
        try:
            parsed = json.loads(text)
            return parsed if isinstance(parsed, dict) else None
        except json.JSONDecodeError:
            pass
        match = _JSON_BLOCK.search(text)
        if not match:
            return None
        try:
            parsed = json.loads(match.group(0))
        except json.JSONDecodeError:
            return None
        return parsed if isinstance(parsed, dict) else None


class LlmClient:
    """llm-proxy 判定客户端。"""

    def __init__(
        self,
        base_url: str,
        model: str,
        token: str = "",
        service_identity: str = "offline-evaluator",
        timeout: float = 60.0,
        temperature: float = 0.0,
        max_retries: int = 1,
        client: Optional[httpx.AsyncClient] = None,
    ):
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.token = token
        self.service_identity = service_identity
        self.timeout = timeout
        self.temperature = temperature
        self.max_retries = max(0, max_retries)
        self._client = client
        self.call_count = 0
        self.prompt_tokens = 0
        self.completion_tokens = 0

    def _headers(self) -> Dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.token:
            headers["Authorization"] = "Bearer %s" % self.token
        if self.service_identity:
            # 计量主体：网关按此身份归属 token 成本
            headers["X-User-Id"] = self.service_identity
        return headers

    def _ensure_client(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=self.timeout)
        return self._client

    async def complete(
        self, system_prompt: str, user_prompt: str
    ) -> Optional[LlmReply]:
        """发起一次判定调用（失败返回 None——调用方按维度降级）。"""
        payload = {
            "model": self.model,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": self.temperature,
        }
        url = "%s/chat/completions" % self.base_url
        last_error: Optional[Exception] = None
        for attempt in range(self.max_retries + 1):
            try:
                client = self._ensure_client()
                response = await client.post(
                    url, json=payload, headers=self._headers()
                )
                response.raise_for_status()
                data = response.json()
                self.call_count += 1
                usage = data.get("usage") or {}
                self.prompt_tokens += int(usage.get("prompt_tokens") or 0)
                self.completion_tokens += int(
                    usage.get("completion_tokens") or 0
                )
                choices = data.get("choices") or []
                content = ""
                if choices:
                    content = (
                        choices[0].get("message") or {}
                    ).get("content") or ""
                return LlmReply(
                    content=content,
                    prompt_tokens=int(usage.get("prompt_tokens") or 0),
                    completion_tokens=int(
                        usage.get("completion_tokens") or 0
                    ),
                )
            except Exception as exc:  # 判定失败不抛给编排层
                last_error = exc
                logger.warning(
                    "llm judge call failed: %s",
                    exc,
                    extra={"event": "eval_llm_fail", "attempt": attempt},
                )
        logger.error(
            "llm judge call abandoned: %s",
            last_error,
            extra={"event": "eval_llm_abandoned"},
        )
        return None

    async def aclose(self) -> None:
        """关闭底层连接。"""
        if self._client is not None:
            await self._client.aclose()
            self._client = None
