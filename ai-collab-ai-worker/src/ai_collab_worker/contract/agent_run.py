"""``AGENT_RUN`` 任务的跨语言契约（P4 契约 2026-11-28 §3.3–§3.7）。

模型分为两组：

- **响应/下发形状**（Java → Python）：``AgentRunContext``、``AgentClaimResponse``、
  ``AgentHeartbeatResponse``、``ToolInvocationResponse``——``extra="ignore"``：Java 侧扩展
  字段被宽容忽略，避免小版本字段新增打断推理面（对齐 ``clients.java_internal._Wire`` 口径）；
- **请求/上报形状**（Python → Java）：``ToolInvocationRequest``、``RunEventReport``、
  ``CompleteRequest``、``FailRequest``——``extra="forbid"``：多字段直接失败，防止"悄悄忽略"
  破坏跨语言演进（对齐 ``contract.common.ContractModel`` 口径）。

事件白名单（§3.7）：只允许 13 种 type；payload 为 JSON 兼容 dict，形状与现有 recorder
一致，未知/缺字段由 Java 宽容渲染。deltas 不落库不占 seq，``text`` 为自包含累计快照。
"""

from __future__ import annotations

import uuid
from enum import StrEnum
from typing import Any, Final, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator
from pydantic.alias_generators import to_camel

from ai_collab_worker.contract.common import SCHEMA_VERSION

#: Stream 派发的任务类型（§3.2）。
TASK_TYPE_AGENT_RUN: Final[str] = "AGENT_RUN"

#: §3.7 事件白名单（Java 校验，未知 type 拒收整批）。
ALLOWED_EVENT_TYPES: Final[frozenset[str]] = frozenset(
    {
        "MODEL_STARTED",
        "MODEL_COMPLETED",
        "TOOL_CALL_PROPOSED",
        "TOOL_CALL_STARTED",
        "TOOL_CALL_COMPLETED",
        "TOOL_CALL_FAILED",
        "PLAN_CREATED",
        "PLAN_UPDATED",
        "DELEGATION_REQUESTED",
        "DELEGATION_COMPLETED",
        "DELEGATION_FAILED",
        "WAITING_FOR_USER_INPUT",
        "RESULT_VERIFIED",
        "CONTEXT_COMPACTED",
    }
)

#: §3.7 批量上限：events ≤ 100/批、deltas ≤ 50/批，超出 400。
EVENTS_MAX_BATCH: Final[int] = 100
DELTAS_MAX_BATCH: Final[int] = 50


class RunOutcome(StrEnum):
    """``complete`` 的 outcome 枚举（§3.4）。"""

    SUCCEEDED = "SUCCEEDED"
    CANCELED = "CANCELED"
    PAUSED = "PAUSED"
    WAITING_APPROVAL_SUSPENDED = "WAITING_APPROVAL_SUSPENDED"
    WAITING_INPUT_SUSPENDED = "WAITING_INPUT_SUSPENDED"


class SessionBudgetLevel(StrEnum):
    """Java 会话预算水位；旧版本 ``SOFT`` / ``HARD`` 仍接受。"""

    OK = "OK"
    FINALIZE = "FINALIZE"
    SOFT = "SOFT"
    HARD = "HARD"
    EXHAUSTED = "EXHAUSTED"


class ToolKind(StrEnum):
    """工具类别（§3.5）；``APPROVAL_WRITE`` / ``CONTROLLED_WRITE`` 走审批 interrupt。"""

    READ_ONLY = "READ_ONLY"
    APPROVAL_WRITE = "APPROVAL_WRITE"
    CONTROLLED_WRITE = "CONTROLLED_WRITE"
    USER_INPUT = "USER_INPUT"


class ToolStatus(StrEnum):
    """tool-invocations 端点的结果状态（§3.6；HTTP 仍 200，工具失败是正常结果）。"""

    OK = "OK"
    FAILED = "FAILED"
    PENDING_APPROVAL = "PENDING_APPROVAL"
    PENDING_USER_INPUT = "PENDING_USER_INPUT"
    REJECTED = "REJECTED"
    UNKNOWN = "UNKNOWN"


class PendingResumeKind(StrEnum):
    """``pendingResume.kind``（§3.5）。"""

    NONE = "NONE"
    APPROVAL = "APPROVAL"
    USER_INPUT = "USER_INPUT"
    PAUSED_CONTINUATION = "PAUSED_CONTINUATION"


class _ResponseWire(BaseModel):
    """Java → Python 方向的宽容基类：camelCase、``extra="ignore"``、不可变。"""

    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="ignore",
        frozen=True,
        hide_input_in_errors=True,
    )


class _RequestWire(BaseModel):
    """Python → Java 方向的严格基类：camelCase、``extra="forbid"``、不可变。"""

    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="forbid",
        frozen=True,
        hide_input_in_errors=True,
    )


# ---- §3.5 运行上下文 ---------------------------------------------------------


class ScenarioSpec(_ResponseWire):
    """场景（§3.5）：key 选择 ``scenario.{key}.*`` 提示词；写开关只是提示，权限在 Java。"""

    key: str = Field(min_length=1, max_length=128)
    write_enabled: bool = False
    allow_external_tools: bool = False


class ContextMessage(_ResponseWire):
    """会话历史一条消息（Java 从会话消息表读取后下发；裁剪在 worker 侧执行）。"""

    role: Literal["USER", "ASSISTANT", "SYSTEM"]
    content: str = Field(max_length=100_000)
    citations: tuple[dict[str, Any], ...] = ()


class ToolDefinition(_ResponseWire):
    """工具定义；``parameters_schema`` 即 Java ``AgentToolRegistry`` 的 JSON Schema。"""

    name: str = Field(min_length=1, max_length=128)
    description: str = Field(default="", max_length=8_000)
    parameters_schema: dict[str, Any] = Field(default_factory=dict)
    kind: ToolKind = ToolKind.READ_ONLY


class RunLimits(_ResponseWire):
    """循环护栏上限与已用量（§3.5）。"""

    max_steps: int = Field(default=12, ge=0)
    max_tool_calls: int = Field(default=8, ge=0)
    max_children: int = Field(default=3, ge=0)
    max_input_tokens: int | None = Field(default=None, ge=0)
    max_output_tokens: int | None = Field(default=None, ge=0)
    steps_used: int = Field(default=0, ge=0)
    tool_calls_used: int = Field(default=0, ge=0)
    children_used: int = Field(default=0, ge=0)


class SessionBudget(_ResponseWire):
    """会话预算水位。"""

    level: SessionBudgetLevel = SessionBudgetLevel.OK


class ContextBudget(_ResponseWire):
    """Java ``AgentContextBudget`` 下发的 H/T/L 单次请求预算（V112）。"""

    model_window_tokens: int = Field(default=0, ge=0)
    hard_input_tokens: int = Field(default=50_000, ge=0)
    soft_trigger_tokens: int = Field(default=42_500, ge=0)
    compaction_target_tokens: int = Field(default=21_250, ge=0)
    conservative_mode: bool = True
    session_budget_level: SessionBudgetLevel = SessionBudgetLevel.OK
    session_tokens_used: int = Field(default=0, ge=0)
    session_token_cap: int | None = Field(default=None, ge=0)


class MemoryIndexEntry(_ResponseWire):
    """L1 项目记忆目录的一条精简投影（不含完整正文）。"""

    id: str = Field(min_length=1, max_length=64)
    type: str = Field(default="FACT", max_length=32)
    verification_state: str = Field(default="UNVERIFIED", max_length=32)
    title: str = Field(default="", max_length=240)
    summary: str = Field(default="", max_length=2_000)
    updated_at: str | None = Field(default=None, max_length=64)


class FocusedDocument(_ResponseWire):
    """本轮显式聚焦文档的元信息（不传全文）。"""

    id: str = Field(min_length=1, max_length=64)
    filename: str = Field(default="", max_length=512)
    content_type: str = Field(default="", max_length=160)
    chunk_count: int = Field(default=0, ge=0)


class ActiveSkill(_ResponseWire):
    """用户显式 ``/技能`` 触发的按需 Skill。"""

    code: str = Field(min_length=1, max_length=64)
    display_name: str = Field(default="", max_length=160)


class PendingResume(_ResponseWire):
    """挂起恢复信息（§3.5）：审批 resume 由 approve 流程写入；用户输入 resume 由提交流程写入。

    Python 用它构造 ``Command(resume=...)``；``proposal_result`` 是提案结果摘要 dict。
    """

    kind: PendingResumeKind = PendingResumeKind.NONE
    proposal_id: str | None = Field(default=None, max_length=64)
    proposal_status: Literal["APPROVED", "REJECTED", None] = None
    proposal_result: dict[str, Any] | None = None
    user_message_id: str | None = Field(default=None, max_length=64)
    user_answer: str | None = Field(default=None, max_length=8_000)


class AgentRunContext(_ResponseWire):
    """``GET /internal/ai/agent/runs/{runId}/context`` 的响应（§3.5，只读、无副作用）。"""

    schema_version: Literal[1] = SCHEMA_VERSION
    run_id: str = Field(min_length=1, max_length=64)
    session_id: str = Field(min_length=1, max_length=64)
    project_id: str = Field(min_length=1, max_length=64)
    user_id: str = Field(min_length=1, max_length=64)
    #: 本次 run 生命周期锁定的模型配置；run_id 仍保留给 Java 反查与租约绑定。
    model_config_id: uuid.UUID | None = None
    goal: str = Field(default="", max_length=8_000)
    scenario: ScenarioSpec = Field(default_factory=lambda: ScenarioSpec(key="project_research"))
    messages: tuple[ContextMessage, ...] = ()
    plan: dict[str, Any] | None = None
    visible_document_ids: tuple[str, ...] = ()
    tools: tuple[ToolDefinition, ...] = ()
    mcp_tools: tuple[ToolDefinition, ...] = ()
    limits: RunLimits = Field(default_factory=RunLimits)
    session_budget: SessionBudget = Field(default_factory=SessionBudget)
    budget: ContextBudget = Field(default_factory=ContextBudget)
    memory_index: tuple[MemoryIndexEntry, ...] = ()
    compaction_summary: str | None = Field(default=None, max_length=64_000)
    focused_documents: tuple[FocusedDocument, ...] = ()
    active_skill: ActiveSkill | None = None
    pending_resume: PendingResume = Field(default_factory=PendingResume)
    event_seq_base: int = Field(default=0, ge=0)
    time_context: str = Field(default="", max_length=2_000)

    @field_validator("visible_document_ids")
    @classmethod
    def _dedupe_visible(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        return tuple(dict.fromkeys(value))

    @property
    def is_budget_exhausted(self) -> bool:
        level = self.budget.session_budget_level
        legacy_not_ok = self.session_budget.level is not SessionBudgetLevel.OK
        if level is SessionBudgetLevel.OK and legacy_not_ok:
            level = self.session_budget.level
        return level is SessionBudgetLevel.EXHAUSTED


# ---- §3.6 工具调用 -----------------------------------------------------------


class ToolInvocationRequest(_RequestWire):
    """``POST .../tool-invocations`` 请求体（§3.6）。

    ``invocationId`` 是幂等键：优先取模型 ``tool_call.id``，否则取确定性派生
    （``sha256(runId|turnSequence|ordinal|toolName|canonicalArguments)``）；子 Agent 加
    ``sub:{i}:`` 前缀。``turnSequence/ordinal`` 只入账本与诊断，不参与幂等判定。
    """

    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    invocation_id: str = Field(min_length=1, max_length=200)
    turn_sequence: int = Field(default=0, ge=0)
    ordinal: int = Field(default=0, ge=0)
    tool_name: str = Field(min_length=1, max_length=128)
    arguments: dict[str, Any] = Field(default_factory=dict)


class ToolInvocationResponse(_ResponseWire):
    """工具调用结果（§3.6）。``executed=False`` 表示命中幂等账本，返回的是已存终态。"""

    status: ToolStatus
    executed: bool = False
    result: dict[str, Any] | None = None
    error: dict[str, Any] | None = None
    proposal_id: str | None = Field(default=None, max_length=64)
    question: str | None = Field(default=None, max_length=8_000)


# ---- §3.7 事件与增量上报 -------------------------------------------------------


class RunEventItem(_RequestWire):
    """一条持久事件；``seq`` 是 Python 侧 checkpoint 内单调计数，恢复重跑保持不变。"""

    seq: int = Field(ge=0)
    type: str
    payload: dict[str, Any] = Field(default_factory=dict)

    @field_validator("type")
    @classmethod
    def _type_in_allowlist(cls, value: str) -> str:
        if value not in ALLOWED_EVENT_TYPES:
            msg = f"事件类型不在白名单内：{value}"
            raise ValueError(msg)
        return value


class RunDeltaItem(_RequestWire):
    """一条增量帧；不落库不占 seq，``text`` 为自包含累计快照，``final=True`` 表示流结束。"""

    model_call_id: str = Field(min_length=1, max_length=128)
    revision: int = Field(ge=1)
    text: str = Field(default="", max_length=200_000)
    final: bool = False


class RunEventReport(_RequestWire):
    """``POST .../events`` 请求体（§3.7）。批量上限 events ≤ 100、deltas ≤ 50。"""

    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    events: tuple[RunEventItem, ...] = Field(default=(), max_length=EVENTS_MAX_BATCH)
    deltas: tuple[RunDeltaItem, ...] = Field(default=(), max_length=DELTAS_MAX_BATCH)


# ---- §3.3 认领 / 心跳 / 失败 与 §3.4 结束上报 -------------------------------------


class AgentClaimResponse(_ResponseWire):
    """claim 成功（§3.3）：``token`` 是新签令牌，``eventSeqBase`` 是上下文事件的基序。"""

    epoch: int = Field(ge=0)
    lease_expires_at: str | None = Field(default=None, max_length=64)
    token: str = Field(min_length=1, max_length=8192, repr=False)
    event_seq_base: int = Field(default=0, ge=0)


class AgentHeartbeatResponse(_ResponseWire):
    """heartbeat（§3.3）：续租 6min、换发新令牌；``cancelRequested``/``pauseRequested``
    为真时 worker 在下一个节点边界停止。"""

    lease_expires_at: str | None = Field(default=None, max_length=64)
    cancel_requested: bool = False
    pause_requested: bool = False
    token: str | None = Field(default=None, max_length=8192, repr=False)


class FailRequest(_RequestWire):
    """``POST .../fail`` 请求体（§3.3）：retryable → ``FAILED_RETRYABLE``，否则 ``FAILED``。"""

    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    error_code: str = Field(min_length=1, max_length=64)
    retryable: bool = False


class CitationWire(_RequestWire):
    """``complete.citations[]`` 的一条（P2 §6 引用身份；Java 落库后前端消费）。"""

    document_id: str = Field(min_length=1, max_length=64)
    chunk_no: int = Field(ge=0)
    content_hash: str = Field(min_length=64, max_length=64)
    body_snapshot_id: str | None = Field(default=None, max_length=64)
    rank: int = Field(default=0, ge=0)
    similarity: float = Field(default=0.0)
    quote: str = Field(default="", max_length=2_000)


class CompleteRequest(_RequestWire):
    """``POST .../complete`` 请求体（§3.4）。

    ``SUCCEEDED/CANCELED/PAUSED`` 是终态/暂停收口；``WAITING_*_SUSPENDED`` 只确认
    "worker 已挂起、checkpoint 已提交"，不改状态（幂等 200）。
    """

    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    outcome: RunOutcome
    final_message: str | None = Field(default=None, max_length=64_000)
    citations: tuple[CitationWire, ...] = ()
    steps_used: int = Field(default=0, ge=0)
    tool_calls_used: int = Field(default=0, ge=0)
    input_tokens: int = Field(default=0, ge=0)
    output_tokens: int = Field(default=0, ge=0)
    cached_tokens: int = Field(default=0, ge=0)
    model_provider: str = Field(default="", max_length=64)
    model_name: str = Field(default="", max_length=256)
    context_tokens_used: int = Field(default=0, ge=0)
    context_window_tokens: int = Field(default=0, ge=0)
    compaction_count: int = Field(default=0, ge=0)
    compaction_summary: str | None = Field(default=None, max_length=64_000)
    error: str | None = Field(default=None, max_length=256)


__all__ = [
    "ALLOWED_EVENT_TYPES",
    "DELTAS_MAX_BATCH",
    "EVENTS_MAX_BATCH",
    "TASK_TYPE_AGENT_RUN",
    "ActiveSkill",
    "AgentClaimResponse",
    "AgentHeartbeatResponse",
    "AgentRunContext",
    "CitationWire",
    "CompleteRequest",
    "ContextBudget",
    "ContextMessage",
    "FailRequest",
    "FocusedDocument",
    "MemoryIndexEntry",
    "PendingResume",
    "PendingResumeKind",
    "RunDeltaItem",
    "RunEventItem",
    "RunEventReport",
    "RunLimits",
    "RunOutcome",
    "ScenarioSpec",
    "SessionBudget",
    "SessionBudgetLevel",
    "ToolDefinition",
    "ToolInvocationRequest",
    "ToolInvocationResponse",
    "ToolKind",
    "ToolStatus",
]
