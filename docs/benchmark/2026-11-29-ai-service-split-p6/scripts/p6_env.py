"""P6 协作能力压测隔离栈公共工具（E5/E6/E7/E8 共用）。

职责：
- 生成一次性隔离环境（PG/Redis/MinIO 密码、JWT/模型主密钥、Ed25519 密钥），
  全部落在 ``target/p6-bench-env/``（git 忽略），不触碰仓库根 ``.env``；
- 通过**真实登录**取得测试 JWT；
- 提供 ``psql``（docker exec）与 HTTP 帮助函数。

设计约束（仓库 AGENTS.md §9）：临时日志/密钥只进 ``target/``；报告中只登记路径与 SHA-256，
不复制任何密钥明文。
"""

from __future__ import annotations

import base64
import json
import os
import secrets
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
BENCH_DIR = ROOT / "target" / "p6-bench-env"

# 隔离栈端口（与 P4/P5 隔离栈并存，互不冲突）
PG_PORT = 27432
REDIS_PORT = 27439
MINIO_PORT = 29300
MINIO_CONSOLE_PORT = 29301
NAMESRV_PORT = 39880
BROKER_PORT = 40920
JAVA_A_PORT = 18094
JAVA_A_MGMT_PORT = 18095
JAVA_B_PORT = 18096
JAVA_B_MGMT_PORT = 18097
WORKER_PORT = 19104
MOCK_PORT = 19094
FRONTEND_PORT = 5174
SENSITIVE_FIELDS = {
    "accessToken",
    "admin",
    "apiKey",
    "authorization",
    "jwtSecret",
    "memberToken",
    "modelConfigMasterKey",
    "password",
    "privateKey",
    "publicKey",
    "redisPassword",
    "secretKey",
    "token",
}


def bench_dir() -> Path:
    BENCH_DIR.mkdir(parents=True, exist_ok=True)
    return BENCH_DIR


def env_file() -> Path:
    return bench_dir() / "p6.env"


def _random(n: int = 24) -> str:
    return secrets.token_urlsafe(n)


def _ed25519_pair() -> tuple[str, str]:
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
        "MINIO_ROOT_USER": "p6bench",
        "MINIO_ROOT_PASSWORD": _random(),
        "MODEL_CONFIG_MASTER_KEY": _random(32),
        "JWT_SECRET": _random(40),
        "INTERNAL_AI_ED25519_KID": "k1",
        "INTERNAL_AI_ED25519_PRIVATE_KEY": private_b64,
        "INTERNAL_AI_ED25519_PUBLIC_KEYS": f"k1={public_b64}",
        "P6_ADMIN_USER": "p6admin",
        "P6_ADMIN_PASSWORD": _random(18),
        "P6_RUNNER_USER": "p6runner",
        "P6_RUNNER_PASSWORD": _random(18),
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
    import hashlib

    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def redact_payload(value: object, key: str | None = None) -> object:
    """递归脱敏可归档 JSON；字段名按大小写无关匹配并做 token 类兜底。"""
    if isinstance(value, dict):
        redacted: dict[str, object] = {}
        for name, item in value.items():
            normalized = name.lower()
            sensitive = (
                normalized in {field.lower() for field in SENSITIVE_FIELDS}
                or normalized.endswith(("token", "secret", "password", "apikey"))
            )
            redacted[name] = "[REDACTED]" if sensitive else redact_payload(item, name)
        return redacted
    if isinstance(value, list):
        return [redact_payload(item, key) for item in value]
    return value


def http_json(
    base: str,
    path: str,
    *,
    method: str = "GET",
    body: dict | None = None,
    token: str | None = None,
    origin: str | None = None,
    timeout: float = 60.0,
    raw_body: bytes | None = None,
    content_type: str | None = None,
) -> tuple[int, object]:
    data = raw_body if raw_body is not None else (json.dumps(body).encode() if body is not None else None)
    headers: dict[str, str] = {}
    if content_type:
        headers["Content-Type"] = content_type
    elif body is not None:
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if origin:
        headers["Origin"] = origin
        headers["Referer"] = origin + "/"
    request = urllib.request.Request(base + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            text = response.read().decode()
            return response.status, (json.loads(text) if text else {})
    except urllib.error.HTTPError as error:
        text = error.read().decode()
        try:
            return error.code, (json.loads(text) if text else {})
        except json.JSONDecodeError:
            return error.code, text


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
        origin=os.environ.get("P6_AUTH_ORIGIN", "http://localhost:5173"),
    )
    if status not in (200, 201):
        raise RuntimeError(f"登录失败 status={status} payload={payload}")
    data = data_of(payload)
    if not isinstance(data, dict) or not data.get("accessToken"):
        raise RuntimeError("登录响应缺少 accessToken")
    return str(data["accessToken"])


def psql(
    sql: str,
    *,
    container: str = "p6-postgres",
    database: str = "ai_collab",
    user: str = "postgres",
) -> list[list[str]]:
    """经 docker exec 执行 SQL，返回以 ``|`` 分隔的行列表。"""
    command = [
        "docker", "exec", container,
        "psql", "-U", user, "-d", database, "-At", "-F", "|", "-v", "ON_ERROR_STOP=1",
        "-c", sql,
    ]
    result = subprocess.run(command, capture_output=True, text=True, timeout=120,
                            encoding="utf-8", errors="replace")
    if result.returncode != 0:
        raise RuntimeError(f"psql 失败: {result.stderr.strip()[:400]}")
    return [line.split("|") for line in result.stdout.splitlines() if line]


def main() -> None:
    import argparse

    parser = argparse.ArgumentParser()
    parser.add_argument("--regenerate", action="store_true")
    args = parser.parse_args()
    values = load_env(regenerate=args.regenerate)
    print(json.dumps(
        {
            "envFile": str(env_file()),
            "keys": sorted(values),
            "ports": {
                "postgres": PG_PORT,
                "redis": REDIS_PORT,
                "minio": MINIO_PORT,
                "namesrv": NAMESRV_PORT,
                "broker": BROKER_PORT,
                "javaA": JAVA_A_PORT,
                "javaB": JAVA_B_PORT,
                "worker": WORKER_PORT,
            },
            "adminUser": values.get("P6_ADMIN_USER"),
        },
        ensure_ascii=False,
        indent=2,
    ))


if __name__ == "__main__":
    main()
