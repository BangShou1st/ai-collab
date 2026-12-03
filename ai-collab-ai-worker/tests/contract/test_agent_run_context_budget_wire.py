"""Java → Python AGENT_RUN context wire contract regression tests."""

import json
from pathlib import Path

from ai_collab_worker.agent.prompts import AgentPromptComposer
from ai_collab_worker.contract.agent_run import (
    AgentRunContext,
    RunLimits,
    SessionBudgetLevel,
    ToolDefinition,
)


def test_java_context_and_finalize_level_are_accepted_by_worker_contract() -> None:
    repo_root = Path(__file__).resolve().parents[3]
    generated_context = (
        repo_root / "ai-collab-backend" / "target" / "contracts" / "agent-run-context-wire.json"
    )
    java_context_json = (
        json.loads(generated_context.read_text(encoding="utf-8"))
        if generated_context.is_file()
        else {
            "schemaVersion": 1,
            "runId": "11111111-1111-4111-8111-111111111111",
            "sessionId": "22222222-2222-4222-8222-222222222222",
            "projectId": "33333333-3333-4333-8333-333333333333",
            "userId": "44444444-4444-4444-8444-444444444444",
            "goal": "完成当前任务并收尾",
            "scheduled": False,
            "scenario": {
                "key": "PROJECT_RESEARCH",
                "writeEnabled": True,
                "allowExternalTools": True,
            },
            "budget": {
                "modelWindowTokens": 128000,
                "hardInputTokens": 120000,
                "softTriggerTokens": 102000,
                "compactionTargetTokens": 51000,
                "conservativeMode": False,
                "sessionBudgetLevel": "FINALIZE",
                "sessionTokensUsed": 1900000,
                "sessionTokenCap": 2000000,
            },
            "sessionBudget": {"level": "FINALIZE"},
            "messages": [],
            "tools": [],
        }
    )

    context = AgentRunContext.model_validate(java_context_json)

    assert context.budget.session_budget_level is context.session_budget.level
    assert not context.is_budget_exhausted

    finalize_context_json = json.loads(json.dumps(java_context_json))
    finalize_context_json["budget"]["sessionBudgetLevel"] = "FINALIZE"
    finalize_context_json["sessionBudget"]["level"] = "FINALIZE"
    finalize_context = AgentRunContext.model_validate(finalize_context_json)
    assert finalize_context.budget.session_budget_level is SessionBudgetLevel.FINALIZE
    assert finalize_context.session_budget.level is SessionBudgetLevel.FINALIZE
    assert not finalize_context.is_budget_exhausted


def test_tool_json_schema_is_not_duplicated_in_system_prompt() -> None:
    context = AgentRunContext(
        run_id="11111111-1111-4111-8111-111111111111",
        session_id="22222222-2222-4222-8222-222222222222",
        project_id="33333333-3333-4333-8333-333333333333",
        user_id="44444444-4444-4444-8444-444444444444",
        tools=(
            ToolDefinition(
                name="create_task_after_approval",
                description="Create one task after approval",
                parameters_schema={
                    "type": "object",
                    "properties": {"title": {"type": "string"}},
                },
            ),
        ),
    )
    composer = AgentPromptComposer.__new__(AgentPromptComposer)

    system = composer._system(context)

    assert "create_task_after_approval" not in system
    assert '"properties"' not in system
    assert "原生 Tool Calling" in system


def test_run_limits_do_not_apply_implicit_cumulative_token_caps() -> None:
    limits = RunLimits()

    assert limits.max_input_tokens is None
    assert limits.max_output_tokens is None
