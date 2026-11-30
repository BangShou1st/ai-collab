"""E3：Agent run 中 kill worker × N，统计恢复耗时 / 工具重复执行 / 最终成功率。

前置（``e3_stack.sh`` 拉起的隔离栈）：
- ``p4-postgres``（Flyway V108 头）/ ``p4-redis`` / Java(18080/18081, 租约 20s、补偿 5s)
  / worker(19100) / mock LLM(19090)；
- 共享模型已发布（provider 指向 mock LLM，OPENAI_COMPATIBLE）；
- ``target/bench-env/e3_jwt.txt`` / ``e3_project.txt``（``e3_seed.py`` 产出）。

口径（总方案 §15 E3）：
- 每轮新会话 + 新 run；kill -9 worker 后立即重启（租约 20s，补偿扫描 5s 重派发）；
- 恢复耗时 = kill 时间戳 → 新 worker 产出的下一个持久事件（``agent_run_event.created_at``）；
- **工具重复执行次数以实际执行记录 + 业务副作用为准**（不能只用账本 PK 唯一性，
  那恒为 0 属同义反复）：每轮校验 Java 侧 ``agent_step(type='TOOL_CALL_COMPLETED')``
  与 ``agent_tool_invocation(status='SUCCEEDED')`` 各恰好 1 条——即工具真实执行了 1 次，
  崩溃重放没有第二次执行；审批写另以 ``project_task`` 行数校验"批准后恰好 1 行"；
- 最终成功率 = SUCCEEDED 轮数 / N。

除崩溃恢复主循环外，另跑 3 个审批语义用例（真实链路：Python interrupt → Java 挂起 →
人工 approve/reject → epoch+1 重派发 → checkpoint 恢复到 SUCCEEDED）：

1. ``approval_before``：提案生成后、批准前，任务表零新增；
2. ``approval_approve``：批准后恰好 1 行、run SUCCEEDED、账本 SUCCEEDED；
3. ``approval_reject``：拒绝后 0 行、run SUCCEEDED（模型收到拒绝继续推理）、账本 REJECTED。

产出：``--out`` 指定的 JSON（原始数据）+ stdout 汇总。
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402

JAVA = os.environ.get("E3_JAVA", "http://127.0.0.1:18080")
JAVA_B = os.environ.get("E3_JAVA_B", "http://127.0.0.1:18081")
PG_CONTAINER = os.environ.get("E3_PG_CONTAINER", "p4-postgres")
WORKER_HEALTH = "http://127.0.0.1:19100/healthz"
WORKER_DIR = Path(os.environ.get("E3_WORKER_DIR", str(p4_env.ROOT / "ai-collab-ai-worker")))
PHASES = ["before_tool"] * 7 + ["during_tool"] * 7 + ["after_tool"] * 6

TOKEN = ""
PROJECT_ID = ""


def load_seed() -> None:
    global TOKEN, PROJECT_ID
    bench = p4_env.bench_dir()
    TOKEN = (bench / "e3_jwt.txt").read_text(encoding="utf-8").strip()
    PROJECT_ID = (bench / "e3_project.txt").read_text(encoding="utf-8").strip()


_TOKEN_REFRESHED_AT = 0.0


def refresh_token_if_stale() -> None:
    """真实登录换发 JWT（E3 全程约 13 分钟，默认 15 分钟令牌会在中途过期）。"""
    global TOKEN, _TOKEN_REFRESHED_AT
    if time.time() - _TOKEN_REFRESHED_AT < 300:
        return
    env = p4_env.load_env()
    TOKEN = p4_env.login(JAVA, env["P4_RUNNER_USER"], env["P4_RUNNER_PASSWORD"])
    _TOKEN_REFRESHED_AT = time.time()
    (p4_env.bench_dir() / "e3_jwt.txt").write_text(TOKEN, encoding="utf-8")


def api(path: str, method: str = "GET", body: dict | None = None,
        token: str | None = None, base: str = JAVA) -> object:
    status, payload = p4_env.http_json(base, path, method=method, body=body,
                                       token=token if token is not None else TOKEN)
    if status >= 400:
        raise RuntimeError(f"{method} {path} -> {status}")
    return p4_env.data_of(payload)


def db_rows(sql: str) -> list[list[str]]:
    return p4_env.psql(PG_CONTAINER, sql)


def parse_ts(value: str) -> float:
    return datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp()


def event_times(run_id: str) -> dict[int, float]:
    rows = db_rows(
        f"SELECT sequence_no, extract(epoch from created_at)::text, type "
        f"FROM agent_run_event WHERE run_id='{run_id}' ORDER BY sequence_no"
    )
    return {int(seq): float(ts) for seq, ts, _type in rows}


def wait_next_event_after(run_id: str, since: float, timeout: float) -> float | None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        for created in event_times(run_id).values():
            if created > since:
                return created
        time.sleep(0.2)
    return None


def wait_status(run_id: str, statuses: set[str], timeout: float) -> str | None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        rows = db_rows(f"SELECT status FROM agent_run WHERE id='{run_id}'")
        if rows and rows[0][0] in statuses:
            return rows[0][0]
        time.sleep(0.5)
    return None


TERMINAL = {"SUCCEEDED", "FAILED", "CANCELED", "BUDGET_EXCEEDED"}


def start_worker() -> subprocess.Popen:
    """用干净环境启动 worker（P0 红线：不继承宿主机 *_API_KEY / POSTGRES_* / JWT_SECRET*）。"""
    # 预检：端口仍被占用说明上一轮 worker 没被真正杀掉，继续会得到"假崩溃"结论。
    # 给操作系统回收监听端口留出有界重试（Windows TIME_WAIT/句柄释放不是瞬时完成）。
    import socket

    deadline = time.time() + 30
    while True:
        probe = socket.socket()
        try:
            probe.settimeout(0.5)
            occupied = probe.connect_ex(("127.0.0.1", 19100)) == 0
        finally:
            probe.close()
        if not occupied:
            break
        if time.time() >= deadline:
            raise RuntimeError("19100 仍被占用：上一轮 worker 未退出，拒绝开始下一轮")
        time.sleep(0.5)
    cfg = p4_env.load_env()
    allowed_worker = {
        "AI_WORKER_DB_PASSWORD", "AI_WORKER_ED25519_PUBLIC_KEYS", "AI_WORKER_ID",
        "AI_WORKER_PROMPTS_DIR", "AI_WORKER_LOG_LEVEL", "AI_WORKER_ROLE",
        "AI_WORKER_HOST", "AI_WORKER_PORT",
    }
    env: dict[str, str] = {}
    for key, value in os.environ.items():
        upper = key.upper()
        if upper.startswith("POSTGRES_") or upper.startswith("JWT_SECRET"):
            continue
        if upper.endswith("_API_KEY"):
            continue
        if upper.startswith("AI_WORKER_") and upper not in allowed_worker:
            continue
        env[key] = value
    env.update({
        "REDIS_URL": f"redis://:{cfg['REDIS_PASSWORD']}@127.0.0.1:25439/0",
        "JAVA_INTERNAL_BASE_URL": JAVA,
        "AI_INDEX_DATABASE_URL":
            f"postgresql://ai_worker:{cfg['AI_WORKER_DB_PASSWORD']}@127.0.0.1:25432/ai_collab",
        "AI_TASK_CONCURRENCY": os.environ.get("AI_TASK_CONCURRENCY", "2"),
        "AI_WORKER_ED25519_PUBLIC_KEYS": cfg["INTERNAL_AI_ED25519_PUBLIC_KEYS"],
        # 事件攒批降到 50ms：压测需要在事件刚产生时注入崩溃，500ms 默认间隔会让
        # kill 常常落在 run 终态之后（测不到恢复，只能作废样本）。
        "AI_WORKER_AGENT_EVENT_FLUSH_INTERVAL_MS": os.environ.get(
            "E3_EVENT_FLUSH_INTERVAL_MS", "50"),
        "PYTHONUTF8": "1",
        "PYTHONIOENCODING": "utf-8",
    })
    # 直接起 venv 内的 python（不经 ``uv run`` 包装）：uv 会再派生一个 python 子进程，
    # kill 包装进程不会杀掉真实服务，压测就会误判"worker 已崩溃"。同时用
    # run_worker_clean.py 保证 SelectorEventLoop（psycopg async 不支持 Proactor）。
    # 启动器随脚本入库（target/ 只放一次性密钥与日志，不放可复现资产）。
    launcher = Path(__file__).resolve().parent / "run_worker_clean.py"
    python = WORKER_DIR / ".venv" / "Scripts" / "python.exe"
    executable = str(python) if python.exists() else sys.executable
    return subprocess.Popen(
        [executable, str(launcher)],
        cwd=str(WORKER_DIR), env=env,
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def wait_worker(timeout: float = 120) -> None:
    p4_env.wait_http(WORKER_HEALTH, timeout=timeout)


def kill_worker(proc: subprocess.Popen) -> float:
    t_kill = time.time()
    if proc.poll() is None:
        # Windows 无 SIGKILL：Popen.kill() 等价于 TerminateProcess（强杀，模拟崩溃）。
        proc.kill()
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            pass
    # venv 的 python.exe 在 Windows 上可能再派生真实解释器：包装进程退出后端口仍被
    # 占用。按监听端口兜底强杀，保证"崩溃"语义真实（否则重连测的是同一个进程）。
    deadline = time.time() + 20
    while time.time() < deadline:
        owner = _port_owner(19100)
        if owner is None:
            return t_kill
        subprocess.run(["taskkill", "/F", "/PID", str(owner)],
                       capture_output=True, text=True, timeout=20)
        time.sleep(0.5)
    # 端口仍未释放：说明真实服务进程未被定位到（例如端口被别的进程占用）。
    # 必须显式失败，否则下一轮 start_worker 会静默连到旧进程，"崩溃"样本失真。
    raise RuntimeError("19100 在 kill 后仍未释放，无法保证崩溃语义")


def _port_owner(port: int) -> int | None:
    """返回监听指定端口的 PID（``netstat -ano`` 解析；无监听返回 None）。"""
    result = subprocess.run(["netstat", "-ano", "-p", "TCP"],
                            capture_output=True, text=True, timeout=20)
    for line in result.stdout.splitlines():
        parts = line.split()
        if len(parts) < 5 or parts[0] != "TCP":
            continue
        local, state, pid = parts[1], parts[3], parts[4]
        if state != "LISTENING":
            continue
        if local.rsplit(":", 1)[-1] == str(port):
            try:
                return int(pid)
            except ValueError:
                continue
    return None


def create_run(skill_code: str = "PROJECT_RESEARCH", content: str = "请核对当前项目任务状态并汇报"):
    refresh_token_if_stale()
    session = api(f"/api/v1/projects/{PROJECT_ID}/agent/sessions", "POST",
                  body={"title": f"E3-{int(time.time() * 1000) % 10**9}"})
    assert isinstance(session, dict)
    run = api(f"/api/v1/projects/{PROJECT_ID}/agent/sessions/{session['id']}/messages", "POST",
              body={"content": content, "skillCode": skill_code})
    assert isinstance(run, dict)
    return str(run["id"]), str(session["id"])


def wait_event_type(run_id: str, event_type: str, timeout: float) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        rows = db_rows(
            f"SELECT count(*) FROM agent_run_event WHERE run_id='{run_id}' AND type='{event_type}'"
        )
        if rows and int(rows[0][0]) > 0:
            return True
        time.sleep(0.2)
    return False


def ledger_evidence(run_id: str | None = None) -> dict:
    where = f"WHERE run_id='{run_id}'" if run_id else ""
    rows = db_rows(f"""
        SELECT count(*), count(DISTINCT invocation_id),
               count(*) FILTER (WHERE status='SUCCEEDED'),
               count(*) FILTER (WHERE status='PENDING'),
               count(*) FILTER (WHERE status='UNKNOWN')
        FROM agent_tool_invocation {where}
    """)
    total, distinct, succeeded, pending, unknown = (int(value) for value in rows[0])
    return {
        "total": total,
        "distinctInvocations": distinct,
        "succeeded": succeeded,
        "pending": pending,
        "unknown": unknown,
        # 同一 invocation 重复落账的唯一可能来源是 PK 冲突（不会发生）；
        # 该值恒 0 才是"账本口径无重复执行"的正面证据。
        "duplicateLedgerRows": max(0, total - distinct),
    }


def execution_evidence(run_id: str) -> dict:
    """工具**实际执行**证据（不依赖账本 PK 唯一性）。

    - ``completedSteps``：Java 记录的工具完成 step 数（每次真实执行一条）；
    - ``succeededInvocations``：账本中 SUCCEEDED 的行数；
    - ``duplicateExecutions``：完成 step 数 - 1（负值归零），>0 即崩溃重放导致重复执行。
    """

    steps = int(db_rows(
        f"SELECT count(*) FROM agent_step WHERE run_id='{run_id}' "
        f"AND type IN ('TOOL_CALL_COMPLETED','TOOL_CALL_FAILED')"
    )[0][0])
    invocations = int(db_rows(
        f"SELECT count(*) FROM agent_tool_invocation WHERE run_id='{run_id}' "
        # REJECTED 也是已结算终态（拒绝路径不执行工具，但仍是一次真实受理）。
        f"AND status IN ('SUCCEEDED','FAILED','REJECTED')"
    )[0][0])
    return {
        "toolExecutionSteps": steps,
        "settledInvocations": invocations,
        # 一次工具调用 = 1 个 step + 1 个账本行；多出来的就是重复执行。
        "duplicateExecutions": max(0, steps - 1),
        "ledgerMismatch": max(0, steps - invocations) + max(0, invocations - steps),
    }


def task_count(project_id: str, title: str | None = None) -> int:
    clause = f" AND title='{title}'" if title else ""
    rows = db_rows(f"SELECT count(*) FROM project_task WHERE project_id='{project_id}'{clause}")
    return int(rows[0][0])


def proposal_for(run_id: str) -> dict | None:
    rows = db_rows(f"""
        SELECT a.id::text, a.status, a.revision, a.tool_name
        FROM agent_approval a WHERE a.run_id='{run_id}' ORDER BY a.created_at DESC LIMIT 1
    """)
    if not rows:
        return None
    approval_id, status, revision, tool_name = rows[0]
    return {"id": approval_id, "status": status, "revision": int(revision), "toolName": tool_name}


def approval_detail(approval_id: str) -> dict | None:
    approvals = api(f"/api/v1/projects/{PROJECT_ID}/agent/approvals?status=PENDING")
    if isinstance(approvals, dict):
        approvals = approvals.get("items") or []
    for item in approvals if isinstance(approvals, list) else []:
        if str(item.get("id")) == approval_id:
            return item
    return None


def resolve_approval(approval: dict, action: str, reason: str | None = None) -> int:
    """真实审批端点：nonce + expectedRevision + Idempotency-Key（必填请求头）。"""
    refresh_token_if_stale()
    body = {"nonce": approval.get("nonce"), "expectedRevision": approval.get("revision")}
    if reason is not None:
        body["reason"] = reason
    import urllib.error
    request = urllib.request.Request(
        f"{JAVA}/api/v1/projects/{PROJECT_ID}/agent/approvals/{approval['id']}/{action}",
        data=json.dumps(body).encode(), method="POST",
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {TOKEN}",
            "Idempotency-Key": str(__import__("uuid").uuid4()),
        })
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            response.read()
            status = response.status
    except urllib.error.HTTPError as error:
        error.read()
        status = error.code
    return status


def configure_mock_tool(name: str, arguments: dict, call_id: str) -> None:
    """切换 mock 下一轮的工具调用（审批写 / 只读），无需重启 mock。"""
    status, _payload = p4_env.http_json(
        "http://127.0.0.1:19090", "/control/tool", method="POST",
        body={"name": name, "arguments": arguments, "callId": call_id})
    if status >= 300:
        raise RuntimeError(f"mock 工具切换失败 status={status}")


def approval_case(action: str, title: str) -> dict:
    """审批语义用例（真实 Python interrupt → 人工审批 → checkpoint 续跑）。"""
    refresh_token_if_stale()
    configure_mock_tool(
        "create_task_after_approval",
        {"title": title, "priority": "MEDIUM", "status": "TODO"},
        f"call_e3_approval_{int(time.time() * 1000) % 10**9}",
    )
    run_id, _session = create_run(
        "MEETING_TO_TASKS",
        "请根据会议纪要创建一个任务：" + title,
    )
    entry: dict = {"runId": run_id, "action": action, "title": title}
    if not wait_event_type(run_id, "APPROVAL_REQUESTED", 180):
        entry["error"] = "approval_requested_timeout"
        return entry
    waiting = wait_status(run_id, {"WAITING_FOR_APPROVAL"}, 60)
    entry["statusBeforeApproval"] = waiting
    entry["tasksBeforeApproval"] = task_count(PROJECT_ID, title)
    proposal = proposal_for(run_id)
    entry["proposal"] = proposal
    if proposal is None:
        entry["error"] = "proposal_missing"
        return entry
    detail = approval_detail(proposal["id"])
    if detail is None:
        entry["error"] = "approval_inbox_missing"
        return entry

    if action == "approve":
        code = resolve_approval(detail, "approve")
    else:
        code = resolve_approval(detail, "reject", "E3 拒绝语义用例")
    entry["approvalHttpStatus"] = code
    entry["statusAfterApproval"] = wait_status(run_id, TERMINAL | {"QUEUED", "RUNNING"}, 60)
    entry["tasksAfterApproval"] = task_count(PROJECT_ID, title)
    entry["terminalStatus"] = wait_status(run_id, TERMINAL, 300)
    entry["ledger"] = ledger_evidence(run_id)
    entry["execution"] = execution_evidence(run_id)
    entry["finalProposal"] = proposal_for(run_id)
    return entry


def crash_round(index: int, phase: str, worker: subprocess.Popen) -> tuple[dict, subprocess.Popen]:
    entry: dict = {"run": index, "phase": phase}
    # 主循环统一用只读工具，保证"业务副作用零重复"可判定。
    # 调用身份必须每轮唯一：账本 invocation_id 由 (runId, tool_call_id) 派生，
    # 但固定的 provider id 在"上一轮已崩溃为 UNKNOWN"时会被幂等回放成结果未知，
    # 让后续轮次直接 FAILED（实测 8/20 假失败）。
    configure_mock_tool("list_tasks", {"status": "TODO"},
                        f"call_e3_crash_{int(time.time() * 1000) % 10**9}_{index}")
    run_id, _session = create_run()
    entry["runId"] = run_id
    if not wait_event_type(run_id, "MODEL_STARTED", 120):
        entry["error"] = "model_started_timeout"
        return entry, worker

    marker = {"before_tool": "MODEL_COMPLETED",
              "during_tool": "TOOL_CALL_STARTED",
              "after_tool": "TOOL_CALL_COMPLETED"}[phase]
    if not wait_event_type(run_id, marker, 180):
        # 事件攒批可能让标记晚到；但若 run 已终态则是真的错过窗口，必须如实记录，
        # 不能当成"崩溃恢复"样本混进统计。
        current = wait_status(run_id, TERMINAL, 5)
        entry["error"] = "run_finished_before_kill" if current else "marker_timeout"
        entry["terminalStatus"] = current
        entry["note"] = "kill 未注入：run 在注入点之前已结束，不计入恢复统计"
        return entry, worker
    if phase == "during_tool":
        time.sleep(0.5)  # 确保工具调用已到达 Java 并在执行中

    # 事件攒批（500ms）会让"计划中的阶段"与真实阶段有偏差：以数据库事实为准
    # 记录崩溃瞬间的工具状态，报告里区分计划阶段与实测阶段。
    observed = db_rows(
        f"SELECT status, dispatch_started_at IS NOT NULL FROM agent_tool_invocation "
        f"WHERE run_id='{run_id}' ORDER BY created_at DESC LIMIT 1")
    if not observed:
        entry["observedPhase"] = "before_tool"
    elif observed[0][0] == "PENDING":
        entry["observedPhase"] = "during_tool"
    else:
        entry["observedPhase"] = "after_tool"

    t_kill = kill_worker(worker)
    # 确认崩溃真实发生：kill 之后 run 必须不再是终态（否则本轮不是有效恢复样本）。
    still_running = wait_status(run_id, {"RUNNING", "QUEUED", "FAILED_RETRYABLE"}, 2)
    entry["crashedWhileActive"] = still_running is not None
    worker = start_worker()
    wait_worker()
    recovery_at = wait_next_event_after(run_id, t_kill, 240) if entry["crashedWhileActive"] else None
    terminal = wait_status(run_id, TERMINAL, 300)
    entry.update({
        "killAt": t_kill,
        "recoveryAt": recovery_at,
        "recoverySeconds": round(recovery_at - t_kill, 3) if recovery_at else None,
        "terminalStatus": terminal,
        "ledger": ledger_evidence(run_id),
        "execution": execution_evidence(run_id),
    })
    return entry, worker


def summarize(report: dict) -> dict:
    secs = sorted(entry["recoverySeconds"] for entry in report["runs"]
                  if entry.get("recoverySeconds") is not None)

    def pct(q: float) -> float | None:
        if not secs:
            return None
        idx = min(len(secs) - 1, max(0, round(q * (len(secs) - 1))))
        return round(secs[idx], 2)

    successes = sum(1 for entry in report["runs"]
                    if entry.get("terminalStatus") == "SUCCEEDED")
    crashed = [entry for entry in report["runs"] if entry.get("crashedWhileActive")]
    duplicates = sum(entry.get("execution", {}).get("duplicateExecutions", 0)
                     for entry in report["runs"])
    # 每轮工具真实执行 1 次（step=1 且账本 settled=1）才算"无重复、无丢失"。
    clean_execution = sum(
        1 for entry in report["runs"]
        if entry.get("execution", {}).get("toolExecutionSteps") == 1
        and entry.get("execution", {}).get("settledInvocations") == 1)
    approvals = report.get("approvals", [])
    return {
        "totalRuns": len(report["runs"]),
        "effectiveCrashRuns": len(crashed),
        "successRate": f"{successes}/{len(report['runs'])}",
        "crashSuccessRate": f"{sum(1 for e in crashed if e.get('terminalStatus') == 'SUCCEEDED')}/{len(crashed)}",
        "recoveryP50Seconds": pct(0.50),
        "recoveryP99Seconds": pct(0.99),
        "duplicateToolExecutions": duplicates,
        "runsWithExactlyOneToolExecution": f"{clean_execution}/{len(report['runs'])}",
        "approvalCases": [
            {
                "action": case.get("action"),
                "tasksBeforeApproval": case.get("tasksBeforeApproval"),
                "tasksAfterApproval": case.get("tasksAfterApproval"),
                "terminalStatus": case.get("terminalStatus"),
                "ledgerSucceeded": (case.get("ledger") or {}).get("succeeded"),
                "toolExecutionSteps": (case.get("execution") or {}).get("toolExecutionSteps"),
                "error": case.get("error"),
            }
            for case in approvals
        ],
        "ledger": report["ledger"],
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--runs", type=int, default=20)
    parser.add_argument("--out", type=str, default="e3-run.json")
    parser.add_argument("--skip-approval", action="store_true")
    args = parser.parse_args()
    load_seed()

    worker = start_worker()
    try:
        wait_worker()
        approvals: list[dict] = []
        if not args.skip_approval:
            stamp = time.strftime("%H%M%S")
            approvals.append(approval_case("approve", f"E3 审批创建任务 {stamp}"))
            approvals.append(approval_case("reject", f"E3 拒绝任务 {stamp}"))

        results: list[dict] = []
        for index, phase in enumerate(PHASES[: args.runs]):
            try:
                entry, worker = crash_round(index, phase, worker)
            except Exception as exc:  # noqa: BLE001 - 单轮失败不中断整个 E3
                entry = {"run": index, "phase": phase,
                         "error": f"{type(exc).__name__}: {exc}"[:200]}
            results.append(entry)
            print(f"[{index + 1}/{args.runs}] {phase}: "
                  f"recovery={entry.get('recoverySeconds')}s "
                  f"terminal={entry.get('terminalStatus')} error={entry.get('error')}")
            time.sleep(2)  # 每轮之间给补偿扫描留出空窗

        report = {
            "environment": {
                "java": JAVA,
                "javaB": JAVA_B,
                "postgresContainer": PG_CONTAINER,
                "leaseDuration": "PT20S",
                "compensationInterval": "5s",
                "workerConcurrency": os.environ.get("AI_TASK_CONCURRENCY", "2"),
            },
            "approvals": approvals,
            "runs": results,
            "ledger": ledger_evidence(),
        }
        out = Path(args.out)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps(summarize(report), ensure_ascii=False, indent=2))
    finally:
        try:
            worker.kill()
        except Exception:  # noqa: BLE001
            pass


if __name__ == "__main__":
    main()
