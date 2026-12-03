"""Agent Harness 的 5 层、Prompt-Caching 友好上下文组装。

层级从上到下依次为：

0. 静态系统内核 + 本轮工具 Schema（按 name 稳定排序）；
1. L1 项目记忆目录（Java 已做 800 token 截断）；
2. 按需 Skill SOP（仅显式 ``/技能`` 或 ``load_skill`` 触发）；
3. 对话摘要与历史消息；
4. 动态尾层：时间上下文 + 聚焦文档指针 + 本轮用户请求。

本模块不再使用 5 轮 / 3500 字符硬截断，也不再有 ``decide.system`` 伪文本工具回退；
所有推理走原生 Tool Calling。
"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass
from typing import Final

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage

from ai_collab_worker.contract.agent_run import AgentRunContext
from ai_collab_worker.prompts.render import load_current
from ai_collab_worker.prompts.store import PromptStore

INSTRUCTION_SUFFIX: Final[str] = ".instruction"
OUTPUT_CONTRACT_SUFFIX: Final[str] = ".output_contract"

HARNESS_SYSTEM: Final[str] = """你是 AI Collab 的项目协作 Agent。

行为纪律：
- 使用原生 Tool Calling；工具调用必须通过结构化 tool_calls，
  禁止在正文输出 CALL_TOOL JSON 或伪造工具调用。
- 只基于工具证据与已注入记忆作答；无法核实的事实明确标注不确定，不虚构来源、任务或 ID。
- 创建/修改任务、里程碑、项目记忆等写操作必须调用对应的审批写工具；提案在 Java 人工批准前不会落库。
- 先利用 L1 记忆目录判断相关性；需要完整内容时调用 get_project_memory，不要假设目录摘要就是全文。
- 用户显式选择 Skill 时遵循其 SOP；模型也可通过 load_skill 加载需要的 SOP。
- 工具失败、拒绝、取消、结果未知要区分表达；失败结果不得当作已验证事实。
- 回答保持简洁、结构化、中文优先，并保留关键引用与可追溯 ID。"""


@dataclass(frozen=True)
class ComposedPrompt:
    """prepare 节点的组装产物：稳定 system 与动态首条 user 消息、Layer 3 历史。"""

    system: str
    first_user: str
    history: tuple[BaseMessage, ...]


class AgentPromptComposer:
    """5 层上下文组装器；生命周期跟随 app（PromptStore 只读）。"""

    def __init__(self, prompt_store: PromptStore) -> None:
        self._store = prompt_store

    def compose(self, context: AgentRunContext) -> ComposedPrompt:
        system = self._system(context)
        history: list[BaseMessage] = []
        for entry in context.messages:
            if entry.role == "USER":
                history.append(HumanMessage(content=entry.content))
            elif entry.role == "ASSISTANT":
                history.append(AIMessage(content=entry.content))
            else:
                history.append(SystemMessage(content=entry.content))
        return ComposedPrompt(
            system=system,
            first_user=_dynamic_tail(context),
            history=tuple(history),
        )

    def skill_sop(self, code: str) -> str:
        normalized = code.strip().upper()
        instruction_key = f"scenario.{normalized.lower()}{INSTRUCTION_SUFFIX}"
        contract_key = f"scenario.{normalized.lower()}{OUTPUT_CONTRACT_SUFFIX}"
        if not self._has_key(instruction_key) or not self._has_key(contract_key):
            raise ValueError(f"未知 Skill：{normalized}")
        instruction = load_current(self._store, instruction_key).text.strip()
        contract = load_current(self._store, contract_key).text.strip()
        return f"## Skill：{normalized}\n### SOP\n{instruction}\n\n### 输出契约\n{contract}"

    def _system(self, context: AgentRunContext) -> str:
        parts = [HARNESS_SYSTEM]
        if context.memory_index:
            lines = ["## Layer 1 · 项目记忆目录（L1）"]
            for memory in context.memory_index:
                state = (
                    memory.verification_state
                    if memory.verification_state == "VERIFIED"
                    else "[未复核]"
                )
                lines.append(
                    f"- {memory.id} | {memory.type} | {state} | {memory.title} | {memory.summary}"
                )
            parts.append("\n".join(lines))
        if context.active_skill is not None:
            parts.append(self.skill_sop(context.active_skill.code))
        return "\n\n".join(part for part in parts if part)

    def _has_key(self, key: str) -> bool:
        return any(entry.key == key for entry in self._store.manifest().prompts)


def _dynamic_tail(context: AgentRunContext) -> str:
    lines = [f"<GOAL>\n{context.goal.strip()}\n</GOAL>"]
    if context.focused_documents:
        docs = [
            {
                "id": doc.id,
                "filename": doc.filename,
                "contentType": doc.content_type,
                "chunkCount": doc.chunk_count,
            }
            for doc in context.focused_documents
        ]
        lines.append(
            "<FOCUSED_DOCUMENTS>\n"
            + json.dumps(docs, ensure_ascii=False, separators=(",", ":"))
            + "\n（仅提供文档指针，不包含全文；按需调用检索/阅读工具。）\n</FOCUSED_DOCUMENTS>"
        )
    if not context.visible_document_ids:
        lines.append(
            "（当前会话没有任何可见文档：search_project_knowledge 不会返回证据，"
            "如需文档内容请先向用户确认范围。）"
        )
    if context.time_context:
        lines.append(f"<TIME_CONTEXT>\n{context.time_context.strip()}\n</TIME_CONTEXT>")
    return "\n\n".join(lines)


def run_scope(context: AgentRunContext) -> tuple[uuid.UUID, uuid.UUID]:
    return uuid.UUID(context.user_id), uuid.UUID(context.project_id)


__all__ = [
    "HARNESS_SYSTEM",
    "AgentPromptComposer",
    "ComposedPrompt",
    "run_scope",
]
