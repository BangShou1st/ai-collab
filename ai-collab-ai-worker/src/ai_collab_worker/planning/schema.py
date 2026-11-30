"""P5 规划阶段 JSON Schema（Python 提示词资产的数据源）。"""

from __future__ import annotations

import json
from typing import Any, Final


def skeleton_schema(max_tasks: int) -> str:
    schema: dict[str, Any] = {
        "type": "object",
        "required": ["summary", "assumptions", "risks", "milestones", "tasks"],
        "additionalProperties": False,
        "properties": {
            "summary": {"type": "string", "minLength": 1, "maxLength": 300},
            "assumptions": {
                "type": "array",
                "maxItems": 8,
                "items": {"type": "string", "maxLength": 160},
            },
            "risks": {
                "type": "array",
                "maxItems": 8,
                "items": {"type": "string", "maxLength": 160},
            },
            "milestones": {
                "type": "array",
                "minItems": 1,
                "maxItems": min(8, max(1, max_tasks)),
                "items": {
                    "type": "object",
                    "required": ["tempKey", "title", "objective", "targetDate", "sortOrder"],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string", "minLength": 1, "maxLength": 40},
                        "title": {"type": "string", "minLength": 1, "maxLength": 80},
                        "objective": {"type": "string", "minLength": 1, "maxLength": 180},
                        "targetDate": {"type": ["string", "null"], "format": "date"},
                        "sortOrder": {"type": "integer", "minimum": 0},
                    },
                },
            },
            "tasks": {
                "type": "array",
                "minItems": 1,
                "maxItems": max(1, max_tasks),
                "items": {
                    "type": "object",
                    "required": [
                        "tempKey",
                        "milestoneTempKey",
                        "title",
                        "objective",
                        "sortOrder",
                    ],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string", "minLength": 1, "maxLength": 40},
                        "milestoneTempKey": {
                            "type": "string",
                            "minLength": 1,
                            "maxLength": 40,
                        },
                        "title": {"type": "string", "minLength": 1, "maxLength": 80},
                        "objective": {"type": "string", "minLength": 1, "maxLength": 180},
                        "sortOrder": {"type": "integer", "minimum": 0},
                    },
                },
            },
        },
    }
    return json.dumps(schema, ensure_ascii=False, separators=(",", ":"))


def detail_schema(
    milestone_count: int, task_count: int, source_limit: int, dependency_limit: int
) -> str:
    schema: dict[str, Any] = {
        "type": "object",
        "required": ["milestones", "tasks"],
        "additionalProperties": False,
        "properties": {
            "milestones": {
                "type": "array",
                "minItems": milestone_count,
                "maxItems": milestone_count,
                "items": {
                    "type": "object",
                    "required": ["tempKey", "description", "sourceRefs"],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string", "minLength": 1, "maxLength": 80},
                        "description": {
                            "type": "string",
                            "minLength": 1,
                            "maxLength": 400,
                        },
                        "sourceRefs": {
                            "type": "array",
                            "maxItems": source_limit,
                            "items": {"type": "string"},
                        },
                    },
                },
            },
            "tasks": {
                "type": "array",
                "minItems": task_count,
                "maxItems": task_count,
                "items": {
                    "type": "object",
                    "required": [
                        "tempKey",
                        "description",
                        "priority",
                        "estimatedHours",
                        "startDate",
                        "dueDate",
                        "suggestedAssigneeId",
                        "dependencyTempKeys",
                        "sourceRefs",
                    ],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string", "minLength": 1, "maxLength": 80},
                        "description": {
                            "type": "string",
                            "minLength": 1,
                            "maxLength": 400,
                        },
                        "priority": {
                            "type": "string",
                            "enum": ["LOW", "MEDIUM", "HIGH", "URGENT"],
                        },
                        "estimatedHours": {"type": ["number", "null"]},
                        "startDate": {"type": ["string", "null"], "format": "date"},
                        "dueDate": {"type": ["string", "null"], "format": "date"},
                        "suggestedAssigneeId": {
                            "type": ["string", "null"],
                            "format": "uuid",
                        },
                        "dependencyTempKeys": {
                            "type": "array",
                            "maxItems": dependency_limit,
                            "items": {"type": "string"},
                        },
                        "sourceRefs": {
                            "type": "array",
                            "maxItems": source_limit,
                            "items": {"type": "string"},
                        },
                    },
                },
            },
        },
    }
    return json.dumps(schema, ensure_ascii=False, separators=(",", ":"))


REFLECT_SCHEMA: Final[str] = json.dumps(
    {
        "type": "object",
        "required": ["issues"],
        "additionalProperties": False,
        "properties": {
            "issues": {
                "type": "array",
                "maxItems": 20,
                "items": {
                    "type": "object",
                    "required": [
                        "severity",
                        "targetType",
                        "targetTempKey",
                        "field",
                        "suggestion",
                    ],
                    "additionalProperties": False,
                    "properties": {
                        "severity": {"type": "string", "enum": ["HARD", "SOFT"]},
                        "targetType": {
                            "type": "string",
                            "enum": ["MILESTONE", "TASK", "PLAN"],
                        },
                        "targetTempKey": {"type": ["string", "null"]},
                        "field": {"type": ["string", "null"]},
                        "suggestion": {
                            "type": "string",
                            "minLength": 1,
                            "maxLength": 300,
                        },
                    },
                },
            }
        },
    },
    ensure_ascii=False,
    separators=(",", ":"),
)

PATCH_SCHEMA: Final[str] = json.dumps(
    {
        "type": "object",
        "required": ["milestonePatches", "taskPatches"],
        "additionalProperties": False,
        "properties": {
            "milestonePatches": {
                "type": "array",
                "items": {
                    "type": "object",
                    "required": ["tempKey"],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string"},
                        "description": {"type": ["string", "null"]},
                        "targetDate": {"type": ["string", "null"], "format": "date"},
                        "sourceRefs": {
                            "type": ["array", "null"],
                            "items": {"type": "string"},
                        },
                    },
                },
            },
            "taskPatches": {
                "type": "array",
                "items": {
                    "type": "object",
                    "required": ["tempKey"],
                    "additionalProperties": False,
                    "properties": {
                        "tempKey": {"type": "string"},
                        "description": {"type": ["string", "null"]},
                        "priority": {
                            "type": ["string", "null"],
                            "enum": ["LOW", "MEDIUM", "HIGH", "URGENT", None],
                        },
                        "estimatedHours": {"type": ["number", "null"]},
                        "startDate": {"type": ["string", "null"], "format": "date"},
                        "dueDate": {"type": ["string", "null"], "format": "date"},
                        "suggestedAssigneeId": {
                            "type": ["string", "null"],
                            "format": "uuid",
                        },
                        "dependencyTempKeys": {
                            "type": ["array", "null"],
                            "items": {"type": "string"},
                        },
                        "sourceRefs": {
                            "type": ["array", "null"],
                            "items": {"type": "string"},
                        },
                    },
                },
            },
        },
    },
    ensure_ascii=False,
    separators=(",", ":"),
)


__all__ = ["PATCH_SCHEMA", "REFLECT_SCHEMA", "detail_schema", "skeleton_schema"]
