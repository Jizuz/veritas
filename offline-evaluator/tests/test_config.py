"""配置契约测试（别名与拼装口径——与平台 .env 命名对齐）。"""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from offline_evaluator.config import Settings  # noqa: E402


def test_es_url_is_alias_of_es_host(monkeypatch):
    """ES_URL 与 ES_HOST 二选一（平台 README 以 ES_URL 表述）。"""
    monkeypatch.setenv("ES_URL", "http://es:9200")
    settings = Settings(_env_file=None)
    assert settings.ES_HOST == "http://es:9200"


def test_llm_proxy_url_is_alias(monkeypatch):
    """LLM_PROXY_URL 与 LLM_PROXY_BASE_URL 二选一。"""
    monkeypatch.setenv("LLM_PROXY_URL", "http://llm:19080/llm/v1")
    settings = Settings(_env_file=None)
    assert settings.LLM_PROXY_BASE_URL == "http://llm:19080/llm/v1"


def test_database_uri_built_from_mysql_parts(monkeypatch):
    """未直填连接串时，按 MYSQL_* 分量拼装（与 YiBot 口径一致）。"""
    monkeypatch.delenv("DATABASE_URI", raising=False)
    monkeypatch.setenv("MYSQL_HOST", "mysql")
    monkeypatch.setenv("MYSQL_PORT", "3306")
    monkeypatch.setenv("MYSQL_USER", "chatte_ro")
    monkeypatch.setenv("MYSQL_PASSWORD", "secret")
    monkeypatch.setenv("MYSQL_DB", "chatte")

    settings = Settings(_env_file=None)
    uri = settings.database_uri()

    assert "mysql+pymysql://chatte_ro:secret@mysql:3306/chatte" in uri


def test_database_uri_direct_value_wins(monkeypatch):
    """直填 DATABASE_URI 优先于分量。"""
    monkeypatch.setenv("DATABASE_URI", "mysql+pymysql://u:p@h:3306/d")
    monkeypatch.setenv("MYSQL_HOST", "other")

    settings = Settings(_env_file=None)

    assert settings.database_uri() == "mysql+pymysql://u:p@h:3306/d"


def test_missing_secret_is_rejected_by_require():
    """密钥缺失时显式失败（不静默降级）。"""
    settings = Settings(_env_file=None)
    try:
        settings.require("FEEDBACK_HASH_SALT")
        raise AssertionError("缺密钥时应抛错")
    except RuntimeError as exc:
        assert "FEEDBACK_HASH_SALT" in str(exc)


def test_lock_defaults_guard_against_duplicate_runs():
    """选主锁默认开启（成本护栏默认生效）。"""
    settings = Settings(_env_file=None)
    assert settings.EVAL_LOCK_ENABLED is True
    assert settings.EVAL_LOCK_TTL_SECONDS > 0
