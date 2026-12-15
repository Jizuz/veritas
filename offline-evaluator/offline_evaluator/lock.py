"""跑批选主锁（防多副本重复执行——成本护栏的一部分，design R3）。

背景：日级跑批的**成本**随执行副本数线性增长（每次跑批数百次判定调用）。
本应用按「单副本运行」部署，但一旦扩副本或人工重复触发，成本即翻倍——
故用 Redis 短锁选主：**同一时刻只允许一个跑批在执行**。

语义：
- 拿不到锁 → 本次跑批**让位**（返回"已有跑批在执行"），不消耗判定成本；
- Redis 不可达 → **保守让位**（不做无声的双跑），除非调用方显式 force；
- 锁为 TTL 自动过期（进程崩溃不会留下永久锁）。
"""

import logging
from typing import Any, Optional, Protocol

logger = logging.getLogger("offline_evaluator.lock")


class RunLock(Protocol):
    """跑批锁契约。"""

    async def acquire(self, key: str, ttl_seconds: int) -> bool:
        """尝试拿锁（成功返回 True）。"""
        ...

    async def release(self, key: str) -> None:
        """释放锁（仅释放自己持有的）。"""
        ...


class NullRunLock:
    """不启用锁（单副本部署 / 本地调试）。"""

    async def acquire(self, key: str, ttl_seconds: int) -> bool:
        """恒成功。"""
        return True

    async def release(self, key: str) -> None:
        """空实现。"""
        return None


class RedisRunLock:
    """Redis 选主锁（SET NX EX）。"""

    def __init__(
        self,
        host: str,
        port: int = 6379,
        password: str = "",
        client: Any = None,
    ):
        self.host = host
        self.port = port
        self.password = password
        self._client = client

    def _ensure_client(self) -> Any:
        """懒加载 redis 客户端（依赖缺失 → 抛错由调用方保守处理）。"""
        if self._client is None:
            from redis.asyncio import Redis

            self._client = Redis(
                host=self.host,
                port=self.port,
                password=self.password or None,
                decode_responses=True,
            )
        return self._client

    async def acquire(self, key: str, ttl_seconds: int) -> bool:
        """SET NX EX 拿锁；Redis 不可用时保守让位（返回 False）。"""
        try:
            client = self._ensure_client()
            acquired = await client.set(key, "1", nx=True, ex=ttl_seconds)
            return bool(acquired)
        except Exception as exc:
            logger.error(
                "eval lock unavailable: %s",
                exc,
                extra={"event": "eval_lock_unavailable"},
            )
            return False

    async def release(self, key: str) -> None:
        """释放锁（Redis 不可用时忽略——TTL 会兜底）。"""
        try:
            client = self._ensure_client()
            await client.delete(key)
        except Exception as exc:
            logger.warning(
                "eval lock release failed: %s",
                exc,
                extra={"event": "eval_lock_release_fail"},
            )

    async def aclose(self) -> None:
        """关闭连接。"""
        if self._client is not None:
            await self._client.aclose()
            self._client = None


def build_lock(
    enabled: bool, host: str, port: int, password: str
) -> RunLock:
    """按配置装配锁实现。"""
    if not enabled:
        return NullRunLock()
    return RedisRunLock(host=host, port=port, password=password)
