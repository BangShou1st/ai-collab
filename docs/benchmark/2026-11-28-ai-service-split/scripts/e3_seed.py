"""P4 隔离栈种子（E3/E4/E9 共用）：真实登录 + 项目 + 共享模型（指向 mock LLM）。

用法（Java 就绪后）：``uv run python e3_seed.py --java http://127.0.0.1:18080``

产物（``target/bench-env/``，git 忽略）：
- ``e3_jwt.txt`` / ``e4_jwt.txt``：**真实登录**得到的 runner JWT；
- ``e3_project.txt`` / ``e4_project.txt``：项目 id；
- ``e3_run.txt``：E4 预建的 run id（worker 执行、SSE 订阅端使用）；
- ``e3_seed.json``：脱敏摘要（用户名、providerId、项目 id；不含任何密钥）。
"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402


def ensure_user(base: str, admin_token: str, username: str, password: str) -> None:
    status, _ = p4_env.http_json(
        base, "/api/v1/admin/test-users", method="POST", token=admin_token,
        body={"username": username, "displayName": username, "password": password},
    )
    if status not in (200, 201, 409):
        raise RuntimeError(f"创建测试用户 {username} 失败 status={status}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="http://127.0.0.1:18080")
    parser.add_argument("--admin-user", default=None)
    parser.add_argument("--admin-password", default=None)
    parser.add_argument("--project-name", default="P4 压测项目")
    args = parser.parse_args()

    env = p4_env.load_env()
    bench = p4_env.bench_dir()

    # 1) local profile 的 LocalDemoUserInitializer 以 ``demo.owner.*`` 建系统管理员
    #    （隔离栈把 DEMO_OWNER_PASSWORD 设为一次性值）；同时保留 admin/admin 兜底。
    admin_user = args.admin_user or "admin"
    admin_password = args.admin_password or "admin"
    try:
        admin_token = p4_env.login(args.java, admin_user, admin_password)
    except RuntimeError:
        admin_user = "p4admin"
        admin_password = env["P4_ADMIN_PASSWORD"]
        admin_token = p4_env.login(args.java, admin_user, admin_password)
    runner_user = env["P4_RUNNER_USER"]
    runner_pass = env["P4_RUNNER_PASSWORD"]
    ensure_user(args.java, admin_token, runner_user, runner_pass)
    runner_token = p4_env.login(args.java, runner_user, runner_pass)

    # 2) runner 建项目（OWNER）。
    status, payload = p4_env.http_json(
        args.java, "/api/v1/projects", method="POST", token=runner_token,
        body={
            "name": f"{args.project_name} {time.strftime('%m%d-%H%M%S')}",
            "description": "P4 隔离压测项目（mock LLM）",
            "type": "INTERNAL_PROJECT",
        },
    )
    if status not in (200, 201):
        raise RuntimeError(f"创建项目失败 status={status}")
    project = p4_env.data_of(payload)
    assert isinstance(project, dict)
    project_id = str(project["id"])

    # 3) 管理员建共享模型（指向 mock LLM），完成准入测试后发布。
    # 幂等：重复执行种子时复用同名 provider（唯一约束 user+name）。
    status, listing = p4_env.http_json(
        args.java, "/api/v1/admin/ai/providers", token=admin_token,
    )
    existing = None
    for item in (p4_env.data_of(listing) or []):
        if isinstance(item, dict) and item.get("name") == "P4-Mock-Chat":
            existing = item
            break
    if existing is not None:
        provider_id = str(existing["id"])
        p4_env.http_json(
            args.java, f"/api/v1/admin/ai/providers/{provider_id}", method="PUT",
            token=admin_token,
            body={
                "name": "P4-Mock-Chat",
                "providerType": "OPENAI_COMPATIBLE",
                "baseUrl": "http://127.0.0.1:19090",
                "apiPath": "/v1/chat/completions",
                "apiKey": "p4-mock-key",
                "modelName": "p4-mock",
                "enabled": True,
                "temperature": 0.1,
                "maxOutputTokens": 512,
                "capabilities": ["CHAT", "STREAMING", "NATIVE_TOOLS", "USAGE"],
                "pricePer1kInput": None,
                "pricePer1kOutput": None,
            },
        )
    else:
        status, payload = p4_env.http_json(
            args.java, "/api/v1/admin/ai/providers", method="POST", token=admin_token,
        body={
            "name": "P4-Mock-Chat",
            "providerType": "OPENAI_COMPATIBLE",
            "baseUrl": "http://127.0.0.1:19090",
            "apiPath": "/v1/chat/completions",
            "apiKey": "p4-mock-key",
            "modelName": "p4-mock",
            "enabled": True,
            "temperature": 0.1,
            "maxOutputTokens": 512,
            "capabilities": ["CHAT", "STREAMING", "NATIVE_TOOLS", "USAGE"],
            "pricePer1kInput": None,
            "pricePer1kOutput": None,
        },
        )
        if status not in (200, 201):
            raise RuntimeError(f"创建供应商失败 status={status}")
        provider = p4_env.data_of(payload)
        assert isinstance(provider, dict)
        provider_id = str(provider["id"])

    status, _ = p4_env.http_json(
        args.java, f"/api/v1/admin/ai/providers/{provider_id}/test",
        method="POST", token=admin_token, body={}, timeout=180,
    )
    if status not in (200, 201):
        raise RuntimeError(f"发布准入测试失败 status={status}")
    status, _ = p4_env.http_json(
        args.java, f"/api/v1/admin/ai/providers/{provider_id}/publish",
        method="POST", token=admin_token, body={},
    )
    if status not in (200, 201):
        raise RuntimeError(f"发布共享模型失败 status={status}")

    # Agent 运行开关是系统配置（DB），隔离库默认 false；打开后才能提交 Agent 会话消息。
    status, config = p4_env.http_json(
        args.java, "/api/v1/admin/config", token=admin_token,
    )
    if status not in (200, 201):
        raise RuntimeError(f"读取系统配置失败 status={status}")
    current = p4_env.data_of(config) or {}
    status, update_payload = p4_env.http_json(
        args.java, "/api/v1/admin/config", method="PUT", token=admin_token,
        body={
            "agentEnabled": True,
            "chatEnabled": True,
            "workerConcurrency": current.get("workerConcurrency") or 2,
            "workerDelayMs": current.get("workerDelayMs") or 1000,
            "scheduleDelayMs": current.get("scheduleDelayMs") or 5000,
            "systemMaintenanceMode": bool(current.get("systemMaintenanceMode")),
            "systemMaintenanceMessage": current.get("systemMaintenanceMessage"),
            "publicRegistrationEnabled": bool(current.get("publicRegistrationEnabled")),
            "defaultChatModel": current.get("defaultChatModel"),
            "defaultAgentModel": current.get("defaultAgentModel"),
            "ragRetrievalThreshold": current.get("ragRetrievalThreshold") or 0.2,
            "ragMaxSources": current.get("ragMaxSources") or 5,
            "expectedVersion": current.get("version") or 0,
        },
    )
    if status not in (200, 201):
        raise RuntimeError(f"开启 Agent 运行失败 status={status}: {update_payload}")

    (bench / "e3_jwt.txt").write_text(runner_token, encoding="utf-8")
    (bench / "e4_jwt.txt").write_text(runner_token, encoding="utf-8")
    (bench / "e3_project.txt").write_text(project_id, encoding="utf-8")
    (bench / "e4_project.txt").write_text(project_id, encoding="utf-8")
    (bench / "e3_seed.json").write_text(
        json.dumps(
            {
                "java": args.java,
                "projectId": project_id,
                "runnerUser": runner_user,
                "adminUser": admin_user,
                "sharedProviderId": provider_id,
                "seededAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            },
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )
    print(json.dumps({"projectId": project_id, "providerId": provider_id},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
