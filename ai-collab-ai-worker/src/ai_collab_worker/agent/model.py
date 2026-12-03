"""Agent 模型调用网关：lease → LangChain 模型 → 流式 deltas → 用量上报。

生产实现 :class:`KernelModelCaller` 复用 ModelKernel 的租借与用量链路
（``purpose=AGENT``），但支持**任意消息列表与工具绑定**（内核的 ``complete``/
``complete_stream`` 只吃 system+user 两段，Agent 多轮循环不适用）：

1. ``LeaseCache.acquire`` 取 lease（缓存到 ``expiresAt − 30s``）；
2. ``build_chat_model`` 构造厂商客户端，``bind_tools`` 绑定工具清单（空清单不绑定）；
3. ``astream`` 流式产出：文本增量经 ``on_delta`` 回调（graph 转成 deltas 上报），
   chunk 合并成最终消息（含聚合的 ``tool_calls``）；
4. 无论成功、失败、取消都经 :class:`UsageCallback` 上报一条用量；
5. 厂商异常包装成 :class:`AppError`（``from None`` 切断异常链），鉴权失败作废缓存 lease。

测试实现直接给 :class:`AgentModelCaller` 协议注入脚本化模型，不走租借。
"""

from __future__ import annotations

import asyncio
import inspect
import time
import uuid
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import Any, Final, Protocol, cast

from langchain_core.messages import AIMessage, BaseMessage

from ai_collab_worker.models.errors import USAGE_CANCELED, classify, to_app_error
from ai_collab_worker.models.factory import ModelRuntime, build_chat_model
from ai_collab_worker.models.kernel import CallScope, ModelKernel
from ai_collab_worker.models.lease import LeasePurpose
from ai_collab_worker.models.usage import UsageCallback

REASON_AUTH: Final[str] = "auth"


@dataclass(frozen=True)
class ModelCallContext:
    """一次模型调用的归属（来自 ``RuntimeHandle``；``bearer_token`` 不参与 repr）。"""

    user_id: uuid.UUID
    project_id: uuid.UUID
    run_id: str
    bearer_token: str = field(repr=False)
    model_config_id: uuid.UUID | None = None

    def __repr__(self) -> str:  # 不输出令牌
        return f"ModelCallContext(run_id={self.run_id}, user_id={self.user_id})"


@dataclass(frozen=True)
class ModelCallOutcome:
    """一次模型调用的结果：合并后的消息（含 ``tool_calls``）+ callId + 用量摘要。"""

    message: BaseMessage
    call_id: str
    provider: str
    model: str
    input_tokens: int
    output_tokens: int
    latency_ms: int
    cached_tokens: int = 0


class AgentModelCaller(Protocol):
    """图依赖的模型调用口；测试用脚本化实现替换。"""

    async def call(
        self,
        messages: Sequence[BaseMessage],
        *,
        tools: Sequence[Mapping[str, Any]],
        on_delta: Callable[[str], None] | None,
        ctx: ModelCallContext,
    ) -> ModelCallOutcome: ...


def chunk_text(chunk: Any) -> str:
    """从 ``AIMessageChunk`` 提取增量文本（OpenAI str / Anthropic str / Gemini 分块列表）。

    与 ``models.kernel._chunk_text`` 同义；复制是为了不跨模块引用私有函数。
    """

    content = getattr(chunk, "content", None)
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        parts: list[str] = []
        for item in content:
            if isinstance(item, str):
                parts.append(item)
            elif isinstance(item, dict):
                text = item.get("text")
                if isinstance(text, str):
                    parts.append(text)
        return "".join(parts)
    return ""


def merge_chunks(chunks: Sequence[Any]) -> BaseMessage:
    """把流式 chunk 合并成一个消息（空流回退为空 ``AIMessage``）。"""

    if not chunks:
        return AIMessage(content="")
    merged = chunks[0]
    for chunk in chunks[1:]:
        merged = merged + chunk
    # AIMessageChunk 是 AIMessage 子类，``+`` 合并后仍是消息。
    return cast(BaseMessage, merged)


class KernelModelCaller:
    """:class:`AgentModelCaller` 的生产实现（ModelKernel 的租借 + 用量链路）。"""

    def __init__(
        self,
        kernel: ModelKernel,
        *,
        runtime: ModelRuntime | None = None,
    ) -> None:
        self._kernel = kernel
        self._runtime = runtime

    async def call(
        self,
        messages: Sequence[BaseMessage],
        *,
        tools: Sequence[Mapping[str, Any]],
        on_delta: Callable[[str], None] | None,
        ctx: ModelCallContext,
    ) -> ModelCallOutcome:
        kernel = self._kernel
        scope = CallScope(
            purpose=LeasePurpose.AGENT,
            user_id=ctx.user_id,
            project_id=ctx.project_id,
            run_id=_as_uuid(ctx.run_id),
            bearer_token=ctx.bearer_token,
            model_config_id=ctx.model_config_id,
        )
        async with await kernel.lease(scope) as lease:
            built = build_chat_model(lease, self._runtime or kernel.runtime)
            callback = UsageCallback()
            status: str | None = None
            failure: BaseException | None = None
            chunks: list[Any] = []
            started = time.perf_counter()
            try:
                tool_dicts = [dict(tool) for tool in tools]
                model = built.model.bind_tools(tool_dicts) if tool_dicts else built.model
                async for chunk in model.astream(list(messages), config={"callbacks": [callback]}):
                    chunks.append(chunk)
                    text = chunk_text(chunk)
                    if text and on_delta is not None:
                        on_delta(text)
            except asyncio.CancelledError as exc:
                status, failure = USAGE_CANCELED, exc
                raise
            except Exception as exc:
                failure = exc
                if classify(exc).reason == REASON_AUTH:
                    kernel.invalidate_lease(scope)
                raise to_app_error(exc) from None
            finally:
                kernel.usage.submit(
                    callback.to_item(
                        lease_id=str(lease.lease_id),
                        purpose=scope.purpose.value,
                        model=lease.model,
                        status=status,
                        error=failure,
                    ),
                    bearer_token=ctx.bearer_token,
                )
                outcome = built.aclose()
                if inspect.isawaitable(outcome):
                    await outcome
            return ModelCallOutcome(
                message=merge_chunks(chunks),
                call_id=callback.call_id,
                provider=lease.provider_type,
                model=lease.model,
                input_tokens=callback.input_tokens,
                output_tokens=callback.output_tokens,
                latency_ms=max(0, int((time.perf_counter() - started) * 1000)),
                cached_tokens=callback.cached_tokens,
            )


def build_tool_definitions(tools: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """``ToolSpec`` dict → OpenAI function-calling 格式（bind_tools 三家适配器都接受）。"""

    definitions: list[dict[str, Any]] = []
    for tool in tools:
        name = str(tool.get("name") or "")
        if not name:
            continue
        definitions.append(
            {
                "type": "function",
                "function": {
                    "name": name,
                    "description": str(tool.get("description") or ""),
                    "parameters": dict(tool.get("parameters") or {"type": "object"}),
                },
            }
        )
    return definitions


def _as_uuid(value: str) -> uuid.UUID:
    try:
        return uuid.UUID(value)
    except ValueError:
        # run_id 非 UUID 形状时退化：租借键仍唯一（lease_request 只用它组键与传参）。
        return uuid.uuid5(uuid.NAMESPACE_URL, f"agent-run:{value}")


__all__ = [
    "REASON_AUTH",
    "AgentModelCaller",
    "KernelModelCaller",
    "ModelCallContext",
    "ModelCallOutcome",
    "build_tool_definitions",
    "chunk_text",
    "merge_chunks",
]
