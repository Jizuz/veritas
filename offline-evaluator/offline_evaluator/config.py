"""集中配置（pydantic-settings 单一配置源）。

- 密钥类字段**无默认值**（空串占位，使用点负责非空校验）——
  缺配置时显式失败，不静默降级（"评测产出假数据"比"评测跑不起来"更危险）；
- 采样率 / 调用上限等成本护栏参数可配（design R3）。
"""

from functools import lru_cache

from pydantic import AliasChoices, Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """离线评测器配置。"""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    # ---- 数据源：chatte 库（只读）----
    # 直填连接串，或给 MYSQL_* 分量（与 YiBot 口径一致，见 .env.example）
    DATABASE_URI: str = Field(
        default="",
        validation_alias=AliasChoices("DATABASE_URI", "MYSQL_URI"),
    )
    MYSQL_HOST: str = ""
    MYSQL_PORT: int = 3306
    MYSQL_USER: str = ""
    MYSQL_PASSWORD: str = ""
    MYSQL_DB: str = ""

    # ---- 监控域 ES ----
    ES_HOST: str = Field(
        default="",
        validation_alias=AliasChoices("ES_HOST", "ES_URL"),
    )
    ES_USER: str = ""
    ES_PASSWORD: str = ""
    ES_INDEX_PREFIX: str = "mon-eval"
    ES_FEEDBACK_INDEX_PREFIX: str = "mon-feedback"
    ES_REQUEST_TIMEOUT_SECONDS: float = 10.0

    # ---- LLM 判定（经 DubheHub llm-proxy，OpenAI 兼容）----
    LLM_PROXY_BASE_URL: str = Field(
        default="",
        validation_alias=AliasChoices(
            "LLM_PROXY_BASE_URL", "LLM_PROXY_URL"
        ),
    )
    LLM_PROXY_TOKEN: str = ""
    LLM_MODEL_CODE: str = "med-chat"
    LLM_TIMEOUT_SECONDS: float = 60.0
    LLM_TEMPERATURE: float = 0.0
    LLM_MAX_RETRIES: int = 1
    # 计量归属身份（评测自身成本进费用口径，自举可见）
    LLM_SERVICE_IDENTITY: str = "offline-evaluator"

    # ---- 检索来源（HolaRAG 重检，供幻觉判定）----
    RAG_BASE_URL: str = ""
    RAG_RETRIEVE_PATH: str = "/api/v1/retrieve"
    RAG_APP_ID: str = "offline-evaluator"
    RAG_TIMEOUT_SECONDS: float = 10.0
    RAG_TOP_K: int = 3

    # ---- 跑批参数（成本护栏）----
    EVAL_CRON: str = "0 30 2 * * *"
    EVAL_SAMPLE_SIZE: int = 200
    EVAL_FEEDBACK_WEIGHT_RATIO: float = 0.5
    EVAL_MAX_LLM_CALLS: int = 800
    EVAL_MAX_CONCURRENCY: int = 4
    EVAL_SESSION_TIMEOUT_SECONDS: float = 120.0
    EVAL_JUDGE_PROMPT_VERSION: str = "v1"
    # 各维度开关（灰度期可只开成本低的两维）
    EVAL_JUDGE_ACCURACY: bool = True
    EVAL_JUDGE_HALLUCINATION: bool = True
    EVAL_JUDGE_EXPLAINABILITY: bool = True
    EVAL_JUDGE_GOAL_DEVIATION: bool = True
    EVAL_JUDGE_TOOL_SELECTION: bool = True
    # 依据摘要最大长度（截断，防原文外泄）
    EVAL_REASON_MAX_LEN: int = 300

    # ---- 跑批选主锁（防多副本重复执行，成本护栏）----
    EVAL_LOCK_ENABLED: bool = True
    EVAL_LOCK_KEY: str = "veritas:eval:run-lock"
    EVAL_LOCK_TTL_SECONDS: int = 7200
    EVAL_REDIS_HOST: str = "127.0.0.1"
    EVAL_REDIS_PORT: int = 6379
    EVAL_REDIS_PASSWORD: str = ""

    # ---- uid 哈希盐（须与 YiBot FEEDBACK_HASH_SALT 一致）----
    FEEDBACK_HASH_SALT: str = ""

    # ---- 服务 ----
    EVAL_PORT: int = 18096

    def database_uri(self) -> str:
        """取业务库连接串（直填优先，否则由 MYSQL_* 分量拼装）。"""
        if self.DATABASE_URI:
            return self.DATABASE_URI
        if not self.MYSQL_HOST or not self.MYSQL_DB:
            return ""
        return (
            "mysql+pymysql://%s:%s@%s:%d/%s?charset=utf8mb4"
            % (
                self.MYSQL_USER,
                self.MYSQL_PASSWORD,
                self.MYSQL_HOST,
                self.MYSQL_PORT,
                self.MYSQL_DB,
            )
        )

    def require(self, *names: str) -> None:
        """校验必填配置（缺失即显式失败）。"""
        missing = [name for name in names if not getattr(self, name, "")]
        if missing:
            raise RuntimeError("缺少必需配置: " + ", ".join(missing))


@lru_cache
def get_settings() -> Settings:
    """取配置单例。"""
    return Settings()
