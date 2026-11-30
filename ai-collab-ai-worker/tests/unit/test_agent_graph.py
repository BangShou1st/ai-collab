"""Agent 推理图单元测试（P4 契约 §5.1/§5.4/§5.5/§5.6/§5.7）。

脚本化 ``AgentModelCaller`` + 进程内假 Java（``agent_run_events`` 收集事件、tool-invocations
带 invocationId 幂等账本）+ 假检索管线：覆盖正常单轮、多轮工具、本地检索、写工具
interrupt→resume、用户输入挂起、无进展护栏、步数上限强制收尾。不访问网络、不访问
数据库（checkpointer 用 langgraph 的 ``InMemorySaver``）。
"""

from __future__ import annotations

import asyncio
import json
import uuid as _uuid
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

import pytest
from langchain_core.messages import AIMessage, BaseMessage
from langgraph.checkpoint.memory import InMemorySaver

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
from ai_collab_worker.agent.model import ModelCallContext, ModelCallOutcome
from ai_collab_worker.agent.prompts import ComposedPrompt
from ai_collab_worker.contract.agent_run import (
    AgentRunContext,
    RunEventReport,
    ToolInvocationResponse,
    ToolStatus,
)
from ai_collab_worker.contract.knowledge_search import (
    ChunkType,
    KnowledgeSearchResponse,
    RerankMode,
    RetrievalStrategy,
    SearchDiagnostics,
    SearchHit,
    SearchScores,
    SourceRef,
)

RUN_ID = "11111111-1111-4111-8111-111111111111"
USER_ID = "22222222-2222-4222-8222-222222222222"
PROJECT_ID = "33333333-3333-4333-8333-333333333333"


# --------------------------------------------------------------------------- #
# 脚本化模型
# --------------------------------------------------------------------------- #
@dataclass
class ScriptedCaller:
    """按轮次回放 AIMessage 序列；记录每次调用。"""

    turns: list[AIMessage] = field(default_factory=list)
    calls: list[list[BaseMessage]] = field(default_factory=list)
    default_text: str = "任务已完成。"

    async def call(
        self,
        messages: Sequence[BaseMessage],
        *,
        tools: Sequence[Mapping[str, Any]],
        on_delta: Callable[[str], None] | None,
        ctx: ModelCallContext,
    ) -> ModelCallOutcome:
        self.calls.append(list(messages))
        message = self.turns.pop(0) if self.turns else AIMessage(content=self.default_text)
        if not getattr(message, "id", None):
            message.id = f"scripted-{len(self.calls)}"
        if on_delta is not None and message.content:
            on_delta(str(message.content))
        return ModelCallOutcome(
            message=message,
            call_id=f"call-{len(self.calls)}",
            provider="scripted",
            model="scripted-1",
            input_tokens=100,
            output_tokens=20,
            latency_ms=5,
        )


def _ai(*tool_calls: dict[str, Any], content: str = "") -> AIMessage:
    if not tool_calls:
        return AIMessage(content=content)
    return AIMessage(
        content=content,
        tool_calls=[
            {"name": call["name"], "args": call.get("args", {}), "id": call["id"]}
            for call in tool_calls
        ],
    )


# --------------------------------------------------------------------------- #
# 假 Java（tool-invocations 幂等账本 + 事件收集）与假检索管线
# --------------------------------------------------------------------------- #
class FakeJavaTools:
    """契约 §3.6 的进程内假实现：invocationId 幂等账本 + 可脚本化响应。"""

    def __init__(self) -> None:
        self.ledger: dict[str, ToolInvocationResponse] = {}
        self.executions: list[tuple[str, str, dict[str, Any]]] = []
        self.responses: dict[str, ToolInvocationResponse] = {}

    async def invoke(
        self,
        *,
        invocation_id: str,
        turn_sequence: int,
        ordinal: int,
        tool_name: str,
        arguments: Mapping[str, Any],
    ) -> ToolInvocationResponse:
        if invocation_id in self.ledger:
            stored = self.ledger[invocation_id]
            return stored.model_copy(update={"executed": False})
        self.executions.append((invocation_id, tool_name, dict(arguments)))
        response = self.responses.get(tool_name) or ToolInvocationResponse(
            status=ToolStatus.OK,
            executed=True,
            result={"echo": tool_name, "args": dict(arguments)},
        )
        self.ledger[invocation_id] = response
        return response


class FakeEventSink:
    """``agent_run_events`` 的进程内收集器（RunEventEmitter 的 Java 依赖）。"""

    def __init__(self) -> None:
        self.reports: list[RunEventReport] = []

    async def agent_run_events(
        self, run_id: str, report: RunEventReport, *, bearer_token: str
    ) -> dict[str, int]:
        _ = run_id, bearer_token
        self.reports.append(report)
        return {"persisted": len(report.events), "deltas": len(report.deltas)}


class FakeSearchPipeline:
    """``search_project_knowledge`` 的本地管线双（§2 行 7：不走 Java）。"""

    def __init__(self, hits: list[Any]) -> None:
        self._hits = hits
        self.requests: list[Any] = []

    async def execute(
        self, request: Any, *, bearer_token: str, run_id: Any = None
    ) -> KnowledgeSearchResponse:
        _ = bearer_token
        _ = run_id
        self.requests.append(request)
        return KnowledgeSearchResponse(
            request_id=request.request_id,
            generation_id=_uuid.UUID("77777777-7777-4777-8777-777777777777"),
            strategy=RetrievalStrategy.HYBRID,
            hits=tuple(self._hits),
            diagnostics=SearchDiagnostics(
                dense_candidates=20,
                lexical_candidates=0,
                iterative_scan=True,
                rerank=RerankMode.HEURISTIC,
                latency_ms=3,
            ),
        )


def _make_deps(
    caller: ScriptedCaller,
    java_tools: FakeJavaTools,
    emitter: RunEventEmitter,
    sink: FakeEventSink,
    search: Any = None,
) -> AgentGraphDeps:
    class _ToolClient:
        async def invoke(
            self,
            *,
            tool_name: str,
            arguments: Mapping[str, Any],
            invocation_id: str,
            turn_sequence: int,
            ordinal: int,
        ) -> ToolInvocationResponse:
            if tool_name == "delegate_document_research":
                raise AssertionError("delegate_document_research 应被图拦截为 Send")
            return await java_tools.invoke(
                invocation_id=invocation_id,
                turn_sequence=turn_sequence,
                ordinal=ordinal,
                tool_name=tool_name,
                arguments=arguments,
            )

    return AgentGraphDeps(
        java=sink,  # type: ignore[arg-type]
        kernel=None,  # type: ignore[arg-type]
        model=caller,
        composer=None,  # type: ignore[arg-type]
        emitter=emitter,
        tool_client=_ToolClient(),  # type: ignore[arg-type]
        search=search,
    )


def _context(**overrides: Any) -> AgentRunContext:
    base: dict[str, Any] = {
        "runId": RUN_ID,
        "sessionId": "44444444-4444-4444-8444-444444444444",
        "projectId": PROJECT_ID,
        "userId": USER_ID,
        "goal": "调研项目风险并汇报",
        "scenario": {"key": "project_research", "writeEnabled": True},
        "messages": [],
        "visibleDocumentIds": ["55555555-5555-4555-8555-555555555555"],
        "tools": [
            {
                "name": "list_tasks",
                "description": "列出任务",
                "parametersSchema": {"type": "object"},
                "kind": "READ_ONLY",
            },
            {
                "name": "search_project_knowledge",
                "description": "检索项目知识",
                "parametersSchema": {"type": "object"},
                "kind": "READ_ONLY",
            },
            {
                "name": "create_task_after_approval",
                "description": "创建任务（需审批）",
                "parametersSchema": {"type": "object"},
                "kind": "APPROVAL_WRITE",
            },
            {
                "name": "request_user_input",
                "description": "向用户澄清",
                "parametersSchema": {"type": "object"},
                "kind": "USER_INPUT",
            },
            {
                "name": "delegate_document_research",
                "description": "委派文档调研",
                "parametersSchema": {"type": "object"},
                "kind": "READ_ONLY",
            },
        ],
        "limits": {
            "maxSteps": 12,
            "maxToolCalls": 8,
            "maxChildren": 3,
            "stepsUsed": 0,
            "toolCallsUsed": 0,
            "childrenUsed": 0,
        },
        "sessionBudget": {"level": "OK"},
        "eventSeqBase": 0,
        "timeContext": "当前北京时间：2026-11-28 12:00:00（UTC+8）",
    }
    base.update(overrides)
    return AgentRunContext.model_validate(base)


def _runtime() -> RuntimeHandle:
    import uuid

    return RuntimeHandle(
        run_id=RUN_ID,
        epoch=1,
        worker_id="w",
        user_id=uuid.UUID(USER_ID),
        project_id=uuid.UUID(PROJECT_ID),
        token_fn=lambda: "test-token",
    )


async def _run_graph(
    caller: ScriptedCaller,
    java_tools: FakeJavaTools,
    sink: FakeEventSink,
    context: AgentRunContext,
    *,
    search: Any = None,
    resume: dict[str, Any] | None = None,
    saver: InMemorySaver | None = None,
) -> dict[str, Any]:
    """编译图并执行（InMemorySaver；thread_id=runId）。返回终态 state。"""

    emitter = RunEventEmitter(
        sink,
        run_id=RUN_ID,
        epoch=1,
        worker_id="w",
        token_fn=lambda: "test-token",
        flush_interval=60.0,  # 测试内不靠后台 flusher；finalize 边界显式 flush
    )
    deps = _make_deps(caller, java_tools, emitter, sink, search)
    graph = build_agent_graph(deps, checkpointer=saver or InMemorySaver())
    config = {
        "configurable": {"thread_id": RUN_ID, "agent_runtime": _runtime()},
        "max_concurrency": 3,
    }
    if resume is not None:
        entry: Any = resume_command(resume)
    else:
        composed = ComposedPrompt(system="你是项目助手。", first_user=context.goal, history=())
        entry = build_initial_state(context, composed, build_spec(context, search_top_k=8))
    result = await graph.ainvoke(entry, config=config)
    await emitter.aclose()
    return dict(result)


def collected_events(sink: FakeEventSink) -> list[tuple[str, dict[str, Any]]]:
    """按序展开所有上报事件：[(type, payload), ...]。"""

    out: list[tuple[str, dict[str, Any]]] = []
    for report in sink.reports:
        for event in report.events:
            out.append((event.type, event.payload))
    return out


# --------------------------------------------------------------------------- #
# 用例（同步入口 + asyncio.run，对齐仓库无 pytest-asyncio 的惯例）
# --------------------------------------------------------------------------- #
def test_single_round_no_tool_calls_completes() -> None:
    async def run() -> None:
        caller = ScriptedCaller(turns=[_ai(content="直接回答。")])
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, _context())
        assert state["final"] == "直接回答。"
        assert java.executions == []
        types = [t for t, _payload in collected_events(sink)]
        assert "MODEL_STARTED" in types
        assert "MODEL_COMPLETED" in types
        assert "RESULT_VERIFIED" in types

    asyncio.run(run())


def test_tool_round_then_final() -> None:
    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-1", "args": {"status": "OPEN"}}),
                _ai(content="共 3 个进行中任务。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, _context())
        assert state["final"] == "共 3 个进行中任务。"
        assert len(java.executions) == 1
        invocation_id, tool_name, _args = java.executions[0]
        assert tool_name == "list_tasks"
        assert invocation_id == "call-1"  # provider tool_call id 直接作为 invocationId

    asyncio.run(run())


def test_duplicate_invocation_replay_executed_false() -> None:
    """§5.7：同 invocationId 重发命中账本，executed=False 且不再执行。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-1", "args": {}}),
                _ai(content="完成。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(caller, java, sink, _context())
        assert len(java.executions) == 1
        replay = await java.invoke(
            invocation_id="call-1",
            turn_sequence=1,
            ordinal=1,
            tool_name="list_tasks",
            arguments={},
        )
        assert replay.executed is False

    asyncio.run(run())


def test_no_progress_guard_fails() -> None:
    """§5.1：连续 NO_PROGRESS_ROUNDS 轮相同调用 → AgentGuardError(AGENT_NO_PROGRESS)。"""

    async def run() -> None:
        from ai_collab_worker.agent.state import NO_PROGRESS_ROUNDS

        same = _ai({"name": "list_tasks", "id": "call-same", "args": {}})
        caller = ScriptedCaller(turns=[same for _ in range(NO_PROGRESS_ROUNDS + 2)])
        java = FakeJavaTools()
        sink = FakeEventSink()
        with pytest.raises(AgentGuardError, match="AGENT_NO_PROGRESS"):
            await _run_graph(caller, java, sink, _context())

    asyncio.run(run())


def test_steps_limit_forces_finalize() -> None:
    """§5.1：步数触达上限 → Command(goto=finalize) 强制收尾而非继续工具轮。"""

    async def run() -> None:
        context = _context(
            limits={
                "maxSteps": 1,
                "maxToolCalls": 8,
                "maxChildren": 3,
                "stepsUsed": 0,
                "toolCallsUsed": 0,
                "childrenUsed": 0,
            }
        )
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-1", "args": {}}),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, context)
        assert state.get("forced_final") is True
        assert "步数或资源上限" in str(state["final"])

    asyncio.run(run())


def test_write_tool_interrupt_and_resume() -> None:
    """§5.4：写工具 PENDING_APPROVAL → interrupt 挂起；Command(resume) 续跑到完成。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {
                        "name": "create_task_after_approval",
                        "id": "call-w1",
                        "args": {"title": "新任务"},
                    }
                ),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        java.responses["create_task_after_approval"] = ToolInvocationResponse(
            status=ToolStatus.PENDING_APPROVAL,
            executed=True,
            proposal_id="prop-1",
            revision=1,
        )
        context = _context()
        saver = InMemorySaver()
        state = await _run_graph(caller, java, sink, context, saver=saver)
        interrupts = state.get("__interrupt__")
        assert interrupts, "写工具后必须 interrupt 挂起"
        value = interrupts[0].value
        assert value["kind"] == "APPROVAL"
        assert value["proposalId"] == "prop-1"

        # resume：审批通过（新 claim 的脚本化续跑）
        caller2 = ScriptedCaller(turns=[_ai(content="提案已通过，任务创建完成。")])
        sink2 = FakeEventSink()
        resumed = await _run_graph(
            caller2,
            java,
            sink2,
            context,
            resume={
                "kind": "APPROVAL",
                "proposal_id": "prop-1",
                "proposal_status": "APPROVED",
                "proposal_result": {"taskId": "t9"},
            },
            saver=saver,
        )
        assert resumed["final"] == "提案已通过，任务创建完成。"
        assert len(java.executions) == 1  # 挂起期间 Java 只受理过一次（账本幂等）

    asyncio.run(run())


def test_request_user_input_interrupt() -> None:
    """§5.5：request_user_input → interrupt；resume 携带用户回答。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {
                        "name": "request_user_input",
                        "id": "call-u1",
                        "args": {"question": "请确认目标范围？"},
                    }
                ),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        java.responses["request_user_input"] = ToolInvocationResponse(
            status=ToolStatus.PENDING_USER_INPUT,
            executed=True,
            question="请确认目标范围？",
        )
        context = _context()
        saver = InMemorySaver()
        state = await _run_graph(caller, java, sink, context, saver=saver)
        interrupts = state.get("__interrupt__")
        assert interrupts
        assert interrupts[0].value["kind"] == "USER_INPUT"

        caller2 = ScriptedCaller(turns=[_ai(content="澄清完成。")])
        sink2 = FakeEventSink()
        resumed = await _run_graph(
            caller2,
            java,
            sink2,
            context,
            resume={"kind": "USER_INPUT", "user_answer": "范围是全项目"},
            saver=saver,
        )
        assert resumed["final"] == "澄清完成。"

    asyncio.run(run())


def test_local_search_tool_uses_python_pipeline() -> None:
    """§2 行 7：search_project_knowledge 是唯一 Python 本地工具（不走 Java）。"""

    async def run() -> None:
        hit = SearchHit(
            rank=1,
            document_id=_uuid.UUID("55555555-5555-4555-8555-555555555555"),
            chunk_no=3,
            content_hash="a" * 64,
            chunk_type=ChunkType.PARENT,
            parent_chunk_no=None,
            heading="风险",
            content="存在交付风险",
            body_snapshot_id=_uuid.UUID("66666666-6666-4666-8666-666666666666"),
            source_ref=SourceRef(),
            context=None,
            scores=SearchScores(dense=0.83, lexical=None, rrf=0.016, rerank=None, final=0.83),
        )
        search = FakeSearchPipeline(hits=[hit])
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {
                        "name": "search_project_knowledge",
                        "id": "call-s1",
                        "args": {"query": "项目风险"},
                    }
                ),
                _ai(content="根据 [S1] 检索结果，存在交付风险。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, _context(), search=search)
        assert java.executions == []  # 本地检索未触达 Java
        assert state["citations"], "本地检索的引用身份进入 state"
        assert state["citations"][0]["chunkNo"] == 3
        assert search.requests, "本地管线收到检索请求"

    asyncio.run(run())


def test_events_emitted_with_whitelist_types() -> None:
    """事件白名单（§3.7）：MODEL_STARTED/COMPLETED/TOOL_CALL_* 依序上报且无越界类型。"""

    from ai_collab_worker.contract.agent_run import ALLOWED_EVENT_TYPES

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-1", "args": {}}),
                _ai(content="完成。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(caller, java, sink, _context())
        types = [t for t, _payload in collected_events(sink)]
        assert types[0] == "MODEL_STARTED"
        assert "MODEL_COMPLETED" in types
        assert "TOOL_CALL_STARTED" in types
        assert "RESULT_VERIFIED" in types
        assert all(t in ALLOWED_EVENT_TYPES for t in types)

    asyncio.run(run())


def test_checkpoint_serializes_without_runtime_handle() -> None:
    """红线：图状态不含令牌/RuntimeHandle；Lease 混入会被序列化防线拦下。"""

    async def run() -> None:
        caller = ScriptedCaller(turns=[_ai(content="简单回答。")])
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, _context())
        payload = json.dumps(
            {key: value for key, value in state.items() if key != "__interrupt__"},
            ensure_ascii=False,
            default=str,
        )
        assert "test-token" not in payload
        assert "RuntimeHandle" not in payload
        assert state.get("messages"), "消息列表保留在 state（checkpoint 可恢复）"

    asyncio.run(run())
