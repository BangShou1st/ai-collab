"""E4 种子：真实登录 + 复用（或新建）项目 + 预建一个**待触发**的 Agent 会话。

与 ``e3_seed.py`` 的差别：
- 不提交消息（run 由 ``e4_trigger.py`` 在 100 客户端连上之后提交，事件才有观察窗口）；
- 会话与项目 id 写入 ``target/bench-env/``（git 忽略），JWT 每次真实登录刷新。
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="http://127.0.0.1:18080")
    parser.add_argument("--project-id", default=None,
                        help="复用既有项目（默认新建）")
    args = parser.parse_args()

    env = p4_env.load_env()
    bench = p4_env.bench_dir()
    token = p4_env.login(args.java, env["P4_RUNNER_USER"], env["P4_RUNNER_PASSWORD"])

    project_id = args.project_id
    if project_id is None:
        status, payload = p4_env.http_json(
            args.java, "/api/v1/projects", method="POST", token=token,
            body={"name": f"P4 E4 压测项目 {time.strftime('%m%d-%H%M%S')}",
                  "description": "P4 E4 SSE 跨实例压测", "type": "INTERNAL_PROJECT"})
        if status not in (200, 201):
            raise RuntimeError(f"创建项目失败 status={status}")
        project_id = str(p4_env.data_of(payload)["id"])

    status, payload = p4_env.http_json(
        args.java, f"/api/v1/projects/{project_id}/agent/sessions", method="POST",
        token=token, body={"title": f"E4-SSE-{time.strftime('%H%M%S')}"})
    if status not in (200, 201):
        raise RuntimeError(f"创建会话失败 status={status}")
    session_id = str(p4_env.data_of(payload)["id"])

    # 1) 开启 mock 闸门：后续模型响应会挂起，保证事件不早于客户端订阅。
    status, _ = p4_env.http_json(
        "http://127.0.0.1:19090", "/control/hold", method="POST",
        body={"enabled": True})
    if status >= 300:
        raise RuntimeError(f"开启 mock 闸门失败 status={status}")

    # 2) 立即提交 run：run 进入 QUEUED/RUNNING 但模型被闸门挂住，不产生持久事件。
    status, payload = p4_env.http_json(
        args.java, f"/api/v1/projects/{project_id}/agent/sessions/{session_id}/messages",
        method="POST", token=token,
        body={"content": "请核对当前项目任务状态并汇报（E4 跨实例事件流）",
              "skillCode": "PROJECT_RESEARCH"})
    # 提交 run 的契约响应是 202 Accepted（异步受理），不是 200。
    if status not in (200, 201, 202):
        raise RuntimeError(f"提交 run 失败 status={status}")
    run_id = str(p4_env.data_of(payload)["id"])
    (bench / "e4_run.txt").write_text(run_id, encoding="utf-8")

    (bench / "e4_jwt.txt").write_text(token, encoding="utf-8")
    (bench / "e4_project.txt").write_text(project_id, encoding="utf-8")
    (bench / "e4_session.txt").write_text(session_id, encoding="utf-8")
    for stale in ("e4_ready.txt", "e4_started.txt"):
        (bench / stale).unlink(missing_ok=True)
    print(json.dumps({"projectId": project_id, "sessionId": session_id,
                      "runId": run_id},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
