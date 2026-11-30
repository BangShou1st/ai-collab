"""Agent run 事件与增量上报（P4 契约 §3.7）。

- ``seq`` 由图节点从 checkpoint 状态计数器分配（``emitter.emit(seq, type, payload)`` 只
  缓存），恢复重跑时同批事件 seq 不变 → Java 按 ``(run_id, client_seq)`` 去重；
- type 只允许 ``ALLOWED_EVENT_TYPES`` 白名单 13 种（契约模型再校验一层，双保险）；
- 攒批：events ≤ 100 / deltas ≤ 50 立即刷；后台 flusher 按 ``flush_interval``（默认 500ms）
  兜底；节点边界由图节点显式 ``flush()``；
- 失败重试 1 次后丢弃并计数，**不阻塞图**（上报失败不影响推理）；
- bearer token 经 ``token_fn`` 现取现用（heartbeat 换发的新令牌立即生效），绝不入批次或日志。
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
from collections.abc import Callable
from typing import Final

from prometheus_client import Counter

from ai_collab_worker.clients.java_internal import JavaInternalClient, JavaInternalError
from ai_collab_worker.contract.agent_run import (
    ALLOWED_EVENT_TYPES,
    DELTAS_MAX_BATCH,
    EVENTS_MAX_BATCH,
    RunDeltaItem,
    RunEventItem,
    RunEventReport,
)

logger: Final[logging.Logger] = logging.getLogger(__name__)

#: 单批上报失败后的重试次数（不阻塞图：耗尽即丢弃）。
REPORT_ATTEMPTS: Final[int] = 2
#: 重试前的短暂退避。
RETRY_DELAY_SECONDS: Final[float] = 0.2

#: 事件丢弃计数（低基数；丢失不影响业务正确性，Java 侧有事件缺失容忍）。
EVENT_DROPPED = Counter(
    "ai_agent_event_dropped_total",
    "Agent run 事件上报重试耗尽后被丢弃的事件数（按事件类型分类）。",
    ("eventType",),
)

DEFAULT_FLUSH_INTERVAL_SECONDS: Final[float] = 0.5

#: 现取现用的 bearer token 读取器（heartbeat 换发的新令牌立即生效）。
TokenFn = Callable[[], str]


class RunEventEmitter:
    """单次 run 的事件/增量收集与攒批上报；生命周期跟随一次 handler 调用。"""

    def __init__(
        self,
        java: JavaInternalClient,
        *,
        run_id: str,
        epoch: int,
        worker_id: str,
        token_fn: TokenFn,
        flush_interval: float = DEFAULT_FLUSH_INTERVAL_SECONDS,
    ) -> None:
        self._java = java
        self._run_id = run_id
        self._epoch = epoch
        self._worker_id = worker_id
        self._token_fn = token_fn
        self._flush_interval = max(0.05, flush_interval)
        self._events: list[RunEventItem] = []
        self._deltas: list[RunDeltaItem] = []
        self._delta_revisions: dict[str, int] = {}
        self._dropped_events = 0
        self._dropped_deltas = 0
        self._flusher: asyncio.Task[None] | None = None
        self._lock = asyncio.Lock()

    # ---- 收集 -----------------------------------------------------------------

    def emit(self, seq: int, event_type: str, payload: dict[str, object] | None = None) -> bool:
        """缓存一条持久事件；非白名单类型丢弃并计数（不抛错）。返回是否被接受。"""

        if event_type not in ALLOWED_EVENT_TYPES:
            EVENT_DROPPED.labels(eventType=event_type).inc()
            return False
        self._events.append(RunEventItem(seq=seq, type=event_type, payload=dict(payload or {})))
        return True

    def add_delta(self, model_call_id: str, cumulative_text: str, *, final: bool = False) -> None:
        """缓存一条增量帧：``revision`` 自增，``text`` 为自包含累计快照。"""

        revision = self._delta_revisions.get(model_call_id, 0) + 1
        self._delta_revisions[model_call_id] = revision
        self._deltas.append(
            RunDeltaItem(
                model_call_id=model_call_id, revision=revision, text=cumulative_text, final=final
            )
        )

    # ---- 生命周期 -------------------------------------------------------------

    def start(self) -> None:
        """启动后台 flusher（按间隔兜底刷批）。"""

        if self._flusher is None:
            self._flusher = asyncio.create_task(self._flush_loop(), name="agent-event-flusher")

    async def aclose(self) -> None:
        """停 flusher 并尽力刷完剩余批次（尽力一次，失败丢弃）。"""

        if self._flusher is not None:
            self._flusher.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._flusher
            self._flusher = None
        await self.flush()

    async def flush(self) -> None:
        """把当前缓冲刷给 Java（节点边界与大小阈值触发；失败重试一次后丢弃）。"""

        async with self._lock:
            await self._flush_locked()

    # ---- 内部 -----------------------------------------------------------------

    async def _flush_loop(self) -> None:
        while True:
            await asyncio.sleep(self._flush_interval)
            async with self._lock:
                if self._events or self._deltas:
                    await self._flush_locked()

    async def _flush_locked(self) -> None:
        while self._events or self._deltas:
            events = self._events[:EVENTS_MAX_BATCH]
            deltas = self._deltas[:DELTAS_MAX_BATCH]
            del self._events[: len(events)]
            del self._deltas[: len(deltas)]
            report = RunEventReport(
                epoch=self._epoch,
                worker_id=self._worker_id,
                events=tuple(events),
                deltas=tuple(deltas),
            )
            ok = await self._report(report)
            if not ok:
                # 整批重试失败：丢弃并计数（事件缺失由 Java 侧容忍，绝不阻塞图）。
                self._dropped_events += len(events)
                self._dropped_deltas += len(deltas)
                for item in events:
                    EVENT_DROPPED.labels(eventType=item.type).inc()
                logger.warning(
                    "agent events dropped run_id=%s events=%d deltas=%d",
                    self._run_id,
                    len(events),
                    len(deltas),
                )

    async def _report(self, report: RunEventReport) -> bool:
        for attempt in range(1, REPORT_ATTEMPTS + 1):
            try:
                await self._java.agent_run_events(
                    self._run_id, report, bearer_token=self._token_fn()
                )
                return True
            except JavaInternalError as exc:
                if attempt >= REPORT_ATTEMPTS:
                    logger.warning(
                        "agent events not accepted run_id=%s status=%s reason=%s code=%s",
                        self._run_id,
                        exc.status,
                        exc.reason,
                        exc.code,
                    )
                    return False
            await asyncio.sleep(RETRY_DELAY_SECONDS)
        return False  # pragma: no cover - 循环必定在最后一次尝试内返回

    @property
    def dropped_events(self) -> int:
        return self._dropped_events

    @property
    def dropped_deltas(self) -> int:
        return self._dropped_deltas


__all__ = [
    "DEFAULT_FLUSH_INTERVAL_SECONDS",
    "REPORT_ATTEMPTS",
    "RunEventEmitter",
]
