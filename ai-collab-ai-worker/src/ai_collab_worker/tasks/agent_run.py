"""``AGENT_RUN`` 任务处理器与传输适配器（P4 契约 §3.3–§3.7、§5.1–§5.7）。

一次 claim 的完整流程：

1. 传输适配器 :class:`AgentRunTransport`：claim/heartbeat/fail 走
   ``/internal/ai/agent/runs/{runId}/**``（``result`` 为 no-op——成功/挂起/取消/暂停由
   处理器自行 ``complete``，携带 finalMessage/citations/stepsUsed/tokens/model）；
2. 处理器 :class:`AgentRunHandler`：``agent_run_context`` 拉上下文 → 组装图依赖（emitter、
   tool client、模型网关、检索管线）→ ``build_agent_graph``（checkpointer=ai_runtime
   ``AsyncPostgresSaver``）→ 按 ``pendingResume``/checkpoint 决定入口
   （``Command(resume=...)`` / ``input=None`` 续跑 / 全新初始 state）→ 执行；
3. 结果收口：正常 → ``complete(SUCCEEDED)``；interrupt → ``complete(WAITING_*_SUSPENDED)``；
   取消 → ``complete(CANCELED)``；暂停 → ``complete(PAUSED)``（checkpoint 保留）；
   护栏 → ``TaskFailedError(retryable=False)``（框架 → ``fail``）；可重试基础设施错误 →
   ``TaskFailedError(retryable=True)``。

红线：bearer token 只经 :class:`RuntimeHandle`（configurable）进入图，绝不入 state/
checkpoint/日志；heartbeat cancel/pause 由 stream 框架代办，本处理器不自管心跳。
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import uuid
from collections.abc import Mapping
from typing import TYPE_CHECKING, Any, Final, cast

from ai_collab_worker.agent.events import RunEventEmitter
from ai_collab_worker.agent.graph import (
    AgentGraphDeps,
    AgentGuardError,
    RuntimeHandle,
    build_agent_graph,
    build_initial_state,
    build_spec,
    resume_command,
)
from ai_collab_worker.agent.model import KernelModelCaller
from ai_collab_worker.agent.prompts import AgentPromptComposer
from ai_collab_worker.agent.runtime_db import AgentRuntimeDatabase
from ai_collab_worker.agent.tools_client import JavaToolClient
from ai_collab_worker.clients.java_internal import (
    JavaInternalClient,
    JavaInternalError,
)
from ai_collab_worker.config import Settings
from ai_collab_worker.contract.agent_run import (
    TASK_TYPE_AGENT_RUN,
    AgentClaimResponse,
    AgentHeartbeatResponse,
    AgentRunContext,
    CitationWire,
    CompleteRequest,
    FailRequest,
    PendingResume,
    PendingResumeKind,
    RunOutcome,
)
from ai_collab_worker.models.kernel import ModelKernel
from ai_collab_worker.prompts.store import PromptStore
from ai_collab_worker.tasks.stream import (
    ClaimResult,
    HeartbeatSignal,
    TaskContext,
    TaskFailedError,
)

if TYPE_CHECKING:
    from langchain_core.runnables import RunnableConfig
    from redis.asyncio import Redis

    from ai_collab_worker.retrieval.pipeline import KnowledgeSearchPipeline

logger: Final[logging.Logger] = logging.getLogger(__name__)

ERROR_CONTEXT_UNAVAILABLE: Final[str] = "AGENT_CONTEXT_UNAVAILABLE"
ERROR_CONTEXT_INVALID: Final[str] = "AGENT_CONTEXT_INVALID"
ERROR_RUNTIME_UNAVAILABLE: Final[str] = "AGENT_RUNTIME_UNAVAILABLE"
ERROR_COMPLETE_FAILED: Final[str] = "AGENT_COMPLETE_FAILED"
ERROR_INTERNAL: Final[str] = "AGENT_INTERNAL"
CANCEL_KEY_PREFIX: Final[str] = "ai:agent:cancel:"
CANCEL_POLL_SECONDS: Final[float] = 0.2

COMPLETE_ATTEMPTS: Final[int] = 3
COMPLETE_BACKOFF_SECONDS: Final[float] = 0.5

_LOST_STATUSES: Final[frozenset[int]] = frozenset({401, 403, 404, 409})


class AgentRunTransport:
    """``AGENT_RUN`` 的 :class:`TaskTransport`：claim/heartbeat/fail 走 agent run 端点。

    ``result`` 为 no-op：成功/挂起/取消/暂停的收口都携带结构化负载，由处理器直接调
    ``complete``；``fail`` 仍走端点（护栏与可重试失败需要 ``errorCode/retryable``）。
    """

    def __init__(self, java: JavaInternalClient, *, worker_id: str) -> None:
        self._java = java
        self._worker_id = worker_id

    async def claim(
        self, task_id: str, *, task_type: str, epoch: int, worker_id: str, bearer_token: str
    ) -> ClaimResult:
        _ = task_type, epoch  # epoch 由 Java 从令牌 ep 读取做条件更新
        response: AgentClaimResponse = await self._java.agent_run_claim(
            task_id, worker_id=worker_id, bearer_token=bearer_token
        )
        return ClaimResult(
            lease_token=f"agent-run:{response.epoch}",
            token=response.token,
            lease_expires_at=response.lease_expires_at,
            epoch=response.epoch,
        )

    async def heartbeat(
        self, task_id: str, *, epoch: int, lease_token: str, bearer_token: str
    ) -> HeartbeatSignal:
        _ = lease_token
        response: AgentHeartbeatResponse = await self._java.agent_run_heartbeat(
            task_id, epoch=epoch, worker_id=self._worker_id, bearer_token=bearer_token
        )
        return HeartbeatSignal(
            token=response.token,
            cancel_requested=response.cancel_requested,
            pause_requested=response.pause_requested,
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
        # 处理器已自行 complete（§3.4：成功/挂起/取消/暂停都走 complete 端点）。
        _ = self, task_id, epoch, lease_token, payload, bearer_token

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
        _ = lease_token
        await self._java.agent_run_fail(
            task_id,
            request=FailRequest(
                epoch=epoch,
                worker_id=self._worker_id,
                error_code=error_code,
                retryable=retryable,
            ),
            bearer_token=bearer_token,
        )


class AgentRunHandler:
    """一次 agent run 的执行器；实例是 ``TaskHandler``（注册进消费框架）。"""

    def __init__(
        self,
        *,
        settings: Settings,
        java: JavaInternalClient,
        kernel: ModelKernel,
        prompt_store: PromptStore,
        runtime_db: AgentRuntimeDatabase,
        search_pipeline: KnowledgeSearchPipeline | None = None,
        worker_id: str,
        redis: Redis | None = None,
    ) -> None:
        self._settings = settings
        self._java = java
        self._kernel = kernel
        self._prompt_store = prompt_store
        self._runtime_db = runtime_db
        self._search_pipeline = search_pipeline
        self._worker_id = worker_id
        self._redis = redis

    async def __call__(self, context: TaskContext) -> Mapping[str, object]:
        try:
            return await self._run(context)
        except AgentGuardError as exc:
            raise TaskFailedError(exc.code[:64], retryable=False) from None

    # ---- 主体 -----------------------------------------------------------------

    async def _run(self, context: TaskContext) -> Mapping[str, object]:
        run_id = context.task_id
        graph_context = await self._fetch_context(context)
        emitter = RunEventEmitter(
            self._java,
            run_id=run_id,
            epoch=context.epoch,
            worker_id=self._worker_id,
            token_fn=lambda: context.token,
            flush_interval=self._settings.agent_event_flush_interval_ms / 1000.0,
        )
        tool_client = JavaToolClient(
            self._java,
            run_id=run_id,
            epoch=context.epoch,
            worker_id=self._worker_id,
            token_fn=lambda: context.token,
        )
        deps = AgentGraphDeps(
            java=self._java,
            kernel=self._kernel,
            model=KernelModelCaller(self._kernel),
            composer=AgentPromptComposer(self._prompt_store),
            emitter=emitter,
            tool_client=tool_client,
            search=self._search_pipeline,
        )
        if not self._runtime_db.ready:
            raise TaskFailedError(ERROR_RUNTIME_UNAVAILABLE, retryable=True)
        saver = self._runtime_db.get_saver()
        graph = build_agent_graph(deps, checkpointer=saver)

        runtime = RuntimeHandle(
            run_id=run_id,
            epoch=context.epoch,
            worker_id=self._worker_id,
            user_id=_as_uuid(graph_context.user_id),
            project_id=_as_uuid(graph_context.project_id),
            token_fn=lambda: context.token,
            model_config_id=graph_context.model_config_id,
        )
        config = cast(
            "RunnableConfig",
            {
                "max_concurrency": self._settings.agent_subgraph_max_concurrency,
                "configurable": {"thread_id": run_id, "agent_runtime": runtime},
            },
        )
        entry = await self._entry(graph_context, run_id, saver)
        emitter.start()
        graph_task = asyncio.create_task(graph.ainvoke(entry, config=config))
        watcher = (
            asyncio.create_task(self._watch_cancel(run_id, graph_task, context))
            if self._redis is not None
            else None
        )
        try:
            result = await graph_task
        except asyncio.CancelledError:
            await self._on_cancel(context)
            if context.abandoned or not (context.cancel_requested or context.pause_requested):
                raise  # 停机取消：不回调、不 ACK
            return {"outcome": "canceled" if context.cancel_requested else "paused"}
        finally:
            if watcher is not None:
                watcher.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await watcher
            await emitter.aclose()
        return await self._finalize(context, result)

    async def _watch_cancel(
        self, run_id: str, graph_task: asyncio.Task[Any], context: TaskContext
    ) -> None:
        """毫秒级取消：轮询 Redis cancel key，命中后立即取消 astream 任务。"""

        from redis.exceptions import RedisError

        assert self._redis is not None
        while not graph_task.done():
            try:
                if await self._redis.exists(CANCEL_KEY_PREFIX + run_id):
                    context.cancel_requested = True
                    graph_task.cancel()
                    return
            except (RedisError, OSError):
                # Redis 抖动时退让给 heartbeat 取消信号，避免误判。
                await asyncio.sleep(1.0)
                continue
            await asyncio.sleep(CANCEL_POLL_SECONDS)

    async def _entry(self, graph_context: AgentRunContext, run_id: str, saver: Any) -> Any:
        """入口三分支：resume（pendingResume）/ 崩溃恢复（input=None）/ 全新。"""

        snapshot = await saver.aget_tuple({"configurable": {"thread_id": run_id}})
        pending = graph_context.pending_resume
        if snapshot is not None:
            if pending.kind is PendingResumeKind.NONE:
                return None  # 崩溃恢复：从最新 checkpoint 继续
            return resume_command(_pending_payload(pending))
        spec = build_spec(graph_context, search_top_k=self._settings.agent_search_top_k)
        composed = AgentPromptComposer(self._prompt_store).compose(graph_context)
        return build_initial_state(graph_context, composed, spec)

    async def _finalize(
        self,
        context: TaskContext,
        result: Mapping[str, Any] | Any,
    ) -> Mapping[str, object]:
        state = result if isinstance(result, Mapping) else {}
        interrupts = state.get("__interrupt__")
        if interrupts:
            value = getattr(interrupts[0], "value", None)
            kind = value.get("kind") if isinstance(value, Mapping) else None
            outcome = (
                RunOutcome.WAITING_APPROVAL_SUSPENDED
                if kind == "APPROVAL"
                else RunOutcome.WAITING_INPUT_SUSPENDED
            )
            await self._complete(context, outcome, state, final_message=None)
            return {"outcome": outcome.value}

        final = str(state.get("final") or "")
        await self._complete(context, RunOutcome.SUCCEEDED, state, final_message=final)
        return {"outcome": RunOutcome.SUCCEEDED.value}

    async def _on_cancel(self, context: TaskContext) -> None:
        """取消/暂停/放弃的边界收口；已终态幂等，epoch 丢失静默放弃。"""

        if context.abandoned:
            return  # 租约已不属于本 worker：静默放弃
        state: Mapping[str, Any] = {}
        if context.cancel_requested:
            outcome = RunOutcome.CANCELED
        elif context.pause_requested:
            outcome = RunOutcome.PAUSED
        else:
            return  # 停机取消：不回调
        await self._complete(context, outcome, state, final_message=None)

    # ---- complete -------------------------------------------------------------

    async def _complete(
        self,
        context: TaskContext,
        outcome: RunOutcome,
        state: Mapping[str, Any],
        *,
        final_message: str | None,
    ) -> None:
        request = CompleteRequest(
            epoch=context.epoch,
            worker_id=self._worker_id,
            outcome=outcome,
            final_message=final_message or None,
            citations=_citations_of(state.get("citations")) if final_message is not None else (),
            steps_used=int(state.get("steps_used", 0)),
            tool_calls_used=int(state.get("tool_calls_used", 0)),
            input_tokens=int(state.get("input_tokens", 0)),
            output_tokens=int(state.get("output_tokens", 0)),
            cached_tokens=int(state.get("cached_tokens", 0)),
            model_provider=str(state.get("model_provider") or ""),
            model_name=str(state.get("model_name") or ""),
            context_tokens_used=int(state.get("context_tokens_used", 0)),
            context_window_tokens=int(state.get("context_window_tokens", 0)),
            compaction_count=int(state.get("compaction_count", 0)),
            compaction_summary=(
                str(state.get("compaction_summary")) if state.get("compaction_summary") else None
            ),
        )
        for attempt in range(1, COMPLETE_ATTEMPTS + 1):
            try:
                await self._java.agent_run_complete(
                    context.task_id, request, bearer_token=context.token
                )
                return
            except JavaInternalError as exc:
                if exc.status in _LOST_STATUSES:
                    # epoch 丢失 / 已终态：以 Java 为准，静默放弃（不 fail、不重试）。
                    logger.info(
                        "agent complete fenced run_id=%s status=%s", context.task_id, exc.status
                    )
                    return
                if not exc.retryable or attempt >= COMPLETE_ATTEMPTS:
                    raise TaskFailedError(ERROR_COMPLETE_FAILED, retryable=True) from None
            await asyncio.sleep(COMPLETE_BACKOFF_SECONDS * attempt)

    # ---- context ---------------------------------------------------------------

    async def _fetch_context(self, context: TaskContext) -> AgentRunContext:
        try:
            return await self._java.agent_run_context(context.task_id, bearer_token=context.token)
        except JavaInternalError as exc:
            if exc.status in _LOST_STATUSES:
                # run 已被取消/接管/终态：不可重试放弃（fail 会被 409 拒，直接丢消息）。
                raise TaskFailedError(ERROR_CONTEXT_UNAVAILABLE, retryable=False) from None
            if exc.reason == "contract":
                raise TaskFailedError(ERROR_CONTEXT_INVALID, retryable=False) from None
            raise TaskFailedError(ERROR_CONTEXT_UNAVAILABLE, retryable=True) from None


def _pending_payload(pending: PendingResume) -> dict[str, Any]:
    """``pendingResume`` → ``Command(resume=...)`` 的内部负载（snake_case，与图节点对齐）。"""

    return {
        "kind": pending.kind.value,
        "proposal_id": pending.proposal_id,
        "proposal_status": pending.proposal_status,
        "proposal_result": pending.proposal_result,
        "user_message_id": pending.user_message_id,
        "user_answer": pending.user_answer,
    }


def _citations_of(raw: object) -> tuple[CitationWire, ...]:
    if not isinstance(raw, list | tuple):
        return ()
    # 与 Java 最终复核的 50 条上限对齐。后读到的正文证据通常更具体，
    # 因此按最新有效读取保序去重，再保留末尾 50 条，避免早期检索结果挤掉正文引用。
    citations: dict[tuple[str, int, str, str | None], CitationWire] = {}
    for item in raw:
        if not isinstance(item, Mapping):
            continue
        try:
            citation = CitationWire.model_validate(dict(item))
        except Exception:
            continue  # 引用形状违规不阻断收口
        identity = (
            citation.document_id,
            citation.chunk_no,
            citation.content_hash,
            citation.body_snapshot_id,
        )
        citations.pop(identity, None)
        citations[identity] = citation
    return tuple(list(citations.values())[-50:])


def _as_uuid(value: str) -> uuid.UUID:
    try:
        return uuid.UUID(value)
    except ValueError:
        return uuid.uuid5(uuid.NAMESPACE_URL, f"agent:{value}")


__all__ = [
    "TASK_TYPE_AGENT_RUN",
    "AgentRunHandler",
    "AgentRunTransport",
]
