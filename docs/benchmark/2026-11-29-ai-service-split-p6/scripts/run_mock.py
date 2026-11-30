"""P6 复用 P5 的确定性 mock LLM（同一份实现，避免重复维护）。"""

from __future__ import annotations

import os
import sys
from pathlib import Path

import uvicorn

P5_SCRIPTS = Path(__file__).resolve().parents[2] / "2026-11-29-ai-service-split-p5" / "scripts"

if __name__ == "__main__":
    sys.path.insert(0, str(P5_SCRIPTS))
    uvicorn.run(
        "p5_mock_llm:app",
        host="127.0.0.1",
        port=int(os.environ.get("P5_MOCK_PORT", "19094")),
        log_level="warning",
    )