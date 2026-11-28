"""invocationId 确定性派生（P4 契约 §5.7）：恢复重跑必须得到同一 id。"""

from __future__ import annotations

from ai_collab_worker.agent.tools_client import (
    canonical_arguments_json,
    derive_invocation_id,
    invocation_id_for,
)


def test_tool_call_id_takes_priority() -> None:
    """有 provider tool_call id 时直接使用（checkpoint 内稳定）。"""

    assert (
        invocation_id_for(
            run_id="run-1",
            turn_sequence=3,
            ordinal=1,
            tool_name="list_tasks",
            arguments={"x": 1},
            tool_call_id="call_abc",
        )
        == "call_abc"
    )


def test_derived_id_is_deterministic() -> None:
    """无 tool_call id 时按 (run|turn|ordinal|tool|canonical args) 派生，重算一致。"""

    first = invocation_id_for(
        run_id="run-1",
        turn_sequence=2,
        ordinal=3,
        tool_name="get_task",
        arguments={"taskId": "t1", "title": "标题"},
        tool_call_id=None,
    )
    second = invocation_id_for(
        run_id="run-1",
        turn_sequence=2,
        ordinal=3,
        tool_name="get_task",
        arguments={"title": "标题", "taskId": "t1"},
        tool_call_id=None,
    )
    assert first == second
    assert first != invocation_id_for(
        run_id="run-1",
        turn_sequence=2,
        ordinal=4,
        tool_name="get_task",
        arguments={"taskId": "t1", "title": "标题"},
        tool_call_id=None,
    )


def test_subagent_prefix() -> None:
    """子 Agent 调用加 ``sub:{i}:`` 命名空间前缀，不与父图冲突。"""

    parent = invocation_id_for(
        run_id="r",
        turn_sequence=1,
        ordinal=1,
        tool_name="list_tasks",
        arguments={},
        tool_call_id="call-1",
    )
    child = invocation_id_for(
        run_id="r",
        turn_sequence=1,
        ordinal=1,
        tool_name="list_tasks",
        arguments={},
        tool_call_id="call-1",
        subagent_index=2,
    )
    assert child.startswith("sub:2:")
    assert parent == "call-1"
    assert parent != child


def test_derive_invocation_id_key_order_insensitive() -> None:
    """canonical JSON：键排序、紧凑分隔符——同义参数同一串。"""

    assert (
        canonical_arguments_json({"b": 1, "a": 2})
        == canonical_arguments_json({"a": 2, "b": 1})
        == '{"a":2,"b":1}'
    )
    a = derive_invocation_id("r", 1, 1, "t", {"a": "中文", "b": 2})
    b = derive_invocation_id("r", 1, 1, "t", {"b": 2, "a": "中文"})
    assert a == b
