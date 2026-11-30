"""P5 隔离栈一次性环境（PG/Redis/MinIO/Ed25519/JWT/管理员）。"""

from __future__ import annotations

import base64
import secrets
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519

ROOT = Path(__file__).resolve().parents[4]
BENCH = ROOT / "target" / "p5-bench-env"
ENV_FILE = BENCH / "p5.env"


def _random(n: int = 24) -> str:
    return secrets.token_urlsafe(n)


def _ed25519_pair() -> tuple[str, str]:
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
    return (
        base64.b64encode(private_der).decode(),
        base64.b64encode(public_der).decode(),
    )


def main() -> None:
    BENCH.mkdir(parents=True, exist_ok=True)
    if ENV_FILE.exists():
        print(ENV_FILE)
        return
    private_b64, public_b64 = _ed25519_pair()
    values = {
        "POSTGRES_PASSWORD": _random(),
        "APP_DB_PASSWORD": _random(),
        "AI_WORKER_DB_PASSWORD": _random(),
        "REDIS_PASSWORD": _random(),
        "MINIO_ROOT_USER": "p5bench",
        "MINIO_ROOT_PASSWORD": _random(),
        "MODEL_CONFIG_MASTER_KEY": _random(32),
        "JWT_SECRET": _random(40),
        "INTERNAL_AI_ED25519_KID": "k1",
        "INTERNAL_AI_ED25519_PRIVATE_KEY": private_b64,
        "INTERNAL_AI_ED25519_PUBLIC_KEYS": f"k1={public_b64}",
        "P5_ADMIN_USER": "p5admin",
        "P5_ADMIN_PASSWORD": _random(18),
        "P5_RUNNER_USER": "p5runner",
        "P5_RUNNER_PASSWORD": _random(18),
        "P5_OUTSIDER_USER": "p5outsider",
        "P5_OUTSIDER_PASSWORD": _random(18),
    }
    ENV_FILE.write_text(
        "\n".join(f"{key}={value}" for key, value in values.items()) + "\n",
        encoding="utf-8",
    )
    print(ENV_FILE)


if __name__ == "__main__":
    main()
