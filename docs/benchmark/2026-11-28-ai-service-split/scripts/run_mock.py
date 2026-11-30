"""启动 P4 压测 mock LLM（19090），供隔离栈与 E3/E4 使用。

用法：``uv run python run_mock.py``（工作目录 ``ai-collab-ai-worker``）。
环境变量与 ``e3_mock_llm`` 一致（E3_MOCK_* / E4_MOCK_*）。

注意：不要用 ``uv run uvicorn ...`` 启动。uv 会再派生一个 python 子进程，
kill 包装进程后端口仍被真实解释器占用，下一轮会静默连到旧配置的 mock
（E3 实测表现为工具参数仍是上一轮的，整轮直接 TOOL_OUTCOME_UNKNOWN）。
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

import uvicorn

if __name__ == "__main__":
    # 以当前解释器直接运行，进程即服务本体（无中间包装层）。
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    # 不开 reload：E3 崩溃注入要求 mock 进程可被确定性拉起/结束，reload 会派生子进程
    # 让"进程已退出"与"端口仍监听"不一致，进而污染恢复时序。
    uvicorn.run(
        "e3_mock_llm:app",
        host="127.0.0.1",
        port=int(os.environ.get("P4_MOCK_PORT", "19090")),
        log_level="warning",
    )
