"""P5 规划推理管线：骨架 → 分批细节 → 修复 → 反思。"""

from __future__ import annotations

import json
import logging
import uuid
from collections.abc import Awaitable, Callable, Sequence
from dataclasses import dataclass
from typing import Any, Final, cast
from xml.sax.saxutils import escape

from ai_collab_worker.clients.java_internal import JavaInternalClient
from ai_collab_worker.contract.planning import (
    PlanContext,
    PlanDraft,
    PlanMetrics,
    PlanMilestone,
    PlanMode,
    PlanReflectIssue,
    PlanResultRequest,
    PlanSkeletonRequest,
    PlanStage,
    PlanTask,
)
from ai_collab_worker.models.kernel import CallScope, Completion, ModelKernel
from ai_collab_worker.models.lease import LeasePurpose
from ai_collab_worker.planning.parser import (
    DetailOutput,
    PlanningParseError,
    apply_patch,
    extract_json_object,
    merge_details,
    parse_detail,
    parse_patch,
    parse_reflect,
    parse_skeleton,
)
from ai_collab_worker.planning.prompts import (
    PlanningPromptComposer,
)
from ai_collab_worker.planning.schema import (
    PATCH_SCHEMA,
    REFLECT_SCHEMA,
    detail_schema,
    skeleton_schema,
)
from ai_collab_worker.planning.sources import (
    PlanningRetriever,
    SourceRegistry,
    source_queries,
    sources_json,
)
from ai_collab_worker.planning.tools import (
    PlanningToolRuntime,
    extract_tool_call,
    tool_result_prompt,
)
from ai_collab_worker.prompts.store import PromptStore

logger: Final[logging.Logger] = logging.getLogger(__name__)

MAX_MODEL_STEPS_PER_STAGE: Final[int] = 14
MAX_REFLECT_ROUNDS: Final[int] = 3
MAX_REFLECT_REPAIRS: Final[int] = 2

ProgressCallback = Callable[[PlanStage, int, int, str], Awaitable[None]]


class PlanningPipelineError(RuntimeError):
    def __init__(self, code: str, *, retryable: bool, stage: PlanStage) -> None:
        super().__init__(code)
        self.code = code
        self.retryable = retryable
        self.stage = stage


@dataclass(frozen=True)
class DetailBatch:
    milestones: tuple[PlanMilestone, ...]
    tasks: tuple[PlanTask, ...]


class _Metrics:
    def __init__(self) -> None:
        self.latency_ms = 0
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.provider = ""
        self.model = ""
        self.calls = 0

    def add(self, completion: Completion) -> None:
        self.calls += 1
        self.latency_ms += completion.latency_ms
        self.prompt_tokens += completion.input_tokens
        self.completion_tokens += completion.output_tokens
        if completion.provider:
            self.provider = completion.provider
        if completion.model:
            self.model = completion.model

    def wire(self) -> PlanMetrics:
        return PlanMetrics(
            provider=self.provider,
            model=self.model,
            latency_ms=self.latency_ms,
            prompt_tokens=self.prompt_tokens,
            completion_tokens=self.completion_tokens,
        )


class _ModelSession:
    def __init__(
        self, kernel: ModelKernel, context: PlanContext, token_fn: Callable[[], str]
    ) -> None:
        self._kernel = kernel
        self._context = context
        self._token_fn = token_fn
        self.metrics = _Metrics()

    async def complete(self, system: str, user: str) -> Completion:
        scope = CallScope(
            purpose=LeasePurpose.PLANNING,
            user_id=self._context.user_id,
            project_id=self._context.project_id,
            bearer_token=self._token_fn(),
            model_config_id=self._context.model_config_id,
        )
        completion = await self._kernel.complete(scope, system_prompt=system, user_prompt=user)
        self.metrics.add(completion)
        return completion


class PlanningPipeline:
    def __init__(
        self,
        *,
        java: JavaInternalClient,
        kernel: ModelKernel,
        prompt_store: PromptStore,
        retriever: PlanningRetriever,
        worker_id: str,
        reflect_enabled: bool = True,
    ) -> None:
        self._java = java
        self._kernel = kernel
        self._prompts = PlanningPromptComposer(prompt_store)
        self._retriever = retriever
        self._worker_id = worker_id
        self._reflect_enabled = reflect_enabled

    async def generate(
        self,
        context: PlanContext,
        *,
        epoch: int,
        token_fn: Callable[[], str],
        progress: ProgressCallback,
    ) -> PlanResultRequest:
        session = _ModelSession(self._kernel, context, token_fn)
        sources = SourceRegistry(context)
        diagnostics: dict[str, Any] = {
            "stages": [],
            "retrievalSources": 0,
            "toolCalls": 0,
            "reflectDegraded": False,
        }
        tools = PlanningToolRuntime(
            java=self._java,
            context=context,
            epoch=epoch,
            worker_id=self._worker_id,
            token_fn=token_fn,
            retriever=self._retriever,
            sources=sources,
        )
        await self._initial_retrieval(context, sources, token_fn)
        diagnostics["retrievalSources"] = sum(
            1 for source in sources.reports() if source.ref
        ) - len(context.seed_sources)

        if context.mode is PlanMode.PARTIAL_REPAIR:
            return await self._partial(context, session, tools, sources, diagnostics, progress)
        if context.mode is PlanMode.RETRY_DETAIL:
            if context.base_version is None:
                raise PlanningPipelineError(
                    "PLANNING_SKELETON_BASELINE_MISSING",
                    retryable=False,
                    stage=PlanStage.DETAIL,
                )
            skeleton = PlanDraft(
                summary=context.base_version.draft.summary,
                assumptions=context.base_version.draft.assumptions,
                risks=context.base_version.draft.risks,
                milestones=context.base_version.draft.milestones,
                tasks=context.base_version.draft.tasks,
            )
            draft, issues = await self._detail_and_reflect(
                context, session, tools, sources, skeleton, diagnostics, progress
            )
            return PlanResultRequest(
                epoch=epoch,
                worker_id=self._worker_id,
                mode=context.mode,
                skeleton=skeleton,
                draft=draft,
                sources=sources.reports(),
                issues=issues,
                metrics=session.metrics.wire(),
                diagnostics=diagnostics,
            )
        return await self._full(
            context, session, tools, sources, diagnostics, progress, epoch, token_fn
        )

    async def _full(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        diagnostics: dict[str, Any],
        progress: ProgressCallback,
        epoch: int,
        token_fn: Callable[[], str],
    ) -> PlanResultRequest:
        skeleton = await self._skeleton(context, session, tools, sources, progress)
        await self._java.plan_skeleton(
            str(context.plan_id),
            str(context.attempt_id),
            PlanSkeletonRequest(
                epoch=epoch,
                worker_id=self._worker_id,
                skeleton=skeleton,
            ),
            bearer_token=token_fn(),
        )
        diagnostics["stages"].append("SKELETON")
        draft, issues = await self._detail_and_reflect(
            context, session, tools, sources, skeleton, diagnostics, progress
        )
        diagnostics["toolCalls"] = tools.calls
        return PlanResultRequest(
            epoch=0,  # handler 用真实 epoch 重建，避免业务层持有调度身份
            worker_id=self._worker_id,
            mode=PlanMode.FULL_GENERATION,
            skeleton=skeleton,
            draft=draft,
            sources=sources.reports(),
            issues=issues,
            metrics=session.metrics.wire(),
            diagnostics=diagnostics,
        )

    async def _skeleton(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        progress: ProgressCallback,
    ) -> PlanDraft:
        await progress(PlanStage.SKELETON, 0, 1, "正在生成规划骨架")
        schema = skeleton_schema(context.max_task_count)
        system, user = self._prompts.pair(
            "planning.skeleton",
            {
                "timeContext": context.time_context,
                "jsonSchema": schema,
                "maxTasks": str(context.max_task_count),
            },
            {
                "planInput": _xml(_plan_input(context)),
                "projectData": _xml(_project_data(context)),
                "sources": _xml(sources_json(sources)),
            },
        )
        output = await self._call_with_tools(
            session,
            tools,
            stage=PlanStage.SKELETON,
            system=system,
            user=user,
            parse=lambda text: parse_skeleton(
                extract_json_object(text), max_tasks=context.max_task_count
            ),
        )
        await progress(PlanStage.SKELETON, 1, 1, "骨架已生成")
        return cast("PlanDraft", output)

    async def _detail_and_reflect(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        skeleton: PlanDraft,
        diagnostics: dict[str, Any],
        progress: ProgressCallback,
    ) -> tuple[PlanDraft, tuple[PlanReflectIssue, ...]]:
        batches = _batches(skeleton, context.limits.max_detail_batch_size)
        details: list[DetailOutput] = []
        for index, batch in enumerate(batches, start=1):
            await progress(
                PlanStage.DETAIL,
                index - 1,
                len(batches),
                f"正在生成细节批次 {index}/{len(batches)}",
            )
            details.extend(
                await self._detail_batch(context, session, tools, sources, skeleton, batch)
            )
            await progress(
                PlanStage.DETAIL, index, len(batches), f"细节批次 {index}/{len(batches)} 已完成"
            )
        diagnostics["stages"].append("DETAIL")
        draft = merge_details(skeleton, details)
        if not self._reflect_enabled:
            return draft, ()
        issues, degraded = await self._reflect_round(
            context, session, tools, sources, draft, progress, round_no=0
        )
        diagnostics["reflectDegraded"] = degraded
        if degraded:
            diagnostics["stages"].append("REFLECT_DEGRADED")
            return draft, ()
        diagnostics["stages"].append("REFLECT")
        for round_no in range(MAX_REFLECT_REPAIRS):
            hard = [issue for issue in issues if issue.severity == "HARD"]
            if not hard:
                break
            scope = _repair_scope(draft, hard, sources.refs())
            if not scope:
                break
            await progress(
                PlanStage.REPAIR, round_no, MAX_REFLECT_REPAIRS, "正在修复反思发现的硬问题"
            )
            patch = await self._repair_patch(context, session, tools, sources, draft, hard, scope)
            member_ids = {
                uuid.UUID(str(member["id"]))
                for member in context.members
                if member.get("id") is not None
            }
            try:
                draft = apply_patch(
                    draft,
                    patch,
                    allowed_fields=scope,
                    locked_fields={
                        "tempKey",
                        "milestoneTempKey",
                        "title",
                        "objective",
                        "sortOrder",
                    },
                    valid_source_refs=set(sources.refs()),
                    member_ids=member_ids,
                )
            except PlanningParseError:
                break
            diagnostics["stages"].append("REPAIR")
            issues, degraded = await self._reflect_round(
                context, session, tools, sources, draft, progress, round_no=round_no + 1
            )
            if degraded:
                diagnostics["reflectDegraded"] = True
                break
            diagnostics["stages"].append("REFLECT")
            await progress(PlanStage.REPAIR, round_no + 1, MAX_REFLECT_REPAIRS, "修复轮次已收口")
        return draft, issues

    async def _detail_batch(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        skeleton: PlanDraft,
        batch: DetailBatch,
    ) -> list[DetailOutput]:
        milestone_keys = {item.temp_key for item in batch.milestones}
        task_keys = {item.temp_key for item in batch.tasks}
        source_limit = min(5, max(0, len(sources.refs())))
        dependency_limit = max(0, len(skeleton.tasks) - 1)
        schema = detail_schema(
            len(batch.milestones), len(batch.tasks), source_limit, dependency_limit
        )
        system, user = self._prompts.pair(
            "planning.detail",
            {
                "timeContext": context.time_context,
                "jsonSchema": schema,
            },
            {
                "planInput": _xml(_plan_input(context)),
                "skeleton": _xml(_skeleton_identity_json(skeleton)),
                "batch": _xml(_batch_json(batch)),
                "memberContext": _xml(_member_context(context)),
                "sources": _xml(sources_json(sources)),
            },
        )
        try:
            return [
                await self._call_with_tools(
                    session,
                    tools,
                    stage=PlanStage.DETAIL,
                    system=system,
                    user=user,
                    parse=lambda text: parse_detail(
                        extract_json_object(text),
                        milestone_keys=milestone_keys,
                        task_keys=task_keys,
                        source_limit=source_limit,
                        dependency_limit=dependency_limit,
                    ),
                )
            ]
        except PlanningPipelineError:
            if len(batch.tasks) <= 1:
                raise
            middle = len(batch.tasks) // 2
            left_tasks = batch.tasks[:middle]
            right_tasks = batch.tasks[middle:]
            left = _batch_for_tasks(skeleton, left_tasks)
            right = _batch_for_tasks(skeleton, right_tasks)
            output = await self._detail_batch(context, session, tools, sources, skeleton, left)
            output.extend(
                await self._detail_batch(context, session, tools, sources, skeleton, right)
            )
            return output

    async def _reflect_round(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        draft: PlanDraft,
        progress: ProgressCallback,
        *,
        round_no: int,
    ) -> tuple[tuple[PlanReflectIssue, ...], bool]:
        await progress(PlanStage.REFLECT, round_no, MAX_REFLECT_ROUNDS, "正在反思规划草稿")
        system, user = self._prompts.pair(
            "planning.reflect",
            {
                "timeContext": context.time_context,
                "jsonSchema": REFLECT_SCHEMA,
            },
            {
                "planInput": _xml(_plan_input(context)),
                "draft": _xml(_draft_json(draft)),
                "existingTasks": _xml(_existing_tasks(context)),
                "sources": _xml(sources_json(sources)),
            },
        )
        try:
            issues = await self._call_with_tools(
                session,
                tools,
                stage=PlanStage.REFLECT,
                system=system,
                user=user,
                parse=lambda text: parse_reflect(extract_json_object(text)),
            )
            await progress(PlanStage.REFLECT, round_no + 1, MAX_REFLECT_ROUNDS, "反思已完成")
            return issues, False
        except PlanningPipelineError as failure:
            logger.warning("planning reflection degraded code=%s", failure.code)
            return (), True

    async def _repair_patch(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        draft: PlanDraft,
        issues: Sequence[PlanReflectIssue],
        scope: dict[str, set[str]],
    ) -> dict[str, Any]:
        system, user = self._prompts.pair(
            "planning.repair",
            {
                "timeContext": context.time_context,
                "jsonSchema": PATCH_SCHEMA,
            },
            {
                "planInput": _xml(_plan_input(context)),
                "draft": _xml(_draft_json(draft)),
                "issues": _xml(_issues_json(issues)),
                "sources": _xml(sources_json(sources)),
            },
        )
        return cast(
            "dict[str, Any]",
            await self._call_with_tools(
                session,
                tools,
                stage=PlanStage.REPAIR,
                system=system,
                user=user
                + "\n<ALLOWED_SCOPE>\n"
                + _xml(
                    json.dumps(
                        {key: sorted(fields) for key, fields in scope.items()},
                        ensure_ascii=False,
                    )
                )
                + "\n</ALLOWED_SCOPE>\n",
                parse=lambda text: parse_patch(extract_json_object(text)),
            ),
        )

    async def _partial(
        self,
        context: PlanContext,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        sources: SourceRegistry,
        diagnostics: dict[str, Any],
        progress: ProgressCallback,
    ) -> PlanResultRequest:
        if context.base_version is None or context.repair_scope is None:
            raise PlanningPipelineError(
                "PLANNING_REPAIR_INPUT_MISSING",
                retryable=False,
                stage=PlanStage.REPAIR,
            )
        draft = PlanDraft(
            summary=context.base_version.draft.summary,
            assumptions=context.base_version.draft.assumptions,
            risks=context.base_version.draft.risks,
            milestones=context.base_version.draft.milestones,
            tasks=context.base_version.draft.tasks,
        )
        scope = {key: set(fields) for key, fields in context.repair_scope.allowed_fields.items()}
        await progress(PlanStage.REPAIR, 0, 1, "正在生成局部修复补丁")
        system, user = self._prompts.pair(
            "planning.partial",
            {
                "timeContext": context.time_context,
                "allowedScope": _xml(
                    json.dumps(
                        {key: sorted(fields) for key, fields in scope.items()},
                        ensure_ascii=False,
                    )
                ),
                "jsonSchema": PATCH_SCHEMA,
            },
            {
                "draft": _xml(_draft_json(draft)),
                "userInstructions": _xml(context.user_instructions or ""),
                "issues": _xml(_issues_json(context.issues)),
                "sources": _xml(sources_json(sources)),
            },
        )
        patch = await self._call_with_tools(
            session,
            tools,
            stage=PlanStage.REPAIR,
            system=system,
            user=user,
            parse=lambda text: parse_patch(extract_json_object(text)),
        )
        diagnostics["stages"].append("REPAIR")
        diagnostics["toolCalls"] = tools.calls
        await progress(PlanStage.REPAIR, 1, 1, "局部修复补丁已生成")
        return PlanResultRequest(
            epoch=0,
            worker_id=self._worker_id,
            mode=PlanMode.PARTIAL_REPAIR,
            patch=patch,
            sources=sources.reports(),
            metrics=session.metrics.wire(),
            diagnostics=diagnostics,
        )

    async def _call_with_tools(
        self,
        session: _ModelSession,
        tools: PlanningToolRuntime,
        *,
        stage: PlanStage,
        system: str,
        user: str,
        parse: Callable[[str], Any],
    ) -> Any:
        prompt = user + tools.protocol(stage.value, self._max_tool_calls())
        corrections = 0
        for _step in range(MAX_MODEL_STEPS_PER_STAGE):
            completion = await session.complete(system, prompt)
            requested = extract_tool_call(completion.text)
            if requested is not None:
                tool_name, arguments = requested
                result = await tools.execute(tool_name, arguments, stage.value)
                prompt += tool_result_prompt(result)
                continue
            try:
                return parse(completion.text)
            except PlanningParseError as failure:
                if corrections >= 1:
                    raise PlanningPipelineError(
                        failure.code, retryable=False, stage=stage
                    ) from None
                corrections += 1
                invalid = completion.text[:8_000]
                prompt += (
                    "\n<INVALID_OUTPUT>\n"
                    + escape(invalid)
                    + "\n</INVALID_OUTPUT>\n"
                    + f"上次输出未通过结构校验（{failure.code}）。只纠正 JSON 结构，"
                    + "保留已授权的业务范围，不要输出解释。\n"
                )
        raise PlanningPipelineError("PLANNING_MODEL_STEP_LIMIT", retryable=True, stage=stage)

    async def _initial_retrieval(
        self, context: PlanContext, sources: SourceRegistry, token_fn: Callable[[], str]
    ) -> None:
        visible = PlanningRetriever.initial_visible(context)
        if not visible or not self._retriever:
            return
        budget_slots = max(0, context.limits.max_sources - len(context.seed_sources))
        if budget_slots <= 0 or sources.remaining_budget <= 0:
            return
        for query in source_queries(context)[:1]:
            hits = await self._retriever.search(
                context,
                query=query,
                top_k=min(8, budget_slots),
                visible_document_ids=visible,
                bearer_token=token_fn(),
            )
            sources.add_hits(hits)

    def _max_tool_calls(self) -> int:
        return 6


def _batches(skeleton: PlanDraft, batch_size: int) -> tuple[DetailBatch, ...]:
    size = max(1, min(20, batch_size))
    tasks = list(skeleton.tasks)
    batches: list[DetailBatch] = []
    covered_milestones: set[str] = set()
    for index in range(0, len(tasks), size):
        chunk = tasks[index : index + size]
        batch = _batch_for_tasks(skeleton, tuple(chunk))
        covered_milestones.update(item.temp_key for item in batch.milestones)
        batches.append(batch)
    missing = [
        milestone
        for milestone in skeleton.milestones
        if milestone.temp_key not in covered_milestones
    ]
    if missing and batches:
        first = batches[0]
        batches[0] = DetailBatch(
            milestones=tuple(first.milestones) + tuple(missing),
            tasks=first.tasks,
        )
    return tuple(batches)


def _batch_for_tasks(skeleton: PlanDraft, tasks: tuple[PlanTask, ...]) -> DetailBatch:
    milestone_keys = {task.milestone_temp_key for task in tasks}
    milestones = tuple(item for item in skeleton.milestones if item.temp_key in milestone_keys)
    return DetailBatch(milestones=milestones, tasks=tasks)


def _repair_scope(
    draft: PlanDraft, issues: Sequence[PlanReflectIssue], valid_refs: frozenset[str]
) -> dict[str, set[str]]:
    milestone_keys = {item.temp_key for item in draft.milestones}
    task_keys = {item.temp_key for item in draft.tasks}
    repairable = {
        "description",
        "priority",
        "estimatedHours",
        "startDate",
        "dueDate",
        "targetDate",
        "suggestedAssigneeId",
        "dependencyTempKeys",
        "sourceRefs",
    }
    scope: dict[str, set[str]] = {}
    for issue in issues:
        key = issue.target_temp_key
        if not key:
            continue
        if issue.target_type == "MILESTONE" and key in milestone_keys:
            fields = scope.setdefault(key, set())
            fields.add(issue.field if issue.field in repairable else "description")
            if issue.field == "sourceRefs" and not valid_refs:
                fields.discard("sourceRefs")
        elif issue.target_type == "TASK" and key in task_keys:
            fields = scope.setdefault(key, set())
            fields.add(issue.field if issue.field in repairable else "description")
    return {key: fields for key, fields in scope.items() if fields}


def _plan_input(context: PlanContext) -> str:
    return (
        f"标题={context.title}\n目标={context.goal}\n约束={context.constraints}\n"
        f"日期={context.plan_start_date}..{context.plan_due_date}\n"
        f"最多任务={context.max_task_count}\n"
    )


def _project_data(context: PlanContext) -> str:
    return json.dumps(
        {
            "project": context.project,
            "members": list(context.members),
            "existingMilestones": list(context.existing_milestones),
            "existingTasks": list(context.existing_tasks),
            "projectMemories": list(context.project_memories),
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _member_context(context: PlanContext) -> str:
    return json.dumps(list(context.members), ensure_ascii=False, separators=(",", ":"))


def _existing_tasks(context: PlanContext) -> str:
    return json.dumps(list(context.existing_tasks), ensure_ascii=False, separators=(",", ":"))


def _skeleton_identity_json(skeleton: PlanDraft) -> str:
    return json.dumps(
        {
            "summary": skeleton.summary,
            "assumptions": list(skeleton.assumptions),
            "risks": list(skeleton.risks),
            "milestones": [
                {
                    "tempKey": item.temp_key,
                    "title": item.title,
                    "objective": item.objective,
                    "targetDate": item.target_date,
                    "sortOrder": item.sort_order,
                }
                for item in skeleton.milestones
            ],
            "tasks": [
                {
                    "tempKey": item.temp_key,
                    "milestoneTempKey": item.milestone_temp_key,
                    "title": item.title,
                    "objective": item.objective,
                    "sortOrder": item.sort_order,
                }
                for item in skeleton.tasks
            ],
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _batch_json(batch: DetailBatch) -> str:
    return json.dumps(
        {
            "milestones": [
                {
                    "tempKey": item.temp_key,
                    "title": item.title,
                    "objective": item.objective,
                    "targetDate": item.target_date,
                    "sortOrder": item.sort_order,
                }
                for item in batch.milestones
            ],
            "tasks": [
                {
                    "tempKey": item.temp_key,
                    "milestoneTempKey": item.milestone_temp_key,
                    "title": item.title,
                    "objective": item.objective,
                    "sortOrder": item.sort_order,
                }
                for item in batch.tasks
            ],
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _draft_json(draft: PlanDraft) -> str:
    return json.dumps(
        draft.model_dump(by_alias=True, mode="json"),
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _issues_json(issues: Sequence[Any]) -> str:
    return json.dumps(
        [issue.model_dump(by_alias=True, mode="json") for issue in issues],
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _xml(value: str) -> str:
    return escape(value)


__all__ = ["DetailBatch", "PlanningPipeline", "PlanningPipelineError"]
