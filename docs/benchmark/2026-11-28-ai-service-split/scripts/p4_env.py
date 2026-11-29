"""P4 压测隔离栈公共工具（E3/E4/E9 共用）。

职责：
- 生成/读取一次性隔离环境（PG/Redis/MinIO 密码、Ed25519 密钥、JWT/模型主密钥），
  全部落在 ``target/bench-env/``（git 忽略），不触碰仓库根 ``.env``；
- 通过**真实登录**取得测试 JWT（``POST /api/v1/auth/login``），不再手工铸 JWT；
- 提供 ``psql``（docker exec）与 HTTP 帮助函数，避免依赖宿主机 psql 客户端。

设计约束（仓库 AGENTS.md §9）：临时日志/密钥只进 ``target/``；报告中只登记路径与 SHA-256，
不复制任何密钥明文。
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import secrets
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
BENCH_DIR = ROOT / "target" / "bench-env"


def bench_dir() -> Path:
    BENCH_DIR.mkdir(parents=True, exist_ok=True)
    return BENCH_DIR


def env_file() -> Path:
    return bench_dir() / "p4.env"


def _random(n: int = 24) -> str:
    return secrets.token_urlsafe(n)


def _ed25519_pair() -> tuple[str, str]:
    """生成 Ed25519 密钥对（PKCS#8 私钥 / SPKI 公钥，base64 DER）。"""
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ed25519

    key = ed25519.Ed25519PrivateKey.generate()
    private_der = key.private_bytes(
        serialization.Encoding.DER,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    public_der = key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return base64.b64encode(private_der).decode(), base64.b64encode(public_der).decode()


def load_env(regenerate: bool = False) -> dict[str, str]:
    """读取（或首次生成）隔离栈环境变量。"""
    path = env_file()
    if path.exists() and not regenerate:
        values: dict[str, str] = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
        return values

    private_b64, public_b64 = _ed25519_pair()
    values = {
        "POSTGRES_PASSWORD": _random(),
        "APP_DB_PASSWORD": _random(),
        "AI_WORKER_DB_PASSWORD": _random(),
        "REDIS_PASSWORD": _random(),
        "MINIO_ROOT_USER": "p4bench",
        "MINIO_ROOT_PASSWORD": _random(),
        "MODEL_CONFIG_MASTER_KEY": _random(32),
        "JWT_SECRET": _random(40),
        "INTERNAL_AI_ED25519_KID": "k1",
        "INTERNAL_AI_ED25519_PRIVATE_KEY": private_b64,
        "INTERNAL_AI_ED25519_PUBLIC_KEYS": f"k1={public_b64}",
        "P4_ADMIN_USER": "p4admin",
        "P4_ADMIN_PASSWORD": _random(18),
        "P4_RUNNER_USER": "p4runner",
        "P4_RUNNER_PASSWORD": _random(18),
    }
    path.write_text(
        "\n".join(f"{key}={value}" for key, value in values.items()) + "\n",
        encoding="utf-8",
    )
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass
    return values


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def http_json(
    base: str,
    path: str,
    *,
    method: str = "GET",
    body: dict | None = None,
    token: str | None = None,
    origin: str | None = None,
    timeout: float = 60.0,
) -> tuple[int, object]:
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if origin:
        # 认证端点校验 Origin/Referer（防 CSRF）；压测脚本用隔离栈放行的来源。
        headers["Origin"] = origin
        headers["Referer"] = origin + "/"
    request = urllib.request.Request(base + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode()
            return response.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as error:
        raw = error.read().decode()
        try:
            return error.code, (json.loads(raw) if raw else {})
        except json.JSONDecodeError:
            return error.code, raw


def data_of(payload: object) -> object:
    if isinstance(payload, dict) and "data" in payload:
        return payload["data"]
    return payload


def wait_http(url: str, timeout: float = 180.0, expect: int = 200) -> None:
    deadline = time.time() + timeout
    last = "no-attempt"
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=3) as response:
                if response.status == expect:
                    return
                last = f"status={response.status}"
        except urllib.error.HTTPError as error:
            if error.code == expect:
                return
            last = f"status={error.code}"
        except Exception as error:  # noqa: BLE001 - 就绪轮询需要吞掉所有连接错误
            last = type(error).__name__
        time.sleep(1)
    raise RuntimeError(f"等待 {url} 超时（{last}）")


def login(base: str, username: str, password: str) -> str:
    status, payload = http_json(
        base,
        "/api/v1/auth/login",
        method="POST",
        body={"username": username, "password": password},
        origin=os.environ.get("P4_AUTH_ORIGIN", "http://localhost:5173"),
    )
    if status not in (200, 201):
        raise RuntimeError(f"登录失败 status={status}")
    data = data_of(payload)
    if not isinstance(data, dict) or not data.get("accessToken"):
        raise RuntimeError("登录响应缺少 accessToken")
    return str(data["accessToken"])


def psql(
    container: str,
    sql: str,
    *,
    database: str = "ai_collab",
    user: str = "postgres",
) -> list[list[str]]:
    """经 docker exec 执行只读 SQL（``-At -F '|'``），返回行列表。"""
    command = [
        "docker", "exec", container,
        "psql", "-U", user, "-d", database, "-At", "-F", "|", "-v", "ON_ERROR_STOP=1",
        "-c", sql,
    ]
    # 必须显式 UTF-8：Windows 默认按 GBK 解码 psql 输出，遇到中文正文会抛
    # UnicodeDecodeError 并让调用方拿到 None（E9/Agent 检索取证实测踩到）。
    result = subprocess.run(command, capture_output=True, text=True, timeout=120,
                            encoding="utf-8", errors="replace")
    if result.returncode != 0:
        raise RuntimeError(f"psql 失败: {result.stderr.strip()[:400]}")
    return [line.split("|") for line in result.stdout.splitlines() if line]


def main() -> None:
    """CLI：``python p4_env.py`` 生成/打印脱敏后的隔离环境摘要（不输出任何密钥值）。"""
    import argparse

    parser = argparse.ArgumentParser()
    parser.add_argument("--regenerate", action="store_true")
    args = parser.parse_args()
    values = load_env(regenerate=args.regenerate)
    print(json.dumps(
        {
            "envFile": str(env_file()),
            "keys": sorted(values),
            "runnerUser": values.get("P4_RUNNER_USER"),
            "adminUser": "admin",
        },
        ensure_ascii=False,
        indent=2,
    ))


if __name__ == "__main__":
    main()
