"""E9 种子：真实上传知识库语料 → 等待索引 READY → 建问答会话。

为什么要真实上传：E9 测的是"知识问答首 token 延迟"，必须走真实检索 + 真实 embedding
租借（代际绑定 EMBEDDING），否则测到的是退化路径（无检索结果）而不是目标口径。

产物（``target/bench-env/``，git 忽略）：``e9_jwt.txt`` / ``e9_project.txt`` /
``e9_session.txt`` / ``e9_seed.json``（脱敏摘要）。
"""

from __future__ import annotations

import argparse
import json
import mimetypes
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402

ROOT = p4_env.ROOT
CORPUS = ROOT / "tests" / "fixtures" / "documents" / "p9-rag-generalization-01"


def configure_embedding(base: str, admin_token: str) -> dict:
    """配置系统级 Embedding（Ollama qwen3-embedding:0.6b，1024 维）。

    Agent 知识检索走"代际绑定 EMBEDDING 租借"，必须先在系统级配置好 provider，
    否则检索会退化（E9 会测到无检索结果的路径，不是目标口径）。
    """

    payload = {
        "provider": "OLLAMA",
        "baseUrl": os.environ.get("E9_EMBEDDING_BASE_URL", "http://127.0.0.1:11434"),
        # Ollama 分支在端点策略里强制要求 /v1/embeddings（兼容层），不是 /api/embed。
        "apiPath": os.environ.get("E9_EMBEDDING_PATH", "/v1/embeddings"),
        "apiKey": None,
        "modelName": os.environ.get("E9_EMBEDDING_MODEL", "qwen3-embedding:0.6b"),
        "dimensions": int(os.environ.get("E9_EMBEDDING_DIMENSIONS", "1024")),
        "batchSize": 16,
    }
    status, body = p4_env.http_json(
        base, "/api/v1/admin/embedding-config", method="PUT", token=admin_token,
        body=payload, timeout=120)
    if status not in (200, 201):
        raise RuntimeError(f"配置系统 Embedding 失败 status={status}: {body}")
    status, body = p4_env.http_json(
        base, "/api/v1/admin/embedding-config/test", method="POST",
        token=admin_token, body={}, timeout=180)
    if status not in (200, 201):
        raise RuntimeError(f"Embedding 连通性测试失败 status={status}: {body}")
    # 首次部署没有 ACTIVE/BUILDING generation 时，文档索引会以
    # INDEX_GENERATION_UNAVAILABLE 失败。走官方 reindex 入口让 Python 建 BUILDING
    # generation 并扇出（与生产"切换 Embedding 配置"同一路径，不手工插表）。
    status, body = p4_env.http_json(
        base, "/api/v1/admin/embedding-config/reindex", method="POST",
        token=admin_token, body=payload, timeout=300)
    if status not in (200, 201):
        raise RuntimeError(f"触发索引重建失败 status={status}: {body}")
    return payload


def upload(base: str, token: str, project: str, path: Path) -> str:
    """multipart 上传单个文档，返回 documentId。"""

    boundary = f"----p4e9{uuid.uuid4().hex}"
    mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
    body = bytearray()
    body += f"--{boundary}\r\n".encode()
    body += (f'Content-Disposition: form-data; name="file"; filename="{path.name}"\r\n'
             f"Content-Type: {mime}\r\n\r\n").encode("utf-8")
    body += path.read_bytes()
    body += f"\r\n--{boundary}--\r\n".encode()
    request = urllib.request.Request(
        f"{base}/api/v1/projects/{project}/documents", data=bytes(body), method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}",
                 "Authorization": f"Bearer {token}"})
    with urllib.request.urlopen(request, timeout=120) as response:
        payload = json.loads(response.read().decode())
    return str(p4_env.data_of(payload)["id"])


def document_status(base: str, token: str, project: str, document: str) -> str:
    status, payload = p4_env.http_json(
        base, f"/api/v1/projects/{project}/documents/{document}", token=token)
    if status >= 300:
        return f"HTTP_{status}"
    return str(p4_env.data_of(payload).get("status"))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--java", default="http://127.0.0.1:18080")
    parser.add_argument("--max-documents", type=int, default=8,
                        help="上传语料篇数（默认 8，覆盖 A/B/C 三组主题）")
    parser.add_argument("--timeout", type=float, default=900.0)
    args = parser.parse_args()

    env = p4_env.load_env()
    bench = p4_env.bench_dir()
    admin_user = "p4admin"
    admin_token = p4_env.login(args.java, admin_user, env["P4_ADMIN_PASSWORD"])
    embedding = configure_embedding(args.java, admin_token)
    print(f"embedding configured: {embedding['provider']}/{embedding['modelName']} "
          f"{embedding['dimensions']}d")
    token = p4_env.login(args.java, env["P4_RUNNER_USER"], env["P4_RUNNER_PASSWORD"])

    status, payload = p4_env.http_json(
        args.java, "/api/v1/projects", method="POST", token=token,
        body={"name": f"P4 E9 知识问答压测 {time.strftime('%m%d-%H%M%S')}",
              "description": "P4 E9 TTFT（真实语料 + 真实 embedding）",
              "type": "INTERNAL_PROJECT"})
    if status not in (200, 201):
        raise RuntimeError(f"创建项目失败 status={status}")
    project = str(p4_env.data_of(payload)["id"])

    files = sorted(path for path in CORPUS.glob("*.md") if path.name[:1] in "ABC")
    files = files[: args.max_documents]
    if not files:
        raise RuntimeError(f"语料目录为空：{CORPUS}")
    documents = {path.name: upload(args.java, token, project, path) for path in files}
    print(f"uploaded {len(documents)} documents")

    deadline = time.time() + args.timeout
    pending = dict(documents)
    while pending and time.time() < deadline:
        for name, document in list(pending.items()):
            state = document_status(args.java, token, project, document)
            if state == "READY":
                pending.pop(name)
            elif state in {"FAILED", "ERROR"}:
                raise RuntimeError(f"索引失败：{name} state={state}")
        if pending:
            time.sleep(3)
    if pending:
        raise RuntimeError(f"索引未在 {args.timeout}s 内 READY：{sorted(pending)}")

    status, payload = p4_env.http_json(
        args.java, f"/api/v1/projects/{project}/knowledge/sessions", method="POST",
        token=token, body={"title": f"E9-{time.strftime('%H%M%S')}"})
    if status not in (200, 201):
        raise RuntimeError(f"创建问答会话失败 status={status}")
    session = str(p4_env.data_of(payload)["id"])

    (bench / "e9_jwt.txt").write_text(token, encoding="utf-8")
    (bench / "e9_project.txt").write_text(project, encoding="utf-8")
    (bench / "e9_session.txt").write_text(session, encoding="utf-8")
    (bench / "e9_seed.json").write_text(json.dumps({
        "projectId": project,
        "sessionId": session,
        "documents": len(documents),
        "corpus": str(CORPUS.relative_to(ROOT)),
        "embedding": {
            "provider": embedding["provider"],
            "model": embedding["modelName"],
            "dimensions": embedding["dimensions"],
        },
    }, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"projectId": project, "sessionId": session,
                      "documents": len(documents)}, ensure_ascii=False))


if __name__ == "__main__":
    main()
