"""E3/E4 压测用的确定性 mock LLM（OpenAI 兼容 /v1/chat/completions）。

脚本（按环境变量注入）：
- 默认 tool_two_round：第 1 轮请求工具（list_tasks），第 2 轮给最终回答；
  ``E3_MOCK_TOOL_NAME`` 可把首轮工具换成审批写（``create_task_after_approval``），
  用于审批 interrupt/resume 与"审批前零写入"的真实链路验证；
  非流式（Agent 图的模型调用走 ainvoke，E3 不需要真流式）。
- E4_MOCK_DELTAS>0 时走 SSE 流式（qa:stream 式 token 流，供 E4 用）。
令牌：直接透传 Authorization（worker 租借到的 lease baseUrl 指向本服务）。
"""

from __future__ import annotations

import asyncio
import json
import os
from typing import Any

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

app = FastAPI()

#: E4 观测窗口闸门：置位后所有模型响应先挂起，直到 ``/control/release``。
#: 这样"先建 run → 100 客户端连上 → 再放行"能保证事件全部落在观察窗口内。
HOLD_ENABLED = False
RELEASE = asyncio.Event()

MODE = os.environ.get("E3_MOCK_MODE", "tool_two_round")
FINAL_TEXT = os.environ.get("E3_MOCK_FINAL_TEXT", "E3 压测最终回答：任务数据已核对完毕。")
TOOL_DELAY_MS = int(os.environ.get("E3_MOCK_TOOL_DELAY_MS", "0"))
# 每轮模型响应前的固定延迟：给 E3 崩溃注入留出"正在推理"的真实时间窗口
# （默认 0 时整轮 run 亚秒级完成，kill 往往落在终态之后，测不到恢复）。
MODEL_DELAY_MS = int(os.environ.get("E3_MOCK_MODEL_DELAY_MS", "0"))
TOOL_NAME = os.environ.get("E3_MOCK_TOOL_NAME", "list_tasks")
# 默认参数必须符合工具 schema（TaskStatus = TODO|IN_PROGRESS|BLOCKED|DONE|CANCELED）；
# 早期脚本用了 "OPEN"，会让 list_tasks 以 AGENT_TOOL_EXECUTION_FAILED 收口。
TOOL_ARGUMENTS = os.environ.get(
    "E3_MOCK_TOOL_ARGUMENTS", json.dumps({"status": "TODO"}, ensure_ascii=False)
)
TOOL_CALL_ID = os.environ.get("E3_MOCK_TOOL_CALL_ID", "call_e3_fixed_0001")
E4_DELTAS = int(os.environ.get("E4_MOCK_DELTAS", "0"))
E4_DELTA_INTERVAL_MS = int(os.environ.get("E4_MOCK_DELTA_INTERVAL_MS", "10"))
# E4 需要足够长的持久事件流：每轮工具调用产生 5 条持久事件
# （MODEL_STARTED/COMPLETED + PROPOSED/STARTED/COMPLETED）。
E4_TOOL_ROUNDS = int(os.environ.get("E4_MOCK_TOOL_ROUNDS", "0"))


@app.post("/v1/chat/completions")
async def chat_completions(request: Request):
    body = await request.json()
    messages = body.get("messages") or []
    request_id = body.get("request_id") or "mock-req"
    saw_tool = any(m.get("role") == "tool" for m in messages)
    tool_rounds_done = sum(1 for m in messages if m.get("role") == "tool")
    model = body.get("model") or "e3-mock"
    tools = body.get("tools") or []
    # 客户端显式 stream=true 时必须回 SSE（先于任何非流式分支）：
    # Agent 图用 astream 调用，对非流式 JSON 会报
    # "No generation chunks were returned"（最终表现为 MODEL_UNAVAILABLE）。
    wants_stream = bool(body.get("stream"))
    if MODEL_DELAY_MS:
        await asyncio.sleep(MODEL_DELAY_MS / 1000.0)
    if HOLD_ENABLED:
        await RELEASE.wait()

    # 发布准入/连接测试没有 tools：始终返回文本（真实 provider 的行为）。
    if not tools:
        if wants_stream:
            return StreamingResponse(
                _single_text_stream(request_id, model, "连接成功"),
                media_type="text/event-stream",
            )
        return JSONResponse({
            "id": f"chatcmpl-{request_id}-text",
            "object": "chat.completion",
            "created": 0,
            "model": model,
            "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "连接成功"},
                "finish_reason": "stop",
            }],
            "usage": {"prompt_tokens": 20, "completion_tokens": 4, "total_tokens": 24},
        })

    if TOOL_DELAY_MS:
        await asyncio.sleep(TOOL_DELAY_MS / 1000.0)

    # ---- 决策：这一轮是"再调工具"还是"给最终回答"（与是否流式无关） ----
    if E4_TOOL_ROUNDS and tool_rounds_done < E4_TOOL_ROUNDS:
        decision = "tool_multi"
    elif saw_tool or MODE == "final_only":
        decision = "final"
    else:
        decision = "tool_first"

    if decision == "tool_multi":
        # 每轮参数必须不同：完全相同的重复调用会被 Java/worker 的
        # AGENT_NO_PROGRESS 护栏拦下（这是正确行为），但 E4 需要的是正常长事件流。
        round_arguments = json.dumps(
            {"status": "TODO", "query": f"E4-round-{tool_rounds_done}"},
            ensure_ascii=False,
        )
        if wants_stream:
            return StreamingResponse(
                _single_tool_stream(request_id, model,
                                    f"call_e4_round_{tool_rounds_done}", round_arguments),
                media_type="text/event-stream")
        return JSONResponse({
            "id": f"chatcmpl-{request_id}-tool-{tool_rounds_done}",
            "object": "chat.completion",
            "created": 0,
            "model": model,
            "choices": [{
                "index": 0,
                "message": {
                    "role": "assistant",
                    "content": None,
                    "tool_calls": [{
                        "id": f"call_e4_round_{tool_rounds_done}",
                        "type": "function",
                        "function": {"name": TOOL_NAME, "arguments": round_arguments},
                    }],
                },
                "finish_reason": "tool_calls",
            }],
            "usage": {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120},
        })

    if decision == "final":
        if E4_DELTAS > 0:
            return StreamingResponse(_e4_stream(request_id, model),
                                     media_type="text/event-stream")
        if wants_stream:
            return StreamingResponse(
                _single_text_stream(request_id, model, FINAL_TEXT),
                media_type="text/event-stream")
        return JSONResponse({
            "id": f"chatcmpl-{request_id}-final",
            "object": "chat.completion",
            "created": 0,
            "model": model,
            "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": FINAL_TEXT},
                "finish_reason": "stop",
            }],
            "usage": {"prompt_tokens": 120, "completion_tokens": 30, "total_tokens": 150},
        })

    # decision == "tool_first"
    if wants_stream:
        return StreamingResponse(
            _single_tool_stream(request_id, model, TOOL_CALL_ID),
            media_type="text/event-stream")
    return JSONResponse({
        "id": f"chatcmpl-{request_id}-tool",
        "object": "chat.completion",
        "created": 0,
        "model": model,
        "choices": [{
            "index": 0,
            "message": {
                "role": "assistant",
                "content": None,
                "tool_calls": [{
                    "id": TOOL_CALL_ID,
                    "type": "function",
                    "function": {"name": TOOL_NAME, "arguments": TOOL_ARGUMENTS},
                }],
            },
            "finish_reason": "tool_calls",
        }],
        "usage": {"prompt_tokens": 100, "completion_tokens": 20, "total_tokens": 120},
    })


async def _e4_stream(request_id: str, model: str):
    """OpenAI 兼容 chunk 流：E4_DELTAS 个 token 增量后收口。"""
    for index in range(E4_DELTAS):
        chunk = {
            "id": f"chatcmpl-{request_id}",
            "object": "chat.completion.chunk",
            "created": 0,
            "model": model,
            "choices": [{"index": 0, "delta": {"content": f"片段{index}。"}, "finish_reason": None}],
        }
        yield f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n"
        await asyncio.sleep(E4_DELTA_INTERVAL_MS / 1000.0)
    final = {
        "id": f"chatcmpl-{request_id}",
        "object": "chat.completion.chunk",
        "created": 0,
        "model": model,
        "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
        "usage": {"prompt_tokens": 100, "completion_tokens": E4_DELTAS * 6, "total_tokens": 100 + E4_DELTAS * 6},
    }
    yield f"data: {json.dumps(final)}\n\n"
    yield "data: [DONE]\n\n"


async def _single_text_stream(request_id: str, model: str, text: str | None):
    """非 E4 场景的 OpenAI 兼容 SSE：一段文本增量 + 结束块 + [DONE]。

    ``text`` 为 None 时输出首轮工具调用增量（Agent 图第一轮请求工具）。
    """
    if text is None:
        tool_chunk = {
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
                        "id": TOOL_CALL_ID,
                        "type": "function",
                        "function": {"name": TOOL_NAME, "arguments": TOOL_ARGUMENTS},
                    }],
                },
                "finish_reason": None,
            }],
        }
        yield f"data: {json.dumps(tool_chunk, ensure_ascii=False)}\n\n"
        finish = dict(tool_chunk)
        finish["choices"] = [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]
        yield f"data: {json.dumps(finish, ensure_ascii=False)}\n\n"
    else:
        text_chunk = {
            "id": f"chatcmpl-{request_id}",
            "object": "chat.completion.chunk",
            "created": 0,
            "model": model,
            "choices": [{"index": 0, "delta": {"content": text}, "finish_reason": None}],
        }
        yield f"data: {json.dumps(text_chunk, ensure_ascii=False)}\n\n"
        finish = dict(text_chunk)
        finish["choices"] = [{"index": 0, "delta": {}, "finish_reason": "stop"}]
        finish["usage"] = {"prompt_tokens": 120, "completion_tokens": 30, "total_tokens": 150}
        yield f"data: {json.dumps(finish, ensure_ascii=False)}\n\n"
    yield "data: [DONE]\n\n"


async def _single_tool_stream(request_id: str, model: str, call_id: str,
                              arguments: str | None = None):
    """工具调用的 SSE 渲染（OpenAI 兼容 chunk 流）。"""

    tool_chunk = {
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
                    "id": call_id,
                    "type": "function",
                    "function": {"name": TOOL_NAME,
                                 "arguments": arguments or TOOL_ARGUMENTS},
                }],
            },
            "finish_reason": None,
        }],
    }
    yield f"data: {json.dumps(tool_chunk, ensure_ascii=False)}\n\n"
    finish = dict(tool_chunk)
    finish["choices"] = [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}]
    yield f"data: {json.dumps(finish, ensure_ascii=False)}\n\n"
    yield "data: [DONE]\n\n"


@app.get("/healthz")
async def healthz() -> dict[str, str]:
    return {"status": "ok"}


@app.post("/control/tool")
async def control_tool(request: Request) -> dict[str, Any]:
    """压测驱动切换下一轮的工具调用（审批写 / 只读），无需重启 mock。"""
    global TOOL_NAME, TOOL_ARGUMENTS, TOOL_CALL_ID
    body = await request.json()
    TOOL_NAME = str(body.get("name") or TOOL_NAME)
    arguments = body.get("arguments")
    TOOL_ARGUMENTS = json.dumps(arguments, ensure_ascii=False) if isinstance(
        arguments, dict) else str(arguments or TOOL_ARGUMENTS)
    TOOL_CALL_ID = str(body.get("callId") or TOOL_CALL_ID)
    return {"toolName": TOOL_NAME, "arguments": TOOL_ARGUMENTS, "callId": TOOL_CALL_ID}


@app.post("/control/hold")
async def control_hold(request: Request) -> dict[str, Any]:
    """开启/关闭 E4 观测窗口闸门（开启后模型响应挂起，直到 ``/control/release``）。"""

    global HOLD_ENABLED
    body = await request.json()
    HOLD_ENABLED = bool(body.get("enabled"))
    if not HOLD_ENABLED:
        RELEASE.set()
    else:
        RELEASE.clear()
    return {"hold": HOLD_ENABLED}


@app.post("/control/release")
async def control_release() -> dict[str, Any]:
    """放行被闸门挂起的模型响应（观测窗口开始）。"""

    RELEASE.set()
    return {"released": True}
