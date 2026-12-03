"""P5 任务规划跨语言契约（FROZEN v1，2026-11-29）。

Java 只信任“身份 + 结构 + 来源可重验”的输入：本文件里的草稿/patch 是模型产物投影，
不是业务事实；Java 在 result 回调中重新校验并写版本。
"""

from __future__ import annotations

import uuid
from enum import StrEnum
from typing import Any, Final, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator
from pydantic.alias_generators import to_camel

from ai_collab_worker.contract.common import SCHEMA_VERSION

TASK_TYPE_PLAN_GENERATE: Final[str] = "PLAN_GENERATE"


class PlanMode(StrEnum):
    FULL_GENERATION = "FULL_GENERATION"
    RETRY_DETAIL = "RETRY_DETAIL"
    PARTIAL_REPAIR = "PARTIAL_REPAIR"


class PlanStage(StrEnum):
    SKELETON = "SKELETON"
    DETAIL = "DETAIL"
    REFLECT = "REFLECT"
    REPAIR = "REPAIR"


class _ResponseWire(BaseModel):
    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="ignore",
        frozen=True,
        hide_input_in_errors=True,
    )


class _RequestWire(BaseModel):
    model_config = ConfigDict(
        alias_generator=to_camel,
        populate_by_name=True,
        extra="forbid",
        frozen=True,
        hide_input_in_errors=True,
    )


class PlanSource(_ResponseWire):
    ref: str = Field(pattern=r"^S([1-9]|1[0-2])$")
    document_id: uuid.UUID
    chunk_id: uuid.UUID | None = None
    chunk_no: int = Field(ge=0)
    content_hash: str = Field(pattern=r"(?i)^[0-9a-f]{64}$")
    body_snapshot_id: uuid.UUID | None = None
    filename: str = Field(default="", max_length=512)
    heading: str | None = Field(default=None, max_length=500)
    similarity: float | None = Field(default=None, ge=0, le=1)
    excerpt: str = Field(default="", max_length=100_000)


class PlanSourceReport(_RequestWire):
    ref: str = Field(pattern=r"^S([1-9]|1[0-2])$")
    document_id: uuid.UUID
    chunk_no: int = Field(ge=0)
    content_hash: str = Field(pattern=r"(?i)^[0-9a-f]{64}$")
    body_snapshot_id: uuid.UUID | None = None
    filename: str = Field(default="", max_length=512)
    heading: str | None = Field(default=None, max_length=500)
    similarity: float | None = Field(default=None, ge=0, le=1)
    excerpt: str = Field(default="", max_length=100_000)


class PlanMilestone(_ResponseWire):
    temp_key: str = Field(min_length=1, max_length=80)
    title: str = Field(min_length=1, max_length=160)
    objective: str = Field(min_length=1, max_length=1000)
    description: str | None = Field(default=None, max_length=4000)
    target_date: str | None = None
    sort_order: int = Field(default=0, ge=0)
    source_refs: tuple[str, ...] = ()


class PlanTask(_ResponseWire):
    temp_key: str = Field(min_length=1, max_length=80)
    milestone_temp_key: str = Field(min_length=1, max_length=80)
    title: str = Field(min_length=1, max_length=160)
    objective: str = Field(min_length=1, max_length=1000)
    description: str | None = Field(default=None, max_length=4000)
    priority: Literal["LOW", "MEDIUM", "HIGH", "URGENT"] | None = None
    estimated_hours: float | None = None
    start_date: str | None = None
    due_date: str | None = None
    suggested_assignee_id: uuid.UUID | None = None
    assignee_id: uuid.UUID | None = None
    dependency_temp_keys: tuple[str, ...] = ()
    source_refs: tuple[str, ...] = ()
    sort_order: int = Field(default=0, ge=0)


class PlanDraft(_ResponseWire):
    summary: str = Field(default="", max_length=2000)
    assumptions: tuple[str, ...] = ()
    risks: tuple[str, ...] = ()
    milestones: tuple[PlanMilestone, ...] = ()
    tasks: tuple[PlanTask, ...] = ()

    @field_validator("assumptions", "risks")
    @classmethod
    def _bounded_items(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        if len(value) > 20 or any(len(item) > 160 for item in value):
            msg = "assumptions/risks 超限"
            raise ValueError(msg)
        return value


class BasePlanSource(_ResponseWire):
    ref: str = Field(pattern=r"^S([1-9]|1[0-2])$")
    document_id: uuid.UUID
    chunk_id: uuid.UUID | None = None
    document_name: str = Field(default="", max_length=512)
    heading: str | None = Field(default=None, max_length=500)
    similarity: float | None = Field(default=None, ge=0, le=1)
    quote_text: str = Field(default="", max_length=100_000)
    content_hash: str = Field(default="", max_length=64)


class PlanBaseDraft(PlanDraft):
    sources: tuple[BasePlanSource, ...] = ()


class PlanBaseVersion(_ResponseWire):
    version_id: uuid.UUID
    version_no: int = Field(ge=1)
    draft: PlanBaseDraft


class RepairScope(_ResponseWire):
    target_temp_keys: tuple[str, ...] = ()
    allowed_fields: dict[str, tuple[str, ...]] = Field(default_factory=dict)
    locked_fields: tuple[str, ...] = ()


class PlanIssue(_ResponseWire):
    code: str = Field(default="", max_length=100)
    severity: str = Field(default="SOFT", max_length=20)
    target_type: str = Field(default="PLAN", max_length=30)
    target_temp_key: str | None = Field(default=None, max_length=100)
    field: str | None = Field(default=None, max_length=100)
    suggestion: str = Field(default="", max_length=300)


class PlanningToolSpec(_ResponseWire):
    name: str = Field(min_length=1, max_length=128)
    description: str = Field(default="", max_length=2_000)
    parameters_schema: dict[str, Any] = Field(default_factory=dict)


class PlanLimits(_ResponseWire):
    max_sources: int = Field(default=12, ge=1, le=12)
    source_codepoint_budget: int = Field(default=16_000, ge=1)
    max_detail_batch_size: int = Field(default=4, ge=1, le=20)
    max_tool_calls: int = Field(default=6, ge=0, le=20)
    deadline_ms: int = Field(default=600_000, ge=1)


class PlanContext(_ResponseWire):
    schema_version: Literal[1] = SCHEMA_VERSION
    plan_id: uuid.UUID
    attempt_id: uuid.UUID
    project_id: uuid.UUID
    user_id: uuid.UUID
    #: 本次规划显式选择的模型配置；Java 按该配置签发模型租约。
    model_config_id: uuid.UUID | None = None
    mode: PlanMode
    title: str = Field(max_length=160)
    goal: str = Field(max_length=2_000)
    constraints: str = Field(default="", max_length=4_000)
    plan_start_date: str
    plan_due_date: str
    max_task_count: int = Field(ge=1, le=40)
    selected_document_ids: tuple[uuid.UUID, ...] = ()
    visible_document_ids: tuple[uuid.UUID, ...] = ()
    seed_sources: tuple[PlanSource, ...] = ()
    project: dict[str, Any] = Field(default_factory=dict)
    members: tuple[dict[str, Any], ...] = ()
    existing_milestones: tuple[dict[str, Any], ...] = ()
    existing_tasks: tuple[dict[str, Any], ...] = ()
    project_memories: tuple[str, ...] = ()
    base_version: PlanBaseVersion | None = None
    repair_scope: RepairScope | None = None
    issues: tuple[PlanIssue, ...] = ()
    user_instructions: str | None = Field(default=None, max_length=2_000)
    tools: tuple[PlanningToolSpec, ...] = ()
    limits: PlanLimits = Field(default_factory=PlanLimits)
    time_context: str = Field(default="", max_length=2_000)


class PlanClaimResponse(_ResponseWire):
    epoch: int = Field(ge=0)
    lease_expires_at: str | None = Field(default=None, max_length=64)
    token: str = Field(min_length=1, max_length=8192, repr=False)


class PlanHeartbeatResponse(_ResponseWire):
    lease_expires_at: str | None = Field(default=None, max_length=64)
    cancel_requested: bool = False
    token: str | None = Field(default=None, max_length=8192, repr=False)


class PlanProgressRequest(_RequestWire):
    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    stage: PlanStage
    completed: int = Field(ge=0)
    total: int = Field(ge=0)
    message: str = Field(default="", max_length=200)


class PlanToolInvocationRequest(_RequestWire):
    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    tool_name: str = Field(min_length=1, max_length=128)
    arguments: dict[str, Any] = Field(default_factory=dict)


class PlanToolInvocationResponse(_ResponseWire):
    status: Literal["OK", "FAILED"]
    result: dict[str, Any] | None = None
    error: dict[str, Any] | None = None


class PlanMetrics(_RequestWire):
    provider: str = Field(default="", max_length=64)
    model: str = Field(default="", max_length=256)
    latency_ms: int = Field(default=0, ge=0)
    prompt_tokens: int = Field(default=0, ge=0)
    completion_tokens: int = Field(default=0, ge=0)


class PlanReflectIssue(_RequestWire):
    severity: Literal["HARD", "SOFT"]
    target_type: Literal["MILESTONE", "TASK", "PLAN"]
    target_temp_key: str | None = Field(default=None, max_length=100)
    field: str | None = Field(default=None, max_length=100)
    suggestion: str = Field(min_length=1, max_length=300)


class PlanResultRequest(_RequestWire):
    schema_version: Literal[1] = SCHEMA_VERSION
    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    mode: PlanMode
    skeleton: PlanDraft | None = None
    draft: PlanDraft | None = None
    patch: dict[str, Any] | None = None
    sources: tuple[PlanSourceReport, ...] = ()
    issues: tuple[PlanReflectIssue, ...] = ()
    metrics: PlanMetrics = Field(default_factory=PlanMetrics)
    diagnostics: dict[str, Any] = Field(default_factory=dict)


class PlanSkeletonRequest(_RequestWire):
    schema_version: Literal[1] = SCHEMA_VERSION
    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    skeleton: PlanDraft


class PlanFailRequest(_RequestWire):
    epoch: int = Field(ge=0)
    worker_id: str = Field(min_length=1, max_length=128)
    error_code: str = Field(min_length=1, max_length=64)
    retryable: bool = False
    stage: PlanStage | None = None


__all__ = [
    "TASK_TYPE_PLAN_GENERATE",
    "BasePlanSource",
    "PlanBaseDraft",
    "PlanBaseVersion",
    "PlanClaimResponse",
    "PlanContext",
    "PlanDraft",
    "PlanFailRequest",
    "PlanHeartbeatResponse",
    "PlanIssue",
    "PlanLimits",
    "PlanMetrics",
    "PlanMilestone",
    "PlanMode",
    "PlanProgressRequest",
    "PlanReflectIssue",
    "PlanResultRequest",
    "PlanSkeletonRequest",
    "PlanSource",
    "PlanSourceReport",
    "PlanStage",
    "PlanTask",
    "PlanToolInvocationRequest",
    "PlanToolInvocationResponse",
    "PlanningToolSpec",
    "RepairScope",
]
