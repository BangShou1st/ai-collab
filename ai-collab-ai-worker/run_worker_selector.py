"""Windows 本地开发启动器：SelectorEventLoop（psycopg async 不支持 Proactor）。

用法：uv run python run_worker_selector.py
"""
import asyncio
import sys

if sys.platform == "win32":
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

import uvicorn

uvicorn.run("ai_collab_worker.main:app", host="127.0.0.1", port=9100, loop="asyncio")
