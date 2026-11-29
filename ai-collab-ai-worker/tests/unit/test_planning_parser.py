"""P5 规划 JSON 解析/合并/补丁的单元测试。"""

from __future__ import annotations

import pytest

from ai_collab_worker.planning.parser import (
    PlanningParseError,
    apply_patch,
    extract_json_object,
    merge_details,
    parse_detail,
    parse_patch,
    parse_reflect,
    parse_skeleton,
)

SKELETON = {
    "summary": "发布计划",
    "assumptions": ["团队可投入"],
    "risks": ["排期紧"],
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
        },
        {
            "tempKey": "t2",
            "milestoneTempKey": "m1",
            "title": "执行回滚演练",
            "objective": "验证回滚流程",
            "sortOrder": 1,
        },
    ],
}


DETAIL = {
    "milestones": [
        {
            "tempKey": "m1",
            "description": "发布准备阶段",
            "sourceRefs": ["S1"],
        }
    ],
    "tasks": [
        {
            "tempKey": "t1",
            "description": "逐项核对发布清单",
            "priority": "HIGH",
            "estimatedHours": 4,
            "startDate": "2026-12-01",
            "dueDate": "2026-12-05",
            "suggestedAssigneeId": None,
            "dependencyTempKeys": [],
            "sourceRefs": ["S1"],
        },
        {
            "tempKey": "t2",
            "description": "执行一次回滚演练",
            "priority": "MEDIUM",
            "estimatedHours": 3,
            "startDate": "2026-12-06",
            "dueDate": "2026-12-10",
            "suggestedAssigneeId": None,
            "dependencyTempKeys": ["t1"],
            "sourceRefs": [],
        },
    ],
}


def test_extract_json_object_accepts_markdown_fence() -> None:
    assert extract_json_object('```json\n{"a":1}\n```') == {"a": 1}


def test_extract_json_object_rejects_non_object() -> None:
    with pytest.raises(PlanningParseError):
        extract_json_object("[1,2]")


def test_skeleton_detail_merge_preserves_identity() -> None:
    skeleton = parse_skeleton(SKELETON, max_tasks=4)
    detail = parse_detail(
        DETAIL,
        milestone_keys={"m1"},
        task_keys={"t1", "t2"},
        source_limit=5,
        dependency_limit=3,
    )
    merged = merge_details(skeleton, [detail])

    assert [task.temp_key for task in merged.tasks] == ["t1", "t2"]
    assert merged.tasks[0].title == "核对清单"
    assert merged.tasks[0].description == "逐项核对发布清单"
    assert merged.tasks[1].dependency_temp_keys == ("t1",)


def test_skeleton_rejects_unknown_field() -> None:
    value = {**SKELETON, "sources": []}
    with pytest.raises(PlanningParseError) as error:
        parse_skeleton(value, max_tasks=4)
    assert error.value.code == "SKELETON_UNKNOWN_FIELD"


def test_detail_rejects_wrong_batch_identity() -> None:
    with pytest.raises(PlanningParseError):
        parse_detail(
            DETAIL,
            milestone_keys={"m1"},
            task_keys={"t1"},
            source_limit=5,
            dependency_limit=3,
        )


def test_reflect_and_patch_parse() -> None:
    issues = parse_reflect(
        {
            "issues": [
                {
                    "severity": "HARD",
                    "targetType": "TASK",
                    "targetTempKey": "t2",
                    "field": "startDate",
                    "suggestion": "移到依赖结束之后",
                }
            ]
        }
    )
    assert issues[0].severity == "HARD"

    patch = parse_patch(
        {
            "milestonePatches": [],
            "taskPatches": [{"tempKey": "t2", "startDate": "2026-12-11"}],
        }
    )
    assert patch["taskPatches"][0]["startDate"] == "2026-12-11"


def test_apply_patch_keeps_unselected_fields() -> None:
    skeleton = parse_skeleton(SKELETON, max_tasks=4)
    detail = parse_detail(
        DETAIL,
        milestone_keys={"m1"},
        task_keys={"t1", "t2"},
        source_limit=5,
        dependency_limit=3,
    )
    draft = merge_details(skeleton, [detail])
    patched = apply_patch(
        draft,
        {
            "milestonePatches": [],
            "taskPatches": [{"tempKey": "t2", "startDate": "2026-12-12"}],
        },
        allowed_fields={"t2": {"startDate"}},
        locked_fields={"tempKey", "milestoneTempKey", "title", "objective", "sortOrder"},
        valid_source_refs={"S1"},
        member_ids=set(),
    )

    assert patched.tasks[1].start_date == "2026-12-12"
    assert patched.tasks[1].title == "执行回滚演练"
    assert patched.tasks[1].dependency_temp_keys == ("t1",)
