"""P5 隔离栈种子：真实登录、项目、共享模型、只读文档与 Agent seedEvidence。"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[4]
BENCH = ROOT / "target" / "p5-bench-env"


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    for line in (BENCH / "p5.env").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
    return values


def http_json(base: str, path: str, *, method: str = "GET",
              body: dict[str, Any] | None = None, token: str | None = None,
              origin: str | None = None, timeout: float = 120.0) -> tuple[int, Any]:
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if origin:
        headers["Origin"] = origin
        headers["Referer"] = origin + "/"
    request = urllib.request.Request(base + path, data=data, method=method,
                                     headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode()
            return response.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        try:
            return exc.code, json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            return exc.code, raw


def data_of(payload: Any) -> Any:
    return payload.get("data") if isinstance(payload, dict) and "data" in payload else payload


def login(base: str, username: str, password: str) -> str:
    status, payload = http_json(
        base, "/api/v1/auth/login", method="POST",
        body={"username": username, "password": password},
        origin="http://localhost:5173",
    )
    if status not in (200, 201):
        raise RuntimeError(f"login failed user={username} status={status}")
    data = data_of(payload)
    if not isinstance(data, dict) or not data.get("accessToken"):
        raise RuntimeError("login response missing accessToken")
    return str(data["accessToken"])


def ensure_user(base: str, admin_token: str, username: str, password: str) -> None:
    status, _ = http_json(
        base, "/api/v1/admin/test-users", method="POST", token=admin_token,
        body={"username": username, "displayName": username, "password": password},
    )
    if status not in (200, 201, 409):
        raise RuntimeError(f"create user failed user={username} status={status}")


def psql(sql: str) -> None:
    result = subprocess.run(
        ["docker", "exec", "p5-postgres", "psql", "-U", "postgres",
         "-d", "ai_collab", "-v", "ON_ERROR_STOP=1", "-c", sql],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
        timeout=120,
    )
    if result.returncode != 0:
        raise RuntimeError(result.stderr[:1000])


def seed_document(project_id: str, user_id: str) -> dict[str, Any]:
    document_id = uuid.uuid4()
    snapshot_id = uuid.uuid4()
    chunk_id = uuid.uuid4()
    content = "发布规范：上线前必须完成回滚演练，并记录验收人和回滚耗时。"
    content_hash = hashlib.sha256(content.encode()).hexdigest()
    psql(f"""
        INSERT INTO project_document
          (id,project_id,display_name,original_filename,mime_type,size_bytes,
           object_key,status,parser_type,chunk_count,uploaded_by,indexed_at)
        VALUES
          ('{document_id}','{project_id}','P5 发布规范.md','P5 发布规范.md',
           'text/markdown',{len(content.encode())},'p5/{document_id}/spec.md',
           'READY','TIKA',1,'{user_id}',now());
        INSERT INTO document_body
          (document_id,snapshot_id,original_content_hash,parse_version)
        VALUES ('{document_id}','{snapshot_id}','{content_hash}','p5-seed');
        INSERT INTO document_body_chunk
          (id,document_id,chunk_no,heading,content,content_hash,metadata)
        VALUES ('{chunk_id}','{document_id}',0,'发布要求','{content}',
                '{content_hash}','{{}}'::jsonb);
    """)
    return {
        "documentId": str(document_id),
        "chunkNo": 0,
        "contentHash": content_hash,
        "bodySnapshotId": str(snapshot_id),
        "similarity": 0.99,
        "origin": "P5_E2E_SEED",
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="http://127.0.0.1:18082")
    parser.add_argument("--skip-document", action="store_true")
    args = parser.parse_args()
    env = load_env()
    BENCH.mkdir(parents=True, exist_ok=True)

    admin = login(args.java, env["P5_ADMIN_USER"], env["P5_ADMIN_PASSWORD"])
    runner_user = env["P5_RUNNER_USER"]
    runner_pass = env["P5_RUNNER_PASSWORD"]
    outsider_user = env["P5_OUTSIDER_USER"]
    outsider_pass = env["P5_OUTSIDER_PASSWORD"]
    ensure_user(args.java, admin, runner_user, runner_pass)
    ensure_user(args.java, admin, outsider_user, outsider_pass)
    runner = login(args.java, runner_user, runner_pass)
    outsider = login(args.java, outsider_user, outsider_pass)

    status, payload = http_json(
        args.java, "/api/v1/projects", method="POST", token=runner,
        body={"name": f"P5 规划验收 {time.strftime('%m%d-%H%M%S')}",
              "description": "P5 isolated E2E", "type": "INTERNAL_PROJECT"},
    )
    if status not in (200, 201):
        raise RuntimeError(f"create project failed status={status}")
    project = data_of(payload)
    assert isinstance(project, dict)
    project_id = str(project["id"])

    status, me = http_json(args.java, "/api/v1/auth/me", token=runner)
    if status not in (200, 201):
        raise RuntimeError(f"read current user failed status={status}")
    runner_id = str(data_of(me)["id"])

    status, provider_payload = http_json(
        args.java, "/api/v1/admin/ai/providers", method="POST", token=admin,
        body={
            "name": "P5-Mock-Chat",
            "providerType": "OPENAI_COMPATIBLE",
            "baseUrl": "http://127.0.0.1:19092",
            "apiPath": "/v1/chat/completions",
            "apiKey": "p5-mock-key",
            "modelName": "p5-mock",
            "enabled": True,
            "temperature": 0.1,
            "maxOutputTokens": 2048,
            "capabilities": ["CHAT", "STREAMING", "NATIVE_TOOLS", "USAGE"],
            "pricePer1kInput": None,
            "pricePer1kOutput": None,
        },
    )
    if status not in (200, 201):
        raise RuntimeError(f"create provider failed status={status}: {provider_payload}")
    provider = data_of(provider_payload)
    assert isinstance(provider, dict)
    provider_id = str(provider["id"])
    status, _ = http_json(
        args.java, f"/api/v1/admin/ai/providers/{provider_id}/test",
        method="POST", token=admin, body={},
    )
    if status not in (200, 201):
        raise RuntimeError(f"provider test failed status={status}")
    status, _ = http_json(
        args.java, f"/api/v1/admin/ai/providers/{provider_id}/publish",
        method="POST", token=admin, body={},
    )
    if status not in (200, 201):
        raise RuntimeError(f"provider publish failed status={status}")

    status, config = http_json(args.java, "/api/v1/admin/config", token=admin)
    current = data_of(config) or {}
    status, _ = http_json(
        args.java, "/api/v1/admin/config", method="PUT", token=admin,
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
            "ragRetrievalThreshold": 0.2,
            "ragMaxSources": 8,
            "expectedVersion": current.get("version") or 0,
        },
    )
    if status not in (200, 201):
        raise RuntimeError(f"enable agent/chat failed status={status}")

    seed = None if args.skip_document else seed_document(project_id, runner_id)
    if seed:
        status, _ = http_json(
            "http://127.0.0.1:19092", "/control/agent-start", method="POST",
            body={"enabled": True},
        )
        http_json("http://127.0.0.1:19092", "/control/agent-seed", method="POST",
                  body=seed)

    (BENCH / "runner_jwt.txt").write_text(runner, encoding="utf-8")
    (BENCH / "outsider_jwt.txt").write_text(outsider, encoding="utf-8")
    (BENCH / "p5_seed.json").write_text(
        json.dumps({
            "java": args.java,
            "projectId": project_id,
            "runnerUserId": runner_id,
            "runnerUser": runner_user,
            "outsiderUser": outsider_user,
            "providerId": provider_id,
            "seed": seed,
        }, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(json.dumps({"projectId": project_id, "providerId": provider_id,
                      "documentId": seed["documentId"] if seed else None},
                     ensure_ascii=False))


if __name__ == "__main__":
    main()
