"""Agent 推理图单元测试（P4 契约 §5.1/§5.4/§5.5/§5.6/§5.7）。

脚本化 ``AgentModelCaller`` + 进程内假 Java（``agent_run_events`` 收集事件、tool-invocations
带 invocationId 幂等账本）+ 假检索管线：覆盖正常单轮、多轮工具、本地检索、写工具
interrupt→resume、用户输入挂起、无进展护栏、步数上限强制收尾。不访问网络、不访问
数据库（checkpointer 用 langgraph 的 ``InMemorySaver``）。
"""

from __future__ import annotations

import asyncio
import json
import logging
import uuid as _uuid
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any

import pytest
from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, ToolMessage
from langgraph.checkpoint.memory import InMemorySaver

from ai_collab_worker.agent.events import RunEventEmitter
from ai_collab_worker.agent.graph import (
    AgentGraphDeps,
    AgentGuardError,
    RuntimeHandle,
    _mask_observations,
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
    SearchRejectedError,
    SearchScores,
    SourceRef,
)
from ai_collab_worker.tasks.agent_run import _citations_of

RUN_ID = "11111111-1111-4111-8111-111111111111"
USER_ID = "22222222-2222-4222-8222-222222222222"
PROJECT_ID = "33333333-3333-4333-8333-333333333333"
MODEL_ID = "44444444-4444-4444-8444-444444444444"


# --------------------------------------------------------------------------- #
# 脚本化模型
# --------------------------------------------------------------------------- #
@dataclass
class ScriptedCaller:
    """按轮次回放 AIMessage 序列；记录每次调用。"""

    turns: list[AIMessage] = field(default_factory=list)
    calls: list[list[BaseMessage]] = field(default_factory=list)
    contexts: list[ModelCallContext] = field(default_factory=list)
    tool_definitions: list[list[Mapping[str, Any]]] = field(default_factory=list)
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
        self.contexts.append(ctx)
        self.tool_definitions.append(list(tools))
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
        self.before_invoke: Callable[[str], None] | None = None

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
        if self.before_invoke is not None:
            self.before_invoke(tool_name)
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


class RejectingSearchPipeline:
    """固定返回一次检索拒绝，用于验证 reason 透传且不泄露查询正文。"""

    def __init__(self, rejection: SearchRejectedError) -> None:
        self.rejection = rejection

    async def execute(
        self, request: Any, *, bearer_token: str, run_id: Any = None
    ) -> KnowledgeSearchResponse:
        _ = request, bearer_token, run_id
        raise self.rejection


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


def _runtime(model_config_id: _uuid.UUID | None = None) -> RuntimeHandle:
    import uuid

    return RuntimeHandle(
        run_id=RUN_ID,
        epoch=1,
        worker_id="w",
        user_id=uuid.UUID(USER_ID),
        project_id=uuid.UUID(PROJECT_ID),
        token_fn=lambda: "test-token",
        model_config_id=model_config_id,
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
    history: Sequence[BaseMessage] = (),
    state_overrides: Mapping[str, Any] | None = None,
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
        "configurable": {
            "thread_id": RUN_ID,
            "agent_runtime": _runtime(context.model_config_id),
        },
        "max_concurrency": 3,
    }
    if resume is not None:
        entry: Any = resume_command(resume)
    else:
        composed = ComposedPrompt(
            system="你是项目助手。", first_user=context.goal, history=tuple(history)
        )
        entry = build_initial_state(context, composed, build_spec(context, search_top_k=8))
        if state_overrides:
            entry.update(state_overrides)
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


def test_agent_model_config_id_reaches_model_call_context() -> None:
    async def run() -> None:
        caller = ScriptedCaller(turns=[_ai(content="直接回答。")])
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(
            caller,
            java,
            sink,
            _context(modelConfigId=MODEL_ID),
        )
        assert len(caller.contexts) == 1
        assert str(caller.contexts[0].model_config_id) == MODEL_ID

    asyncio.run(run())


def test_pre_compaction_runs_before_first_model_on_small_window() -> None:
    """大窗口历史切到小窗口：先压缩一次，再进入模型；短上下文不压缩。"""

    async def run() -> None:
        history = (
            HumanMessage(content="历史问题" * 3_500),
            AIMessage(content="历史回答" * 3_500),
        )
        context = _context(
            budget={
                "modelWindowTokens": 10_000,
                "hardInputTokens": 10_000,
                "softTriggerTokens": 8_500,
                "compactionTargetTokens": 4_250,
            }
        )
        caller = ScriptedCaller(
            turns=[_ai(content="已压缩的会话摘要。"), _ai(content="最终回答。")]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, context, history=history)

        assert len(caller.calls) == 2, "压缩模型必须在目标模型之前只调用一次"
        assert "## 已压缩的历史上下文" in str(caller.calls[1][1].content)
        types = [event_type for event_type, _payload in collected_events(sink)]
        assert types.index("CONTEXT_COMPACTED") < types.index("MODEL_STARTED")
        assert state["compaction_count"] == 1
        assert state["final"] == "最终回答。"

        short_sink = FakeEventSink()
        short_caller = ScriptedCaller(turns=[_ai(content="短上下文直接回答。")])
        await _run_graph(
            short_caller,
            FakeJavaTools(),
            short_sink,
            _context(
                budget={
                    "modelWindowTokens": 100_000,
                    "hardInputTokens": 100_000,
                    "softTriggerTokens": 85_000,
                    "compactionTargetTokens": 42_500,
                }
            ),
            history=(HumanMessage(content="很短的历史"),),
        )
        assert len(short_caller.calls) == 1
        assert "CONTEXT_COMPACTED" not in {
            event_type for event_type, _payload in collected_events(short_sink)
        }

    asyncio.run(run())


def test_observation_masking_preserves_tool_results_in_ample_window() -> None:
    messages: list[BaseMessage] = [HumanMessage(content="请综合这些项目证据。")]
    expected_results: list[str] = []
    for index in range(3):
        call_id = f"ample-tool-{index}"
        result = f"第 {index + 1} 轮完整工具证据：" + ("详情与依据。" * 30)
        expected_results.append(result)
        messages.extend(
            [
                AIMessage(
                    content="",
                    tool_calls=[{"name": "lookup", "args": {}, "id": call_id, "type": "tool_call"}],
                ),
                ToolMessage(content=result, tool_call_id=call_id),
            ]
        )

    visible = _mask_observations(messages, soft_trigger_tokens=500_000)

    assert [str(message.content) for message in visible if isinstance(message, ToolMessage)] == (
        expected_results
    )


def test_observation_masking_starts_at_65_percent_and_compaction_stays_at_85_percent() -> None:
    messages: list[BaseMessage] = [HumanMessage(content="请综合这些项目证据。")]
    expected_results: list[str] = []
    for index in range(3):
        call_id = f"small-tool-{index}"
        result = f"第 {index + 1} 轮完整工具证据：" + ("细节与依据。" * 250)
        expected_results.append(result)
        messages.extend(
            [
                AIMessage(
                    content="",
                    tool_calls=[{"name": "lookup", "args": {}, "id": call_id, "type": "tool_call"}],
                ),
                ToolMessage(content=result, tool_call_id=call_id),
            ]
        )

    visible = _mask_observations(messages, soft_trigger_tokens=1_000)
    visible_results = [
        str(message.content) for message in visible if isinstance(message, ToolMessage)
    ]

    assert visible_results[0].startswith("[已折叠早期工具结果:")
    assert visible_results[1:] == expected_results[-2:]

    async def run() -> None:
        context = _context(
            budget={
                "modelWindowTokens": 10_000,
                "hardInputTokens": 10_000,
                "softTriggerTokens": 8_500,
                "compactionTargetTokens": 4_250,
            }
        )
        caller = ScriptedCaller(
            turns=[_ai(content="已压缩的会话摘要。"), _ai(content="最终回答。")]
        )
        sink = FakeEventSink()
        await _run_graph(
            caller,
            FakeJavaTools(),
            sink,
            context,
            history=(
                HumanMessage(content="历史问题" * 3_500),
                AIMessage(content="历史回答" * 3_500),
            ),
        )

        assert len(caller.calls) == 2
        types = [event_type for event_type, _payload in collected_events(sink)]
        assert "CONTEXT_COMPACTED" in types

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


def test_successful_java_read_tool_citations_reach_final_state() -> None:
    async def run() -> None:
        citation = {
            "documentId": "55555555-5555-4555-8555-555555555555",
            "chunkNo": 29,
            "contentHash": "a" * 64,
            "bodySnapshotId": "66666666-6666-4666-8666-666666666666",
            "similarity": 1.0,
            "quote": "PostgreSQL PITR 恢复步骤。",
        }
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "read_document_section", "id": "read-citation", "args": {}}),
                _ai(content="PITR 使用 WAL 归档恢复。"),
            ]
        )
        java = FakeJavaTools()
        java.responses["read_document_section"] = ToolInvocationResponse(
            status=ToolStatus.OK,
            result={"data": {"items": []}, "citations": [citation]},
        )
        state = await _run_graph(caller, java, FakeEventSink(), _context())

        assert state["citations"] == [
            {
                "documentId": citation["documentId"],
                "chunkNo": 29,
                "contentHash": citation["contentHash"],
                "bodySnapshotId": citation["bodySnapshotId"],
                "similarity": 1.0,
                "quote": citation["quote"],
            }
        ]

    asyncio.run(run())


def test_completion_citations_deduplicate_and_keep_the_latest_fifty() -> None:
    raw = [
        {
            "documentId": str(_uuid.UUID(int=1)),
            "chunkNo": index,
            "contentHash": f"{index:064x}",
            "bodySnapshotId": str(_uuid.UUID(int=2)),
            "quote": f"quote-{index}",
        }
        for index in range(61)
    ]

    citations = _citations_of(raw)

    assert len(citations) == 50
    assert citations[0].chunk_no == 11
    assert citations[-1].chunk_no == 60


def test_paused_continuation_appends_the_persisted_user_message() -> None:
    message_id = "77777777-7777-4777-8777-777777777777"
    command = resume_command(
        {
            "kind": "PAUSED_CONTINUATION",
            "user_message_id": message_id,
            "user_answer": "重点补上 K8s 和 SkyWalking 部分，继续吧",
        }
    )

    messages = command.update["messages"]
    assert len(messages) == 1
    assert isinstance(messages[0], HumanMessage)
    assert messages[0].id == message_id
    assert messages[0].content == "重点补上 K8s 和 SkyWalking 部分，继续吧"


def test_java_tool_is_not_started_or_completed_twice_by_python() -> None:
    """Java 回调工具只由 Java 写 STARTED/COMPLETED；Python 仅负责 PROPOSED。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-java-1", "args": {}}),
                _ai(content="完成。"),
            ]
        )
        sink = FakeEventSink()
        await _run_graph(caller, FakeJavaTools(), sink, _context())

        event_types = [
            event_type
            for event_type, payload in collected_events(sink)
            if payload.get("toolCallId") == "call-java-1"
        ]
        assert event_types == ["TOOL_CALL_PROPOSED"]

    asyncio.run(run())


def test_model_completed_and_proposal_are_flushed_before_java_execution() -> None:
    """Java 工具真正执行前，MODEL_COMPLETED 与 TOOL_CALL_PROPOSED 必须已落库。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai({"name": "list_tasks", "id": "call-flush-1", "args": {}}),
                _ai(content="完成。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        visible_before_execute: list[tuple[str, dict[str, Any]]] = []

        def before_invoke(tool_name: str) -> None:
            assert tool_name == "list_tasks"
            visible_before_execute.extend(collected_events(sink))

        java.before_invoke = before_invoke
        await _run_graph(caller, java, sink, _context())

        types = [event_type for event_type, _payload in visible_before_execute]
        assert "MODEL_COMPLETED" in types
        assert "TOOL_CALL_PROPOSED" in types
        assert types.index("MODEL_COMPLETED") < types.index("TOOL_CALL_PROPOSED")
        assert "TOOL_CALL_STARTED" not in types

    asyncio.run(run())


def test_v2_none_token_caps_ignore_more_than_fifty_thousand_prior_input() -> None:
    """V2 的 max_input_tokens=None 不设累计上限，60K 已用量仍应继续正常工具推理。"""

    async def run() -> None:
        context = _context(
            limits={
                "maxSteps": 12,
                "maxToolCalls": 8,
                "maxChildren": 3,
                "maxInputTokens": None,
                "maxOutputTokens": None,
                "stepsUsed": 0,
                "toolCallsUsed": 0,
                "childrenUsed": 0,
            }
        )
        caller = ScriptedCaller(turns=[_ai(content="基于已收集事实继续正常回答。")])
        state = await _run_graph(
            caller,
            FakeJavaTools(),
            FakeEventSink(),
            context,
            state_overrides={"input_tokens": 60_001},
        )

        assert state["final"] == "基于已收集事实继续正常回答。"
        assert len(caller.calls) == 1
        assert caller.tool_definitions[0], "首次调用仍是正常 agent 节点，而非 synthesize"
        assert all(
            "禁止继续调用任何工具" not in str(message.content) for message in caller.calls[0]
        )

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


def test_steps_limit_synthesizes_with_tools_disabled() -> None:
    """步数触达 max_steps-1 → synthesize 仍调用模型，但必须禁用工具并产出真实答案。"""

    async def run() -> None:
        context = _context(
            limits={
                "maxSteps": 2,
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
                _ai(content="项目风险集中在交付排期，尚无阻塞。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, context)
        assert state.get("forced_final") is True
        assert state["final"] == "项目风险集中在交付排期，尚无阻塞。"
        assert len(caller.calls) == 2
        assert caller.tool_definitions[1] == []
        assert "禁止继续调用任何工具" in str(caller.calls[1][1].content)
        verified = [
            payload
            for event_type, payload in collected_events(sink)
            if event_type == "RESULT_VERIFIED"
        ]
        assert verified[-1]["forced"] is True

    asyncio.run(run())


def test_tool_call_limit_synthesizes_instead_of_empty_template() -> None:
    """工具预算触顶仍应让模型基于已收集事实合成，而不是返回固定上限模板。"""

    async def run() -> None:
        context = _context(
            limits={
                "maxSteps": 12,
                "maxToolCalls": 1,
                "maxChildren": 3,
                "stepsUsed": 0,
                "toolCallsUsed": 0,
                "childrenUsed": 0,
            }
        )
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {"name": "list_tasks", "id": "call-1", "args": {}},
                    content="我先检查一下项目任务。",
                ),
                _ai(content="已核实的任务与风险如下：交付排期存在风险。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        state = await _run_graph(caller, java, sink, context)

        assert state.get("forced_final") is True
        assert state["final"] == "已核实的任务与风险如下：交付排期存在风险。"
        assert len(java.executions) == 1
        assert caller.tool_definitions[1] == []
        assert state["tool_calls_used"] == 1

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
        event_types = [
            event_type
            for event_type, payload in collected_events(sink)
            if payload.get("toolCallId") == "call-s1"
        ]
        assert event_types == ["TOOL_CALL_PROPOSED", "TOOL_CALL_STARTED", "TOOL_CALL_COMPLETED"]

    asyncio.run(run())


def test_search_rejection_reason_is_exposed_without_query_leak(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """检索拒绝必须保留固定 reason/status，供受控日志与调用方定位；日志不含查询正文。"""

    async def run() -> None:
        caplog.set_level(logging.WARNING, logger="ai_collab_worker.agent.graph")
        query = "请检索项目里数据库恢复方案的隐藏查询"
        rejection = SearchRejectedError(
            503,
            "RETRIEVAL_DENSE_UNAVAILABLE",
            "provider_unavailable",
            message="查询向量化服务暂不可用",
            retryable=True,
        )
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {
                        "name": "search_project_knowledge",
                        "id": "call-rejected",
                        "args": {"query": query},
                    }
                ),
                _ai(content="检索失败，先根据已有信息回答。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(
            caller,
            java,
            sink,
            _context(),
            search=RejectingSearchPipeline(rejection),
        )

        failed = [
            payload
            for event_type, payload in collected_events(sink)
            if event_type == "TOOL_CALL_FAILED"
            and payload.get("toolName") == "search_project_knowledge"
        ]
        assert failed
        assert failed[0]["error"] == {
            "code": "SEARCH_REJECTED",
            "reason": "provider_unavailable",
            "status": 503,
            "retryable": True,
        }
        assert "reason=provider_unavailable" in caplog.text
        assert query not in caplog.text

    asyncio.run(run())


def test_events_emitted_with_whitelist_types() -> None:
    """事件白名单（§3.7）：MODEL_STARTED/COMPLETED/TOOL_CALL_* 依序上报且无越界类型。"""

    from ai_collab_worker.contract.agent_run import ALLOWED_EVENT_TYPES

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {
                        "name": "search_project_knowledge",
                        "id": "call-local-wire",
                        "args": {"query": "项目风险"},
                    }
                ),
                _ai(content="完成。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(caller, java, sink, _context(), search=FakeSearchPipeline(hits=[]))
        types = [t for t, _payload in collected_events(sink)]
        assert types[0] == "MODEL_STARTED"
        assert "MODEL_COMPLETED" in types
        assert "TOOL_CALL_STARTED" in types
        assert "RESULT_VERIFIED" in types
        assert all(t in ALLOWED_EVENT_TYPES for t in types)

    asyncio.run(run())


def test_model_completed_payload_matches_java_wire_fields() -> None:
    """MODEL_COMPLETED 载荷与 Java recorder 对齐：toolCallCount 为主键，toolCalls 兼容保留。"""

    async def run() -> None:
        caller = ScriptedCaller(
            turns=[
                _ai(
                    {"name": "list_tasks", "id": "call-1", "args": {}},
                    {"name": "list_tasks", "id": "call-2", "args": {"status": "OPEN"}},
                ),
                _ai(content="共 3 个进行中任务。"),
            ]
        )
        java = FakeJavaTools()
        sink = FakeEventSink()
        await _run_graph(caller, java, sink, _context())

        completed = [
            payload
            for event_type, payload in collected_events(sink)
            if event_type == "MODEL_COMPLETED"
        ]
        assert len(completed) == 2

        first, final = completed
        # 第一轮：模型请求了 2 个工具，但工具尚未执行，toolCallsUsed 仍为 0。
        assert first["toolCallCount"] == 2
        assert first["toolCalls"] == 2
        assert first["stepsUsed"] == 1
        assert first["toolCallsUsed"] == 0
        assert first["provider"] == "scripted"
        assert first["model"] == "scripted-1"
        assert first["modelCallId"] == f"{RUN_ID}:mc1"

        # 第二轮：工具已执行完毕，步数与工具数随本轮结束值上报。
        assert final["toolCallCount"] == 0
        assert final["toolCalls"] == 0
        assert final["stepsUsed"] == 2
        assert final["toolCallsUsed"] == 2
        assert final["modelCallId"] == f"{RUN_ID}:mc2"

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
