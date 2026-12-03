"""凭据租借：``Lease`` 模型与进程内缓存（P1 契约 §2.3 / §2.5）。

``Lease`` 的密钥字段只以 :class:`pydantic.SecretStr` 存在：``repr``/``str``/``model_dump`` 都只
给出掩码；``pickle``（``__reduce__``/``__reduce_ex__``/``__getstate__``）与
``model_dump_json`` 直接抛错，``json.dumps(lease)`` 天然抛 ``TypeError``。这样 lease 永远进不了
LangGraph checkpoint、缓存文件或消息队列。

缓存键为 ``(purpose, userId, projectId, taskId|runId)``，在 ``expiresAt − 30s`` 失效；只在内存，
不写盘。

脱敏登记（:data:`~ai_collab_worker.security.SECRETS`，引用计数）有两类持有者：

- **缓存**：lease 进缓存时登记一次，淘汰/作废/清空时注销这一次；
- **每次调用**：:meth:`LeaseCache.acquire` 返回的 :class:`LeaseHandle` 登记一次，调用结束时
  :meth:`LeaseHandle.release` 注销这一次。

因此缓存淘汰（过期、换新 lease、鉴权失败作废）不会把仍在使用的密钥提前注销；剩余有效期
不足 30s、不进缓存的 lease 也会在调用结束时注销，不会永久留在登记表里。
"""

from __future__ import annotations

import asyncio
import uuid
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime, timedelta
from enum import StrEnum
from typing import Any, Final, NoReturn

from pydantic import BaseModel, ConfigDict, Field, SecretStr, field_validator, model_validator
from pydantic.alias_generators import to_camel

from ai_collab_worker.security.redaction import SECRETS, SecretRegistry

#: 缓存提前失效的余量（契约：expiresAt − 30s）。
LEASE_EXPIRY_MARGIN: Final[timedelta] = timedelta(seconds=30)


class LeasePurpose(StrEnum):
    """租借用途（契约 §2.1 枚举；``RERANK`` 由 P2 契约 P1-R4 新增）。"""

    KNOWLEDGE_CHAT = "KNOWLEDGE_CHAT"
    AGENT = "AGENT"
    PLANNING = "PLANNING"
    QUERY_PLAN = "QUERY_PLAN"
    MEMORY_EXTRACTION = "MEMORY_EXTRACTION"
    EMBEDDING = "EMBEDDING"
    RERANK = "RERANK"


class LeaseProtocol(StrEnum):
    """厂商协议（契约 §2.3）。

    ``LLAMACPP_RERANK`` 由 P2 契约 P1-R5 新增，``GEMINI_EMBEDDINGS`` 由 P2-R1 第 4 条新增。
    """

    OPENAI_CHAT = "OPENAI_CHAT"
    ANTHROPIC_MESSAGES = "ANTHROPIC_MESSAGES"
    GEMINI_GENERATE_CONTENT = "GEMINI_GENERATE_CONTENT"
    OPENAI_EMBEDDINGS = "OPENAI_EMBEDDINGS"
    GEMINI_EMBEDDINGS = "GEMINI_EMBEDDINGS"
    LLAMACPP_RERANK = "LLAMACPP_RERANK"


#: 向量化协议：``params`` 必须带 ``batchSize``（P2-R1 第 4 条）。
EMBEDDING_PROTOCOLS: Final[frozenset[LeaseProtocol]] = frozenset(
    {LeaseProtocol.OPENAI_EMBEDDINGS, LeaseProtocol.GEMINI_EMBEDDINGS}
)

#: 允许 ``apiKey = null`` 的协议：reranker 无凭据（P1-R5）、OLLAMA 等本地向量化端点无凭据
#: （Java 现状：非 OLLAMA 才强制要 key，由 Java 在租借时判定，Python 只负责不发鉴权头）。
KEYLESS_PROTOCOLS: Final[frozenset[LeaseProtocol]] = frozenset(
    {LeaseProtocol.LLAMACPP_RERANK, LeaseProtocol.OPENAI_EMBEDDINGS}
)


class LeaseRequest(BaseModel):
    """``POST /internal/ai/credentials/lease`` 请求体。

    P2-R1 第 3 条（系统级 ``EMBEDDING`` 租借）：**只有**带 ``taskId`` 且 ``purpose = EMBEDDING``
    时，``userId`` / ``projectId`` 才允许为 ``null``（Java 按 ``tid`` 校验任务绑定）；其余请求
    规则不变，``userId`` / ``projectId`` 必填。
    """

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, frozen=True)

    purpose: LeasePurpose
    user_id: uuid.UUID | None
    project_id: uuid.UUID | None
    task_id: uuid.UUID | None = None
    run_id: uuid.UUID | None = None
    generation_id: uuid.UUID | None = Field(default=None, exclude_if=lambda value: value is None)
    model_config_id: uuid.UUID | None = Field(default=None, exclude_if=lambda value: value is None)

    @model_validator(mode="after")
    def _require_principal_unless_system_task(self) -> LeaseRequest:
        system_task = self.task_id is not None and self.purpose is LeasePurpose.EMBEDDING
        if not system_task and (self.user_id is None or self.project_id is None):
            msg = "userId/projectId 只在带 taskId 的 EMBEDDING 租借里允许为空"
            raise ValueError(msg)
        if self.generation_id is not None and self.purpose is not LeasePurpose.EMBEDDING:
            raise ValueError("generationId is only accepted for EMBEDDING leases")
        return self

    def cache_key(self) -> tuple[str, ...]:
        scope = self.task_id or self.run_id
        key: tuple[str, ...] = (
            self.purpose.value,
            str(self.user_id or "-"),
            str(self.project_id or "-"),
            str(scope or "-"),
        )
        if self.generation_id is not None:
            key = (*key, f"generation:{self.generation_id}")
        if self.model_config_id is not None:
            key = (*key, f"model:{self.model_config_id}")
        return key


class LeaseParams(BaseModel):
    """lease 附带的参数；未知字段忽略（Java 侧可能扩展）。

    - 聊天：``temperature`` / ``maxOutputTokens``；
    - 向量化（P2-R1 第 4 条）：``dimensions``（``null`` = 请求体不带该字段）、``batchSize``；
    - rerank（P1-R5）：``maxCandidates`` / ``timeoutMs``。
    """

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, frozen=True)

    temperature: float | None = Field(default=None, ge=0.0, le=2.0)
    max_output_tokens: int | None = Field(default=None, ge=1)
    dimensions: int | None = Field(default=None, ge=1, le=4096)
    batch_size: int | None = Field(default=None, ge=1, le=256)
    max_candidates: int | None = Field(default=None, ge=1, le=50)
    timeout_ms: int | None = Field(default=None, ge=1, le=60_000)


class Lease(BaseModel):
    """Java 下发的短期凭据。密钥只在 :meth:`reveal_key` 一处取明文。"""

    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        frozen=True,
        extra="ignore",
        hide_input_in_errors=True,
    )

    lease_id: uuid.UUID
    protocol: LeaseProtocol
    provider_type: str = Field(min_length=1, max_length=64)
    base_url: str = Field(min_length=1, max_length=2048)
    api_path: str | None = Field(default=None, max_length=512)
    model: str = Field(min_length=1, max_length=256)
    api_key: SecretStr | None = Field(default=None, repr=False)
    params: LeaseParams = Field(default_factory=LeaseParams)
    capabilities: frozenset[str] = frozenset()
    expires_at: datetime

    @field_validator("expires_at")
    @classmethod
    def _require_timezone(cls, value: datetime) -> datetime:
        if value.tzinfo is None:
            return value.replace(tzinfo=UTC)
        return value

    @field_validator("base_url")
    @classmethod
    def _require_http_url(cls, value: str) -> str:
        if not value.startswith(("https://", "http://")):
            msg = "baseUrl 必须是 http(s) URL"
            raise ValueError(msg)
        return value.rstrip("/")

    @field_validator("api_key")
    @classmethod
    def _blank_key_is_none(cls, value: SecretStr | None) -> SecretStr | None:
        if value is None or not value.get_secret_value():
            return None
        return value

    @model_validator(mode="after")
    def _check_protocol_shape(self) -> Lease:
        # 消息只写字段名，不写值（hide_input_in_errors 之外再兜一层）。
        if self.api_key is None and self.protocol not in KEYLESS_PROTOCOLS:
            msg = "该协议的 lease 必须带 apiKey"
            raise ValueError(msg)
        if self.protocol in EMBEDDING_PROTOCOLS and self.params.batch_size is None:
            msg = "向量化 lease 的 params 必须带 batchSize"
            raise ValueError(msg)
        if self.protocol is LeaseProtocol.LLAMACPP_RERANK and (
            self.params.max_candidates is None or self.params.timeout_ms is None
        ):
            msg = "rerank lease 的 params 必须带 maxCandidates 与 timeoutMs"
            raise ValueError(msg)
        return self

    @property
    def has_key(self) -> bool:
        return self.api_key is not None

    def reveal_key(self) -> str:
        """唯一取明文的入口：只允许在构造厂商客户端时调用。无凭据的 lease 调用即报错。"""

        if self.api_key is None:
            msg = "lease 没有 apiKey"
            raise RuntimeError(msg)
        return self.api_key.get_secret_value()

    def reveal_key_or_none(self) -> str | None:
        """无凭据协议（reranker、本地向量化端点）用：没有 key 时返回 ``None``，不发鉴权头。"""

        return None if self.api_key is None else self.api_key.get_secret_value()

    def has_capability(self, name: str) -> bool:
        return name in self.capabilities

    def is_fresh(self, *, now: datetime | None = None) -> bool:
        current = now or datetime.now(UTC)
        return current < self.expires_at - LEASE_EXPIRY_MARGIN

    # ---- 禁止序列化 -------------------------------------------------------

    def __reduce__(self) -> NoReturn:
        _refuse()

    def __reduce_ex__(self, protocol: Any) -> NoReturn:
        _refuse()

    def __getstate__(self) -> NoReturn:
        _refuse()

    def __copy__(self) -> NoReturn:
        _refuse()

    def __deepcopy__(self, memo: dict[int, Any] | None = None) -> NoReturn:
        _refuse()

    def model_dump_json(self, **_kwargs: Any) -> NoReturn:
        _refuse()


def _refuse() -> NoReturn:
    msg = "Lease 含凭据，禁止序列化/复制"
    raise TypeError(msg)


def _register(registry: SecretRegistry, lease: Lease) -> None:
    """登记 lease 的密钥进日志脱敏；无凭据 lease（P1-R5 reranker 等）不登记。"""

    key = lease.reveal_key_or_none()
    if key is not None:
        registry.add(key)


def _unregister(registry: SecretRegistry, lease: Lease) -> None:
    key = lease.reveal_key_or_none()
    if key is not None:
        registry.discard(key)


LeaseFetcher = Callable[[LeaseRequest, str], Awaitable[Lease]]


class LeaseHandle:
    """一次调用持有的 lease：持有期间密钥保持脱敏登记，:meth:`release` 注销本次登记（幂等）。

    用法::

        async with await cache.acquire(request, bearer_token=token) as lease:
            ...  # lease.reveal_key() 只在这里使用
    """

    __slots__ = ("_lease", "_registry", "_released")

    def __init__(self, lease: Lease, registry: SecretRegistry) -> None:
        self._lease = lease
        self._registry = registry
        self._released = False
        _register(registry, lease)

    @property
    def lease(self) -> Lease:
        if self._released:
            msg = "lease 已释放"
            raise RuntimeError(msg)
        return self._lease

    @property
    def released(self) -> bool:
        return self._released

    def release(self) -> None:
        if self._released:
            return
        self._released = True
        _unregister(self._registry, self._lease)

    async def __aenter__(self) -> Lease:
        return self.lease

    async def __aexit__(self, *_exc: object) -> None:
        self.release()

    def __repr__(self) -> str:  # 不输出密钥
        state = "released" if self._released else "held"
        return f"LeaseHandle(lease_id={self._lease.lease_id}, {state})"

    def __reduce__(self) -> NoReturn:
        _refuse()


class LeaseCache:
    """进程内 lease 缓存：键 ``(purpose, userId, projectId, taskId|runId)``。

    同一键并发获取只发一次请求（per-key 锁）。``bearer_token`` 只用于本次租借调用，不进键、
    不缓存。调用方一律经 :meth:`acquire` 取 :class:`LeaseHandle`，用完 ``release``。
    """

    def __init__(
        self,
        fetcher: LeaseFetcher,
        *,
        registry: SecretRegistry = SECRETS,
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
    ) -> None:
        self._fetcher = fetcher
        self._registry = registry
        self._clock = clock
        self._entries: dict[tuple[str, ...], Lease] = {}
        self._locks: dict[tuple[str, ...], asyncio.Lock] = {}

    async def acquire(self, request: LeaseRequest, *, bearer_token: str) -> LeaseHandle:
        """取 lease 并为本次调用登记密钥；从拿到 lease 到登记之间没有 ``await``，不会被淘汰插队。"""

        lease = await self._obtain(request, bearer_token=bearer_token)
        return LeaseHandle(lease, self._registry)

    async def _obtain(self, request: LeaseRequest, *, bearer_token: str) -> Lease:
        key = request.cache_key()
        self._evict_expired()
        cached = self._entries.get(key)
        if cached is not None and cached.is_fresh(now=self._clock()):
            return cached
        lock = self._locks.setdefault(key, asyncio.Lock())
        async with lock:
            cached = self._entries.get(key)
            if cached is not None and cached.is_fresh(now=self._clock()):
                return cached
            if cached is not None:
                self._drop(key)
            lease = await self._fetcher(request, bearer_token)
            if lease.is_fresh(now=self._clock()):
                # 缓存自己的那一份登记；淘汰时只注销这一份。
                _register(self._registry, lease)
                self._entries[key] = lease
            # 剩余有效期不足 30s：本次仍可使用但不进缓存，登记只由调用方的 LeaseHandle 持有。
            return lease

    def invalidate(self, request: LeaseRequest) -> None:
        self._drop(request.cache_key())

    def clear(self) -> None:
        for key in list(self._entries):
            self._drop(key)

    def __len__(self) -> int:
        return len(self._entries)

    def __reduce__(self) -> NoReturn:
        _refuse()

    def _evict_expired(self) -> None:
        now = self._clock()
        for key, lease in list(self._entries.items()):
            if not lease.is_fresh(now=now):
                self._drop(key)

    def _drop(self, key: tuple[str, ...]) -> None:
        lease = self._entries.pop(key, None)
        if lease is not None:
            _unregister(self._registry, lease)


__all__ = [
    "EMBEDDING_PROTOCOLS",
    "KEYLESS_PROTOCOLS",
    "LEASE_EXPIRY_MARGIN",
    "Lease",
    "LeaseCache",
    "LeaseFetcher",
    "LeaseHandle",
    "LeaseParams",
    "LeaseProtocol",
    "LeasePurpose",
    "LeaseRequest",
]
