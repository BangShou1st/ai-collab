"""场景提示词组装（P4 契约 §2 行 9：Java ``AgentModelMessageComposer`` + ``scenario.*`` 迁移）。

- system prompt：``scenario.{key}.instruction`` + ``scenario.{key}.output_contract`` +
  时间上下文（Java ``TimeContext`` 随 context 下发，Python 不自产时间语义）；
- 未知场景 key（PromptPack 没有该 scenario）时回落到 ``decide.system``（沿用既有单轮决策
  提示词的纪律口径，占位符按现有变量渲染）——保守对齐"提示词资产唯一来源是 PromptPack"；
- 首条 user 消息：run goal + 裁剪后的会话历史（``HISTORY_MAX_TURNS`` /
  ``HISTORY_CHAR_BUDGET`` 预算，Java ``AgentContextAssembler`` 预算逻辑等价移植）；
- ``sessionBudget=EXHAUSTED`` 时工具列表剥空（``AgentSessionBudgetPolicy`` 语义）。
"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass
from typing import Final

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage

from ai_collab_worker.agent.state import HISTORY_CHAR_BUDGET, HISTORY_MAX_TURNS
from ai_collab_worker.contract.agent_run import AgentRunContext
from ai_collab_worker.prompts.render import load_current, render_template
from ai_collab_worker.prompts.store import PromptStore

DECIDE_SYSTEM_KEY: Final[str] = "decide.system"

INSTRUCTION_SUFFIX: Final[str] = ".instruction"
OUTPUT_CONTRACT_SUFFIX: Final[str] = ".output_contract"


@dataclass(frozen=True)
class ComposedPrompt:
    """prepare 节点的组装产物：system prompt 与首条 user 消息（含裁剪后的历史）。"""

    system: str
    first_user: str
    history: tuple[BaseMessage, ...]


def trim_history(context: AgentRunContext) -> tuple[tuple[BaseMessage, ...], int]:
    """多轮历史裁剪：最多 ``HISTORY_MAX_TURNS`` 条、字符总量 ≤ ``HISTORY_CHAR_BUDGET``。

    从**最新**往回保留；被裁掉的条数返回给调用方记录诊断。USER→HumanMessage、
    ASSISTANT→AIMessage、SYSTEM→SystemMessage。
    """

    kept: list[BaseMessage] = []
    budget = HISTORY_CHAR_BUDGET
    for entry in reversed(context.messages):
        if len(kept) >= HISTORY_MAX_TURNS or budget <= 0:
            break
        cost = len(entry.content)
        if cost > budget:
            break
        budget -= cost
        if entry.role == "USER":
            kept.append(HumanMessage(content=entry.content))
        elif entry.role == "ASSISTANT":
            kept.append(AIMessage(content=entry.content))
        else:
            kept.append(SystemMessage(content=entry.content))
    kept.reverse()
    dropped = max(0, len(context.messages) - len(kept))
    return tuple(kept), dropped


class AgentPromptComposer:
    """场景提示词组装器；生命周期跟随 app（PromptStore 只读）。"""

    def __init__(self, prompt_store: PromptStore) -> None:
        self._store = prompt_store

    def compose(self, context: AgentRunContext) -> ComposedPrompt:
        """组装 system prompt 与首条 user 消息（不调模型、纯函数式）。"""

        system = self._system_prompt(context)
        history, _dropped = trim_history(context)
        first_user = _first_user_message(context)
        return ComposedPrompt(system=system, first_user=first_user, history=history)

    def _system_prompt(self, context: AgentRunContext) -> str:
        scenario_key = context.scenario.key
        instruction_key = f"scenario.{scenario_key}{INSTRUCTION_SUFFIX}"
        contract_key = f"scenario.{scenario_key}{OUTPUT_CONTRACT_SUFFIX}"
        if self._has_key(instruction_key) and self._has_key(contract_key):
            instruction = load_current(self._store, instruction_key).text
            output_contract = load_current(self._store, contract_key).text
            parts = [instruction.strip(), output_contract.strip()]
        else:
            # 未知场景：回落到既有单轮决策提示词（纪律口径一致），占位符按现有变量渲染。
            decide = load_current(self._store, DECIDE_SYSTEM_KEY)
            tools_json = _tools_json(context)
            parts = [
                render_template(
                    decide.text,
                    {
                        "scenarioCode": scenario_key,
                        "locale": "zh-CN",
                        "goal": context.goal,
                        "allowWrite": "true" if context.scenario.write_enabled else "false",
                        "allowExternal": (
                            "true" if context.scenario.allow_external_tools else "false"
                        ),
                        "toolsJson": tools_json,
                    },
                ).strip()
            ]
        if context.time_context:
            parts.append(f"## 当前时间\n{context.time_context.strip()}")
        return "\n\n".join(part for part in parts if part)

    def _has_key(self, key: str) -> bool:
        return any(entry.key == key for entry in self._store.manifest().prompts)


def _tools_json(context: AgentRunContext) -> str:
    return json.dumps(
        [
            {
                "name": tool.name,
                "description": tool.description,
                "inputSchema": tool.parameters_schema,
            }
            for tool in context.tools
        ],
        ensure_ascii=False,
        separators=(",", ":"),
    )


def _first_user_message(context: AgentRunContext) -> str:
    """首条 user 消息：run goal（附加可见文档范围提示，供模型理解检索边界）。"""

    lines = [f"<GOAL>\n{context.goal.strip()}\n</GOAL>"]
    if not context.visible_document_ids:
        lines.append(
            "（当前会话没有任何可见文档：search_project_knowledge 不会返回证据，"
            "如需文档内容请先向用户确认范围。）"
        )
    return "\n\n".join(lines)


def run_scope(context: AgentRunContext) -> tuple[uuid.UUID, uuid.UUID]:
    """从 context 解析 userId/projectId（Java 入站已校验属主，这里只做形状解析）。"""

    return uuid.UUID(context.user_id), uuid.UUID(context.project_id)


__all__ = [
    "DECIDE_SYSTEM_KEY",
    "HISTORY_CHAR_BUDGET",
    "HISTORY_MAX_TURNS",
    "AgentPromptComposer",
    "ComposedPrompt",
    "run_scope",
    "trim_history",
]
