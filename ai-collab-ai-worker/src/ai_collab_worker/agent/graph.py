"""Agent 推理图（P4 契约 §5.1）：``prepare → [compact] → agent ⇄ tools → [synthesize] → finalize``。

结构：

- ``prepare``：计划事件（context.plan 存在时 ``PLAN_CREATED``）；
- ``compact``：进入模型前的窗口守卫。大窗口会话切到小窗口后，若当前消息与系统提示
  超过目标模型软压缩线（缺省按窗口 85%），先压缩成摘要并产生 ``CONTEXT_COMPACTED``；
- ``agent``：绑定工具的流式模型调用；``MODEL_STARTED/COMPLETED`` 事件 + deltas；步数 /
  工具数 / 会话预算 / V1 累计 token 上限触达 → 路由 ``synthesize``；
- ``synthesize``：禁用工具的最后 1 次流式合成调用；仅失败或空文本才退回固定兜底文案；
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
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Final, cast

from langchain_core.messages import (
    AIMessage,
    BaseMessage,
    HumanMessage,
    RemoveMessage,
    SystemMessage,
    ToolMessage,
)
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
    ToolSpecDict,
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
from ai_collab_worker.qa.assembly import estimate_tokens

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
LOAD_SKILL_TOOL: Final[str] = "load_skill"

#: 调研子 Agent 的小循环上限与摘要长度。
SUB_MAX_STEPS: Final[int] = 3
SUB_SUMMARY_MAX: Final[int] = 4_000
#: 本地检索 hit 的正文字数上限（进模型上下文与引用 quote 分别再截断）。
HIT_CONTENT_MAX: Final[int] = 1_200
#: 引用 quote 截断（与 QA 管线同口径，Java ``insertCitation`` 1000 code points）。
QUOTE_MAX_CODE_POINTS: Final[int] = 1_000
#: 本地检索 deadline（与 QA 进程内直调一致）。
LOCAL_SEARCH_DEADLINE_MS: Final[int] = SEARCH_DEADLINE_MS

#: 进入模型前的窗口守卫：Java 未下发软触发线时，按模型窗口的 85% 兜底。
PRE_COMPACT_WINDOW_RATIO: Final[float] = 0.85

#: 单次工具输出截断（2000 token）与 Observation Masking 保留轮次。
TOOL_OUTPUT_MAX_TOKENS: Final[int] = 2_000
TOOL_OUTPUT_HEAD_RATIO: Final[float] = 0.7
OBSERVATION_KEEP_TOOL_ROUNDS: Final[int] = 2

#: 步数/工具数/token 上限触达时的收尾文案（AgentConvergencePolicy 语义的保守等价）。
FORCED_FINAL_TEXT: Final[str] = (
    "已达到本轮执行的步数或资源上限，以下基于当前已收集的信息收尾；如需继续，请发起新一轮处理。"
)

#: 触达收敛边界后的最后纯文本合成指令；不得诱导模型继续调用工具。
SYNTHESIZE_INSTRUCTION: Final[str] = (
    "已达到本轮工具或步数边界，禁止继续调用任何工具。"
    "请立即基于目前已收集的所有项目事实与文档证据，给出清晰、结构化的最终回答；"
    "对尚未核实的部分如实标注，不要虚构。"
)

#: 部分推理模型会把预算耗在思考阶段；最后一次合成用显式用户指令只取正文。
SYNTHESIZE_FOLLOWUP: Final[str] = (
    "请现在直接输出最终回答正文，不要输出思考过程、分析过程或任何工具调用。"
)


class AgentGuardError(Exception):
    """循环护栏触发的失败（``fail`` 语义，``retryable=False``；code 对齐现状错误码）。"""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message


class RuntimeHandle:
    """一次 claim 的运行期身份（``config.configurable`` 传入；**绝不入 state/checkpoint**）。"""

    __slots__ = (
        "epoch",
        "model_config_id",
        "project_id",
        "run_id",
        "token_fn",
        "user_id",
        "worker_id",
    )

    def __init__(
        self,
        *,
        run_id: str,
        epoch: int,
        worker_id: str,
        user_id: uuid.UUID,
        project_id: uuid.UUID,
        token_fn: Callable[[], str],
        model_config_id: uuid.UUID | None = None,
    ) -> None:
        self.run_id = run_id
        self.epoch = epoch
        self.worker_id = worker_id
        self.user_id = user_id
        self.project_id = project_id
        self.token_fn = token_fn
        self.model_config_id = model_config_id

    def model_ctx(self) -> ModelCallContext:
        return ModelCallContext(
            user_id=self.user_id,
            project_id=self.project_id,
            run_id=self.run_id,
            model_config_id=self.model_config_id,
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
    specs: list[ToolSpecDict] = [
        {
            "name": tool.name,
            "description": tool.description,
            "parameters": dict(tool.parameters_schema),
            "kind": tool.kind.value,
        }
        for tool in tools
    ]
    if specs and all(tool["name"] != LOAD_SKILL_TOOL for tool in specs):
        specs.append(
            {
                "name": LOAD_SKILL_TOOL,
                "description": "按需加载只读 Skill SOP；参数 skill_code 例如 WEEKLY_REPORT。",
                "parameters": {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["skill_code"],
                    "properties": {
                        "skill_code": {"type": "string", "minLength": 1, "maxLength": 64}
                    },
                },
                "kind": "READ_ONLY",
            }
        )
    return {
        "tools": sorted(specs, key=lambda tool: str(tool["name"])),
        "visible_document_ids": list(context.visible_document_ids),
        "max_steps": context.limits.max_steps,
        "max_tool_calls": context.limits.max_tool_calls,
        "max_children": context.limits.max_children,
        "max_input_tokens": context.limits.max_input_tokens,
        "max_output_tokens": context.limits.max_output_tokens,
        "budget_exhausted": context.is_budget_exhausted,
        "search_top_k": search_top_k,
        "write_enabled": context.scenario.write_enabled,
        "scenario_key": context.active_skill.code if context.active_skill else "GENERAL",
        "hard_input_tokens": context.budget.hard_input_tokens,
        "soft_trigger_tokens": context.budget.soft_trigger_tokens,
        "compaction_target_tokens": context.budget.compaction_target_tokens,
        "model_window_tokens": context.budget.model_window_tokens,
        "conservative_mode": context.budget.conservative_mode,
        "session_budget_level": _session_budget_level(context),
        "memory_index": [
            {
                "id": memory.id,
                "type": memory.type,
                "verificationState": memory.verification_state,
                "title": memory.title,
                "summary": memory.summary,
            }
            for memory in context.memory_index
        ],
        "compaction_summary": context.compaction_summary,
        "focused_documents": [
            {
                "id": document.id,
                "filename": document.filename,
                "contentType": document.content_type,
                "chunkCount": document.chunk_count,
            }
            for document in context.focused_documents
        ],
        "active_skill": (
            {"code": context.active_skill.code, "displayName": context.active_skill.display_name}
            if context.active_skill
            else None
        ),
    }


def _session_budget_level(context: AgentRunContext) -> str:
    level = context.budget.session_budget_level.value
    legacy = context.session_budget.level.value
    if level == "OK" and legacy != "OK":
        return legacy
    return level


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
        "cached_tokens": 0,
        "context_tokens_used": 0,
        "context_window_tokens": context.budget.model_window_tokens,
        "compaction_count": 0,
        "compaction_summary": context.compaction_summary,
        "no_progress_streak": 0,
        "citations": [],
        "subagent_results": [],
        "model_provider": "",
        "model_name": "",
        "forced_final": False,
    }


def resume_command(pending: dict[str, Any]) -> Command[Any]:
    """审批/用户澄清走 interrupt resume；暂停后补充指令追加到 checkpoint 消息流。"""

    if pending.get("kind") == "PAUSED_CONTINUATION":
        answer = pending.get("user_answer")
        message_id = pending.get("user_message_id")
        if not isinstance(answer, str) or not answer.strip() or not isinstance(message_id, str):
            raise ValueError("PAUSED_CONTINUATION 缺少持久化的用户消息")
        return Command(update={"messages": [HumanMessage(content=answer, id=message_id)]})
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


def _make_compact(deps: AgentGraphDeps) -> NodeFn:
    async def compact(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:
        runtime = runtime_of(config)
        spec = state["spec"]
        messages = list(state.get("messages") or [])
        target = max(1_000, int(spec.get("compaction_target_tokens", 10_000)))
        before = _estimate_messages(messages)
        removed, recent = _partition_for_compaction(messages, target)
        if not removed:
            return {}
        previous = str(state.get("compaction_summary") or "").strip()
        transcript = _transcript_for_compaction(removed)
        prompt = (
            "请把以下 Agent 会话压缩成结构化中文摘要。保留：核心目标、已核实事实与引用 ID、"
            "已批准/待审批提案、关键工具结论、剩余待办与未解决风险。不要虚构，不要输出工具调用。\n\n"
            f"已有摘要：\n{previous or '（无）'}\n\n待压缩轨迹：\n{transcript}"
        )
        outcome = await deps.model.call(
            [
                SystemMessage(content="你是上下文压缩器，只输出紧凑的结构化摘要，不调用工具。"),
                HumanMessage(content=prompt),
            ],
            tools=(),
            on_delta=None,
            ctx=runtime.model_ctx(),
        )
        summary = _text_of(outcome.message).strip() or previous
        after = _estimate_messages(recent) + estimate_tokens(summary)
        logger.info(
            "agent pre-compaction context run_id=%s before_tokens=%d after_tokens=%d "
            "target_tokens=%d",
            runtime.run_id,
            before,
            after,
            target,
        )
        seq = int(state.get("event_seq", 0))
        deps.emitter.emit(
            seq,
            "CONTEXT_COMPACTED",
            {
                "beforeTokens": before,
                "afterTokens": after,
                "targetTokens": target,
                "summaryChars": len(summary),
            },
        )
        removals = [
            RemoveMessage(id=str(message.id)) for message in removed if getattr(message, "id", None)
        ]
        return {
            "messages": removals,
            "event_seq": seq + 1,
            "input_tokens": outcome.input_tokens,
            "output_tokens": outcome.output_tokens,
            "cached_tokens": outcome.cached_tokens,
            "compaction_count": int(state.get("compaction_count", 0)) + 1,
            "compaction_summary": summary,
            "context_tokens_used": after,
        }

    return compact


def _positive_cap(value: object) -> int | None:
    """V1 兼容的累计上限：只有非空正整数才参与收尾判定，None/0 表示不设累计上限。"""

    if isinstance(value, bool) or not isinstance(value, int):
        return None
    return value if value > 0 else None


def _convergence_reason(state: AgentGraphState) -> str | None:
    """返回本轮是否必须进入纯文本合成，以及触发的边界类型。"""

    spec = state["spec"]
    steps_used = int(state.get("steps_used", 0))
    tool_calls_used = int(state.get("tool_calls_used", 0))
    max_steps = max(0, int(spec["max_steps"]))
    max_tool_calls = max(0, int(spec["max_tool_calls"]))

    if tool_calls_used >= max_tool_calls:
        return "TOOL_CALLS"
    # 为最后一次纯文本合成保留 1 步，避免 synthesize 再次撞到 max_steps。
    if steps_used >= max(0, max_steps - 1):
        return "STEPS"
    if str(spec.get("session_budget_level") or "OK") in ("FINALIZE", "EXHAUSTED"):
        return "SESSION_BUDGET"

    input_cap = _positive_cap(spec.get("max_input_tokens"))
    if input_cap is not None and int(state.get("input_tokens", 0)) >= input_cap:
        return "INPUT_TOKENS"
    output_cap = _positive_cap(spec.get("max_output_tokens"))
    if output_cap is not None and int(state.get("output_tokens", 0)) >= output_cap:
        return "OUTPUT_TOKENS"
    return None


def _make_agent(deps: AgentGraphDeps) -> NodeFn:
    async def agent(
        state: AgentGraphState, config: RunnableConfig
    ) -> Command[Any] | dict[str, Any]:
        runtime = runtime_of(config)
        spec = state["spec"]
        steps_used = int(state.get("steps_used", 0))
        if _convergence_reason(state) is not None:
            # 走 state 标志 + 条件边路由（Command goto 会与条件边并发调度
            # synthesize/finalize，两个节点同一步写 event_seq 触发 InvalidUpdateError）。
            return {"forced_final": True}

        seq = int(state.get("event_seq", 0))
        call_seq = int(state.get("model_call_seq", 0)) + 1
        model_call_id = f"{runtime.run_id}:mc{call_seq}"
        deps.emitter.emit(seq, "MODEL_STARTED", {"modelCallId": model_call_id})

        cumulative: list[str] = []
        model_messages = _model_messages(state)
        active_tokens = _estimate_messages(model_messages)
        model_tools = build_tool_definitions(spec["tools"])

        def on_delta(text: str) -> None:
            cumulative.append(text)
            deps.emitter.add_delta(model_call_id, "".join(cumulative))

        outcome = await deps.model.call(
            model_messages,
            tools=model_tools,
            on_delta=on_delta,
            ctx=runtime.model_ctx(),
        )
        message = outcome.message
        if not getattr(message, "id", None):
            message.id = model_call_id  # 确定性 id：恢复重跑时 add_messages 幂等合并

        tool_calls = _tool_calls_of(message)
        # 与 Java 侧 MODEL_COMPLETED 载荷对齐：toolCallCount 为前端当前读取的键，
        # toolCalls 保留给旧消费方；stepsUsed 是本轮结束后的步数，toolCallsUsed 是
        # 本轮工具尚未执行时的已用工具数（工具执行后由 tools 节点推进）。
        deps.emitter.emit(
            seq + 1,
            "MODEL_COMPLETED",
            {
                "modelCallId": model_call_id,
                "inputTokens": outcome.input_tokens,
                "outputTokens": outcome.output_tokens,
                "toolCallCount": len(tool_calls),
                "toolCalls": len(tool_calls),
                "provider": outcome.provider,
                "model": outcome.model,
                "stepsUsed": steps_used + 1,
                "toolCallsUsed": int(state.get("tool_calls_used", 0)),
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
            "cached_tokens": outcome.cached_tokens,
            "context_tokens_used": active_tokens,
            "context_window_tokens": int(spec.get("model_window_tokens", 0)),
            "model_provider": outcome.provider,
            "model_name": outcome.model,
        }

    return agent


def _citations_from_tool_response(response: ToolInvocationResponse) -> list[CitationIdentity]:
    """保留 Java 只读工具实际读取的引用身份，供最终答案在 Java 侧复核。"""

    result = response.result
    raw_citations = result.get("citations") if isinstance(result, Mapping) else None
    if not isinstance(raw_citations, list | tuple):
        return []

    citations: list[CitationIdentity] = []
    for raw in raw_citations:
        if not isinstance(raw, Mapping):
            continue
        document_id = raw.get("documentId")
        chunk_no = raw.get("chunkNo")
        content_hash = raw.get("contentHash")
        snapshot_id = raw.get("bodySnapshotId")
        if (
            not isinstance(document_id, str)
            or not document_id
            or isinstance(chunk_no, bool)
            or not isinstance(chunk_no, int)
            or not isinstance(content_hash, str)
            or len(content_hash) != 64
            or not isinstance(snapshot_id, str)
            or not snapshot_id
        ):
            continue

        citation: CitationIdentity = {
            "documentId": document_id,
            "chunkNo": chunk_no,
            "contentHash": content_hash,
            "bodySnapshotId": snapshot_id,
        }
        rank = raw.get("rank")
        if isinstance(rank, int) and not isinstance(rank, bool) and rank >= 0:
            citation["rank"] = rank
        similarity = raw.get("similarity")
        if isinstance(similarity, int | float) and not isinstance(similarity, bool):
            citation["similarity"] = float(similarity)
        quote = raw.get("quote")
        if isinstance(quote, str):
            citation["quote"] = quote[:2_000]
        citations.append(citation)
    return citations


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

        # 先把本轮全部提案写出，再执行任何工具：Java 工具事件由 Java 在真正执行时写，
        # Python 只保留进程内工具的 STARTED/COMPLETED，避免同一 toolCallId 双写。
        for call in tool_calls:
            name = str(call.get("name") or "")
            arguments = dict(call.get("args") or {})
            tool_call_id = str(call.get("id") or "")
            emitter.emit(
                seq,
                "TOOL_CALL_PROPOSED",
                {"toolCallId": tool_call_id, "toolName": name, "arguments": arguments},
            )
            seq += 1
        if tool_calls:
            await emitter.flush()

        for index, call in enumerate(tool_calls):
            name = str(call.get("name") or "")
            arguments = dict(call.get("args") or {})
            tool_call_id = str(call.get("id") or "")
            ordinal = ordinal_base + index + 1
            if name == DELEGATE_TOOL:
                delegation_calls.append((tool_call_id, arguments))
                continue

            local_tool = name in (SEARCH_TOOL, LOAD_SKILL_TOOL)
            if local_tool:
                emitter.emit(
                    seq, "TOOL_CALL_STARTED", {"toolCallId": tool_call_id, "toolName": name}
                )
                seq += 1
                await emitter.flush()

            if name == SEARCH_TOOL:
                # 红线：search_project_knowledge 是唯一 Python 本地工具，不走 Java。
                response, citations = await _run_local_search(deps, spec, runtime, arguments)
                new_citations.extend(citations)
            elif name == LOAD_SKILL_TOOL:
                response = _load_skill_response(deps, arguments)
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
                if response.status is ToolStatus.OK:
                    new_citations.extend(_citations_from_tool_response(response))

            if response.status is ToolStatus.PENDING_APPROVAL:
                approval = _interrupt_for_approval(
                    invocation_id=invocation_id if name != SEARCH_TOOL else tool_call_id,
                    tool_name=name,
                    arguments=arguments,
                    response=response,
                )
                approved = str(approval.get("proposal_status") or "") == "APPROVED"
                if local_tool:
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
                    await emitter.flush()
                approval_message = _approval_tool_message(tool_call_id, approval)
                approval_message.id = f"{runtime.run_id}:tool:{tool_call_id}:approval"
                messages_out.append(approval_message)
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
                        id=f"{runtime.run_id}:tool:{tool_call_id}:user-input",
                    )
                )
                tool_calls_used += 1
                continue

            payload_event = "TOOL_CALL_COMPLETED"
            if response.status in (ToolStatus.FAILED, ToolStatus.REJECTED):
                payload_event = "TOOL_CALL_FAILED"
            if local_tool:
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
                await emitter.flush()
            messages_out.append(
                ToolMessage(
                    content=_truncate_tool_output(result_to_tool_content(response), name),
                    tool_call_id=tool_call_id,
                    id=f"{runtime.run_id}:tool:{tool_call_id}",
                )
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
                    id=f"{runtime.run_id}:invalid-tool:{index + 1}",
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
        cached_tokens = 0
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
                cached_tokens += outcome.cached_tokens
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
                        "cached_tokens": cached_tokens,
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
                            content=_truncate_tool_output(result_to_tool_content(response), name),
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
                "cached_tokens": cached_tokens,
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
                "cached_tokens": cached_tokens,
            }

    return research


def _make_research_join(deps: AgentGraphDeps) -> NodeFn:
    async def research_join(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:
        runtime = runtime_of(config)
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
                messages.append(
                    ToolMessage(
                        content=body,
                        tool_call_id=tool_call_id,
                        id=f"{runtime.run_id}:tool:{tool_call_id}:delegation",
                    )
                )
        return {
            "messages": messages,
            "event_seq": seq,
            "delegation_reported": len(results),
            "pending_delegation_tool_call_ids": [],
        }

    return research_join


def _make_synthesize(deps: AgentGraphDeps) -> NodeFn:
    """边界收尾：强制禁用工具的最后一次流式合成；失败/空文本才退回固定文案。"""

    async def synthesize(state: AgentGraphState, config: RunnableConfig) -> dict[str, Any]:
        runtime = runtime_of(config)
        seq = int(state.get("event_seq", 0))
        call_seq = int(state.get("model_call_seq", 0)) + 1
        model_call_id = f"{runtime.run_id}:mc{call_seq}"
        deps.emitter.emit(seq, "MODEL_STARTED", {"modelCallId": model_call_id})

        messages = _model_messages(state)
        insert_at = 1 if messages and isinstance(messages[0], SystemMessage) else 0
        messages.insert(insert_at, SystemMessage(content=SYNTHESIZE_INSTRUCTION))
        messages.append(HumanMessage(content=SYNTHESIZE_FOLLOWUP))
        cumulative: list[str] = []

        def on_delta(text: str) -> None:
            cumulative.append(text)
            deps.emitter.add_delta(model_call_id, "".join(cumulative))

        try:
            outcome = await deps.model.call(
                messages,
                tools=(),
                on_delta=on_delta,
                ctx=runtime.model_ctx(),
            )
        except Exception as exc:
            logger.warning(
                "agent synthesize failed run_id=%s error=%s", runtime.run_id, type(exc).__name__
            )
            return {
                "forced_final": True,
                "final": FORCED_FINAL_TEXT,
                "event_seq": seq + 1,
            }

        message = outcome.message
        if not getattr(message, "id", None):
            message.id = model_call_id
        text = _text_of(message).strip() or "".join(cumulative).strip()
        steps_used = int(state.get("steps_used", 0)) + 1
        deps.emitter.emit(
            seq + 1,
            "MODEL_COMPLETED",
            {
                "modelCallId": model_call_id,
                "inputTokens": outcome.input_tokens,
                "outputTokens": outcome.output_tokens,
                "toolCallCount": 0,
                "toolCalls": 0,
                "provider": outcome.provider,
                "model": outcome.model,
                "stepsUsed": steps_used,
                "toolCallsUsed": int(state.get("tool_calls_used", 0)),
                "latencyMs": outcome.latency_ms,
            },
        )
        deps.emitter.add_delta(model_call_id, "".join(cumulative), final=True)
        update: dict[str, Any] = {
            "forced_final": True,
            "final": text or FORCED_FINAL_TEXT,
            "event_seq": seq + 2,
            "model_call_seq": call_seq,
            "turn_seq": int(state.get("turn_seq", 0)) + 1,
            "steps_used": steps_used,
            "input_tokens": outcome.input_tokens,
            "output_tokens": outcome.output_tokens,
            "cached_tokens": outcome.cached_tokens,
            "context_tokens_used": _estimate_messages(messages),
            "context_window_tokens": int(state["spec"].get("model_window_tokens", 0)),
            "model_provider": outcome.provider,
            "model_name": outcome.model,
        }
        if text:
            update["messages"] = [message]
        return update

    return synthesize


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
        return "synthesize"
    last = _last_ai_message(state)
    if last is not None and (_tool_calls_of(last) or getattr(last, "invalid_tool_calls", None)):
        return "tools"
    return "finalize"


def _route_context(state: AgentGraphState) -> str:
    spec = state["spec"]
    messages = state.get("messages") or []
    trigger = _compaction_trigger_tokens(spec)
    # 至少保留 system + 一条历史 + 当前用户目标，短会话即使提示词偏长也不做有损压缩。
    if trigger > 0 and len(messages) > 3 and _estimate_messages(_model_messages(state)) >= trigger:
        return "compact"
    return "agent"


def _compaction_trigger_tokens(spec: RunSpecDict) -> int:
    """软压缩线：优先使用 Java 的 H/T/L 预算，并用真实模型窗口 85% 兜底。"""

    soft_trigger = max(0, int(spec.get("soft_trigger_tokens", 0)))
    model_window = max(0, int(spec.get("model_window_tokens", 0)))
    window_trigger = int(model_window * PRE_COMPACT_WINDOW_RATIO) if model_window > 0 else 0
    if soft_trigger > 0 and window_trigger > 0:
        return min(soft_trigger, window_trigger)
    return soft_trigger or window_trigger


def build_agent_graph(
    deps: AgentGraphDeps,
    *,
    checkpointer: BaseCheckpointSaver[Any],
) -> CompiledStateGraph[Any]:
    """编译一次 run 的推理图（``thread_id=runId``；checkpointer 由 runtime_db 提供）。"""

    builder = StateGraph(AgentGraphState)
    builder.add_node("prepare", cast("Any", _make_prepare(deps)))
    builder.add_node("compact", cast("Any", _make_compact(deps)))
    builder.add_node("agent", cast("Any", _make_agent(deps)))
    builder.add_node("tools", cast("Any", _make_tools(deps)))
    builder.add_node("research", cast("Any", _make_research(deps)), input_schema=DelegationSpecDict)
    builder.add_node("research_join", cast("Any", _make_research_join(deps)))
    builder.add_node("synthesize", cast("Any", _make_synthesize(deps)))
    builder.add_node("finalize", cast("Any", _make_finalize(deps)))
    builder.add_edge(START, "prepare")
    builder.add_conditional_edges(
        "prepare", _route_context, {"compact": "compact", "agent": "agent"}
    )
    builder.add_edge("compact", "agent")
    builder.add_conditional_edges(
        "agent",
        _route_after_agent,
        {"tools": "tools", "synthesize": "synthesize", "finalize": "finalize"},
    )
    builder.add_conditional_edges("tools", _route_context, {"compact": "compact", "agent": "agent"})
    builder.add_edge("research", "research_join")
    builder.add_conditional_edges(
        "research_join", _route_context, {"compact": "compact", "agent": "agent"}
    )
    builder.add_edge("synthesize", "finalize")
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


def _model_messages(state: AgentGraphState) -> list[BaseMessage]:
    spec = state.get("spec")
    soft_trigger_tokens = max(0, int(spec.get("soft_trigger_tokens", 0) or 0)) if spec else 0
    messages = _mask_observations(
        list(state.get("messages") or []), soft_trigger_tokens=soft_trigger_tokens
    )
    summary = str(state.get("compaction_summary") or "").strip()
    if summary:
        summary_message = SystemMessage(content="## 已压缩的历史上下文\n" + summary)
        insert_at = 1 if messages and isinstance(messages[0], SystemMessage) else 0
        messages.insert(insert_at, summary_message)
    return messages


def _mask_observations(
    messages: list[BaseMessage], *, soft_trigger_tokens: int
) -> list[BaseMessage]:
    """上下文接近预算时折叠早期工具结果，最近两轮始终保留原文。"""

    if soft_trigger_tokens <= 0:
        return messages
    masking_threshold = soft_trigger_tokens * 65 // 100
    if _estimate_messages(messages) < masking_threshold:
        return messages

    names: dict[str, str] = {}
    rounds: list[set[str]] = []
    for message in messages:
        if isinstance(message, AIMessage):
            calls = _tool_calls_of(message)
            if calls:
                ids = {str(call.get("id")) for call in calls if call.get("id")}
                for call in calls:
                    if call.get("id"):
                        names[str(call.get("id"))] = str(call.get("name") or "tool")
                rounds.append(ids)
    keep: set[str] = set()
    for ids in rounds[-OBSERVATION_KEEP_TOOL_ROUNDS:]:
        keep.update(ids)
    masked: list[BaseMessage] = []
    for message in messages:
        if isinstance(message, ToolMessage) and str(message.tool_call_id) not in keep:
            original = _text_of(message)
            if original.startswith("[已折叠早期工具结果:"):
                masked.append(message)
                continue
            name = names.get(str(message.tool_call_id), "tool")
            masked.append(
                ToolMessage(
                    content=f"[已折叠早期工具结果: {name}, 共 {len(original)} 字符]",
                    tool_call_id=message.tool_call_id,
                    id=message.id,
                )
            )
        else:
            masked.append(message)
    return masked


def _estimate_messages(messages: Sequence[BaseMessage]) -> int:
    total = 0
    for message in messages:
        total += estimate_tokens(_text_of(message))
        for call in _tool_calls_of(message):
            total += estimate_tokens(
                json.dumps(call.get("args") or {}, ensure_ascii=False, separators=(",", ":"))
            )
    return total


def _partition_for_compaction(
    messages: Sequence[BaseMessage], target_tokens: int
) -> tuple[list[BaseMessage], list[BaseMessage]]:
    if len(messages) <= 3:
        return [], list(messages)
    system = [messages[0]] if isinstance(messages[0], SystemMessage) else []
    tail = messages[1:] if system else list(messages)
    groups: list[list[BaseMessage]] = []
    for message in tail:
        if isinstance(message, ToolMessage) and groups:
            groups[-1].append(message)
        else:
            groups.append([message])
    keep_from = len(groups)
    kept_tokens = _estimate_messages(system)
    while keep_from > 0:
        candidate = groups[keep_from - 1]
        candidate_tokens = _estimate_messages(candidate)
        if keep_from < len(groups) and kept_tokens + candidate_tokens > target_tokens:
            break
        kept_tokens += candidate_tokens
        keep_from -= 1
    if keep_from == len(groups):
        keep_from = len(groups) - 1
    removed = [message for group in groups[:keep_from] for message in group]
    recent = system + [message for group in groups[keep_from:] for message in group]
    return removed, recent


def _transcript_for_compaction(messages: Sequence[BaseMessage]) -> str:
    lines: list[str] = []
    for message in messages:
        role = message.__class__.__name__
        lines.append(f"[{role}] {_text_of(message)}")
    transcript = "\n\n".join(lines)
    return _truncate_text_to_tokens(transcript, 40_000)


def _truncate_text_to_tokens(text: str, max_tokens: int) -> str:
    estimate = estimate_tokens(text)
    if estimate <= max_tokens or not text:
        return text
    ratio = max_tokens / max(1, estimate)
    max_chars = max(200, int(len(text) * ratio))
    if max_chars >= len(text):
        return text
    head = int(max_chars * 0.7)
    tail = max_chars - head
    return (
        text[:head]
        + f"\n\n[...上下文过长，已省略约 {estimate - max_tokens} token...]\n\n"
        + (text[-tail:] if tail else "")
    )


def _truncate_tool_output(content: str, tool_name: str) -> str:
    estimate = estimate_tokens(content)
    if estimate <= TOOL_OUTPUT_MAX_TOKENS:
        return content
    ratio = TOOL_OUTPUT_MAX_TOKENS / max(1, estimate)
    max_chars = max(200, int(len(content) * ratio))
    head = int(max_chars * TOOL_OUTPUT_HEAD_RATIO)
    tail = max_chars - head
    return (
        content[:head]
        + f"\n\n[工具 {tool_name} 输出过长，已截断中间部分；"
        + "请用更精确的参数继续查询]\n\n"
        + (content[-tail:] if tail else "")
    )


def _load_skill_response(
    deps: AgentGraphDeps, arguments: Mapping[str, Any]
) -> ToolInvocationResponse:
    code = str(arguments.get("skill_code") or arguments.get("skillCode") or "").strip()
    if not code:
        return ToolInvocationResponse(
            status=ToolStatus.FAILED,
            executed=True,
            error={"code": "INVALID_ARGUMENTS", "message": "skill_code 不能为空"},
        )
    try:
        sop = deps.composer.skill_sop(code)
    except ValueError:
        return ToolInvocationResponse(
            status=ToolStatus.FAILED,
            executed=True,
            error={"code": "AGENT_SKILL_NOT_FOUND", "message": "Skill 不存在"},
        )
    return ToolInvocationResponse(
        status=ToolStatus.OK,
        executed=True,
        result={"skillCode": code.upper(), "sop": sop},
    )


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
    finalized = str(state.get("final") or "").strip()
    if finalized:
        return finalized
    if bool(state.get("forced_final", False)):
        # 合成节点异常/空输出才到这里；不能把先前的进度说明冒充最终答案。
        return FORCED_FINAL_TEXT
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
        "tool_calls_used": int(state.get("tool_calls_used", 0)) + len(delegation_calls),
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

    def _failed(
        code: str,
        *,
        reason: str | None = None,
        status: int | None = None,
        retryable: bool | None = None,
    ) -> tuple[ToolInvocationResponse, list[CitationIdentity]]:
        error: dict[str, Any] = {"code": code}
        if reason:
            error["reason"] = reason
        if status is not None:
            error["status"] = status
        if retryable is not None:
            error["retryable"] = retryable
        return (
            ToolInvocationResponse(status=ToolStatus.FAILED, executed=True, error=error),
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
    except SearchRejectedError as rejected:
        # 只记录固定标签与状态码，不记录用户查询或文档 ID；reason 帮助定位租约/可见性拒绝。
        logger.warning(
            "agent local search rejected run_id=%s status=%s code=%s reason=%s retryable=%s",
            runtime.run_id,
            rejected.status,
            rejected.code,
            rejected.reason,
            rejected.retryable,
        )
        return _failed(
            "SEARCH_REJECTED",
            reason=rejected.reason,
            status=rejected.status,
            retryable=rejected.retryable,
        )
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
