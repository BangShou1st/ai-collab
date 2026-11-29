"""规划阶段 JSON 的严格解析与合并（不信任模型输出）。"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass
from datetime import date
from decimal import Decimal, InvalidOperation
from typing import Any, Final

from ai_collab_worker.contract.planning import (
    PlanDraft,
    PlanMilestone,
    PlanReflectIssue,
    PlanTask,
)

ROOT_SKELETON: Final[frozenset[str]] = frozenset(
    {"summary", "assumptions", "risks", "milestones", "tasks"}
)
ROOT_DETAIL: Final[frozenset[str]] = frozenset({"milestones", "tasks"})
ROOT_REFLECT: Final[frozenset[str]] = frozenset({"issues"})
ROOT_PATCH: Final[frozenset[str]] = frozenset({"milestonePatches", "taskPatches"})


class PlanningParseError(ValueError):
    """模型输出不符合本阶段结构；由调用方尝试一次修复。"""

    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


def extract_json_object(text: str) -> dict[str, Any]:
    value = (text or "").strip()
    if value.startswith("```"):
        first_newline = value.find("\n")
        if first_newline >= 0:
            value = value[first_newline + 1 :]
        if value.endswith("```"):
            value = value[:-3]
        value = value.strip()
    try:
        parsed = json.loads(value)
    except json.JSONDecodeError:
        start = value.find("{")
        end = _matching_brace(value, start) if start >= 0 else -1
        if start < 0 or end < 0:
            raise PlanningParseError("JSON_OBJECT_REQUIRED") from None
        try:
            parsed = json.loads(value[start : end + 1])
        except json.JSONDecodeError:
            raise PlanningParseError("JSON_INVALID") from None
    if not isinstance(parsed, dict):
        raise PlanningParseError("JSON_OBJECT_REQUIRED")
    return parsed


def _matching_brace(text: str, start: int) -> int:
    depth = 0
    in_string = False
    escaped = False
    for index in range(start, len(text)):
        char = text[index]
        if in_string:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == '"':
                in_string = False
            continue
        if char == '"':
            in_string = True
        elif char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return index
    return -1


def _only_keys(value: dict[str, Any], allowed: frozenset[str], code: str) -> None:
    if any(key not in allowed for key in value):
        raise PlanningParseError(code)


def _object(value: object, code: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise PlanningParseError(code)
    return value


def _array(value: object, code: str) -> list[Any]:
    if not isinstance(value, list):
        raise PlanningParseError(code)
    return value


def _text(value: object, code: str, *, min_length: int = 1, max_length: int = 4_000) -> str:
    if not isinstance(value, str):
        raise PlanningParseError(code)
    result = value.strip()
    if len(result) < min_length or len(result) > max_length:
        raise PlanningParseError(code)
    return result


def _optional_text(value: object, code: str, maximum: int) -> str | None:
    if value is None:
        return None
    return _text(value, code, min_length=0, max_length=maximum)


def _string_list(value: object, code: str, maximum: int, item_max: int = 100) -> tuple[str, ...]:
    values = _array(value, code)
    if len(values) > maximum:
        raise PlanningParseError(code)
    result: list[str] = []
    for item in values:
        result.append(_text(item, code, max_length=item_max))
    return tuple(dict.fromkeys(result))


def _date_text(value: object, code: str) -> str | None:
    if value is None:
        return None
    text = _text(value, code, max_length=32)
    try:
        date.fromisoformat(text)
    except ValueError:
        raise PlanningParseError(code) from None
    return text


def _uuid_text(value: object, code: str) -> uuid.UUID | None:
    if value is None:
        return None
    try:
        return uuid.UUID(_text(value, code, max_length=64))
    except ValueError:
        raise PlanningParseError(code) from None


def _source_refs(value: object, code: str, maximum: int) -> tuple[str, ...]:
    refs = _string_list(value, code, maximum, item_max=8)
    if any(not _is_source_ref(ref) for ref in refs):
        raise PlanningParseError(code)
    return refs


def _is_source_ref(value: str) -> bool:
    if not value.startswith("S") or not value[1:].isdigit():
        return False
    number = int(value[1:])
    return 1 <= number <= 12


def parse_skeleton(raw: dict[str, Any], *, max_tasks: int) -> PlanDraft:
    _only_keys(raw, ROOT_SKELETON, "SKELETON_UNKNOWN_FIELD")
    summary = _text(raw.get("summary"), "SKELETON_SUMMARY_INVALID", max_length=300)
    assumptions = _string_list(raw.get("assumptions"), "SKELETON_ASSUMPTIONS_INVALID", 8, 160)
    risks = _string_list(raw.get("risks"), "SKELETON_RISKS_INVALID", 8, 160)
    milestone_values = _array(raw.get("milestones"), "SKELETON_MILESTONES_INVALID")
    task_values = _array(raw.get("tasks"), "SKELETON_TASKS_INVALID")
    if not 1 <= len(milestone_values) <= min(8, max_tasks):
        raise PlanningParseError("SKELETON_MILESTONE_COUNT_INVALID")
    if not 1 <= len(task_values) <= max_tasks:
        raise PlanningParseError("SKELETON_TASK_COUNT_INVALID")

    milestones: list[PlanMilestone] = []
    milestone_keys: set[str] = set()
    for value in milestone_values:
        item = _object(value, "SKELETON_MILESTONE_INVALID")
        _only_keys(
            item,
            frozenset({"tempKey", "title", "objective", "targetDate", "sortOrder"}),
            "SKELETON_MILESTONE_UNKNOWN_FIELD",
        )
        temp_key = _text(item.get("tempKey"), "SKELETON_MILESTONE_KEY_INVALID", max_length=40)
        if temp_key in milestone_keys:
            raise PlanningParseError("SKELETON_TEMP_KEY_DUPLICATE")
        milestone_keys.add(temp_key)
        milestones.append(
            PlanMilestone(
                temp_key=temp_key,
                title=_text(item.get("title"), "SKELETON_MILESTONE_TITLE_INVALID", max_length=80),
                objective=_text(
                    item.get("objective"),
                    "SKELETON_MILESTONE_OBJECTIVE_INVALID",
                    max_length=180,
                ),
                target_date=_date_text(item.get("targetDate"), "SKELETON_MILESTONE_DATE_INVALID"),
                sort_order=_non_negative_int(item.get("sortOrder"), "SKELETON_SORT_ORDER_INVALID"),
            )
        )

    tasks: list[PlanTask] = []
    task_keys: set[str] = set()
    for value in task_values:
        item = _object(value, "SKELETON_TASK_INVALID")
        _only_keys(
            item,
            frozenset({"tempKey", "milestoneTempKey", "title", "objective", "sortOrder"}),
            "SKELETON_TASK_UNKNOWN_FIELD",
        )
        temp_key = _text(item.get("tempKey"), "SKELETON_TASK_KEY_INVALID", max_length=40)
        if temp_key in task_keys or temp_key in milestone_keys:
            raise PlanningParseError("SKELETON_TEMP_KEY_DUPLICATE")
        task_keys.add(temp_key)
        milestone_key = _text(
            item.get("milestoneTempKey"), "SKELETON_TASK_MILESTONE_INVALID", max_length=40
        )
        if milestone_key not in milestone_keys:
            raise PlanningParseError("SKELETON_TASK_MILESTONE_UNKNOWN")
        tasks.append(
            PlanTask(
                temp_key=temp_key,
                milestone_temp_key=milestone_key,
                title=_text(item.get("title"), "SKELETON_TASK_TITLE_INVALID", max_length=80),
                objective=_text(
                    item.get("objective"),
                    "SKELETON_TASK_OBJECTIVE_INVALID",
                    max_length=180,
                ),
                sort_order=_non_negative_int(item.get("sortOrder"), "SKELETON_SORT_ORDER_INVALID"),
            )
        )
    return PlanDraft(
        summary=summary,
        assumptions=assumptions,
        risks=risks,
        milestones=tuple(milestones),
        tasks=tuple(tasks),
    )


@dataclass(frozen=True)
class DetailMilestone:
    temp_key: str
    description: str
    source_refs: tuple[str, ...]


@dataclass(frozen=True)
class DetailTask:
    temp_key: str
    description: str
    priority: str
    estimated_hours: Decimal | None
    start_date: str | None
    due_date: str | None
    suggested_assignee_id: uuid.UUID | None
    dependency_temp_keys: tuple[str, ...]
    source_refs: tuple[str, ...]


@dataclass(frozen=True)
class DetailOutput:
    milestones: tuple[DetailMilestone, ...]
    tasks: tuple[DetailTask, ...]


def parse_detail(
    raw: dict[str, Any],
    *,
    milestone_keys: set[str],
    task_keys: set[str],
    source_limit: int,
    dependency_limit: int,
) -> DetailOutput:
    _only_keys(raw, ROOT_DETAIL, "DETAIL_UNKNOWN_FIELD")
    milestone_values = _array(raw.get("milestones"), "DETAIL_MILESTONES_INVALID")
    task_values = _array(raw.get("tasks"), "DETAIL_TASKS_INVALID")
    if len(milestone_values) != len(milestone_keys) or len(task_values) != len(task_keys):
        raise PlanningParseError("DETAIL_BATCH_COUNT_MISMATCH")
    milestones: list[DetailMilestone] = []
    seen_milestones: set[str] = set()
    for value in milestone_values:
        item = _object(value, "DETAIL_MILESTONE_INVALID")
        _only_keys(
            item,
            frozenset({"tempKey", "description", "sourceRefs"}),
            "DETAIL_MILESTONE_UNKNOWN_FIELD",
        )
        temp_key = _text(item.get("tempKey"), "DETAIL_MILESTONE_KEY_INVALID", max_length=80)
        if temp_key not in milestone_keys or temp_key in seen_milestones:
            raise PlanningParseError("DETAIL_MILESTONE_IDENTITY_INVALID")
        seen_milestones.add(temp_key)
        milestones.append(
            DetailMilestone(
                temp_key=temp_key,
                description=_text(
                    item.get("description"),
                    "DETAIL_MILESTONE_DESCRIPTION_INVALID",
                    max_length=400,
                ),
                source_refs=_source_refs(
                    item.get("sourceRefs"), "DETAIL_MILESTONE_SOURCE_INVALID", source_limit
                ),
            )
        )
    if seen_milestones != milestone_keys:
        raise PlanningParseError("DETAIL_MILESTONE_IDENTITY_INVALID")

    tasks: list[DetailTask] = []
    seen_tasks: set[str] = set()
    for value in task_values:
        item = _object(value, "DETAIL_TASK_INVALID")
        _only_keys(
            item,
            frozenset(
                {
                    "tempKey",
                    "description",
                    "priority",
                    "estimatedHours",
                    "startDate",
                    "dueDate",
                    "suggestedAssigneeId",
                    "dependencyTempKeys",
                    "sourceRefs",
                }
            ),
            "DETAIL_TASK_UNKNOWN_FIELD",
        )
        temp_key = _text(item.get("tempKey"), "DETAIL_TASK_KEY_INVALID", max_length=80)
        if temp_key not in task_keys or temp_key in seen_tasks:
            raise PlanningParseError("DETAIL_TASK_IDENTITY_INVALID")
        seen_tasks.add(temp_key)
        priority = _text(item.get("priority"), "DETAIL_TASK_PRIORITY_INVALID", max_length=16)
        if priority not in {"LOW", "MEDIUM", "HIGH", "URGENT"}:
            raise PlanningParseError("DETAIL_TASK_PRIORITY_INVALID")
        dependencies = _string_list(
            item.get("dependencyTempKeys"),
            "DETAIL_TASK_DEPENDENCY_INVALID",
            dependency_limit,
            80,
        )
        tasks.append(
            DetailTask(
                temp_key=temp_key,
                description=_text(
                    item.get("description"),
                    "DETAIL_TASK_DESCRIPTION_INVALID",
                    max_length=400,
                ),
                priority=priority,
                estimated_hours=_decimal_or_none(
                    item.get("estimatedHours"), "DETAIL_TASK_HOURS_INVALID"
                ),
                start_date=_date_text(item.get("startDate"), "DETAIL_TASK_DATE_INVALID"),
                due_date=_date_text(item.get("dueDate"), "DETAIL_TASK_DATE_INVALID"),
                suggested_assignee_id=_uuid_text(
                    item.get("suggestedAssigneeId"), "DETAIL_TASK_ASSIGNEE_INVALID"
                ),
                dependency_temp_keys=dependencies,
                source_refs=_source_refs(
                    item.get("sourceRefs"), "DETAIL_TASK_SOURCE_INVALID", source_limit
                ),
            )
        )
    if seen_tasks != task_keys:
        raise PlanningParseError("DETAIL_TASK_IDENTITY_INVALID")
    return DetailOutput(tuple(milestones), tuple(tasks))


def merge_details(skeleton: PlanDraft, details: list[DetailOutput]) -> PlanDraft:
    milestones: dict[str, DetailMilestone] = {}
    tasks: dict[str, DetailTask] = {}
    for output in details:
        for milestone_detail in output.milestones:
            if milestone_detail.temp_key in milestones:
                raise PlanningParseError("DETAIL_DUPLICATE_MILESTONE")
            milestones[milestone_detail.temp_key] = milestone_detail
        for task_detail in output.tasks:
            if task_detail.temp_key in tasks:
                raise PlanningParseError("DETAIL_DUPLICATE_TASK")
            tasks[task_detail.temp_key] = task_detail
    if set(milestones) != {item.temp_key for item in skeleton.milestones}:
        raise PlanningParseError("DETAIL_MISSING_MILESTONE")
    if set(tasks) != {item.temp_key for item in skeleton.tasks}:
        raise PlanningParseError("DETAIL_MISSING_TASK")

    merged_milestones = tuple(
        PlanMilestone(
            temp_key=item.temp_key,
            title=item.title,
            objective=item.objective,
            description=milestones[item.temp_key].description,
            target_date=item.target_date,
            sort_order=item.sort_order,
            source_refs=milestones[item.temp_key].source_refs,
        )
        for item in skeleton.milestones
    )
    merged_tasks = tuple(
        PlanTask(
            temp_key=item.temp_key,
            milestone_temp_key=item.milestone_temp_key,
            title=item.title,
            objective=item.objective,
            description=tasks[item.temp_key].description,
            priority=tasks[item.temp_key].priority,
            estimated_hours=_float_or_none(tasks[item.temp_key].estimated_hours),
            start_date=tasks[item.temp_key].start_date,
            due_date=tasks[item.temp_key].due_date,
            suggested_assignee_id=tasks[item.temp_key].suggested_assignee_id,
            dependency_temp_keys=tasks[item.temp_key].dependency_temp_keys,
            source_refs=tasks[item.temp_key].source_refs,
            sort_order=item.sort_order,
        )
        for item in skeleton.tasks
    )
    return PlanDraft(
        summary=skeleton.summary,
        assumptions=skeleton.assumptions,
        risks=skeleton.risks,
        milestones=merged_milestones,
        tasks=merged_tasks,
    )


def parse_reflect(raw: dict[str, Any]) -> tuple[PlanReflectIssue, ...]:
    _only_keys(raw, ROOT_REFLECT, "REFLECT_UNKNOWN_FIELD")
    values = _array(raw.get("issues"), "REFLECT_ISSUES_INVALID")
    if len(values) > 20:
        raise PlanningParseError("REFLECT_ISSUES_LIMIT")
    issues: list[PlanReflectIssue] = []
    for value in values:
        item = _object(value, "REFLECT_ISSUE_INVALID")
        _only_keys(
            item,
            frozenset({"severity", "targetType", "targetTempKey", "field", "suggestion"}),
            "REFLECT_ISSUE_UNKNOWN_FIELD",
        )
        severity = _text(item.get("severity"), "REFLECT_SEVERITY_INVALID", max_length=8)
        if severity not in {"HARD", "SOFT"}:
            raise PlanningParseError("REFLECT_SEVERITY_INVALID")
        target_type = _text(item.get("targetType"), "REFLECT_TARGET_INVALID", max_length=20)
        if target_type not in {"PLAN", "MILESTONE", "TASK"}:
            raise PlanningParseError("REFLECT_TARGET_INVALID")
        issues.append(
            PlanReflectIssue(
                severity=severity,
                target_type=target_type,
                target_temp_key=_optional_text(
                    item.get("targetTempKey"), "REFLECT_TARGET_KEY_INVALID", 100
                ),
                field=_optional_text(item.get("field"), "REFLECT_FIELD_INVALID", 100),
                suggestion=_text(
                    item.get("suggestion"), "REFLECT_SUGGESTION_INVALID", max_length=300
                ),
            )
        )
    return tuple(issues)


def parse_patch(raw: dict[str, Any]) -> dict[str, Any]:
    _only_keys(raw, ROOT_PATCH, "PATCH_UNKNOWN_FIELD")
    milestone_values = _array(raw.get("milestonePatches"), "PATCH_MILESTONES_INVALID")
    task_values = _array(raw.get("taskPatches"), "PATCH_TASKS_INVALID")
    if len(milestone_values) > 40 or len(task_values) > 40:
        raise PlanningParseError("PATCH_TARGET_LIMIT")
    milestone_allowed = frozenset({"tempKey", "description", "targetDate", "sourceRefs"})
    task_allowed = frozenset(
        {
            "tempKey",
            "description",
            "priority",
            "estimatedHours",
            "startDate",
            "dueDate",
            "suggestedAssigneeId",
            "dependencyTempKeys",
            "sourceRefs",
        }
    )
    milestones: list[dict[str, Any]] = []
    for value in milestone_values:
        item = _object(value, "PATCH_MILESTONE_INVALID")
        _only_keys(item, milestone_allowed, "PATCH_MILESTONE_UNKNOWN_FIELD")
        item["tempKey"] = _text(item.get("tempKey"), "PATCH_TARGET_INVALID", max_length=100)
        _validate_patch_values(item, milestone=True)
        milestones.append(item)
    tasks: list[dict[str, Any]] = []
    for value in task_values:
        item = _object(value, "PATCH_TASK_INVALID")
        _only_keys(item, task_allowed, "PATCH_TASK_UNKNOWN_FIELD")
        item["tempKey"] = _text(item.get("tempKey"), "PATCH_TARGET_INVALID", max_length=100)
        _validate_patch_values(item, milestone=False)
        tasks.append(item)
    return {"milestonePatches": milestones, "taskPatches": tasks}


def apply_patch(
    draft: PlanDraft,
    patch: dict[str, Any],
    *,
    allowed_fields: dict[str, set[str]],
    locked_fields: set[str],
    valid_source_refs: set[str],
    member_ids: set[uuid.UUID],
) -> PlanDraft:
    milestone_targets = {item.temp_key: item for item in draft.milestones}
    task_targets = {item.temp_key: item for item in draft.tasks}
    seen: set[str] = set()
    for item in patch.get("milestonePatches", []):
        key = item["tempKey"]
        if key not in milestone_targets or key in seen:
            raise PlanningParseError("PATCH_TARGET_INVALID")
        seen.add(key)
        _validate_field_scope(key, item, allowed_fields, locked_fields, milestone=True)
        original = milestone_targets[key]
        source_refs = item.get("sourceRefs", original.source_refs)
        _check_refs(source_refs, valid_source_refs)
        milestone_targets[key] = PlanMilestone(
            temp_key=original.temp_key,
            title=original.title,
            objective=original.objective,
            description=item.get("description", original.description),
            target_date=item.get("targetDate", original.target_date),
            sort_order=original.sort_order,
            source_refs=tuple(source_refs or ()),
        )
    for item in patch.get("taskPatches", []):
        key = item["tempKey"]
        if key not in task_targets or key in seen:
            raise PlanningParseError("PATCH_TARGET_INVALID")
        seen.add(key)
        _validate_field_scope(key, item, allowed_fields, locked_fields, milestone=False)
        original_task = task_targets[key]
        source_refs = item.get("sourceRefs", original_task.source_refs)
        dependencies = item.get("dependencyTempKeys", original_task.dependency_temp_keys)
        _check_refs(source_refs, valid_source_refs)
        if any(dep not in task_targets or dep == key for dep in (dependencies or ())):
            raise PlanningParseError("PATCH_DEPENDENCY_INVALID")
        assignee = item.get("suggestedAssigneeId", original_task.suggested_assignee_id)
        if assignee is not None and assignee not in member_ids:
            raise PlanningParseError("PATCH_ASSIGNEE_INVALID")
        estimated = item.get("estimatedHours", original_task.estimated_hours)
        if estimated is not None:
            estimated = _decimal_or_none(estimated, "PATCH_HOURS_INVALID")
            estimated = float(estimated) if estimated is not None else None
        task_targets[key] = PlanTask(
            temp_key=original_task.temp_key,
            milestone_temp_key=original_task.milestone_temp_key,
            title=original_task.title,
            objective=original_task.objective,
            description=item.get("description", original_task.description),
            priority=item.get("priority", original_task.priority),
            estimated_hours=estimated,
            start_date=item.get("startDate", original_task.start_date),
            due_date=item.get("dueDate", original_task.due_date),
            suggested_assignee_id=assignee,
            dependency_temp_keys=tuple(dependencies or ()),
            source_refs=tuple(source_refs or ()),
            sort_order=original_task.sort_order,
        )
    return PlanDraft(
        summary=draft.summary,
        assumptions=draft.assumptions,
        risks=draft.risks,
        milestones=tuple(milestone_targets[item.temp_key] for item in draft.milestones),
        tasks=tuple(task_targets[item.temp_key] for item in draft.tasks),
    )


def _validate_field_scope(
    key: str,
    patch: dict[str, Any],
    allowed_fields: dict[str, set[str]],
    locked_fields: set[str],
    *,
    milestone: bool,
) -> None:
    allowed = allowed_fields.get(key, set())
    for field, value in patch.items():
        if field == "tempKey":
            continue
        if field in {"tempKey", "milestoneTempKey", "title", "objective", "sortOrder"}:
            raise PlanningParseError("PATCH_IDENTITY_MUTATION")
        if field in locked_fields or field not in allowed:
            raise PlanningParseError("PATCH_FIELD_NOT_ALLOWED")
        if value is not None and field in {"sourceRefs"}:
            _string_list(value, "PATCH_LIST_INVALID", 5, 8)
        if milestone and field not in {"description", "targetDate", "sourceRefs"}:
            raise PlanningParseError("PATCH_FIELD_NOT_ALLOWED")
        if not milestone and field not in {
            "description",
            "priority",
            "estimatedHours",
            "startDate",
            "dueDate",
            "suggestedAssigneeId",
            "dependencyTempKeys",
            "sourceRefs",
        }:
            raise PlanningParseError("PATCH_FIELD_NOT_ALLOWED")


def _check_refs(refs: object, valid_source_refs: set[str]) -> None:
    if refs is None:
        return
    if not isinstance(refs, list | tuple):
        raise PlanningParseError("PATCH_SOURCE_INVALID")
    if any(str(ref) not in valid_source_refs for ref in refs):
        raise PlanningParseError("PATCH_SOURCE_INVALID")


def _validate_patch_values(item: dict[str, Any], *, milestone: bool) -> None:
    for field, value in item.items():
        if field == "tempKey" or value is None:
            continue
        if field in {"sourceRefs", "dependencyTempKeys"}:
            _string_list(value, "PATCH_LIST_INVALID", 5, 8)
        elif field in {"startDate", "dueDate", "targetDate"}:
            _date_text(value, "PATCH_DATE_INVALID")
        elif field == "estimatedHours":
            _decimal_or_none(value, "PATCH_HOURS_INVALID")
        elif field == "suggestedAssigneeId":
            _uuid_text(value, "PATCH_ASSIGNEE_INVALID")
        elif field == "priority":
            if value not in {"LOW", "MEDIUM", "HIGH", "URGENT"}:
                raise PlanningParseError("PATCH_PRIORITY_INVALID")
        elif field == "description":
            _text(value, "PATCH_DESCRIPTION_INVALID", max_length=400)
        elif milestone:
            raise PlanningParseError("PATCH_FIELD_INVALID")


def _decimal_or_none(value: object, code: str) -> Decimal | None:
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, int | float | str):
        raise PlanningParseError(code)
    try:
        parsed = Decimal(str(value))
    except InvalidOperation:
        raise PlanningParseError(code) from None
    if parsed < Decimal("0.5") or parsed > Decimal("80"):
        raise PlanningParseError(code)
    return parsed


def _non_negative_int(value: object, code: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise PlanningParseError(code)
    return value


def _float_or_none(value: Decimal | None) -> float | None:
    return float(value) if value is not None else None


__all__ = [
    "DetailMilestone",
    "DetailOutput",
    "DetailTask",
    "PlanningParseError",
    "apply_patch",
    "extract_json_object",
    "merge_details",
    "parse_detail",
    "parse_patch",
    "parse_reflect",
    "parse_skeleton",
]
