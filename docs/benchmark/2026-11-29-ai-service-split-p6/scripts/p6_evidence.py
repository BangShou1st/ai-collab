"""P6 验收证据归档：把实测结果 JSON 复制到证据目录并登记 SHA-256。

输出目录：``docs/acceptance-evidence/2026-11-29/p6-redis-collaboration/``
（只放文本报告与脱敏数据；截图/录屏等二进制证据不入库）。
"""

from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p6_env as env  # noqa: E402

ROOT = Path(__file__).resolve().parents[4]
EVIDENCE = ROOT / "docs" / "acceptance-evidence" / "2026-11-29" / "p6-redis-collaboration"
RESULTS = env.bench_dir() / "results"


def main() -> None:
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    copied: list[dict] = []
    for name in ("e5", "e6", "e7", "e8"):
        source = RESULTS / f"{name}.json"
        if not source.exists():
            continue
        target = EVIDENCE / f"{name}-results.json"
        payload = json.loads(source.read_text(encoding="utf-8"))
        redacted = env.redact_payload(payload)
        target.write_text(
            json.dumps(redacted, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        copied.append({
            "file": target.name,
            "sha256": env.sha256_file(target),
            "bytes": target.stat().st_size,
        })
    manifest = {
        "taskId": "p6-redis-collaboration",
        "date": "2026-11-29",
        "redaction": {
            "excluded": ["seed-results.json"],
            "reason": "seed 原件包含测试登录令牌；外置归档也只保留脱敏 E5-E8",
            "fields": sorted(env.SENSITIVE_FIELDS),
        },
        "artifacts": copied,
    }
    (EVIDENCE / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(manifest, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
