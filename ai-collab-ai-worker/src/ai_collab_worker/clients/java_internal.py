"""Java 内部接口客户端（P1 契约 §2 凭据租借、§3 用量回报、§4.3 任务回调）。

全部由 Python 发起，路径固定：

- ``POST {base}/internal/ai/credentials/lease``（scope ``credentials:lease``）
- ``POST {base}/internal/ai/usage``（scope ``usage:report``）
- ``POST {base}/internal/ai/tasks/{taskId}/claim``
- ``GET  {base}/internal/ai/tasks/{taskId}/snapshot``
- ``POST {base}/internal/ai/tasks/{taskId}/heartbeat``
- ``POST {base}/internal/ai/tasks/{taskId}/result``
- ``POST {base}/internal/ai/tasks/{taskId}/fail``
- ``GET  {base}/internal/ai/documents/{docId}/body``（P2 §4.3，scope ``index:document:{docId}``）
- ``{POST|GET} {base}/internal/ai/agent/runs/{runId}/**``（P4 契约 §3.3–§3.7，scope
  ``agent:run:{runId}``：claim/heartbeat/context/tool-invocations/events/complete/fail）

固定口径：

- **令牌只透传**：``bearer_token`` 是 Java 签发的 Ed25519 短令牌原值，原样放进
  ``Authorization``，不重签、不落盘、不打印；
- 失败统一抛 :class:`JavaInternalError`：``reason`` 是低基数短语，``status`` 是 HTTP 状态
  （传输层失败为 ``None``），``code`` 是响应信封里的错误码（如 ``TASK_CLAIM_CONFLICT``，只接受
  ``[A-Z_]`` 形状，避免把任意响应内容带进日志）。异常消息只含 reason 与 status；
- 本客户端**不重试**：重试策略属于调用方（用量上报按同一 callId 退避重试，任务回调由消费框架
  决定），这样每个调用点的幂等语义都是显式的；
- 日志只记路径类别、状态与耗时，绝不记请求体、响应体、令牌与 lease 的 apiKey。
"""

from __future__ import annotations

import logging
import re
import time
import uuid
from collections.abc import Mapping, Sequence
from typing import Any, Final, Literal, overload

import httpx
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator
from pydantic.alias_generators import to_camel

from ai_collab_worker.contract.agent_run import (
    AgentClaimResponse,
    AgentHeartbeatResponse,
    AgentRunContext,
    CompleteRequest,
    FailRequest,
    RunEventReport,
    ToolInvocationRequest,
    ToolInvocationResponse,
)
from ai_collab_worker.contract.knowledge_search import ChunkType
from ai_collab_worker.contract.planning import (
    PlanClaimResponse,
    PlanContext,
    PlanFailRequest,
    PlanHeartbeatResponse,
    PlanProgressRequest,
    PlanResultRequest,
    PlanSkeletonRequest,
    PlanToolInvocationRequest,
    PlanToolInvocationResponse,
)
from ai_collab_worker.models.lease import Lease, LeaseRequest

logger: Final[logging.Logger] = logging.getLogger(__name__)

LEASE_PATH: Final[str] = "/internal/ai/credentials/lease"
USAGE_PATH: Final[str] = "/internal/ai/usage"
TASKS_PATH: Final[str] = "/internal/ai/tasks"
DOCUMENTS_PATH: Final[str] = "/internal/ai/documents"
AGENT_RUNS_PATH: Final[str] = "/internal/ai/agent/runs"
PLANS_PATH: Final[str] = "/internal/ai/plans"

DEFAULT_BODY_PAGE_LIMIT: Final[int] = 200
MAX_BODY_PAGE_LIMIT: Final[int] = 200
CODE_INDEX_SNAPSHOT_STALE: Final[str] = "INDEX_SNAPSHOT_STALE"
#: P4 §3.3：run 认领冲突（已被认领/终态/epoch 不符）与心跳租约丢失。
CODE_AGENT_RUN_CLAIM_CONFLICT: Final[str] = "AGENT_RUN_CLAIM_CONFLICT"
CODE_AGENT_RUN_EPOCH_STALE: Final[str] = "AGENT_RUN_EPOCH_STALE"
CODE_PLANNING_ATTEMPT_CLAIM_CONFLICT: Final[str] = "PLANNING_ATTEMPT_CLAIM_CONFLICT"
CODE_PLANNING_ATTEMPT_EPOCH_STALE: Final[str] = "PLANNING_ATTEMPT_EPOCH_STALE"

CONNECT_TIMEOUT_SECONDS: Final[float] = 2.0
READ_TIMEOUT_SECONDS: Final[float] = 10.0
WRITE_TIMEOUT_SECONDS: Final[float] = 10.0
POOL_TIMEOUT_SECONDS: Final[float] = 2.0

REASON_TIMEOUT: Final[str] = "timeout"
REASON_UNAVAILABLE: Final[str] = "unavailable"
REASON_UNAUTHORIZED: Final[str] = "unauthorized"
REASON_FORBIDDEN: Final[str] = "forbidden"
REASON_NOT_FOUND: Final[str] = "not_found"
REASON_CONFLICT: Final[str] = "conflict"
REASON_RATE_LIMITED: Final[str] = "rate_limited"
REASON_REJECTED: Final[str] = "rejected"
REASON_CONTRACT: Final[str] = "contract"

#: 响应信封里允许透出的错误码形状。
_CODE_PATTERN: Final[re.Pattern[str]] = re.compile(r"^[A-Z][A-Z0-9_]{0,63}$")


class JavaInternalError(Exception):
    """Java 内部接口调用失败；消息不含响应体与令牌。"""

    def __init__(
        self,
        reason: str,
        *,
        status: int | None = None,
        code: str | None = None,
        retryable: bool = False,
    ) -> None:
        super().__init__(f"{reason}:{status if status is not None else '-'}")
        self.reason = reason
        self.status = status
        self.code = code
        self.retryable = retryable

    @property
    def is_snapshot_stale(self) -> bool:
        """是否为 409 ``INDEX_SNAPSHOT_STALE``（契约 §4.2、§4.3 明确不可重试放弃）。"""

        return self.status == 409 and self.code == CODE_INDEX_SNAPSHOT_STALE


class _Wire(BaseModel):
    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="ignore",
        frozen=True,
        hide_input_in_errors=True,
    )


class ClaimResponse(_Wire):
    """claim 成功：``leaseToken`` 用于后续回调，``token`` 是新签的任务令牌。"""

    lease_token: str = Field(min_length=1, max_length=512, repr=False)
    lease_expires_at: str | None = Field(default=None, max_length=64)
    token: str = Field(min_length=1, max_length=8192, repr=False)


class HeartbeatResponse(_Wire):
    """heartbeat：续租 60s，换发新令牌；``cancelRequested`` 为真时调用方必须中止。"""

    lease_expires_at: str | None = Field(default=None, max_length=64)
    cancel_requested: bool = False
    token: str | None = Field(default=None, max_length=8192, repr=False)


class UsageItemResult(_Wire):
    """用量回报的逐条结果。"""

    call_id: str = Field(min_length=1, max_length=128)
    accepted: bool
    reason: str | None = Field(default=None, max_length=256)


def _normalize_snapshot_task_id(data: object) -> object:
    if (
        isinstance(data, Mapping)
        and "taskId" not in data
        and "task_id" not in data
        and "jobId" in data
    ):
        return {**data, "taskId": data["jobId"]}
    return data


class IndexDocumentSnapshot(_Wire):
    """``INDEX_DOCUMENT`` 任务快照（P2 契约 §4.2）。"""

    schema_version: Literal[1] = 1
    task_id: uuid.UUID | None = None
    task_type: Literal["INDEX_DOCUMENT"] = "INDEX_DOCUMENT"
    project_id: uuid.UUID
    document_id: uuid.UUID
    generation_id: uuid.UUID | None = None
    body_snapshot_id: uuid.UUID
    parse_version: str | None = Field(default=None, max_length=128)
    body_chunk_count: int = Field(ge=0)
    body_version: int = Field(default=0, ge=0)

    @model_validator(mode="before")
    @classmethod
    def _coerce_task_id(cls, data: object) -> object:
        return _normalize_snapshot_task_id(data)


class DeleteDocumentIndexSnapshot(_Wire):
    """``DELETE_DOCUMENT_INDEX`` 任务快照（P2 契约 §4.2：只带 projectId/documentId）。"""

    schema_version: Literal[1] = 1
    task_id: uuid.UUID | None = None
    task_type: Literal["DELETE_DOCUMENT_INDEX"] = "DELETE_DOCUMENT_INDEX"
    project_id: uuid.UUID
    document_id: uuid.UUID

    @model_validator(mode="before")
    @classmethod
    def _coerce_task_id(cls, data: object) -> object:
        return _normalize_snapshot_task_id(data)


class ReindexGenerationSnapshot(_Wire):
    """``REINDEX_GENERATION`` 任务快照（P2 契约 §4.2：只带 taskId/taskType）。"""

    schema_version: Literal[1] = 1
    task_id: uuid.UUID | None = None
    task_type: Literal["REINDEX_GENERATION"] = "REINDEX_GENERATION"

    @model_validator(mode="before")
    @classmethod
    def _coerce_task_id(cls, data: object) -> object:
        return _normalize_snapshot_task_id(data)


IndexTaskSnapshot = IndexDocumentSnapshot | DeleteDocumentIndexSnapshot | ReindexGenerationSnapshot


def parse_index_snapshot(task_type: str, payload: Mapping[str, Any]) -> IndexTaskSnapshot:
    """按索引任务类型解析快照；未知类型抛 ``ValueError``，字段违规抛 ``ValidationError``。"""

    if task_type == "INDEX_DOCUMENT":
        return IndexDocumentSnapshot.model_validate(payload)
    if task_type == "DELETE_DOCUMENT_INDEX":
        return DeleteDocumentIndexSnapshot.model_validate(payload)
    if task_type == "REINDEX_GENERATION":
        return ReindexGenerationSnapshot.model_validate(payload)
    msg = f"unsupported index task_type: {task_type}"
    raise ValueError(msg)


class DocumentBodyChunk(_Wire):
    """Java ``document_body_chunk`` 分页中的单行切片（P2 契约 §4.3）。"""

    chunk_no: int = Field(ge=0)
    chunk_type: ChunkType = ChunkType.STANDARD
    parent_chunk_no: int | None = Field(default=None, ge=0)
    heading: str | None = Field(default=None, max_length=300)
    content: str = Field(repr=False)
    content_hash: str = Field(min_length=64, max_length=64, pattern=r"^[0-9a-fA-F]{64}$")
    metadata: dict[str, Any] = Field(default_factory=dict, repr=False)


class DocumentBodyPage(_Wire):
    """``GET /internal/ai/documents/{docId}/body`` 的单页响应（P2 契约 §4.3）。"""

    document_id: uuid.UUID
    project_id: uuid.UUID
    body_snapshot_id: uuid.UUID
    parse_version: str | None = Field(default=None, max_length=128)
    total_chunks: int = Field(ge=0)
    chunks: tuple[DocumentBodyChunk, ...] = ()
    next_cursor: str | None = Field(default=None, max_length=1024)


class JavaInternalClient:
    """Java 内部接口的异步客户端；生命周期跟随 app（同一连接池）。"""

    def __init__(
        self,
        *,
        base_url: str,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self._base_url: Final[str] = base_url.rstrip("/")
        self._client: Final[httpx.AsyncClient] = httpx.AsyncClient(
            transport=transport,
            timeout=httpx.Timeout(
                connect=CONNECT_TIMEOUT_SECONDS,
                read=READ_TIMEOUT_SECONDS,
                write=WRITE_TIMEOUT_SECONDS,
                pool=POOL_TIMEOUT_SECONDS,
            ),
        )

    async def aclose(self) -> None:
        await self._client.aclose()

    # ---- §2 凭据租借 ----------------------------------------------------------

    async def lease(self, request: LeaseRequest, *, bearer_token: str) -> Lease:
        """租借一次凭据；响应校验失败时不回显任何字段值（含 apiKey）。"""

        payload = await self._request(
            "POST",
            LEASE_PATH,
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="lease",
        )
        try:
            return Lease.model_validate(payload)
        except ValidationError:
            logger.warning("java internal contract mismatch kind=lease")
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False) from None

    # ---- §3 用量回报 ----------------------------------------------------------

    async def report_usage(
        self,
        items: Sequence[Mapping[str, object]],
        *,
        bearer_token: str,
    ) -> tuple[UsageItemResult, ...]:
        """整批 200 返回逐条结果；逐条结果容忍 ``[...]`` 或 ``{"results"|"items": [...]}``。"""

        payload = await self._request(
            "POST",
            USAGE_PATH,
            body={"items": [dict(item) for item in items]},
            bearer_token=bearer_token,
            kind="usage",
            allow_list=True,
        )
        raw: object = payload
        if isinstance(payload, dict):
            raw = payload.get("results", payload.get("items", []))
        if not isinstance(raw, list):
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=True)
        try:
            return tuple(UsageItemResult.model_validate(entry) for entry in raw)
        except ValidationError:
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=True) from None

    # ---- §4.3 任务回调 --------------------------------------------------------

    async def claim(
        self,
        task_id: str,
        *,
        task_type: str,
        epoch: int,
        worker_id: str,
        bearer_token: str,
    ) -> ClaimResponse:
        payload = await self._request(
            "POST",
            f"{TASKS_PATH}/{task_id}/claim",
            body={"taskType": task_type, "epoch": epoch, "workerId": worker_id},
            bearer_token=bearer_token,
            kind="claim",
        )
        return _validate(ClaimResponse, payload, kind="claim")

    @overload
    async def snapshot(self, task_id: str, *, bearer_token: str) -> dict[str, Any]: ...

    @overload
    async def snapshot(
        self, task_id: str, *, bearer_token: str, task_type: Literal["INDEX_DOCUMENT"]
    ) -> IndexDocumentSnapshot: ...

    @overload
    async def snapshot(
        self, task_id: str, *, bearer_token: str, task_type: Literal["DELETE_DOCUMENT_INDEX"]
    ) -> DeleteDocumentIndexSnapshot: ...

    @overload
    async def snapshot(
        self, task_id: str, *, bearer_token: str, task_type: Literal["REINDEX_GENERATION"]
    ) -> ReindexGenerationSnapshot: ...

    @overload
    async def snapshot(
        self, task_id: str, *, bearer_token: str, task_type: str
    ) -> dict[str, Any] | IndexTaskSnapshot: ...

    async def snapshot(
        self,
        task_id: str,
        *,
        bearer_token: str,
        task_type: str | None = None,
    ) -> dict[str, Any] | IndexTaskSnapshot:
        """读取任务快照；未传 ``task_type`` 时沿用 P1 返回原始 dict，传索引任务类型时校验形状。"""

        payload = await self._request(
            "GET",
            f"{TASKS_PATH}/{task_id}/snapshot",
            body=None,
            bearer_token=bearer_token,
            kind="snapshot",
        )
        if not isinstance(payload, dict):
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=True)
        if task_type is None or task_type not in (
            "INDEX_DOCUMENT",
            "DELETE_DOCUMENT_INDEX",
            "REINDEX_GENERATION",
        ):
            return payload
        try:
            parsed = parse_index_snapshot(task_type, payload)
        except (ValidationError, ValueError):
            logger.warning("java internal contract mismatch kind=snapshot task_type=%s", task_type)
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False) from None
        if parsed.task_id is not None and str(parsed.task_id) != str(task_id):
            logger.warning("java internal contract mismatch kind=snapshot task_id_mismatch")
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False)
        return parsed

    # ---- P2 §4.3 文档正文块分页读取 --------------------------------------------

    async def get_document_body_page(
        self,
        doc_id: str | uuid.UUID,
        *,
        cursor: str | None = None,
        limit: int = DEFAULT_BODY_PAGE_LIMIT,
        bearer_token: str,
    ) -> DocumentBodyPage:
        """分页读取文档已切好的正文块（``GET /internal/ai/documents/{docId}/body``）。

        - 409 ``INDEX_SNAPSHOT_STALE`` 与 404 均为 ``retryable=False`` 的业务错误；
        - 响应体严格校验 :class:`DocumentBodyPage`，不将正文或令牌写入异常与日志。
        """

        doc_id_str = str(doc_id).strip()
        if not doc_id_str or any(ch in doc_id_str for ch in ("/", "\\", "?", "#")):
            msg = "doc_id must be a valid path segment"
            raise ValueError(msg)
        if not 1 <= limit <= MAX_BODY_PAGE_LIMIT:
            msg = f"limit must be within 1..{MAX_BODY_PAGE_LIMIT}"
            raise ValueError(msg)
        params: dict[str, str | int] = {"limit": limit}
        if cursor is not None:
            params["cursor"] = cursor
        payload = await self._request(
            "GET",
            f"{DOCUMENTS_PATH}/{doc_id_str}/body",
            body=None,
            params=params,
            bearer_token=bearer_token,
            kind="document_body",
        )
        try:
            page = DocumentBodyPage.model_validate(payload)
        except ValidationError:
            logger.warning("java internal contract mismatch kind=document_body")
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False) from None
        try:
            expected_doc_id = uuid.UUID(doc_id_str)
        except ValueError:
            expected_doc_id = None
        if expected_doc_id is not None and page.document_id != expected_doc_id:
            logger.warning("java internal contract mismatch kind=document_body id_mismatch")
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False)
        return page

    async def heartbeat(
        self,
        task_id: str,
        *,
        epoch: int,
        lease_token: str,
        bearer_token: str,
    ) -> HeartbeatResponse:
        payload = await self._request(
            "POST",
            f"{TASKS_PATH}/{task_id}/heartbeat",
            body={"epoch": epoch, "leaseToken": lease_token},
            bearer_token=bearer_token,
            kind="heartbeat",
        )
        return _validate(HeartbeatResponse, payload, kind="heartbeat")

    async def result(
        self,
        task_id: str,
        *,
        epoch: int,
        lease_token: str,
        payload: Mapping[str, object],
        bearer_token: str,
    ) -> None:
        await self._request(
            "POST",
            f"{TASKS_PATH}/{task_id}/result",
            body={"epoch": epoch, "leaseToken": lease_token, "payload": dict(payload)},
            bearer_token=bearer_token,
            kind="result",
            allow_empty=True,
        )

    async def fail(
        self,
        task_id: str,
        *,
        epoch: int,
        lease_token: str,
        error_code: str,
        retryable: bool,
        bearer_token: str,
    ) -> None:
        await self._request(
            "POST",
            f"{TASKS_PATH}/{task_id}/fail",
            body={
                "epoch": epoch,
                "leaseToken": lease_token,
                "errorCode": error_code,
                "retryable": retryable,
            },
            bearer_token=bearer_token,
            kind="fail",
            allow_empty=True,
        )

    # ---- P4 §3.3–§3.7 Agent run 控制面 -----------------------------------------

    async def agent_run_claim(
        self,
        run_id: str,
        *,
        worker_id: str,
        bearer_token: str,
    ) -> AgentClaimResponse:
        """认领一次 run（§3.3）：epoch 取令牌 ``ep`` 做条件更新；409 = 认领冲突，不重试。"""

        payload = await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/claim",
            body={"workerId": worker_id},
            bearer_token=bearer_token,
            kind="agent_claim",
        )
        return _validate(AgentClaimResponse, payload, kind="agent_claim")

    async def agent_run_heartbeat(
        self,
        run_id: str,
        *,
        epoch: int,
        worker_id: str,
        bearer_token: str,
    ) -> AgentHeartbeatResponse:
        """续租并换发新令牌；409 ``AGENT_RUN_EPOCH_STALE`` = 租约已不属于本 worker。"""

        payload = await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/heartbeat",
            body={"epoch": epoch, "workerId": worker_id},
            bearer_token=bearer_token,
            kind="agent_heartbeat",
        )
        return _validate(AgentHeartbeatResponse, payload, kind="agent_heartbeat")

    async def agent_run_context(self, run_id: str, *, bearer_token: str) -> AgentRunContext:
        """读取运行上下文（§3.5，只读）；形状违规视为契约错误（不可重试）。"""

        payload = await self._request(
            "GET",
            f"{AGENT_RUNS_PATH}/{run_id}/context",
            body=None,
            bearer_token=bearer_token,
            kind="agent_context",
        )
        try:
            return AgentRunContext.model_validate(payload)
        except ValidationError as exc:
            # 只记录字段路径与错误类型（不记录值，避免把业务内容写进日志）。
            fields = ",".join(
                f"{'.'.join(str(part) for part in error['loc'])}:{error['type']}"
                for error in exc.errors()[:8]
            )
            logger.warning("java internal contract mismatch kind=agent_context fields=%s", fields)
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False) from None

    async def agent_run_tool_invocation(
        self,
        run_id: str,
        request: ToolInvocationRequest,
        *,
        bearer_token: str,
    ) -> ToolInvocationResponse:
        """执行一次工具调用（§3.6）。HTTP 200 下 ``status`` 承载业务结果（含 FAILED/UNKNOWN）。"""

        payload = await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/tool-invocations",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="agent_tool_invocation",
        )
        return _validate(ToolInvocationResponse, payload, kind="agent_tool_invocation")

    async def agent_run_events(
        self,
        run_id: str,
        report: RunEventReport,
        *,
        bearer_token: str,
    ) -> None:
        """上报事件与增量（§3.7）；失败由调用方（emitter）重试一次后丢弃，不阻塞图。"""

        await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/events",
            body=report.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="agent_events",
            allow_empty=True,
        )

    async def agent_run_complete(
        self,
        run_id: str,
        request: CompleteRequest,
        *,
        bearer_token: str,
    ) -> None:
        """结束上报（§3.4）；对已终态 run 幂等，epoch 不符 409（不重试）。"""

        await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/complete",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="agent_complete",
            allow_empty=True,
        )

    async def agent_run_fail(
        self,
        run_id: str,
        request: FailRequest,
        *,
        bearer_token: str,
    ) -> None:
        """失败上报（§3.3）；终态幂等，epoch 不符 409（不重试）。"""

        await self._request(
            "POST",
            f"{AGENT_RUNS_PATH}/{run_id}/fail",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="agent_fail",
            allow_empty=True,
        )

    # ---- P5 规划 attempt 控制面 ------------------------------------------------

    async def plan_claim(
        self,
        plan_id: str,
        attempt_id: str,
        *,
        worker_id: str,
        bearer_token: str,
    ) -> PlanClaimResponse:
        payload = await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/claim",
            body={"workerId": worker_id},
            bearer_token=bearer_token,
            kind="plan_claim",
        )
        return _validate(PlanClaimResponse, payload, kind="plan_claim")

    async def plan_heartbeat(
        self,
        plan_id: str,
        attempt_id: str,
        *,
        epoch: int,
        worker_id: str,
        bearer_token: str,
    ) -> PlanHeartbeatResponse:
        payload = await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/heartbeat",
            body={"epoch": epoch, "workerId": worker_id},
            bearer_token=bearer_token,
            kind="plan_heartbeat",
        )
        return _validate(PlanHeartbeatResponse, payload, kind="plan_heartbeat")

    async def plan_context(
        self, plan_id: str, attempt_id: str, *, bearer_token: str
    ) -> PlanContext:
        payload = await self._request(
            "GET",
            f"{_plan_path(plan_id, attempt_id)}/context",
            body=None,
            bearer_token=bearer_token,
            kind="plan_context",
        )
        try:
            return PlanContext.model_validate(payload)
        except ValidationError as exc:
            fields = ",".join(
                f"{'.'.join(str(part) for part in error['loc'])}:{error['type']}"
                for error in exc.errors()[:8]
            )
            logger.warning("java internal contract mismatch kind=plan_context fields=%s", fields)
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False) from None

    async def plan_progress(
        self,
        plan_id: str,
        attempt_id: str,
        request: PlanProgressRequest,
        *,
        bearer_token: str,
    ) -> None:
        await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/progress",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="plan_progress",
            allow_empty=True,
        )

    async def plan_tool_invocation(
        self,
        plan_id: str,
        attempt_id: str,
        request: PlanToolInvocationRequest,
        *,
        bearer_token: str,
    ) -> PlanToolInvocationResponse:
        payload = await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/tool-invocations",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="plan_tool",
        )
        return _validate(PlanToolInvocationResponse, payload, kind="plan_tool")

    async def plan_result(
        self,
        plan_id: str,
        attempt_id: str,
        request: PlanResultRequest,
        *,
        bearer_token: str,
    ) -> dict[str, Any]:
        payload = await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/result",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="plan_result",
        )
        if not isinstance(payload, dict):
            raise JavaInternalError(REASON_CONTRACT, status=200, retryable=False)
        return payload

    async def plan_skeleton(
        self,
        plan_id: str,
        attempt_id: str,
        request: PlanSkeletonRequest,
        *,
        bearer_token: str,
    ) -> None:
        await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/skeleton",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="plan_skeleton",
            allow_empty=True,
        )

    async def plan_fail(
        self,
        plan_id: str,
        attempt_id: str,
        request: PlanFailRequest,
        *,
        bearer_token: str,
    ) -> None:
        await self._request(
            "POST",
            f"{_plan_path(plan_id, attempt_id)}/fail",
            body=request.model_dump(by_alias=True, mode="json"),
            bearer_token=bearer_token,
            kind="plan_fail",
            allow_empty=True,
        )

    # ---- 内部 ----------------------------------------------------------------

    async def _request(
        self,
        method: str,
        path: str,
        *,
        body: Mapping[str, object] | None,
        params: Mapping[str, str | int] | None = None,
        bearer_token: str,
        kind: str,
        allow_list: bool = False,
        allow_empty: bool = False,
    ) -> Any:
        headers = {"Authorization": f"Bearer {bearer_token}"} if bearer_token else {}
        started = time.perf_counter()
        try:
            response = await self._client.request(
                method,
                f"{self._base_url}{path}",
                json=dict(body) if body is not None else None,
                params=dict(params) if params is not None else None,
                headers=headers,
            )
        except httpx.TimeoutException:
            _log(kind, None, started, REASON_TIMEOUT)
            raise JavaInternalError(REASON_TIMEOUT, retryable=True) from None
        except httpx.HTTPError:
            _log(kind, None, started, REASON_UNAVAILABLE)
            raise JavaInternalError(REASON_UNAVAILABLE, retryable=True) from None

        status = response.status_code
        if status >= 300:
            reason, retryable = _classify(status)
            _log(kind, status, started, reason)
            raise JavaInternalError(
                reason, status=status, code=_error_code(response), retryable=retryable
            )
        _log(kind, status, started, "ok")
        if allow_empty and not response.content:
            return None
        try:
            payload = response.json()
        except ValueError:
            if allow_empty:
                return None
            raise JavaInternalError(REASON_CONTRACT, status=status, retryable=True) from None
        if isinstance(payload, dict) or (allow_list and isinstance(payload, list)) or allow_empty:
            return payload
        raise JavaInternalError(REASON_CONTRACT, status=status, retryable=True)


def _plan_path(plan_id: str, attempt_id: str) -> str:
    try:
        plan_uuid = uuid.UUID(plan_id)
        attempt_uuid = uuid.UUID(attempt_id)
    except (ValueError, AttributeError):
        raise ValueError("plan_id/attempt_id must be UUID") from None
    return f"{PLANS_PATH}/{plan_uuid}/attempts/{attempt_uuid}"


def _validate[ModelT: BaseModel](model: type[ModelT], payload: object, *, kind: str) -> ModelT:
    try:
        return model.model_validate(payload)
    except ValidationError:
        logger.warning("java internal contract mismatch kind=%s", kind)
        raise JavaInternalError(REASON_CONTRACT, status=200, retryable=True) from None


def _classify(status: int) -> tuple[str, bool]:
    if status == 401:
        return REASON_UNAUTHORIZED, False
    if status == 403:
        return REASON_FORBIDDEN, False
    if status == 404:
        return REASON_NOT_FOUND, False
    if status == 409:
        return REASON_CONFLICT, False
    if status == 429:
        return REASON_RATE_LIMITED, True
    if 400 <= status < 500:
        return REASON_REJECTED, False
    return REASON_UNAVAILABLE, True


def _error_code(response: httpx.Response) -> str | None:
    try:
        payload = response.json()
    except ValueError:
        return None
    if not isinstance(payload, dict):
        return None
    code = payload.get("code")
    if not isinstance(code, str):
        error = payload.get("error")
        code = error.get("code") if isinstance(error, dict) else None
    if isinstance(code, str) and _CODE_PATTERN.match(code):
        return code
    return None


def _log(kind: str, status: int | None, started: float, outcome: str) -> None:
    elapsed_ms = int((time.perf_counter() - started) * 1000)
    level = logging.INFO if outcome == "ok" else logging.WARNING
    logger.log(
        level,
        "java internal call kind=%s status=%s outcome=%s elapsed_ms=%d",
        kind,
        status if status is not None else "-",
        outcome,
        elapsed_ms,
    )


__all__ = [
    "CODE_INDEX_SNAPSHOT_STALE",
    "DEFAULT_BODY_PAGE_LIMIT",
    "DOCUMENTS_PATH",
    "LEASE_PATH",
    "MAX_BODY_PAGE_LIMIT",
    "REASON_CONFLICT",
    "REASON_CONTRACT",
    "REASON_FORBIDDEN",
    "REASON_NOT_FOUND",
    "REASON_RATE_LIMITED",
    "REASON_REJECTED",
    "REASON_TIMEOUT",
    "REASON_UNAUTHORIZED",
    "REASON_UNAVAILABLE",
    "TASKS_PATH",
    "USAGE_PATH",
    "ClaimResponse",
    "DeleteDocumentIndexSnapshot",
    "DocumentBodyChunk",
    "DocumentBodyPage",
    "HeartbeatResponse",
    "IndexDocumentSnapshot",
    "IndexTaskSnapshot",
    "JavaInternalClient",
    "JavaInternalError",
    "ReindexGenerationSnapshot",
    "UsageItemResult",
    "parse_index_snapshot",
]
