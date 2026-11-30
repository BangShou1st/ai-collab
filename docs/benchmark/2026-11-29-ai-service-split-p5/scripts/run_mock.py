from __future__ import annotations

import os
import sys
from pathlib import Path

import uvicorn

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    uvicorn.run(
        "p5_mock_llm:app",
        host="127.0.0.1",
        port=int(os.environ.get("P5_MOCK_PORT", "19090")),
        log_level="warning",
    )
