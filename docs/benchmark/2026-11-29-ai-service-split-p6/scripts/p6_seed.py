"""P6 隔离栈种子：管理员登录、Embedding 供应商、E5 项目、E7 的 50 人项目。

只创建验收所需的数据，不改仓库根 ``.env``；结果写入 ``target/p6-bench-env/results/seed.json``。
"""

from __future__ import annotations

import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p6_env as env  # noqa: E402

BASE_A = f"http://127.0.0.1:{env.JAVA_A_PORT}"
BASE_B = f"http://127.0.0.1:{env.JAVA_B_PORT}"


def results_dir() -> Path:
    path = env.bench_dir() / "results"
    path.mkdir(parents=True, exist_ok=True)
    return path


def write_result(name: str, payload: dict) -> None:
    path = results_dir() / name
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[p6_seed] wrote {path}")


def main() -> None:
    cfg = env.load_env()
    admin = env.login(BASE_A, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])

    # 1) Embedding 供应商（本机 Ollama，真实向量化）。
    #    索引 Embedding 必须是 1024 维（Java 侧 SystemEmbeddingService.reindex 的硬约束），
    #    因此用 qwen3-embedding:0.6b 而不是 768 维的 nomic-embed-text。
    #    走 reindex 通道：它会保存候选配置并派发 REINDEX_GENERATION，
    #    由 worker 建出与该指纹匹配的索引代（普通 update 不会建代，文档会停在 INDEXING）。
    embedding_body = {
        "provider": "OLLAMA",
        "baseUrl": "http://127.0.0.1:11434",
        "apiPath": "/v1/embeddings",
        "apiKey": "",
        "modelName": "qwen3-embedding:0.6b",
        "dimensions": 1024,
        "batchSize": 16,
    }
    status, payload = env.http_json(
        BASE_A, "/api/v1/admin/embedding-config/reindex", method="POST", token=admin,
        body=embedding_body,
    )
    print(f"[p6_seed] embedding-reindex status={status} {payload}")
    if status not in (200, 201):
        raise SystemExit("Embedding 供应商重建索引通道调用失败")

    # 2) E5 项目（文档索引）
    status, payload = env.http_json(
        BASE_A, "/api/v1/projects", method="POST", token=admin,
        body={"name": "P6-E5-文档索引", "type": "OTHER", "description": "E5 压测项目"},
    )
    if status not in (200, 201):
        raise SystemExit(f"创建 E5 项目失败 status={status} {payload}")
    e5_project = str(env.data_of(payload)["id"])

    # 3) E7 项目（50 人）
    status, payload = env.http_json(
        BASE_A, "/api/v1/projects", method="POST", token=admin,
        body={"name": "P6-E7-五十人项目", "type": "OTHER", "description": "E7 压测项目"},
    )
    if status not in (200, 201):
        raise SystemExit(f"创建 E7 项目失败 status={status} {payload}")
    e7_project = str(env.data_of(payload)["id"])

    # 4) 50 个成员（管理接口建用户 + 直接写 project_member，避免走邀请流程）。
    #    脚本可重复执行：已存在的同名用户直接复用。
    status, payload = env.http_json(BASE_A, "/api/v1/admin/users", token=admin)
    existing_users = {}
    if status == 200 and isinstance(env.data_of(payload), list):
        for item in env.data_of(payload):
            existing_users[str(item.get("username"))] = str(item.get("id"))
    member_ids: list[str] = []
    for index in range(50):
        username = f"p6member{index:02d}"
        if username in existing_users:
            member_ids.append(existing_users[username])
            continue
        status, payload = env.http_json(
            BASE_A, "/api/v1/admin/test-users", method="POST", token=admin,
            body={"username": username, "displayName": f"成员{index:02d}",
                  "password": cfg["P6_RUNNER_PASSWORD"]},
        )
        if status not in (200, 201):
            raise SystemExit(f"创建成员失败 status={status} {payload}")
        member_ids.append(str(env.data_of(payload)["userId"]))

    for user_id in member_ids:
        env.psql(
            f"insert into project_member(project_id, user_id, role) "
            f"values ('{e7_project}', '{user_id}', 'MEMBER') on conflict do nothing;"
        )

    # 5) 记录一个成员的登录令牌（E7 收件箱读 P99 用）
    member_token = env.login(BASE_A, "p6member00", cfg["P6_RUNNER_PASSWORD"])

    write_result("seed.json", {
        "admin": admin,
        "memberToken": member_token,
        "e5ProjectId": e5_project,
        "e7ProjectId": e7_project,
        "memberUserIds": member_ids,
        "baseA": BASE_A,
        "baseB": BASE_B,
        "createdAt": time.time(),
    })
    print(f"[p6_seed] e5Project={e5_project} e7Project={e7_project} members={len(member_ids)}")


if __name__ == "__main__":
    main()