"""Agent 推理图（P4 契约 §5.1）：``prepare → agent ⇄ tools → finalize`` + 调研子 Agent。

结构：

- ``prepare``：计划事件（context.plan 存在时 ``PLAN_CREATED``）；
- ``agent``：绑定工具的流式模型调用；``MODEL_STARTED/COMPLETED`` 事件 + deltas；步数 /
  工具数 / token 上限触达 → ``Command(goto=finalize)`` 强制收尾；
- ``tools``：逐 ``tool_call`` 执行——``search_project_knowledge`` 是唯一 Python 本地工具
  （进程内 ``KnowledgeSearchPipeline`` 直调，``visibleDocumentIds`` 来自 context，
  空集合=不检索）；``delegate_document_research`` 拦截转 ``Send`` 并行子 Agent
  （≤ ``maxChildren``）；写工具 ``PENDING_APPROVAL`` / ``PENDING_USER_INPUT`` →
  ``interrupt()`` 挂起；无进展护栏（连续 ``NO_PROGRESS_ROUNDS`` 轮重复相同调用 →
  ``AGENT_NO_PROGRESS`` 失败）；
- ``research``（子 Agent）：受限工具集（只读）+ 小循环，结果经 ``operator.add`` 汇合；
- ``research_join``：``DELEGATION_COMPLETED/FAILED`` 事件 + 委派 tool_call 的应答消息；
- ``finalize``：最终消息 + 引用 + ``RESULT_VERIFIED``。

凭据红线：``RuntimeHandle``（bearer token 等）经 ``RunnableConfig.configurable`` 进入节点，
**绝不进入 state**；state 只含消息文本、工具参数/结果 JSON、计数器与引用身份，可被
pickle / ormsgpack 序列化（``Lease`` 一旦混入会被其序列化拒绝防线拦下）。
``invocationId`` 优先取 ``tool_call.id``、否则确定性派生，``turnSequence/ordinal`` 由
checkpoint 状态计数器承载，恢复重跑重算一致（§5.7 幂等）。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import uuid
from collections.abc import Mapping
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Final, cast

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage, ToolMessage
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, Send, interrupt

from ai_collab_worker.agent.events import RunEventEmitter
from ai_collab_worker.agent.model import (
    AgentModelCaller,
    ModelCallContext,
    build_tool_definitions,
)
from ai_collab_worker.agent.prompts import ComposedPrompt
from ai_collab_worker.agent.state import (
    NO_PROGRESS_ROUNDS,
    AgentGraphState,
    CitationIdentity,
    DelegationSpecDict,
    RunSpecDict,
)
from ai_collab_worker.agent.tools_client import (
    JavaToolClient,
    canonical_arguments_json,
    invocation_id_for,
    result_to_tool_content,
)
from ai_collab_worker.clients.java_internal import JavaInternalClient
from ai_collab_worker.contract.agent_run import AgentRunContext, ToolInvocationResponse, ToolStatus
from ai_collab_worker.contract.knowledge_qa import SEARCH_DEADLINE_MS
from ai_collab_worker.contract.knowledge_search import (
    KnowledgeSearchRequest,
    QueryRole,
    RerankMode,
    RetrievalStrategy,
    SearchIntent,
    SearchQuery,
)
from ai_collab_worker.models.kernel import ModelKernel

if TYPE_CHECKING:
    from collections.abc import Callable, Mapping, Sequence
    from collections.abc import Coroutine as _Coroutine

    from langchain_core.runnables import RunnableConfig
    from langgraph.checkpoint.base import BaseCheckpointSaver
    from langgraph.graph.state import CompiledStateGraph

    from ai_collab_worker.agent.prompts import AgentPromptComposer
    from ai_collab_worker.retrieval.pipeline import KnowledgeSearchPipeline

    type NodeReturn = "dict[str, Any] | Command[Any] | None"
    type NodeFn = Callable[[AgentGraphState, RunnableConfig], _Coroutine[Any, Any, NodeReturn]]
    type BranchFn = Callable[[DelegationSpecDict, RunnableConfig], _Coroutine[Any, Any, NodeReturn]]

logger: Final[logging.Logger] = logging.getLogger(__name__)

#: Java 工具注册表中由图内拦截、不发给 tool-invocations 端点的两个特殊工具。
DELEGATE_TOOL: Final[str] = "delegate_document_research"
SEARCH_TOOL: Final[str] = "search_project_knowledge"

#: 调研子 Agent 的小循环上限与摘要长度。
SUB_MAX_STEPS: Final[int] = 3
SUB_SUMMARY_MAX: Final[int] = 4_000
#: 本地检索 hit 的正文字数上限（进模型上下文与引用 quote 分别再截断）。
HIT_CONTENT_MAX: Final[int] = 1_200
#: 引用 quote 截断（与 QA 管线同口径，Java ``insertCitation`` 1000 code points）。
QUOTE_MAX_CODE_POINTS: Final[int] = 1_000
#: 本地检索 deadline（与 QA 进程内直调一致）。
LOCAL_SEARCH_DEADLINE_MS: Final[int] = SEARCH_DEADLINE_MS

#: 步数/工具数/token 上限触达时的收尾文案（AgentConvergencePolicy 语义的保守等价）。
FORCED_FINAL_TEXT: Final[str] = (
    "已达到本轮执行的步数或资源上限，以下基于当前已收集的信息收尾；如需继续，请发起新一轮处理。"
)


class AgentGuardError(Exception):
    """循环护栏触发的失败（``fail`` 语义，``retryable=False``；code 对齐现状错误码）。"""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message


class RuntimeHandle:
    """一次 claim 的运行期身份（``config.configurable`` 传入；**绝不入 state/checkpoint**）。"""

    __slots__ = ("epoch", "project_id", "run_id", "token_fn", "user_id", "worker_id")

    def __init__(
        self,
        *,
        run_id: str,
        epoch: int,
        worker_id: str,
        user_id: uuid.UUID,
        project_id: uuid.UUID,
        token_fn: Callable[[], str],
    ) -> None:
        self.run_id = run_id
        self.epoch = epoch
        self.worker_id = worker_id
        self.user_id = user_id
        self.project_id = project_id
        self.token_fn = token_fn

    def model_ctx(self) -> ModelCallContext:
        return ModelCallContext(
            user_id=self.user_id,
            project_id=self.project_id,
            run_id=self.run_id,
            bearer_token=self.token_fn(),
        )

    def __repr__(self) -> str:  # 不输出令牌
        return f"RuntimeHandle(run_id={self.run_id}, epoch={self.epoch}, worker={self.worker_id})"


@dataclass(frozen=True)
class AgentGraphDeps:
    """一次 run 的图依赖（handler 在 claim 后构造；服务对象与 emitter 不入 state）。"""

    java: JavaInternalClient
    kernel: ModelKernel
    model: AgentModelCaller
    composer: AgentPromptComposer
    emitter: RunEventEmitter
    tool_client: JavaToolClient
    search: KnowledgeSearchPipeline | None = None


def runtime_of(config: RunnableConfig) -> RuntimeHandle:
    """从 ``RunnableConfig`` 取运行期身份（handler 保证已注入）。"""

    raw_configurable: Any = dict(config).get("configurable") or {}
    configurable: Mapping[str, Any] = (
        raw_configurable if isinstance(raw_configurable, Mapping) else {}
    )
    handle = configurable.get("agent_runtime")
    if not isinstance(handle, RuntimeHandle):
        msg = "config.configurable 缺少 agent_runtime（RuntimeHandle）"
        raise RuntimeError(msg)
    return handle


# --------------------------------------------------------------------------- #
# 初始状态与恢复入口
# --------------------------------------------------------------------------- #


def build_spec(context: AgentRunContext, *, search_top_k: int) -> RunSpecDict:
    """context → 可序列化的 ``RunSpecDict``（``EXHAUSTED`` 时剥空工具列表）。"""

    tools = () if context.is_budget_exhausted else context.tools
    return {
        "tools": [
            {
                "name": tool.name,
                "description": tool.description,
                "parameters": dict(tool.parameters_schema),
                "kind": tool.kind.value,
            }
            for tool in tools
        ],
        "visible_document_ids": list(context.visible_document_ids),
        "max_steps": context.limits.max_steps,
        "max_tool_calls": context.limits.max_tool_calls,
        "max_children": context.limits.max_children,
        "max_input_tokens": context.limits.max_input_tokens,
        "max_output_tokens": context.limits.max_output_tokens,
        "budget_exhausted": context.is_budget_exhausted,
        "search_top_k": search_top_k,
        "write_enabled": context.scenario.write_enabled,
        "scenario_key": context.scenario.key,
    }


def build_initial_state(
    context: AgentRunContext,
    composed: ComposedPrompt,
    spec: RunSpecDict,
) -> AgentGraphState:
    """全新 run 的初始 state（resume / 崩溃恢复不从这里进入）。"""

    messages: list[BaseMessage] = [SystemMessage(content=composed.system)]
    messages.extend(composed.history)
    messages.append(HumanMessage(content=composed.first_user))
    for index, message in enumerate(messages):
        if not getattr(message, "id", None):
            message.id = f"init-{index}"
    return {
        "spec": spec,
        "plan": context.plan,
        "messages": cast("list[Any]", messages),
        "event_seq": context.event_seq_base,
        "model_call_seq": 0,
        "turn_seq": 0,
        "tool_ordinal": 0,
        "steps_used": context.limits.steps_used,
        "tool_calls_used": context.limits.tool_calls_used,
        "children_used": context.limits.children_used,
        "input_tokens": 0,
        "output_tokens": 0,
        "no_progress_streak": 0,
        "citations": [],
        "subagent_results": [],
        "model_provider": "",
        "model_name": "",
        "forced_final": False,
    }


def resume_command(pending: dict[str, Any]) -> Command[Any]:
    """审批/用户输入 resume 的入口（§5.4.3：``Command(resume=pendingResume)``）。"""

    return Command(resume=pending)


# --------------------------------------------------------------------------- #
# 节点
# --------------------------------------------------------------------------- #


def _make_prepare(deps: AgentGraphDeps) -> NodeFn:
    async def prepare(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:  # noqa: ARG001 - LangGraph 以关键字传入 config
        plan = state.get("plan")
        if not plan:
            return {}
        seq = int(state.get("event_seq", 0))
        deps.emitter.emit(seq, "PLAN_CREATED", {"plan": plan})
        return {"event_seq": seq + 1}

    return prepare


def _make_agent(deps: AgentGraphDeps) -> NodeFn:
    async def agent(
        state: AgentGraphState, config: RunnableConfig
    ) -> Command[Any] | dict[str, Any]:
        runtime = runtime_of(config)
        spec = state["spec"]
        steps_used = int(state.get("steps_used", 0))
        # 强制收尾（AgentConvergencePolicy 语义）：步数 / 工具数 / 输入输出 token 上限。
        forced = (
            steps_used >= int(spec["max_steps"])
            or int(state.get("tool_calls_used", 0)) >= int(spec["max_tool_calls"])
            or int(state.get("output_tokens", 0)) >= int(spec["max_output_tokens"])
            or int(state.get("input_tokens", 0)) >= int(spec["max_input_tokens"])
        )
        if forced:
            # 强制收尾走 state 标志 + 条件边路由（Command goto 会与条件边并发调度
            # finalize/tools，两个节点同一步写 event_seq 触发 InvalidUpdateError）。
            return {"forced_final": True}

        seq = int(state.get("event_seq", 0))
        call_seq = int(state.get("model_call_seq", 0)) + 1
        model_call_id = f"{runtime.run_id}:mc{call_seq}"
        deps.emitter.emit(seq, "MODEL_STARTED", {"modelCallId": model_call_id})

        cumulative: list[str] = []

        def on_delta(text: str) -> None:
            cumulative.append(text)
            deps.emitter.add_delta(model_call_id, "".join(cumulative))

        outcome = await deps.model.call(
            state.get("messages") or [],
            tools=build_tool_definitions(spec["tools"]),
            on_delta=on_delta,
            ctx=runtime.model_ctx(),
        )
        message = outcome.message
        if not getattr(message, "id", None):
            message.id = model_call_id  # 确定性 id：恢复重跑时 add_messages 幂等合并

        tool_calls = _tool_calls_of(message)
        deps.emitter.emit(
            seq + 1,
            "MODEL_COMPLETED",
            {
                "modelCallId": model_call_id,
                "inputTokens": outcome.input_tokens,
                "outputTokens": outcome.output_tokens,
                "toolCalls": len(tool_calls),
                "latencyMs": outcome.latency_ms,
            },
        )
        deps.emitter.add_delta(model_call_id, "".join(cumulative), final=True)
        return {
            "messages": [message],
            "event_seq": seq + 2,
            "model_call_seq": call_seq,
            "turn_seq": int(state.get("turn_seq", 0)) + 1,
            "steps_used": steps_used + 1,
            "input_tokens": outcome.input_tokens,
            "output_tokens": outcome.output_tokens,
            "model_provider": outcome.provider,
            "model_name": outcome.model,
        }

    return agent


def _make_tools(deps: AgentGraphDeps) -> NodeFn:
    async def tools(
        state: AgentGraphState, config: RunnableConfig
    ) -> Command[Any] | dict[str, Any]:
        runtime = runtime_of(config)
        spec = state["spec"]
        emitter = deps.emitter
        last = _last_ai_message(state)
        tool_calls = _tool_calls_of(last)
        invalid_calls = list(getattr(last, "invalid_tool_calls", None) or []) if last else []
        if not tool_calls and not invalid_calls:
            return {"messages": []}

        seq = int(state.get("event_seq", 0))
        turn_seq = int(state.get("turn_seq", 0))
        ordinal_base = int(state.get("tool_ordinal", 0))
        tool_calls_used = int(state.get("tool_calls_used", 0))
        messages_out: list[ToolMessage] = []
        new_citations: list[CitationIdentity] = []
        delegation_calls: list[tuple[str, dict[str, Any]]] = []

        for index, call in enumerate(tool_calls):
            name = str(call.get("name") or "")
            arguments = dict(call.get("args") or {})
            tool_call_id = str(call.get("id") or "")
            ordinal = ordinal_base + index + 1
            emitter.emit(
                seq,
                "TOOL_CALL_PROPOSED",
                {"toolCallId": tool_call_id, "toolName": name, "arguments": arguments},
            )
            seq += 1

            if name == DELEGATE_TOOL:
                delegation_calls.append((tool_call_id, arguments))
                continue

            emitter.emit(seq, "TOOL_CALL_STARTED", {"toolCallId": tool_call_id, "toolName": name})
            seq += 1

            if name == SEARCH_TOOL:
                # 红线：search_project_knowledge 是唯一 Python 本地工具，不走 Java。
                response, citations = await _run_local_search(deps, spec, runtime, arguments)
                new_citations.extend(citations)
            else:
                invocation_id = invocation_id_for(
                    run_id=runtime.run_id,
                    turn_sequence=turn_seq,
                    ordinal=ordinal,
                    tool_name=name,
                    arguments=arguments,
                    tool_call_id=tool_call_id or None,
                )
                response = await deps.tool_client.invoke(
                    tool_name=name,
                    arguments=arguments,
                    invocation_id=invocation_id,
                    turn_sequence=turn_seq,
                    ordinal=ordinal,
                )

            if response.status is ToolStatus.PENDING_APPROVAL:
                approval = _interrupt_for_approval(
                    invocation_id=invocation_id if name != SEARCH_TOOL else tool_call_id,
                    tool_name=name,
                    arguments=arguments,
                    response=response,
                )
                approved = str(approval.get("proposal_status") or "") == "APPROVED"
                emitter.emit(
                    seq,
                    "TOOL_CALL_COMPLETED" if approved else "TOOL_CALL_FAILED",
                    {
                        "toolCallId": tool_call_id,
                        "toolName": name,
                        "status": "OK" if approved else "REJECTED",
                        "proposalId": approval.get("proposalId"),
                    },
                )
                seq += 1
                messages_out.append(_approval_tool_message(tool_call_id, approval))
                tool_calls_used += 1
                continue
            if response.status is ToolStatus.PENDING_USER_INPUT:
                emitter.emit(
                    seq,
                    "WAITING_FOR_USER_INPUT",
                    {"toolCallId": tool_call_id, "question": response.question or ""},
                )
                seq += 1
                answer = _interrupt_for_user_input(response)
                messages_out.append(
                    ToolMessage(
                        content=answer if answer else "（用户未提供回答）",
                        tool_call_id=tool_call_id,
                    )
                )
                tool_calls_used += 1
                continue

            payload_event = "TOOL_CALL_COMPLETED"
            if response.status in (ToolStatus.FAILED, ToolStatus.REJECTED):
                payload_event = "TOOL_CALL_FAILED"
            emitter.emit(
                seq,
                payload_event,
                {
                    "toolCallId": tool_call_id,
                    "toolName": name,
                    "status": response.status.value,
                    "error": response.error,
                },
            )
            seq += 1
            messages_out.append(
                ToolMessage(content=result_to_tool_content(response), tool_call_id=tool_call_id)
            )
            tool_calls_used += 1

        # 形状非法的 tool_call：给模型回一条错误应答，避免下一轮 API 报"调用未应答"。
        for index, invalid in enumerate(invalid_calls):
            messages_out.append(
                ToolMessage(
                    content=json.dumps(
                        {"status": "FAILED", "error": {"code": "INVALID_TOOL_CALL"}},
                        ensure_ascii=False,
                        separators=(",", ":"),
                    ),
                    tool_call_id=str(getattr(invalid, "id", None) or f"invalid-{index + 1}"),
                )
            )

        if delegation_calls:
            return _finish_delegation(deps, state, seq, tool_calls, messages_out, delegation_calls)

        # ---- 无进展护栏（§5.1：连续 N 轮重复相同调用 → AGENT_NO_PROGRESS） ----
        signature = _tool_signature(tool_calls)
        streak = int(state.get("no_progress_streak", 0))
        if signature is not None and signature == state.get("last_tool_signature"):
            streak += 1
            if streak + 1 >= NO_PROGRESS_ROUNDS:
                raise AgentGuardError(
                    "AGENT_NO_PROGRESS", f"连续 {streak + 1} 轮重复相同的工具调用"
                )
        else:
            streak = 0
        return {
            "messages": messages_out,
            "citations": new_citations,
            "event_seq": seq,
            "tool_calls_used": tool_calls_used,
            "tool_ordinal": ordinal_base + len(tool_calls) + len(invalid_calls),
            "no_progress_streak": streak,
            "last_tool_signature": signature,
        }

    return tools


def _make_research(deps: AgentGraphDeps) -> BranchFn:
    async def research(branch: DelegationSpecDict, config: RunnableConfig) -> dict[str, Any]:
        runtime = runtime_of(config)
        objective = str(branch.get("objective") or "")
        spec = branch["spec"]
        messages: list[BaseMessage] = list(branch.get("messages") or [])
        index = int(branch.get("subagent_index") or 0)
        tool_defs = build_tool_definitions(
            [tool for tool in spec["tools"] if tool.get("kind") == "READ_ONLY"]
        )
        citations: list[CitationIdentity] = []
        executed = 0
        input_tokens = 0
        output_tokens = 0
        try:
            for step in range(SUB_MAX_STEPS):
                outcome = await deps.model.call(
                    messages,
                    tools=tool_defs,
                    on_delta=None,
                    ctx=runtime.model_ctx(),
                )
                message = outcome.message
                input_tokens += outcome.input_tokens
                output_tokens += outcome.output_tokens
                if not getattr(message, "id", None):
                    message.id = f"{runtime.run_id}:sub{index}:mc{step}"
                messages.append(message)
                tool_calls = _tool_calls_of(message)
                if not tool_calls:
                    return {
                        "subagent_results": [
                            {
                                "objective": objective,
                                "summary": _text_of(message)[:SUB_SUMMARY_MAX],
                                "success": True,
                                "toolCalls": executed,
                            }
                        ],
                        "citations": citations,
                        "input_tokens": input_tokens,
                        "output_tokens": output_tokens,
                    }
                for call_index, call in enumerate(tool_calls):
                    name = str(call.get("name") or "")
                    arguments = dict(call.get("args") or {})
                    call_id = str(call.get("id") or "")
                    invocation_id = invocation_id_for(
                        run_id=runtime.run_id,
                        turn_sequence=step + 1,
                        ordinal=call_index + 1,
                        tool_name=name,
                        arguments=arguments,
                        tool_call_id=call_id or None,
                        subagent_index=index,
                    )
                    if name == SEARCH_TOOL:
                        response, sub_citations = await _run_local_search(
                            deps, spec, runtime, arguments
                        )
                        citations.extend(sub_citations)
                    else:
                        response = await deps.tool_client.invoke(
                            tool_name=name,
                            arguments=arguments,
                            invocation_id=invocation_id,
                            turn_sequence=step + 1,
                            ordinal=call_index + 1,
                        )
                    messages.append(
                        ToolMessage(
                            content=result_to_tool_content(response),
                            tool_call_id=call_id,
                        )
                    )
                    executed += 1
            return {
                "subagent_results": [
                    {
                        "objective": objective,
                        "summary": "调研步数用尽，未得出结论",
                        "success": False,
                        "toolCalls": executed,
                    }
                ],
                "citations": citations,
                "input_tokens": input_tokens,
                "output_tokens": output_tokens,
            }
        except Exception as exc:  # 子 Agent 失败被吸收为 DELEGATION_FAILED，不上抛。
            logger.warning("agent research branch failed error=%s", type(exc).__name__)
            return {
                "subagent_results": [
                    {
                        "objective": objective,
                        "summary": f"调研失败：{type(exc).__name__}",
                        "success": False,
                        "toolCalls": executed,
                    }
                ],
                "citations": citations,
                "input_tokens": input_tokens,
                "output_tokens": output_tokens,
            }

    return research


def _make_research_join(deps: AgentGraphDeps) -> NodeFn:
    async def research_join(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:  # noqa: ARG001 - LangGraph 以关键字传入 config
        results = list(state.get("subagent_results") or [])
        reported = int(state.get("delegation_reported", 0))
        pending_ids = list(state.get("pending_delegation_tool_call_ids") or [])
        seq = int(state.get("event_seq", 0))
        for result in results[reported:]:
            event_type = "DELEGATION_COMPLETED" if result.get("success") else "DELEGATION_FAILED"
            deps.emitter.emit(
                seq,
                event_type,
                {
                    "objective": result.get("objective"),
                    "summary": result.get("summary"),
                    "toolCalls": result.get("toolCalls"),
                },
            )
            seq += 1
        messages: list[ToolMessage] = []
        if pending_ids:
            digest = json.dumps(
                [
                    {
                        "objective": result.get("objective"),
                        "summary": result.get("summary"),
                        "success": bool(result.get("success")),
                    }
                    for result in results[reported:]
                ],
                ensure_ascii=False,
                separators=(",", ":"),
            )
            body = json.dumps(
                {"status": "OK", "result": {"delegations": digest[:SUB_SUMMARY_MAX]}},
                ensure_ascii=False,
                separators=(",", ":"),
            )
            for tool_call_id in pending_ids:
                messages.append(ToolMessage(content=body, tool_call_id=tool_call_id))
        return {
            "messages": messages,
            "event_seq": seq,
            "delegation_reported": len(results),
            "pending_delegation_tool_call_ids": [],
        }

    return research_join


def _make_finalize(deps: AgentGraphDeps) -> NodeFn:
    async def finalize(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:  # noqa: ARG001 - LangGraph 以关键字传入 config
        seq = int(state.get("event_seq", 0))
        citations = list(state.get("citations") or [])
        final_text = _final_message_text(state)
        deps.emitter.emit(
            seq,
            "RESULT_VERIFIED",
            {"citations": len(citations), "forced": bool(state.get("forced_final", False))},
        )
        await deps.emitter.flush()  # 节点边界刷批
        return {"event_seq": seq + 1, "final": final_text}

    return finalize


# --------------------------------------------------------------------------- #
# 路由与装配
# --------------------------------------------------------------------------- #


def _route_after_agent(state: AgentGraphState) -> str:
    if bool(state.get("forced_final", False)):
        return "finalize"
    last = _last_ai_message(state)
    if last is not None and (_tool_calls_of(last) or getattr(last, "invalid_tool_calls", None)):
        return "tools"
    return "finalize"


def build_agent_graph(
    deps: AgentGraphDeps,
    *,
    checkpointer: BaseCheckpointSaver[Any],
) -> CompiledStateGraph[Any]:
    """编译一次 run 的推理图（``thread_id=runId``；checkpointer 由 runtime_db 提供）。"""

    builder = StateGraph(AgentGraphState)
    builder.add_node("prepare", cast("Any", _make_prepare(deps)))
    builder.add_node("agent", cast("Any", _make_agent(deps)))
    builder.add_node("tools", cast("Any", _make_tools(deps)))
    builder.add_node("research", cast("Any", _make_research(deps)), input_schema=DelegationSpecDict)
    builder.add_node("research_join", cast("Any", _make_research_join(deps)))
    builder.add_node("finalize", cast("Any", _make_finalize(deps)))
    builder.add_edge(START, "prepare")
    builder.add_edge("prepare", "agent")
    builder.add_conditional_edges(
        "agent", _route_after_agent, {"tools": "tools", "finalize": "finalize"}
    )
    builder.add_edge("tools", "agent")
    builder.add_edge("research", "research_join")
    builder.add_edge("research_join", "agent")
    builder.add_edge("finalize", END)
    return builder.compile(checkpointer=checkpointer)


# --------------------------------------------------------------------------- #
# 内部工具
# --------------------------------------------------------------------------- #


def _tool_calls_of(message: BaseMessage | None) -> list[dict[str, Any]]:
    if message is None:
        return []
    raw = getattr(message, "tool_calls", None)
    if not raw:
        return []
    return [dict(call) for call in raw if isinstance(call, dict)]


def _last_ai_message(state: AgentGraphState) -> AIMessage | None:
    messages = state.get("messages") or []
    for message in reversed(messages):
        if isinstance(message, AIMessage):
            return message
    return None


def _text_of(message: BaseMessage) -> str:
    text = getattr(message, "text", None)
    return text if isinstance(text, str) else str(message.content)


def _final_message_text(state: AgentGraphState) -> str:
    messages = state.get("messages") or []
    for message in reversed(messages):
        if isinstance(message, AIMessage):
            text = _text_of(message).strip()
            if text:
                return text
    return FORCED_FINAL_TEXT


def _tool_signature(tool_calls: Sequence[Mapping[str, Any]]) -> str | None:
    """本轮工具调用签名（重复调用判定）；无调用返回 ``None``。"""

    if not tool_calls:
        return None
    items = [
        [str(call.get("name") or ""), canonical_arguments_json(dict(call.get("args") or {}))]
        for call in tool_calls
    ]
    digest = json.dumps(items, ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(digest.encode("utf-8")).hexdigest()


def _interrupt_for_approval(
    *,
    invocation_id: str,
    tool_name: str,
    arguments: dict[str, Any],
    response: ToolInvocationResponse,
) -> dict[str, Any]:
    """写工具 ``PENDING_APPROVAL`` → ``interrupt()`` 挂起；resume 值来自 context.pendingResume。"""

    value = interrupt(
        {
            "kind": "APPROVAL",
            "invocationId": invocation_id,
            "toolName": tool_name,
            "arguments": arguments,
            "proposalId": response.proposal_id,
        }
    )
    return dict(value) if isinstance(value, dict) else {}


def _interrupt_for_user_input(response: ToolInvocationResponse) -> str:
    """``request_user_input`` → ``interrupt()``；resume 值携带 ``user_answer``。"""

    value = interrupt({"kind": "USER_INPUT", "question": response.question or ""})
    if isinstance(value, dict):
        return str(value.get("user_answer") or "")
    return str(value or "")


def _approval_tool_message(tool_call_id: str, approval: dict[str, Any]) -> ToolMessage:
    """resume 值（pendingResume，内部 snake_case 键）→ 写工具的应答消息（写执行在 Java）。"""

    approved = str(approval.get("proposal_status") or "") == "APPROVED"
    body: dict[str, Any] = {
        "status": "OK" if approved else "REJECTED",
        "approved": approved,
        "proposalId": approval.get("proposal_id"),
    }
    if approved:
        body["result"] = approval.get("proposal_result") or {}
    else:
        body["note"] = "提案被拒绝、过期或未批准，写操作未执行。"
    return ToolMessage(
        content=json.dumps(body, ensure_ascii=False, separators=(",", ":")),
        tool_call_id=tool_call_id,
    )


def _extract_objectives(delegation_calls: Sequence[tuple[str, dict[str, Any]]]) -> list[str]:
    objectives: list[str] = []
    for _call_id, arguments in delegation_calls:
        raw = arguments.get("objectives")
        if isinstance(raw, str):
            raw = [raw]
        if isinstance(raw, list):
            objectives.extend(str(item).strip() for item in raw if str(item).strip())
    return objectives


def _finish_delegation(
    deps: AgentGraphDeps,
    state: AgentGraphState,
    seq: int,
    tool_calls: Sequence[Mapping[str, Any]],
    messages_out: list[ToolMessage],
    delegation_calls: Sequence[tuple[str, dict[str, Any]]],
) -> Command[Any] | dict[str, Any]:
    """委派收口：发 ``DELEGATION_REQUESTED``，构造 ``Send`` 分支与委派应答。"""

    spec = state["spec"]
    children_used = int(state.get("children_used", 0))
    remaining = max(0, int(spec["max_children"]) - children_used)
    objectives = _extract_objectives(delegation_calls)[:remaining]
    dropped = len(_extract_objectives(delegation_calls)) - len(objectives)
    pending_ids = [call_id for call_id, _ in delegation_calls]
    updates: dict[str, Any] = {
        "children_used": children_used + len(objectives),
        "no_progress_streak": 0,
        "last_tool_signature": None,
        "tool_ordinal": int(state.get("tool_ordinal", 0)) + len(tool_calls),
    }
    if not objectives:
        # 委派配额用尽：直接给模型回"配额已用尽"应答，不再进入子 Agent。
        for tool_call_id in pending_ids:
            messages_out.append(
                ToolMessage(
                    content=json.dumps(
                        {"status": "OK", "result": {"note": "DELEGATION_QUOTA_EXHAUSTED"}},
                        ensure_ascii=False,
                        separators=(",", ":"),
                    ),
                    tool_call_id=tool_call_id,
                )
            )
        updates["pending_delegation_tool_call_ids"] = []
        return {
            "messages": messages_out,
            "citations": [],
            "event_seq": seq,
            "tool_calls_used": int(state.get("tool_calls_used", 0)) + len(pending_ids),
            **updates,
        }

    deps.emitter.emit(seq, "DELEGATION_REQUESTED", {"objectives": objectives, "dropped": dropped})
    sub_spec: RunSpecDict = {
        **spec,
        "tools": [tool for tool in spec["tools"] if tool.get("kind") == "READ_ONLY"],
        "max_steps": SUB_MAX_STEPS,
    }
    base_messages = list(state.get("messages") or [])
    system = (
        base_messages[0] if base_messages and isinstance(base_messages[0], SystemMessage) else None
    )
    sends: list[Send] = []
    for index, objective in enumerate(objectives):
        branch_messages: list[BaseMessage] = []
        if system is not None:
            branch_messages.append(system)
        branch_messages.append(HumanMessage(content=objective))
        branch: DelegationSpecDict = {
            "objective": objective,
            "messages": cast("list[Any]", branch_messages),
            "spec": sub_spec,
            "subagent_index": index,
        }
        sends.append(Send("research", dict(branch)))
    updates.update(
        {
            "messages": cast("list[Any]", messages_out),
            "citations": [],
            "event_seq": seq + 1,
            "pending_delegation_tool_call_ids": pending_ids,
        }
    )
    return Command(goto=sends, update=updates)


async def _run_local_search(
    deps: AgentGraphDeps,
    spec: RunSpecDict,
    runtime: RuntimeHandle,
    arguments: dict[str, Any],
) -> tuple[ToolInvocationResponse, list[CitationIdentity]]:
    """``search_project_knowledge`` 进程内直调（红线：visible 来自 context；空=不检索）。"""

    from ai_collab_worker.contract.knowledge_search import SearchRejectedError

    def _failed(code: str) -> tuple[ToolInvocationResponse, list[CitationIdentity]]:
        return (
            ToolInvocationResponse(status=ToolStatus.FAILED, executed=True, error={"code": code}),
            [],
        )

    visible: list[uuid.UUID] = []
    for raw in spec["visible_document_ids"]:
        try:
            visible.append(uuid.UUID(str(raw)))
        except ValueError:
            continue
    if not visible:
        response = ToolInvocationResponse(
            status=ToolStatus.OK,
            executed=True,
            result={"hits": [], "total": 0, "note": "NO_VISIBLE_DOCUMENTS"},
        )
        return response, []
    if deps.search is None:
        return _failed("RETRIEVAL_UNCONFIGURED")

    query = str(arguments.get("query") or arguments.get("question") or "").strip()[:2_000]
    if not query:
        return _failed("INVALID_ARGUMENTS")
    top_k = max(1, min(20, int(spec["search_top_k"])))
    request = KnowledgeSearchRequest(
        request_id=uuid.uuid4(),
        project_id=runtime.project_id,
        user_id=runtime.user_id,
        intent=SearchIntent.AGENT_RESEARCH,
        strategy=RetrievalStrategy.HYBRID,
        queries=(SearchQuery(text=query, role=QueryRole.PRIMARY),),
        original_query=query,
        visible_document_ids=tuple(visible),
        top_k=top_k,
        candidate_pool=max(top_k, min(50, 2 * top_k)),
        rerank=RerankMode.HEURISTIC,
        deadline_ms=LOCAL_SEARCH_DEADLINE_MS,
    )
    try:
        async with asyncio.timeout(LOCAL_SEARCH_DEADLINE_MS / 1000.0):
            search_response = await deps.search.execute(
                request,
                bearer_token=runtime.token_fn(),
                run_id=uuid.UUID(runtime.run_id),
            )
    except TimeoutError:
        return _failed("SEARCH_DEADLINE_EXCEEDED")
    except SearchRejectedError:
        return _failed("SEARCH_REJECTED")
    hits = [
        {
            "rank": hit.rank,
            "documentId": str(hit.document_id),
            "chunkNo": hit.chunk_no,
            "heading": hit.heading or "",
            "content": hit.content[:HIT_CONTENT_MAX],
            "score": hit.scores.final,
            "bodySnapshotId": str(hit.body_snapshot_id),
        }
        for hit in search_response.hits
    ]
    citations: list[CitationIdentity] = [
        {
            "documentId": str(hit.document_id),
            "chunkNo": hit.chunk_no,
            "contentHash": hit.content_hash,
            "bodySnapshotId": str(hit.body_snapshot_id),
            "rank": hit.rank,
            "similarity": hit.scores.final,
            "quote": hit.content[:QUOTE_MAX_CODE_POINTS],
        }
        for hit in search_response.hits
    ]
    return (
        ToolInvocationResponse(
            status=ToolStatus.OK,
            executed=True,
            result={"hits": hits, "total": len(hits)},
        ),
        citations,
    )


__all__ = [
    "DELEGATE_TOOL",
    "FORCED_FINAL_TEXT",
    "LOCAL_SEARCH_DEADLINE_MS",
    "SEARCH_TOOL",
    "SUB_MAX_STEPS",
    "AgentGraphDeps",
    "AgentGuardError",
    "RuntimeHandle",
    "build_agent_graph",
    "build_initial_state",
    "build_spec",
    "resume_command",
    "runtime_of",
]
