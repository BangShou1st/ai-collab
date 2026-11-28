"""Java tool-invocations 端点封装与 ``invocationId`` 确定性派生（P4 契约 §3.6、§5.7）。

幂等键规则（§5.7）：

1. 优先取 checkpoint 内 AI message 的 ``tool_call.id``（provider 生成、随 checkpoint 持久，
   恢复后不变）；
2. provider 无 id 时取 ``sha256(runId|turnSequence|ordinal|toolName|canonicalArgumentsJson)``；
   ``turnSequence/ordinal`` 由 checkpoint 状态携带，恢复后重算结果一致；
3. 子 Agent 加 ``sub:{i}:`` 命名空间前缀，避免与父图冲突。

``UNKNOWN``（结果未知）处理：不得当作已验证事实进入上下文；重试同 ``invocationId``
一次，仍 ``UNKNOWN`` 则把失败语义交给模型。
"""

from __future__ import annotations

import hashlib
import json
import logging
from collections.abc import Callable, Mapping
from typing import Any, Final

from ai_collab_worker.clients.java_internal import JavaInternalClient
from ai_collab_worker.contract.agent_run import (
    ToolInvocationRequest,
    ToolInvocationResponse,
    ToolStatus,
)

logger: Final[logging.Logger] = logging.getLogger(__name__)

#: 子 Agent invocationId 前缀模板（§5.6）。
SUB_INVOCATION_PREFIX_TEMPLATE: Final[str] = "sub:{index}:{tool_call_id}"

#: ``UNKNOWN`` 的同 invocationId 重试次数（含首次共 2 次）。
UNKNOWN_RETRIES: Final[int] = 1

#: 工具结果进模型上下文的正文上限（超长截断； Sanitizer 后仍可能很大）。
TOOL_RESULT_TEXT_MAX: Final[int] = 20_000

#: （runId, turnSequence, ordinal, toolName, canonicalArguments）派生输入的形状说明。
InvocationSeed = tuple[str, int, int, str, str]


def canonical_arguments_json(arguments: Mapping[str, Any]) -> str:
    """canonical JSON：键排序、紧凑分隔符、保留中文——同一语义参数得到同一串。"""

    return json.dumps(dict(arguments), ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def derive_invocation_id(
    run_id: str,
    turn_sequence: int,
    ordinal: int,
    tool_name: str,
    arguments: Mapping[str, Any],
) -> str:
    """无 provider ``tool_call.id`` 时的确定性派生（§5.7 第 2 条）。"""

    payload = "|".join(
        (
            run_id,
            str(int(turn_sequence)),
            str(int(ordinal)),
            tool_name,
            canonical_arguments_json(arguments),
        )
    )
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def invocation_id_for(
    *,
    run_id: str,
    turn_sequence: int,
    ordinal: int,
    tool_name: str,
    arguments: Mapping[str, Any],
    tool_call_id: str | None,
    subagent_index: int | None = None,
) -> str:
    """按契约优先级生成 ``invocationId``；子 Agent 结果加 ``sub:{i}:`` 前缀。"""

    raw = (tool_call_id or "").strip()
    if not raw:
        raw = derive_invocation_id(run_id, turn_sequence, ordinal, tool_name, arguments)
    if subagent_index is None:
        return raw
    return SUB_INVOCATION_PREFIX_TEMPLATE.format(index=int(subagent_index), tool_call_id=raw)


TokenFn = Callable[[], str]


class JavaToolClient:
    """工具执行客户端：一次 ``invoke`` = tool-invocations 端点调用 + ``UNKNOWN`` 单次重试。"""

    def __init__(
        self,
        java: JavaInternalClient,
        *,
        run_id: str,
        epoch: int,
        worker_id: str,
        token_fn: TokenFn,
    ) -> None:
        self._java = java
        self._run_id = run_id
        self._epoch = epoch
        self._worker_id = worker_id
        self._token_fn = token_fn

    async def invoke(
        self,
        *,
        tool_name: str,
        arguments: Mapping[str, Any],
        invocation_id: str,
        turn_sequence: int,
        ordinal: int,
    ) -> ToolInvocationResponse:
        """执行工具调用；``UNKNOWN`` 时以同一 ``invocationId`` 重试一次（§5.7）。

        传输层失败（超时/5xx）抛 :class:`JavaInternalError` —— 工具失败是正常结果，
        传输失败才是基础设施故障，由图/处理器按可重试错误处理。
        """

        response = await self._invoke_once(
            tool_name=tool_name,
            arguments=arguments,
            invocation_id=invocation_id,
            turn_sequence=turn_sequence,
            ordinal=ordinal,
        )
        for _ in range(UNKNOWN_RETRIES):
            if response.status is not ToolStatus.UNKNOWN:
                return response
            response = await self._invoke_once(
                tool_name=tool_name,
                arguments=arguments,
                invocation_id=invocation_id,
                turn_sequence=turn_sequence,
                ordinal=ordinal,
            )
        return response

    async def _invoke_once(
        self,
        *,
        tool_name: str,
        arguments: Mapping[str, Any],
        invocation_id: str,
        turn_sequence: int,
        ordinal: int,
    ) -> ToolInvocationResponse:
        request = ToolInvocationRequest(
            epoch=self._epoch,
            worker_id=self._worker_id,
            invocation_id=invocation_id,
            turn_sequence=turn_sequence,
            ordinal=ordinal,
            tool_name=tool_name,
            arguments=dict(arguments),
        )
        return await self._java.agent_run_tool_invocation(
            self._run_id, request, bearer_token=self._token_fn()
        )


def result_to_tool_content(response: ToolInvocationResponse) -> str:
    """把工具结果渲染成进模型上下文的 JSON 文本（失败/未知语义显式区分，不得当作已验证事实）。"""

    status = response.status
    if status is ToolStatus.OK:
        body: dict[str, Any] = {"status": "OK", "result": response.result or {}}
    elif status is ToolStatus.FAILED:
        body = {"status": "FAILED", "error": response.error or {"code": "TOOL_FAILED"}}
    elif status is ToolStatus.REJECTED:
        body = {"status": "REJECTED", "error": response.error or {"code": "REJECTED"}}
    elif status is ToolStatus.UNKNOWN:
        body = {
            "status": "UNKNOWN",
            "note": "工具结果未知：该内容未经核实，不得当作已验证事实引用。",
            "error": response.error,
        }
    elif status is ToolStatus.PENDING_APPROVAL:
        body = {"status": "PENDING_APPROVAL", "proposalId": response.proposal_id}
    else:  # PENDING_USER_INPUT
        body = {"status": "PENDING_USER_INPUT", "question": response.question or ""}
    text = json.dumps(body, ensure_ascii=False, separators=(",", ":"))
    if len(text) > TOOL_RESULT_TEXT_MAX:
        text = text[:TOOL_RESULT_TEXT_MAX] + "…（结果过长已截断）"
    return text


__all__ = [
    "SUB_INVOCATION_PREFIX_TEMPLATE",
    "TOOL_RESULT_TEXT_MAX",
    "UNKNOWN_RETRIES",
    "InvocationSeed",
    "JavaToolClient",
    "TokenFn",
    "canonical_arguments_json",
    "derive_invocation_id",
    "invocation_id_for",
    "result_to_tool_content",
]
