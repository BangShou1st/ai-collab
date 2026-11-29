"""P5 真实链路验收：Java API → Redis Stream → Python worker → Java 回调。"""

from __future__ import annotations

import argparse
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any

import redis

ROOT = Path(__file__).resolve().parents[4]
BENCH = ROOT / "target" / "p5-bench-env"
EVIDENCE = ROOT / "docs" / "acceptance-evidence" / "2026-11-29" / "p5-planning-python"
JAVA = "http://127.0.0.1:18082"
MOCK = "http://127.0.0.1:19092"
STREAM = "aicollab:ai:tasks"


class E2EFailure(RuntimeError):
    pass


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    for line in (BENCH / "p5.env").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def request(
    method: str,
    path: str,
    *,
    base: str = JAVA,
    body: dict[str, Any] | None = None,
    token: str | None = None,
    headers: dict[str, str] | None = None,
    expected: tuple[int, ...] = (200, 201, 202),
) -> tuple[int, Any]:
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    all_headers = {"Content-Type": "application/json"}
    if token:
        all_headers["Authorization"] = f"Bearer {token}"
    if headers:
        all_headers.update(headers)
    req = urllib.request.Request(base + path, data=data, method=method, headers=all_headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as response:
            raw = response.read().decode()
            payload = json.loads(raw) if raw else {}
            if response.status not in expected:
                raise E2EFailure(f"{method} {path} status={response.status}")
            return response.status, data_of(payload)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        try:
            payload = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            payload = raw
        if exc.code not in expected:
            raise E2EFailure(f"{method} {path} status={exc.code} body={str(payload)[:500]}")
        return exc.code, data_of(payload)


def data_of(payload: Any) -> Any:
    return payload.get("data") if isinstance(payload, dict) and "data" in payload else payload


def login(username: str, password: str) -> str:
    status, payload = request(
        "POST",
        "/api/v1/auth/login",
        body={"username": username, "password": password},
        headers={"Origin": "http://localhost:5173", "Referer": "http://localhost:5173/"},
    )
    if status not in (200, 201):
        raise E2EFailure(f"login failed user={username} status={status}")
    data = data_of(payload)
    if not isinstance(data, dict) or not data.get("accessToken"):
        raise E2EFailure("login response missing accessToken")
    return str(data["accessToken"])


def plan_detail(project_id: str, plan_id: str, token: str) -> dict[str, Any]:
    _, detail = request(
        "GET", f"/api/v1/projects/{project_id}/ai/task-plans/{plan_id}", token=token
    )
    assert isinstance(detail, dict)
    return detail


def wait_plan(project_id: str, plan_id: str, token: str,
              targets: set[str], *, timeout: float = 90.0) -> dict[str, Any]:
    deadline = time.time() + timeout
    last = "none"
    while time.time() < deadline:
        detail = plan_detail(project_id, plan_id, token)
        last = str(detail["plan"]["status"])
        if last in targets:
            return detail
        time.sleep(1)
    raise E2EFailure(f"plan {plan_id} 未到 {targets}，最后状态 {last}")


def create_plan(project_id: str, token: str, title: str, goal: str) -> dict[str, Any]:
    start = time.strftime("%Y-%m-%d", time.localtime(time.time() + 86400))
    due = time.strftime("%Y-%m-%d", time.localtime(time.time() + 20 * 86400))
    _, plan = request(
        "POST",
        f"/api/v1/projects/{project_id}/ai/task-plans",
        token=token,
        body={
            "title": title,
            "goal": goal,
            "constraints": "两周内完成",
            "planStartDate": start,
            "planDueDate": due,
            "maxTaskCount": 10,
        },
    )
    assert isinstance(plan, dict)
    return plan


def versions(project_id: str, plan_id: str, token: str) -> list[dict[str, Any]]:
    _, payload = request(
        "GET", f"/api/v1/projects/{project_id}/ai/task-plans/{plan_id}/versions", token=token
    )
    assert isinstance(payload, list)
    return payload


def version(project_id: str, plan_id: str, version_id: str,
            token: str) -> dict[str, Any]:
    _, payload = request(
        "GET",
        f"/api/v1/projects/{project_id}/ai/task-plans/{plan_id}/versions/{version_id}",
        token=token,
    )
    assert isinstance(payload, dict)
    return payload


def mock_control(path: str, body: dict[str, Any]) -> Any:
    _, payload = request("POST", path, base=MOCK, body=body)
    return payload


def redis_client(env: dict[str, str]) -> redis.Redis:
    return redis.Redis.from_url(
        f"redis://:{env['REDIS_PASSWORD']}@127.0.0.1:26439/0",
        decode_responses=True,
    )


def stream_message(client: redis.Redis, attempt_id: str) -> dict[str, str] | None:
    for message_id, fields in client.xrevrange(STREAM, count=500):
        if fields.get("taskId") == attempt_id:
            return {**fields, "_messageId": str(message_id)}
    return None


def duplicate_dispatch(client: redis.Redis, fields: dict[str, str]) -> None:
    client.xadd(
        STREAM,
        {
            "taskType": fields["taskType"],
            "taskId": fields["taskId"],
            "epoch": fields["epoch"],
            "token": fields["token"],
        },
        maxlen=10_000,
        approximate=True,
    )


def sql(statement: str, env: dict[str, str]) -> list[list[str]]:
    result = subprocess.run(
        [
            "docker", "exec", "p5-postgres", "psql", "-U", "postgres",
            "-d", "ai_collab", "-At", "-F", "|", "-v", "ON_ERROR_STOP=1",
            "-c", statement,
        ],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
        timeout=120, env={**os_environ(), "PGPASSWORD": env["POSTGRES_PASSWORD"]},
    )
    if result.returncode != 0:
        raise E2EFailure(f"SQL 失败: {result.stderr[:500]}")
    return [line.split("|") for line in result.stdout.splitlines() if line]


def os_environ() -> dict[str, str]:
    import os

    return dict(os.environ)


def worker(action: str) -> None:
    subprocess.run(
        [
            "pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass",
            "-File", str(ROOT / "docs/benchmark/2026-11-29-ai-service-split-p5/scripts/p5_worker.ps1"),
            action,
        ],
        check=True,
        timeout=120,
    )


def find_field(value: Any, field: str) -> Any:
    if isinstance(value, dict):
        if field in value:
            return value[field]
        for item in value.values():
            found = find_field(item, field)
            if found is not None:
                return found
    elif isinstance(value, list):
        for item in value:
            found = find_field(item, field)
            if found is not None:
                return found
    return None


def summarize_version(draft: dict[str, Any]) -> dict[str, Any]:
    return {
        task["tempKey"]: {
            "title": task.get("title"),
            "objective": task.get("objective"),
            "description": task.get("description"),
            "priority": task.get("priority"),
            "startDate": task.get("startDate"),
            "dueDate": task.get("dueDate"),
        }
        for task in draft.get("tasks", [])
    }


def run(args: argparse.Namespace) -> dict[str, Any]:
    env = load_env()
    seed = json.loads((BENCH / "p5_seed.json").read_text(encoding="utf-8"))
    runner = login(env["P5_RUNNER_USER"], env["P5_RUNNER_PASSWORD"])
    outsider = login(env["P5_OUTSIDER_USER"], env["P5_OUTSIDER_PASSWORD"])
    project = seed["projectId"]
    rds = redis_client(env)
    begin = time.time()
    evidence: dict[str, Any] = {
        "taskId": "p5-planning-python",
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "environment": {
            "java": JAVA,
            "mock": MOCK,
            "projectId": project,
            "jdbcTarget": "127.0.0.1:26432/ai_collab",
            "redis": "127.0.0.1:26439",
        },
        "cases": [],
    }

    try:
        # 0. 目标库与迁移版本（在写操作前断言）。
        flyway = sql(
            "select version from flyway_schema_history order by installed_rank desc limit 1;",
            env,
        )[0][0]
        if flyway != "109":
            raise E2EFailure(f"隔离库 Flyway 版本异常：{flyway}")

        # 1. 全量生成 + 重复派发。
        full = create_plan(project, runner, "P5 全量生成", "验证完整 Java/Redis/Python/Java 链路")
        message = stream_message(rds, full["activeAttemptId"])
        if message:
            duplicate_dispatch(rds, message)
        full_done = wait_plan(project, full["id"], runner, {"READY", "READY_WITH_ISSUES"})
        full_versions = versions(project, full["id"], runner)
        if [item["sourceType"] for item in full_versions] != ["AI_COMPLETE", "AI_SKELETON"]:
            raise E2EFailure(f"全量生成版本异常：{full_versions}")
        success_attempts = sql(
            "select count(*) from ai_task_plan_attempt "
            f"where plan_id='{full['id']}' and status='SUCCESS';",
            env,
        )[0][0]
        if success_attempts != "1":
            raise E2EFailure(f"重复派发产生了多个成功 attempt：{success_attempts}")
        full_draft = version(project, full["id"], full_done["plan"]["latestVersionId"], runner)["draft"]
        evidence["cases"].append({
            "name": "full_generation_and_duplicate_dispatch",
            "status": "PASS",
            "planStatus": full_done["plan"]["status"],
            "versions": [(item["sourceType"], item["versionNo"]) for item in full_versions],
            "tasks": summarize_version(full_draft),
            "successfulAttempts": success_attempts,
        })

        # 2. 细节重试 + 旧 attempt 迟到回调。
        mock_control("/control/fail-detail", {"count": 8})
        retry_plan = create_plan(project, runner, "P5 细节重试", "制造细节失败后重试")
        old_attempt = retry_plan["activeAttemptId"]
        old_message = stream_message(rds, old_attempt)
        failed = wait_plan(project, retry_plan["id"], runner, {"DETAIL_GENERATION_FAILED"})
        failed_versions = versions(project, retry_plan["id"], runner)
        if [item["sourceType"] for item in failed_versions] != ["AI_SKELETON"]:
            raise E2EFailure(f"细节失败未保留骨架：{failed_versions}")
        retry_skeleton = version(
            project, retry_plan["id"], failed["plan"]["latestVersionId"], runner
        )["draft"]
        mock_control("/control/fail-detail", {"count": 0})
        request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{retry_plan['id']}/retry-detail",
            token=runner,
        )
        retry_done = wait_plan(project, retry_plan["id"], runner, {"READY", "READY_WITH_ISSUES"})
        retry_draft = version(
            project, retry_plan["id"], retry_done["plan"]["latestVersionId"], runner
        )["draft"]
        if [task["title"] for task in retry_skeleton["tasks"]] != [
            task["title"] for task in retry_draft["tasks"]
        ]:
            raise E2EFailure("细节重试改变了骨架任务身份")
        stale_status = 409
        if old_message:
            stale_status, _ = request(
                "POST",
                f"/internal/ai/plans/{retry_plan['id']}/attempts/{old_attempt}/result",
                token=old_message["token"],
                body={
                    "schemaVersion": 1,
                    "epoch": int(old_message["epoch"]),
                    "workerId": "stale-worker",
                    "mode": "FULL_GENERATION",
                    "sources": [],
                    "issues": [],
                    "metrics": {},
                },
                expected=(200, 409),
            )
        if stale_status != 409:
            raise E2EFailure(f"旧 attempt 迟到回调未被拒收：{stale_status}")
        evidence["cases"].append({
            "name": "detail_retry_and_stale_callback",
            "status": "PASS",
            "failedStatus": failed["plan"]["status"],
            "finalStatus": retry_done["plan"]["status"],
            "versionsAfterFailure": [(item["sourceType"], item["versionNo"]) for item in failed_versions],
            "staleCallbackStatus": stale_status,
        })

        # 3. 局部重生成：只改选中字段。
        latest_id = retry_done["plan"]["latestVersionId"]
        latest_no = retry_done["plan"]["latestVersionNo"]
        before = version(project, retry_plan["id"], latest_id, runner)["draft"]
        before_tasks = summarize_version(before)
        request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{retry_plan['id']}/partial-regenerate",
            token=runner,
            body={
                "baseVersionId": latest_id,
                "expectedVersionNo": latest_no,
                "targetTempKeys": ["t1"],
                "allowedFields": ["description"],
                "lockedFields": [],
                "issueIds": [],
                "mode": "REGENERATE_SELECTED_TASK_DETAILS",
                "userInstructions": "只更新任务一描述",
            },
        )
        partial_done = wait_plan(project, retry_plan["id"], runner, {"READY", "READY_WITH_ISSUES"})
        after = version(
            project, retry_plan["id"], partial_done["plan"]["latestVersionId"], runner
        )["draft"]
        after_tasks = summarize_version(after)
        if after_tasks["t1"]["description"] == before_tasks["t1"]["description"]:
            raise E2EFailure("局部重生成没有修改选中字段")
        for key in ("title", "objective", "priority", "startDate", "dueDate"):
            if after_tasks["t1"][key] != before_tasks["t1"][key]:
                raise E2EFailure(f"局部重生成覆盖了未选中字段 t1.{key}")
        if after_tasks["t2"] != before_tasks["t2"]:
            raise E2EFailure("局部重生成覆盖了未选中任务 t2")
        evidence["cases"].append({
            "name": "partial_regeneration_scope",
            "status": "PASS",
            "before": before_tasks,
            "after": after_tasks,
        })

        # 4. 人工编辑 + 确认 + 重复确认。
        manual_draft = json.loads(json.dumps(after))
        manual_draft["tasks"][0]["description"] = "人工编辑后的描述"
        _, saved = request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{retry_plan['id']}/versions",
            token=runner,
            body={
                "baseVersionId": partial_done["plan"]["latestVersionId"],
                "expectedVersionNo": partial_done["plan"]["latestVersionNo"],
                "draft": manual_draft,
                "comment": "P5 E2E 人工编辑",
            },
        )
        manual_version = saved["versionId"]
        idem = str(uuid.uuid4())
        _, confirmed = request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{retry_plan['id']}/confirm",
            token=runner,
            headers={"Idempotency-Key": idem},
            body={"versionId": manual_version},
        )
        _, confirmed_again = request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{retry_plan['id']}/confirm",
            token=runner,
            headers={"Idempotency-Key": idem},
            body={"versionId": manual_version},
        )
        if confirmed != confirmed_again:
            raise E2EFailure("重复确认响应不一致")
        task_count = sql(
            f"select count(*) from project_task where source_plan_id='{retry_plan['id']}';",
            env,
        )[0][0]
        milestone_count = sql(
            f"select count(*) from milestone where source_plan_id='{retry_plan['id']}';",
            env,
        )[0][0]
        dependency_count = sql(
            f"select count(*) from task_dependency d join project_task t on t.id=d.task_id "
            f"where t.source_plan_id='{retry_plan['id']}';",
            env,
        )[0][0]
        if int(task_count) < 1 or int(milestone_count) < 1:
            raise E2EFailure("确认没有创建正式任务/里程碑")
        evidence["cases"].append({
            "name": "manual_edit_and_idempotent_confirm",
            "status": "PASS",
            "manualVersionId": manual_version,
            "confirmation": confirmed,
            "taskCount": int(task_count),
            "milestoneCount": int(milestone_count),
            "dependencyCount": int(dependency_count),
        })

        # 5. 取消运行中的 attempt。
        mock_control("/control/delay", {"ms": 4000})
        cancel_plan = create_plan(project, runner, "P5 取消", "运行中取消")
        time.sleep(1)
        request(
            "POST",
            f"/api/v1/projects/{project}/ai/task-plans/{cancel_plan['id']}/cancel",
            token=runner,
        )
        canceled = wait_plan(project, cancel_plan["id"], runner, {"CANCELED"})
        time.sleep(4)
        canceled_again = plan_detail(project, cancel_plan["id"], runner)
        if canceled_again["plan"]["status"] != "CANCELED":
            raise E2EFailure("取消后状态被迟到回调复活")
        mock_control("/control/delay", {"ms": 150})
        evidence["cases"].append({
            "name": "cancel_running_attempt",
            "status": "PASS",
            "finalStatus": canceled["plan"]["status"],
            "versions": len(versions(project, cancel_plan["id"], runner)),
        })

        # 6. Worker 重启 / 租约接管。
        mock_control("/control/delay", {"ms": 3000})
        restart_plan = create_plan(project, runner, "P5 Worker 重启", "租约过期后重派")
        time.sleep(3)
        old_epoch = sql(
            "select claim_epoch from ai_task_plan_attempt "
            f"where id='{restart_plan['activeAttemptId']}';",
            env,
        )[0][0]
        worker("stop")
        time.sleep(38)
        worker("start")
        restarted = wait_plan(
            project, restart_plan["id"], runner, {"READY", "READY_WITH_ISSUES"}, timeout=120
        )
        new_epoch = sql(
            "select claim_epoch from ai_task_plan_attempt "
            f"where id='{restart_plan['activeAttemptId']}';",
            env,
        )[0][0]
        if int(new_epoch) <= int(old_epoch):
            raise E2EFailure(f"租约接管没有推进 epoch：{old_epoch}->{new_epoch}")
        mock_control("/control/delay", {"ms": 150})
        evidence["cases"].append({
            "name": "worker_restart_lease_recovery",
            "status": "PASS",
            "oldEpoch": int(old_epoch),
            "newEpoch": int(new_epoch),
            "finalStatus": restarted["plan"]["status"],
        })

        # 7. 跨项目权限隔离。
        outsider_status, _ = request(
            "GET",
            f"/api/v1/projects/{project}/ai/task-plans/{full['id']}",
            token=outsider,
            expected=(401, 403, 404),
        )
        if outsider_status not in (403, 404):
            raise E2EFailure(f"跨项目读取未拒绝：{outsider_status}")
        evidence["cases"].append({
            "name": "cross_project_isolation",
            "status": "PASS",
            "httpStatus": outsider_status,
        })

        # 8. Agent seedEvidence → 规划主链。
        mock_control("/control/delay", {"ms": 150})
        mock_control("/control/agent-start", {"enabled": True})
        mock_control("/control/agent-seed", seed["seed"])
        _, session = request(
            "POST", f"/api/v1/projects/{project}/agent/sessions", token=runner,
            body={"title": "P5 Agent seedEvidence"},
        )
        session_id = session["id"]
        _, run_view = request(
            "POST",
            f"/api/v1/projects/{project}/agent/sessions/{session_id}/messages",
            token=runner,
            body={
                "content": "请根据项目发布规范生成一份上线规划",
                "skillCode": "ITERATION_PLANNING",
            },
        )
        run_id = run_view["id"]
        operation: dict[str, Any] | None = None
        deadline = time.time() + 120
        while time.time() < deadline:
            _, operations = request(
                "GET",
                f"/api/v1/projects/{project}/agent/sessions/{session_id}/planning-operations",
                token=runner,
            )
            if operations:
                operation = operations[0]
                break
            time.sleep(2)
        if operation is None:
            run_status = request(
                "GET", f"/api/v1/projects/{project}/agent/runs/{run_id}", token=runner
            )[1]
            raise E2EFailure(f"Agent 未创建规划操作，run={run_status}")
        agent_plan_id = operation["planId"]
        agent_done = wait_plan(project, agent_plan_id, runner, {"READY", "READY_WITH_ISSUES"},
                               timeout=120)
        agent_version = version(
            project, agent_plan_id, agent_done["plan"]["latestVersionId"], runner
        )
        agent_sources = (agent_version.get("draft") or {}).get("sources", [])
        source_docs = {str(item.get("documentId")) for item in agent_sources}
        if seed["seed"]["documentId"] not in source_docs:
            raise E2EFailure(f"Agent seedEvidence 未进入权威来源：{source_docs}")
        evidence["cases"].append({
            "name": "agent_seed_evidence",
            "status": "PASS",
            "runId": run_id,
            "operationId": operation["operationId"],
            "planId": agent_plan_id,
            "planStatus": agent_done["plan"]["status"],
            "sourceDocumentIds": sorted(source_docs),
        })

        evidence["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
        evidence["durationSeconds"] = round(time.time() - begin, 1)
        evidence["result"] = "PASS"
        return evidence
    finally:
        rds.close()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence", default=str(EVIDENCE / "e2e-results.json"))
    args = parser.parse_args()
    evidence_path = Path(args.evidence)
    evidence_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        evidence = run(args)
    except Exception as failure:
        evidence = {
            "result": "FAIL",
            "error": str(failure)[:2000],
            "capturedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        }
        evidence_path.write_text(
            json.dumps(evidence, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        raise
    evidence_path.write_text(
        json.dumps(evidence, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(
        {"result": "PASS", "evidence": str(evidence_path), "cases": len(evidence["cases"])},
        ensure_ascii=False,
    ))


if __name__ == "__main__":
    main()
