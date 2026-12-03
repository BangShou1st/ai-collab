"""``PLAN_GENERATE`` 任务处理器与传输适配器（P5 契约 §3–§8）。"""

from __future__ import annotations

import asyncio
import logging
import traceback
import uuid
from collections.abc import Mapping
from typing import Any, Final

from ai_collab_worker.auth.token import peek_claims
from ai_collab_worker.clients.java_internal import JavaInternalClient, JavaInternalError
from ai_collab_worker.config import Settings
from ai_collab_worker.contract.common import AppError
from ai_collab_worker.contract.planning import (
    TASK_TYPE_PLAN_GENERATE,
    PlanFailRequest,
    PlanProgressRequest,
    PlanResultRequest,
    PlanStage,
)
from ai_collab_worker.planning.pipeline import (
    PlanningPipeline,
    PlanningPipelineError,
)
from ai_collab_worker.planning.sources import PlanningRetriever
from ai_collab_worker.prompts.store import PromptStore
from ai_collab_worker.tasks.stream import (
    ClaimResult,
    HeartbeatSignal,
    TaskContext,
    TaskFailedError,
)

logger: Final[logging.Logger] = logging.getLogger(__name__)


def _exception_locations(exc: BaseException) -> str:
    """Return source locations only; never include provider text or exception messages."""
    frames = traceback.extract_tb(exc.__traceback__) if exc.__traceback__ is not None else []
    return " <- ".join(f"{frame.name}:{frame.lineno}" for frame in frames[-8:]) or "unavailable"


def _identity(token: str) -> tuple[uuid.UUID, uuid.UUID]:
    claims = peek_claims(token) or {}
    try:
        plan_id = uuid.UUID(str(claims["plid"]))
        attempt_id = uuid.UUID(str(claims["aid"]))
    except (KeyError, ValueError):
        raise ValueError("planning token claims missing") from None
    return plan_id, attempt_id


class PlanAttemptTransport:
    def __init__(self, java: JavaInternalClient, *, worker_id: str) -> None:
        self._java = java
        self._worker_id = worker_id

    async def claim(
        self,
        task_id: str,
        *,
        task_type: str,
        epoch: int,
        worker_id: str,
        bearer_token: str,
    ) -> ClaimResult:
        _ = task_type, epoch
        plan_id, attempt_id = _identity(bearer_token)
        if str(attempt_id) != str(task_id):
            raise JavaInternalError("contract", status=401, retryable=False)
        response = await self._java.plan_claim(
            str(plan_id),
            str(attempt_id),
            worker_id=worker_id,
            bearer_token=bearer_token,
        )
        return ClaimResult(
            lease_token=f"plan-attempt:{response.epoch}",
            token=response.token,
            lease_expires_at=response.lease_expires_at,
            epoch=response.epoch,
        )

    async def heartbeat(
        self, task_id: str, *, epoch: int, lease_token: str, bearer_token: str
    ) -> HeartbeatSignal:
        _ = task_id, lease_token
        plan_id, attempt_id = _identity(bearer_token)
        response = await self._java.plan_heartbeat(
            str(plan_id),
            str(attempt_id),
            epoch=epoch,
            worker_id=self._worker_id,
            bearer_token=bearer_token,
        )
        return HeartbeatSignal(
            token=response.token,
            cancel_requested=response.cancel_requested,
            pause_requested=False,
        )

    async def result(
        self,
        task_id: str,
        *,
        epoch: int,
        lease_token: str,
        payload: Mapping[str, object],
        bearer_token: str,
    ) -> None:
        _ = task_id, epoch, lease_token
        plan_id, attempt_id = _identity(bearer_token)
        request = PlanResultRequest.model_validate(payload)
        await self._java.plan_result(
            str(plan_id), str(attempt_id), request, bearer_token=bearer_token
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
        _ = task_id, lease_token
        plan_id, attempt_id = _identity(bearer_token)
        await self._java.plan_fail(
            str(plan_id),
            str(attempt_id),
            PlanFailRequest(
                epoch=epoch,
                worker_id=self._worker_id,
                error_code=error_code[:64],
                retryable=retryable,
            ),
            bearer_token=bearer_token,
        )


class PlanningJobHandler:
    def __init__(
        self,
        *,
        settings: Settings,
        java: JavaInternalClient,
        prompt_store: PromptStore,
        pipeline: PlanningPipeline,
        worker_id: str,
    ) -> None:
        self._settings = settings
        self._java = java
        _ = prompt_store
        self._pipeline = pipeline
        self._worker_id = worker_id

    async def __call__(self, context: TaskContext) -> Mapping[str, object]:
        try:
            plan_id, attempt_id = _identity(context.token)
            plan_context = await self._java.plan_context(
                str(plan_id), str(attempt_id), bearer_token=context.token
            )
            if plan_context.plan_id != plan_id or plan_context.attempt_id != attempt_id:
                raise PlanningPipelineError(
                    "PLANNING_CONTEXT_IDENTITY_MISMATCH",
                    retryable=False,
                    stage=PlanStage.SKELETON,
                )

            async def progress(stage: PlanStage, completed: int, total: int, message: str) -> None:
                await self._java.plan_progress(
                    str(plan_id),
                    str(attempt_id),
                    PlanProgressRequest(
                        epoch=context.epoch,
                        worker_id=self._worker_id,
                        stage=stage,
                        completed=completed,
                        total=total,
                        message=message,
                    ),
                    bearer_token=context.token,
                )

            timeout = self._settings.planning_job_deadline_ms / 1000.0
            async with asyncio.timeout(timeout):
                result = await self._pipeline.generate(
                    plan_context,
                    epoch=context.epoch,
                    token_fn=lambda: context.token,
                    progress=progress,
                )
            result = result.model_copy(
                update={"epoch": context.epoch, "worker_id": self._worker_id}
            )
            return result.model_dump(by_alias=True, mode="json")
        except TimeoutError:
            raise TaskFailedError("DEADLINE_EXCEEDED", retryable=True) from None
        except PlanningPipelineError as exc:
            raise TaskFailedError(exc.code[:64], retryable=exc.retryable) from None
        except JavaInternalError as exc:
            if exc.status in {401, 403, 404, 409}:
                raise TaskFailedError("PLANNING_ATTEMPT_EPOCH_STALE", retryable=False) from None
            raise TaskFailedError(
                f"PLANNING_JAVA_{exc.reason.upper()}"[:64],
                retryable=exc.retryable or (exc.status or 0) >= 500,
            ) from None
        except AppError as exc:
            raise TaskFailedError(exc.code.value[:64], retryable=exc.retryable) from None
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.warning(
                "planning handler crashed task_id=%s error=%s location=%s",
                context.task_id,
                type(exc).__name__,
                _exception_locations(exc),
            )
            raise TaskFailedError("PLANNING_INTERNAL", retryable=True) from None


def build_planning_handler(
    *,
    settings: Settings,
    java: JavaInternalClient,
    kernel: Any,
    prompt_store: PromptStore,
    search_pipeline: Any,
    worker_id: str,
) -> tuple[PlanningJobHandler, PlanAttemptTransport]:
    retriever = PlanningRetriever(search_pipeline)
    pipeline = PlanningPipeline(
        java=java,
        kernel=kernel,
        prompt_store=prompt_store,
        retriever=retriever,
        worker_id=worker_id,
        reflect_enabled=True,
    )
    return (
        PlanningJobHandler(
            settings=settings,
            java=java,
            prompt_store=prompt_store,
            pipeline=pipeline,
            worker_id=worker_id,
        ),
        PlanAttemptTransport(java, worker_id=worker_id),
    )


__all__ = [
    "TASK_TYPE_PLAN_GENERATE",
    "PlanAttemptTransport",
    "PlanningJobHandler",
    "build_planning_handler",
]
