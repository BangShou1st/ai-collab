"""LangGraph checkpoint 的 ``ai_runtime`` 运行时数据库（P4 契约 §4.2）。

- 复用 ``AI_INDEX_DATABASE_URL``（同库同角色 ``ai_worker``），**独立小连接池**
  （min 0 / max 4），不复用 ``ai_index`` 池；
- 连接 options 强制 ``search_path=ai_runtime``：checkpoint 表（``checkpoints`` /
  ``checkpoint_blobs`` / ``checkpoint_writes`` / ``checkpoint_migrations``）由
  ``AsyncPostgresSaver.setup()`` 自建，不纳入 worker checksum 迁移清单（P4-R7）；
- 凭据红线：连接串密码登记进日志脱敏；checkpoint 内容的凭据防线在 ``Lease`` 的
  序列化拒绝（``models.lease``）与图状态构造（state 不含令牌）。
"""

from __future__ import annotations

import logging
from typing import TYPE_CHECKING, Final

from psycopg import AsyncConnection
from psycopg.conninfo import make_conninfo
from psycopg.errors import Error as PsycopgError
from psycopg.rows import DictRow, dict_row
from psycopg_pool import AsyncConnectionPool
from pydantic import SecretStr

from ai_collab_worker.index.db import database_password
from ai_collab_worker.security.redaction import SECRETS

if TYPE_CHECKING:
    from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver

logger: Final[logging.Logger] = logging.getLogger(__name__)

#: checkpoint 表所在的运行时 schema（``ai-collab-deploy/postgres/db-init.sql`` 已建、属主
#: ``ai_worker``；业务角色无权限）。
RUNTIME_SCHEMA: Final[str] = "ai_runtime"

#: 独立小池（契约 §4.2：min 0 / max 4）。
POOL_MIN_SIZE: Final[int] = 0
POOL_MAX_SIZE: Final[int] = 4

#: 就绪失败原因（固定文本，不含连接串或异常正文）。
READY_NOT_STARTED: Final[str] = "ai_runtime_not_started"
READY_UNREACHABLE: Final[str] = "ai_runtime_unreachable"
READY_SETUP_FAILED: Final[str] = "ai_runtime_setup_failed"

#: 与 langgraph ``_ainternal.Conn`` 的池类型一致。
RuntimePool = AsyncConnectionPool[AsyncConnection[DictRow]]


def runtime_conninfo(url: SecretStr) -> str:
    """连接串 + ``search_path=ai_runtime``（``make_conninfo`` 负责转义）。"""

    return make_conninfo(url.get_secret_value(), options=f"-c search_path={RUNTIME_SCHEMA}")


class AgentRuntimeDatabase:
    """LangGraph checkpoint 的连接池 + :class:`AsyncPostgresSaver` 宿主；生命周期跟随 app。"""

    def __init__(self, url: SecretStr) -> None:
        self._url = url
        password = database_password(url)
        if password:
            SECRETS.add(password)
        self._pool: RuntimePool | None = None
        self._saver: AsyncPostgresSaver | None = None
        self._failure: str | None = READY_NOT_STARTED

    @property
    def pool(self) -> RuntimePool:
        """连接池（懒构造；首次 :meth:`ensure_checkpoint_tables` 时打开）。"""

        if self._pool is None:
            self._pool = AsyncConnectionPool(
                conninfo=runtime_conninfo(self._url),
                min_size=POOL_MIN_SIZE,
                max_size=POOL_MAX_SIZE,
                open=False,
                # saver 全程假设 autocommit + dict row + 立即 prepare（对齐
                # ``AsyncPostgresSaver.from_conn_string`` 的连接口径）。
                kwargs={"autocommit": True, "prepare_threshold": 0, "row_factory": dict_row},
            )
        return self._pool

    def readiness_failure(self) -> str | None:
        return self._failure

    @property
    def ready(self) -> bool:
        return self._failure is None

    async def ensure_checkpoint_tables(self) -> None:
        """打开连接池并执行 ``saver.setup()``（幂等，启动时执行一次）。

        失败只记录固定原因，不抛出（由 ``/readyz`` 暴露）；saver 在表就绪前不创建，
        避免半初始化对象被装配使用。
        """

        # 延迟导入：langgraph 只在 agent 链路使用。
        from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver

        try:
            pool = self.pool
            await pool.open(wait=True, timeout=10.0)
        except (PsycopgError, OSError, TimeoutError) as exc:
            logger.warning("ai_runtime connect failed error=%s", type(exc).__name__)
            self._failure = READY_UNREACHABLE
            return
        try:
            saver = AsyncPostgresSaver(pool)
            await saver.setup()
        except (PsycopgError, OSError, RuntimeError, ValueError) as exc:
            logger.warning("ai_runtime setup failed error=%s", type(exc).__name__)
            self._failure = READY_SETUP_FAILED
            return
        self._saver = saver
        self._failure = None
        logger.info("ai_runtime checkpoint tables ready")

    def get_saver(self) -> AsyncPostgresSaver:
        """返回就绪的 :class:`AsyncPostgresSaver`；未就绪时抛 :class:`RuntimeError`。"""

        if self._saver is None:
            msg = "ai_runtime 未就绪：请先执行 ensure_checkpoint_tables()"
            raise RuntimeError(msg)
        return self._saver

    async def aclose(self) -> None:
        if self._pool is not None:
            await self._pool.close()
            self._pool = None
        self._saver = None


__all__ = [
    "POOL_MAX_SIZE",
    "POOL_MIN_SIZE",
    "READY_NOT_STARTED",
    "READY_SETUP_FAILED",
    "READY_UNREACHABLE",
    "RUNTIME_SCHEMA",
    "AgentRuntimeDatabase",
    "runtime_conninfo",
]
