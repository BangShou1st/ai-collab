"""P5 真实链路用确定性 mock LLM（OpenAI 兼容）。

按 system prompt 分流：
- 规划骨架/细节/反思/局部修复 → 返回对应 JSON；
- Agent 工具调用 → 返回 ``start_task_plan`` 原生 tool_call（stream=true 时返回 SSE）。
"""

from __future__ import annotations

import asyncio
import json
import os
import re
from datetime import date, timedelta
from typing import Any

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

app = FastAPI()

DELAY_MS = int(os.environ.get("P5_MOCK_DELAY_MS", "0"))
fail_detail_calls = int(os.environ.get("P5_FAIL_DETAIL_CALLS", "0"))
agent_start_enabled = os.environ.get("P5_AGENT_START_ENABLED", "0") == "1"
agent_seed_json: dict[str, Any] | None = None


@app.post("/v1/chat/completions")
async def chat_completions(request: Request):
    global fail_detail_calls
    body = await request.json()
    messages = body.get("messages") or []
    system = "\n".join(
        str(item.get("content") or "") for item in messages if item.get("role") == "system"
    )
    user = "\n".join(
        str(item.get("content") or "") for item in messages if item.get("role") == "user"
    )
    model = body.get("model") or "p5-mock"
    request_id = body.get("request_id") or "p5-mock"
    wants_stream = bool(body.get("stream"))
    has_tools = bool(body.get("tools"))
    saw_tool = any(item.get("role") == "tool" for item in messages)
    if DELAY_MS:
        await asyncio.sleep(DELAY_MS / 1000.0)

    if has_tools and agent_start_enabled and not saw_tool:
        tool_call = _start_task_plan_call()
        if wants_stream:
            return StreamingResponse(
                _tool_stream(request_id, model, tool_call),
                media_type="text/event-stream",
            )
        return JSONResponse(_tool_response(request_id, model, tool_call))
    if has_tools:
        text = "连接成功"
        if wants_stream:
            return StreamingResponse(_text_stream(request_id, model, text),
                                     media_type="text/event-stream")
        return JSONResponse(_text_response(request_id, model, text))

    if "项目规划骨架生成器" in system:
        content = json.dumps(_skeleton(), ensure_ascii=False)
    elif "项目规划细节生成器" in system:
        if fail_detail_calls > 0:
            fail_detail_calls -= 1
            return JSONResponse({"error": {"message": "mock detail failure"}}, status_code=500)
        content = json.dumps(_detail(user), ensure_ascii=False)
    elif "项目规划审阅器" in system:
        content = '{"issues":[]}'
    elif "规划补丁修复器" in system:
        content = json.dumps(_repair_patch(user), ensure_ascii=False)
    elif "规划局部重生成器" in system:
        content = json.dumps(_partial_patch(user), ensure_ascii=False)
    else:
        content = "连接成功"

    if wants_stream:
        return StreamingResponse(_text_stream(request_id, model, content),
                                 media_type="text/event-stream")
    return JSONResponse(_text_response(request_id, model, content))


@app.get("/healthz")
async def healthz() -> dict[str, str]:
    return {"status": "ok"}


@app.post("/control/fail-detail")
async def control_fail_detail(request: Request) -> dict[str, int]:
    global fail_detail_calls
    body = await request.json()
    fail_detail_calls = max(0, int(body.get("count", 0)))
    return {"failDetailCalls": fail_detail_calls}


@app.post("/control/delay")
async def control_delay(request: Request) -> dict[str, int]:
    global DELAY_MS
    body = await request.json()
    DELAY_MS = max(0, int(body.get("ms", 0)))
    return {"delayMs": DELAY_MS}


@app.post("/control/agent-start")
async def control_agent_start(request: Request) -> dict[str, bool]:
    global agent_start_enabled
    body = await request.json()
    agent_start_enabled = bool(body.get("enabled"))
    return {"enabled": agent_start_enabled}


@app.post("/control/agent-seed")
async def control_agent_seed(request: Request) -> dict[str, Any]:
    global agent_seed_json
    body = await request.json()
    agent_seed_json = body if body else None
    return {"seed": agent_seed_json}


def _skeleton() -> dict[str, Any]:
    due = (date.today() + timedelta(days=20)).isoformat()
    return {
        "summary": "P5 发布准备计划",
        "assumptions": ["团队本周可投入"],
        "risks": ["外部依赖可能延迟"],
        "milestones": [{
            "tempKey": "m1",
            "title": "发布准备",
            "objective": "完成上线前核对",
            "targetDate": due,
            "sortOrder": 0,
        }],
        "tasks": [
            {
                "tempKey": "t1",
                "milestoneTempKey": "m1",
                "title": "任务一",
                "objective": "目标一",
                "sortOrder": 0,
            },
            {
                "tempKey": "t2",
                "milestoneTempKey": "m1",
                "title": "任务二",
                "objective": "目标二",
                "sortOrder": 1,
            },
        ],
    }


def _detail(user: str) -> dict[str, Any]:
    batch = _tag_json(user, "BATCH") or {"milestones": [{"tempKey": "m1"}],
                                          "tasks": [{"tempKey": "t1"}]}
    refs = ["S1"] if '"ref":"S1"' in user.replace(" ", "") else []
    milestones = []
    for item in batch.get("milestones", []):
        milestones.append({
            "tempKey": item["tempKey"],
            "description": "发布准备阶段",
            "sourceRefs": refs,
        })
    tasks = []
    start = date.today() + timedelta(days=2)
    for index, item in enumerate(batch.get("tasks", [])):
        item_start = start if index == 0 else start + timedelta(days=3)
        item_due = item_start + timedelta(days=2)
        tasks.append({
            "tempKey": item["tempKey"],
            "description": f"{item.get('title', item['tempKey'])}的细节描述",
            "priority": "HIGH" if index == 0 else "MEDIUM",
            "estimatedHours": 4 + index,
            "startDate": item_start.isoformat(),
            "dueDate": item_due.isoformat(),
            "suggestedAssigneeId": None,
            "dependencyTempKeys": ["t1"] if index == 1 else [],
            "sourceRefs": refs,
        })
    return {"milestones": milestones, "tasks": tasks}


def _repair_patch(user: str) -> dict[str, Any]:
    return {"milestonePatches": [], "taskPatches": []}


def _partial_patch(user: str) -> dict[str, Any]:
    scope = _tag_json(user, "ALLOWED_SCOPE") or {}
    key = next(iter(scope), "t1")
    return {
        "milestonePatches": [],
        "taskPatches": [{"tempKey": key, "description": "P5 局部重生成描述"}],
    }


def _start_task_plan_call() -> dict[str, Any]:
    start = (date.today() + timedelta(days=1)).isoformat()
    due = (date.today() + timedelta(days=30)).isoformat()
    arguments: dict[str, Any] = {
        "title": "Agent seedEvidence 规划",
        "goal": "验证 Agent 种子证据进入 Python 规划",
        "constraints": "使用已核验项目资料",
        "planStartDate": start,
        "planDueDate": due,
        "maxTaskCount": 10,
    }
    seed = agent_seed_json
    if seed is None:
        seed_raw = os.environ.get("P5_AGENT_SEED_JSON")
        seed = json.loads(seed_raw) if seed_raw else None
    if seed:
        arguments["documentIds"] = [seed["documentId"]]
        arguments["seedEvidence"] = [seed]
    return {
        "id": "call_p5_start_plan",
        "name": "start_task_plan",
        "arguments": arguments,
    }


def _tag_json(text: str, tag: str) -> dict[str, Any] | None:
    match = re.search(
        rf"<{tag}>\s*(.*?)\s*</{tag}>", text, re.DOTALL
    )
    if not match:
        return None
    try:
        value = json.loads(match.group(1))
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def _text_response(request_id: str, model: str, text: str) -> dict[str, Any]:
    return {
        "id": f"chatcmpl-{request_id}",
        "object": "chat.completion",
        "created": 0,
        "model": model,
        "choices": [{
            "index": 0,
            "message": {"role": "assistant", "content": text},
            "finish_reason": "stop",
        }],
        "usage": {"prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 150},
    }


def _tool_response(request_id: str, model: str, call: dict[str, Any]) -> dict[str, Any]:
    return {
        "id": f"chatcmpl-{request_id}",
        "object": "chat.completion",
        "created": 0,
        "model": model,
        "choices": [{
            "index": 0,
            "message": {
                "role": "assistant",
                "content": None,
                "tool_calls": [{
                    "id": call["id"],
                    "type": "function",
                    "function": {
                        "name": call["name"],
                        "arguments": json.dumps(call["arguments"], ensure_ascii=False),
                    },
                }],
            },
            "finish_reason": "tool_calls",
        }],
        "usage": {"prompt_tokens": 100, "completion_tokens": 30, "total_tokens": 130},
    }


async def _text_stream(request_id: str, model: str, text: str):
    chunk = {
        "id": f"chatcmpl-{request_id}",
        "object": "chat.completion.chunk",
        "created": 0,
        "model": model,
        "choices": [{"index": 0, "delta": {"content": text}, "finish_reason": None}],
    }
    yield f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n"
    finish = dict(chunk)
    finish["choices"] = [{"index": 0, "delta": {}, "finish_reason": "stop"}]
    finish["usage"] = {"prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 150}
    yield f"data: {json.dumps(finish, ensure_ascii=False)}\n\n"
    yield "data: [DONE]\n\n"


async def _tool_stream(request_id: str, model: str, call: dict[str, Any]):
    chunk = {
        "id": f"chatcmpl-{request_id}",
        "object": "chat.completion.chunk",
        "created": 0,
        "model": model,
        "choices": [{
            "index": 0,
            "delta": {
                "role": "assistant",
                "tool_calls": [{
                    "index": 0,
                    "id": call["id"],
                    "type": "function",
                    "function": {
                        "name": call["name"],
                        "arguments": json.dumps(call["arguments"], ensure_ascii=False),
                    },
                }],
            },
            "finish_reason": None,
        }],
    }
    yield f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n"
    finish = dict(chunk)
    finish["choices"] = [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]
    yield f"data: {json.dumps(finish, ensure_ascii=False)}\n\n"
    yield "data: [DONE]\n\n"
