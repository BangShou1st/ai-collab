"""Agent 推理图的 LangGraph 状态（P4 契约 §5.1、§4.2 凭据红线）。

状态只含**可序列化且无凭据**的数据：langchain 消息、工具参数/结果 JSON、计数器、引用身份
（``CitationWire`` 形状的 dict）。bearer token 与 lease 绝不进入——token 经
``RunnableConfig`` 的 ``configurable``（``RuntimeHandle``）传递，lease 在
``models.lease`` 已禁止序列化，checkpoint 序列化遇到即抛错。

``event_seq`` 承载事件单调计数（恢复重跑时同批事件 seq 不变 → Java 按
``(run_id, client_seq)`` 去重）；``turn_seq`` / 工具序号由状态计数器派生，保证
``invocationId`` 跨崩溃恢复可重算一致（§5.7）。
"""

from __future__ import annotations

import operator
from typing import Annotated, Any, Final, TypedDict

from langchain_core.messages import AnyMessage
from langgraph.graph.message import add_messages

#: 无进展护栏阈值：连续 N 轮重复相同工具调用（或无新增工具结果）判定失败（P4 §5.1）。
NO_PROGRESS_ROUNDS: Final[int] = 3


class CitationIdentity(TypedDict, total=False):
    """引用身份（``complete.citations[]`` / ``contract.agent_run.CitationWire`` 的 dict 形状）。"""

    documentId: str
    chunkNo: int
    contentHash: str
    bodySnapshotId: str | None
    rank: int
    similarity: float
    quote: str


class SubagentResult(TypedDict, total=False):
    """一个调研子 Agent 的结果摘要（``DELEGATION_COMPLETED/FAILED`` payload 的一部分）。"""

    objective: str
    summary: str
    success: bool
    toolCalls: int


class ToolSpecDict(TypedDict):
    """下发给图的工具定义（context.tools 的可序列化投影）。"""

    name: str
    description: str
    parameters: dict[str, Any]
    kind: str


class RunSpecDict(TypedDict):
    """本轮 run 的静态规格（context 的可序列化投影；只含数据，不含凭据）。"""

    tools: list[ToolSpecDict]
    visible_document_ids: list[str]
    max_steps: int
    max_tool_calls: int
    max_children: int
    max_input_tokens: int | None
    max_output_tokens: int | None
    budget_exhausted: bool
    search_top_k: int
    write_enabled: bool
    scenario_key: str
    hard_input_tokens: int
    soft_trigger_tokens: int
    compaction_target_tokens: int
    model_window_tokens: int
    conservative_mode: bool
    session_budget_level: str
    memory_index: list[dict[str, Any]]
    compaction_summary: str | None
    focused_documents: list[dict[str, Any]]
    active_skill: dict[str, Any] | None


class DelegationSpecDict(TypedDict):
    """``Send`` 分支输入：一个调研子 Agent 的任务。"""

    objective: str
    messages: list[AnyMessage]
    spec: RunSpecDict
    subagent_index: int


class AgentGraphState(TypedDict, total=False):
    """图状态。

    ``messages`` 为 langchain 消息列表（``add_messages`` reducer：节点只返回新增消息）；
    ``subagent_results`` / ``citations`` 用 ``operator.add`` 累加，父图与 ``Send`` 并行
    分支的写入合并时不会互相覆盖；其余计数器为整条覆盖（只在父图单线程节点更新）。
    """

    # 静态规格（context 投影）
    spec: RunSpecDict
    plan: dict[str, Any] | None
    # 对话
    messages: Annotated[list[AnyMessage], add_messages]
    # 事件与调用计数（checkpoint 持久，恢复重跑可重算 invocationId）
    event_seq: int
    model_call_seq: int
    turn_seq: int
    tool_ordinal: int
    # 预算与引用
    citations: Annotated[list[CitationIdentity], operator.add]
    steps_used: int
    tool_calls_used: int
    children_used: int
    # token 用量按增量累加（父图 agent 节点与 Send 并行 research 分支都只返回增量）。
    input_tokens: Annotated[int, operator.add]
    output_tokens: Annotated[int, operator.add]
    cached_tokens: Annotated[int, operator.add]
    context_tokens_used: int
    context_window_tokens: int
    compaction_count: int
    compaction_summary: str | None
    # 循环护栏
    no_progress_streak: int
    last_tool_signature: str | None
    # 委派（父图单线程节点维护）
    pending_delegation_tool_call_ids: list[str]
    delegation_reported: int
    # 产出
    final: str | None
    forced_final: bool
    model_provider: str
    model_name: str
    # 子 Agent
    subagent_results: Annotated[list[SubagentResult], operator.add]


__all__ = [
    "NO_PROGRESS_ROUNDS",
    "AgentGraphState",
    "CitationIdentity",
    "DelegationSpecDict",
    "RunSpecDict",
    "SubagentResult",
    "ToolSpecDict",
]
