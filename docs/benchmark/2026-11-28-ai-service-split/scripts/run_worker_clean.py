"""P4 压测 worker 启动器：清理禁入环境变量 + Windows SelectorEventLoop。

为什么需要：
- worker 拒绝继承宿主机无关的 ``*_API_KEY`` / ``POSTGRES_*`` / ``JWT_SECRET*``（P0 红线），
  而压测机常常已经导出了这些变量，因此必须先清洗再启动；
- Windows 上 psycopg async 不支持默认的 ProactorEventLoop，必须显式用 SelectorEventLoop。

仅隔离压测使用，不参与生产部署（生产由容器环境变量注入并由 uvicorn 启动）。
"""

from __future__ import annotations

import asyncio
import os
import selectors
import sys

if sys.platform == "win32":
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

#: 允许进入 worker 的 ``AI_WORKER_*`` 变量（其余一律删除）。
ALLOWED_WORKER_VARS = frozenset({
    "AI_WORKER_DB_PASSWORD",
    "AI_WORKER_ED25519_PUBLIC_KEYS",
    "AI_WORKER_ID",
    "AI_WORKER_PROMPTS_DIR",
    "AI_WORKER_LOG_LEVEL",
    "AI_WORKER_ROLE",
    "AI_WORKER_HOST",
    "AI_WORKER_PORT",
    # 压测专用：事件攒批间隔（E3 需要更小的窗口来注入崩溃）。
    "AI_WORKER_AGENT_EVENT_FLUSH_INTERVAL_MS",
})


def sanitize_environment() -> None:
    """删除宿主机可能泄漏的凭据类变量（只按名字判断，不读取值）。"""

    for key in list(os.environ):
        upper = key.upper()
        if (
            upper.startswith("POSTGRES_")
            or upper.startswith("JWT_SECRET")
            or upper.endswith("_API_KEY")
            or (upper.startswith("AI_WORKER_") and upper not in ALLOWED_WORKER_VARS)
        ):
            os.environ.pop(key, None)


def main() -> None:
    sanitize_environment()

    import uvicorn  # noqa: PLC0415 - 必须在环境清洗之后导入

    host = os.environ.get("AI_WORKER_HOST", "127.0.0.1")
    port = int(os.environ.get("AI_WORKER_PORT", "19100"))
    config = uvicorn.Config(
        "ai_collab_worker.main:app", host=host, port=port, loop="asyncio"
    )
    server = uvicorn.Server(config)

    # 显式用 SelectorEventLoop 承载服务，不依赖 uvicorn 内部的 asyncio.run 选择。
    loop = asyncio.SelectorEventLoop(selectors.SelectSelector())
    asyncio.set_event_loop(loop)
    try:
        loop.run_until_complete(server.serve())
    finally:
        loop.close()


if __name__ == "__main__":
    main()
