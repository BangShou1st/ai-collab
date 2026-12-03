"""P5 规划管线（无网络）的单元测试。"""

from __future__ import annotations

import asyncio
import uuid
from pathlib import Path
from typing import Any

from ai_collab_worker.contract.planning import (
    PlanBaseDraft,
    PlanBaseVersion,
    PlanContext,
    PlanIssue,
    PlanLimits,
    PlanMilestone,
    PlanMode,
    PlanTask,
    RepairScope,
)
from ai_collab_worker.models.kernel import CallScope, Completion
from ai_collab_worker.planning.pipeline import PlanningPipeline
from ai_collab_worker.planning.sources import PlanningRetriever
from ai_collab_worker.prompts.store import PromptStore

ROOT = Path(__file__).resolve().parents[2]
MODEL_ID = uuid.UUID("44444444-4444-4444-8444-444444444444")


class FakeKernel:
    def __init__(self, responses: list[str]) -> None:
        self._responses = list(responses)
        self.prompts: list[tuple[str, str]] = []
        self.scopes: list[CallScope] = []

    async def complete(
        self, scope: CallScope, *, system_prompt: str, user_prompt: str
    ) -> Completion:
        self.scopes.append(scope)
        self.prompts.append((system_prompt, user_prompt))
        if not self._responses:
            raise AssertionError("unexpected model call")
        return Completion(
            text=self._responses.pop(0),
            call_id=str(uuid.uuid4()),
            input_tokens=11,
            output_tokens=7,
            latency_ms=13,
            provider="fake",
            model="fake-plan",
        )


class FakeJava:
    async def plan_skeleton(self, *args: object, **kwargs: object) -> None:
        _ = args, kwargs

    async def plan_tool_invocation(self, *args: object, **kwargs: object) -> Any:
        raise AssertionError("tool should not be called")


def context(mode: PlanMode = PlanMode.FULL_GENERATION) -> PlanContext:
    base = None
    repair = None
    if mode is PlanMode.RETRY_DETAIL:
        base = PlanBaseVersion(
            version_id=uuid.uuid4(),
            version_no=1,
            draft=PlanBaseDraft(
                summary="发布计划",
                milestones=(
                    PlanMilestone(
                        temp_key="m1",
                        title="发布准备",
                        objective="完成上线准备",
                        target_date="2026-12-20",
                    ),
                ),
                tasks=(
                    PlanTask(
                        temp_key="t1",
                        milestone_temp_key="m1",
                        title="核对清单",
                        objective="确认发布条件",
                    ),
                ),
            ),
        )
    if mode is PlanMode.PARTIAL_REPAIR:
        base = PlanBaseVersion(
            version_id=uuid.uuid4(),
            version_no=2,
            draft=PlanBaseDraft(
                summary="发布计划",
                milestones=(
                    PlanMilestone(
                        temp_key="m1",
                        title="发布准备",
                        objective="完成上线准备",
                        description="旧描述",
                        target_date="2026-12-20",
                    ),
                ),
                tasks=(
                    PlanTask(
                        temp_key="t1",
                        milestone_temp_key="m1",
                        title="核对清单",
                        objective="确认发布条件",
                        description="旧任务描述",
                        priority="HIGH",
                        start_date="2026-12-01",
                        due_date="2026-12-05",
                    ),
                ),
            ),
        )
        repair = RepairScope(
            target_temp_keys=("t1",),
            allowed_fields={"t1": ("description",)},
            locked_fields=("tempKey", "title", "objective", "sortOrder"),
        )
    return PlanContext(
        plan_id=uuid.uuid4(),
        attempt_id=uuid.uuid4(),
        project_id=uuid.uuid4(),
        user_id=uuid.uuid4(),
        mode=mode,
        title="发布计划",
        goal="完成上线准备",
        constraints="两周内",
        plan_start_date="2026-12-01",
        plan_due_date="2026-12-31",
        max_task_count=2,
        base_version=base,
        repair_scope=repair,
        issues=(
            (
                PlanIssue(
                    code="TASK_DATE_INVALID",
                    severity="HARD",
                    target_type="TASK",
                    target_temp_key="t1",
                    field="description",
                ),
            )
            if mode is PlanMode.PARTIAL_REPAIR
            else ()
        ),
        limits=PlanLimits(
            max_sources=4,
            source_codepoint_budget=8000,
            max_detail_batch_size=4,
            max_tool_calls=0,
            deadline_ms=60000,
        ),
        time_context="当前时间：2026-11-29",
    )


SKELETON = {
    "summary": "发布计划",
    "assumptions": [],
    "risks": [],
    "milestones": [
        {
            "tempKey": "m1",
            "title": "发布准备",
            "objective": "完成上线准备",
            "targetDate": "2026-12-20",
            "sortOrder": 0,
        }
    ],
    "tasks": [
        {
            "tempKey": "t1",
            "milestoneTempKey": "m1",
            "title": "核对清单",
            "objective": "确认发布条件",
            "sortOrder": 0,
        }
    ],
}

DETAIL = {
    "milestones": [{"tempKey": "m1", "description": "发布准备阶段", "sourceRefs": []}],
    "tasks": [
        {
            "tempKey": "t1",
            "description": "逐项核对发布清单",
            "priority": "HIGH",
            "estimatedHours": 4,
            "startDate": "2026-12-02",
            "dueDate": "2026-12-05",
            "suggestedAssigneeId": None,
            "dependencyTempKeys": [],
            "sourceRefs": [],
        }
    ],
}


def test_full_generation_runs_skeleton_detail_reflect() -> None:
    asyncio.run(_full_generation_runs_skeleton_detail_reflect())


async def _full_generation_runs_skeleton_detail_reflect() -> None:
    import json

    kernel = FakeKernel(
        [
            json.dumps(SKELETON, ensure_ascii=False),
            json.dumps(DETAIL, ensure_ascii=False),
            '{"issues":[]}',
        ]
    )
    pipeline = PlanningPipeline(
        java=FakeJava(),  # type: ignore[arg-type]
        kernel=kernel,  # type: ignore[arg-type]
        prompt_store=PromptStore(ROOT / "prompts"),
        retriever=PlanningRetriever(None),
        worker_id="test-worker",
    )
    seen: list[tuple[str, int, int, str]] = []

    async def progress(stage: Any, completed: int, total: int, message: str) -> None:
        seen.append((stage.value, completed, total, message))

    result = await pipeline.generate(
        context(), epoch=3, token_fn=lambda: "token", progress=progress
    )

    assert result.skeleton is not None
    assert result.draft is not None
    assert result.draft.tasks[0].description == "逐项核对发布清单"
    assert result.metrics.prompt_tokens == 33
    assert result.diagnostics["stages"] == ["SKELETON", "DETAIL", "REFLECT"]
    assert [item[0] for item in seen][:2] == ["SKELETON", "SKELETON"]


def test_hard_reflect_issue_repairs_with_json_serializable_scope() -> None:
    asyncio.run(_hard_reflect_issue_repairs_with_json_serializable_scope())


async def _hard_reflect_issue_repairs_with_json_serializable_scope() -> None:
    import json

    kernel = FakeKernel(
        [
            json.dumps(SKELETON, ensure_ascii=False),
            json.dumps(DETAIL, ensure_ascii=False),
            json.dumps(
                {
                    "issues": [
                        {
                            "severity": "HARD",
                            "targetType": "TASK",
                            "targetTempKey": "t1",
                            "field": "description",
                            "suggestion": "补齐任务说明",
                        }
                    ]
                },
                ensure_ascii=False,
            ),
            '{"milestonePatches":[],"taskPatches":[{"tempKey":"t1","description":"修复后的任务说明"}]}',
            '{"issues":[]}',
        ]
    )
    pipeline = PlanningPipeline(
        java=FakeJava(),  # type: ignore[arg-type]
        kernel=kernel,  # type: ignore[arg-type]
        prompt_store=PromptStore(ROOT / "prompts"),
        retriever=PlanningRetriever(None),
        worker_id="test-worker",
    )

    async def progress(stage: Any, completed: int, total: int, message: str) -> None:
        _ = stage, completed, total, message

    result = await pipeline.generate(
        context(), epoch=3, token_fn=lambda: "token", progress=progress
    )

    assert result.draft is not None
    assert result.draft.tasks[0].description == "修复后的任务说明"
    assert result.diagnostics["stages"] == [
        "SKELETON",
        "DETAIL",
        "REFLECT",
        "REPAIR",
        "REFLECT",
    ]
    assert '{"t1": ["description"]}' in kernel.prompts[3][1]


def test_model_config_id_is_forwarded_to_planning_lease() -> None:
    asyncio.run(_model_config_id_is_forwarded_to_planning_lease())


async def _model_config_id_is_forwarded_to_planning_lease() -> None:
    import json

    kernel = FakeKernel(
        [
            json.dumps(SKELETON, ensure_ascii=False),
            json.dumps(DETAIL, ensure_ascii=False),
            '{"issues":[]}',
        ]
    )
    pipeline = PlanningPipeline(
        java=FakeJava(),  # type: ignore[arg-type]
        kernel=kernel,  # type: ignore[arg-type]
        prompt_store=PromptStore(ROOT / "prompts"),
        retriever=PlanningRetriever(None),
        worker_id="test-worker",
    )
    planning_context = context().model_copy(update={"model_config_id": MODEL_ID})
    await pipeline.generate(
        planning_context,
        epoch=3,
        token_fn=lambda: "token",
        progress=lambda *_args: asyncio.sleep(0),
    )

    assert kernel.scopes
    assert all(scope.model_config_id == MODEL_ID for scope in kernel.scopes)


def test_retry_detail_uses_base_skeleton() -> None:
    asyncio.run(_retry_detail_uses_base_skeleton())


async def _retry_detail_uses_base_skeleton() -> None:
    import json

    base = context(PlanMode.RETRY_DETAIL).base_version
    assert base is not None
    kernel = FakeKernel(
        [
            json.dumps(
                {
                    "milestones": [{"tempKey": "m1", "description": "新阶段", "sourceRefs": []}],
                    "tasks": [
                        {
                            "tempKey": "t1",
                            "description": "新细节",
                            "priority": "HIGH",
                            "estimatedHours": 2,
                            "startDate": "2026-12-02",
                            "dueDate": "2026-12-03",
                            "suggestedAssigneeId": None,
                            "dependencyTempKeys": [],
                            "sourceRefs": [],
                        }
                    ],
                },
                ensure_ascii=False,
            ),
            '{"issues":[]}',
        ]
    )
    pipeline = PlanningPipeline(
        java=FakeJava(),  # type: ignore[arg-type]
        kernel=kernel,  # type: ignore[arg-type]
        prompt_store=PromptStore(ROOT / "prompts"),
        retriever=PlanningRetriever(None),
        worker_id="test-worker",
    )

    async def progress(*args: object, **kwargs: object) -> None:
        _ = args, kwargs

    result = await pipeline.generate(
        context(PlanMode.RETRY_DETAIL),
        epoch=1,
        token_fn=lambda: "token",
        progress=progress,
    )
    assert result.skeleton is not None
    assert result.skeleton.tasks[0].title == "核对清单"
    assert result.draft is not None
    assert result.draft.tasks[0].description == "新细节"


def test_partial_repair_returns_patch_only() -> None:
    asyncio.run(_partial_repair_returns_patch_only())


async def _partial_repair_returns_patch_only() -> None:
    kernel = FakeKernel(
        ['{"milestonePatches":[],"taskPatches":[{"tempKey":"t1","description":"续接修复"}]}']
    )
    pipeline = PlanningPipeline(
        java=FakeJava(),  # type: ignore[arg-type]
        kernel=kernel,  # type: ignore[arg-type]
        prompt_store=PromptStore(ROOT / "prompts"),
        retriever=PlanningRetriever(None),
        worker_id="test-worker",
    )

    async def progress(*args: object, **kwargs: object) -> None:
        _ = args, kwargs

    result = await pipeline.generate(
        context(PlanMode.PARTIAL_REPAIR),
        epoch=2,
        token_fn=lambda: "token",
        progress=progress,
    )
    assert result.mode is PlanMode.PARTIAL_REPAIR
    assert result.patch is not None
    assert result.draft is None
    assert result.patch["taskPatches"][0]["description"] == "续接修复"
