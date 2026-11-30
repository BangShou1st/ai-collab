"""P4 Agent 推理图（LangGraph）。

- ``graph.build_agent_graph``：``prepare → agent ⇄ tools → finalize`` 主循环 + 文档调研
  子 Agent（``Send`` 并行，≤ ``limits.maxChildren``）；
- ``tools_client.JavaToolClient``：Java tool-invocations 端点封装与 ``invocationId`` 确定性派生；
- ``events.RunEventEmitter``：白名单事件与流式 deltas 攒批上报；
- ``runtime_db.AgentRuntimeDatabase``：``ai_runtime`` schema 的 ``AsyncPostgresSaver`` 宿主。

凭据红线：bearer token 只经 :class:`graph.RuntimeHandle`（``RunnableConfig`` configurable）
进入节点闭包，**绝不进入图状态**；state 只含消息文本、工具参数/结果 JSON、计数器与引用身份。
"""

from ai_collab_worker.agent.events import RunEventEmitter
from ai_collab_worker.agent.runtime_db import AgentRuntimeDatabase
from ai_collab_worker.agent.state import AgentGraphState
from ai_collab_worker.agent.tools_client import (
    SUB_INVOCATION_PREFIX_TEMPLATE,
    JavaToolClient,
    derive_invocation_id,
)

__all__ = [
    "SUB_INVOCATION_PREFIX_TEMPLATE",
    "AgentGraphState",
    "AgentRuntimeDatabase",
    "JavaToolClient",
    "RunEventEmitter",
    "derive_invocation_id",
]
