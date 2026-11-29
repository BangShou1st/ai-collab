"""Windows 本地开发启动器：SelectorEventLoop（psycopg async 不支持 Proactor）。

用法：uv run python run_worker_selector.py
"""

import asyncio
import os
import sys

if sys.platform == "win32":
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

import uvicorn

config = uvicorn.Config(
    "ai_collab_worker.main:app",
    host=os.environ.get("AI_WORKER_HOST", "127.0.0.1"),
    port=int(os.environ.get("AI_WORKER_PORT", "9100")),
    loop="asyncio",
)
server = uvicorn.Server(config)


async def _serve() -> None:
    await server.serve()


if sys.platform == "win32":
    asyncio.run(_serve(), loop_factory=asyncio.SelectorEventLoop)
else:
    asyncio.run(_serve())
