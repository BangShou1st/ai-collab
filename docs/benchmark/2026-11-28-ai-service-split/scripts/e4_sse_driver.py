"""E4：100 个 SSE 客户端连实例 A，事件由实例 B 写入，真实断线 + Last-Event-ID 重连。

口径（契约 §3.8 / 总方案 §15 E4）：

- 双 Java 实例共享 PG/Redis；**事件由 B 落库并 XADD/PUBLISH**（Python worker 的
  ``JAVA_INTERNAL_BASE_URL`` 指向 B），客户端只连 A，验证跨实例 Pub/Sub 唤醒 + DB 追赶；
- 每个客户端在读取过程中**真正关闭 TCP 连接**（``response.aclose()``）再按
  ``Last-Event-ID: <已收最大 seq>`` 重连，不是"同一连接里假装断线"；
- 延迟分两类分别统计，不能混在一起：
  * ``live``：该 seq 首次送达时连接**从未断过**（增量实时投递）；
  * ``replay``：该 seq 首次送达发生在断线重连之后（补发，天然更慢）。
- 正确性断言：终态事件到达后，每个客户端都应完整收到 ``1..N`` 的全部持久事件；
  ``lost``/``duplicate`` 必须为 0 才算通过。

前置：``e4_seed.py`` 已提交 run 并开启 mock 闸门（模型响应挂起，不产生持久事件）。
驱动先把 100 个客户端全部连上 A，再 ``/control/release`` 放行模型，事件才开始产生——
这样"订阅先于事件"是确定性的，不依赖时序运气。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import random
import sys
import time
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p4_env  # noqa: E402

JAVA_A = os.environ.get("E4_JAVA_A", "http://127.0.0.1:18080")
PG_CONTAINER = os.environ.get("E4_PG_CONTAINER", "p4-postgres")
TERMINAL_TYPES = {"RUN_SUCCEEDED", "RUN_FAILED", "RUN_CANCELED", "RUN_BUDGET_EXCEEDED"}

#: 并发建连上限：100 客户端同时重连会打满 Windows 临时端口/服务端 accept 队列，
#: 表现为 ConnectTimeout（与 SSE 语义无关的压测噪声）。分波建连后不再复现。
_CONNECT_GATE = asyncio.Semaphore(25)


def bench_file(name: str) -> Path:
    return p4_env.bench_dir() / name


def load_seed() -> tuple[str, str, str]:
    token = bench_file("e4_jwt.txt").read_text(encoding="utf-8").strip()
    project = bench_file("e4_project.txt").read_text(encoding="utf-8").strip()
    run = bench_file("e4_run.txt").read_text(encoding="utf-8").strip()
    return token, project, run


def event_rows(run_id: str) -> list[tuple[int, str, float]]:
    rows = p4_env.psql(
        PG_CONTAINER,
        "SELECT sequence_no, type, extract(epoch from created_at)::text "
        f"FROM agent_run_event WHERE run_id='{run_id}' ORDER BY sequence_no",
    )
    return [(int(seq), kind, float(ts)) for seq, kind, ts in rows]


#: seq → 事件落库时刻（epoch 秒）。实时/重放判定与延迟基准共用。
_event_created: dict[int, float] = {}

#: run 状态缓存（由单一后台任务刷新）。绝不能在每个客户端里直接跑 psql：
#: `docker exec psql` 是同步子进程，100 个客户端各查一次会把事件循环堵死
#: （实测让整轮从秒级退化到分钟级）。
_run_state: dict[str, object] = {"terminal": False, "maxSeq": 0}


def _run_terminal_and_caught_up(run_id: str, cursor: int) -> bool:
    """run 已终态且客户端游标已到最大序（服务端可能尚未关闭连接）。"""

    return bool(_run_state["terminal"]) and cursor >= int(_run_state["maxSeq"])


async def _poll_run_state(run_id: str, stop: asyncio.Event) -> None:
    """后台单点轮询 run 状态（每秒一次），供全部客户端读取缓存。

    ``p4_env.psql`` 是同步子进程（``docker exec``）；直接在协程里调用会阻塞整个
    事件循环，100 客户端时每轮几百毫秒的阻塞会让客户端读不到 EOF/终态事件
    （实测表现为 25 条连接悬挂到硬超时）。因此放到线程池执行。
    """

    while not stop.is_set():
        try:
            snapshot = await asyncio.to_thread(_read_run_snapshot, run_id)
            if snapshot is not None:
                status, max_seq, created = snapshot
                _run_state["terminal"] = status in {
                    "SUCCEEDED", "FAILED", "CANCELED", "BUDGET_EXCEEDED"}
                _run_state["maxSeq"] = max_seq
                _event_created.update(created)
        except Exception:  # noqa: BLE001 - 轮询失败不致命，下一轮重试
            pass
        try:
            await asyncio.wait_for(stop.wait(), timeout=1.0)
        except asyncio.TimeoutError:
            continue


def _read_run_snapshot(run_id: str) -> tuple[str, int, dict[int, float]] | None:
    """一次 psql 取回 run 状态、最大事件序与全部事件时刻（线程池里执行）。"""

    rows = p4_env.psql(
        PG_CONTAINER,
        "SELECT r.status, COALESCE(max(e.sequence_no), 0), "
        "COALESCE(json_agg(json_build_array(e.sequence_no, "
        "extract(epoch from e.created_at)) ORDER BY e.sequence_no) "
        "FILTER (WHERE e.sequence_no IS NOT NULL), '[]')::text "
        "FROM agent_run r LEFT JOIN agent_run_event e ON e.run_id=r.id "
        f"WHERE r.id='{run_id}' GROUP BY r.status",
    )
    if not rows:
        return None
    status, max_seq, created_json = rows[0]
    created = {
        int(seq): float(ts) for seq, ts in json.loads(created_json) if seq is not None
    }
    return status, int(max_seq), created


class SseClient:
    """单客户端：连 A，随机真实断线，按 Last-Event-ID 续读。

    实时 vs 重放口径（关键）：以**该事件落库时刻**与**本次连接建立时刻**比较，
    而不是"这是第几次连接"——
      * 事件在本次连接建立**之后**才产生 → 实时增量（live）；
      * 事件在连接建立**之前**已存在 → 补发/重放（replay）。
    这样即使 100 个客户端的订阅建立有先后，也不会把补发误算成实时（否则 P99 会
    被"2 分钟前就产生的事件"污染成 128s 这种假数字）。
    """

    def __init__(self, index: int, run_id: str, project_id: str, token: str) -> None:
        self.index = index
        self.run_id = run_id
        self.project_id = project_id
        self.token = token
        self.cursor = 0
        self.delivered: dict[int, list[float]] = {}
        self.live: dict[int, float] = {}
        self.replay: dict[int, float] = {}
        self.reconnects = 0
        self.terminal_seen = False
        self.error: str | None = None
        self.saw_terminal_event = False
        # 断线次数与间隔贴近真实移动网络：每客户端断 1-2 次，且断在较多事件之后
        # （否则几乎每个事件都变成"补发"，实时增量样本会被稀释到个位数）。
        self._planned_breaks = random.randint(1, 2)
        self._breaks_done = 0
        self._next_break_at = random.randint(8, 20)
        self._events_since_connect = 0
        #: 本次连接建立时刻（用于区分实时增量与补发）。
        self._connected_at = 0.0
        #: 订阅已建立（服务端返回 200 并开始推送）。
        self.connected = asyncio.Event()

    async def run(self) -> None:
        import httpx

        url = (f"{JAVA_A}/api/v1/projects/{self.project_id}/agent/runs/"
               f"{self.run_id}/events")
        headers = {
            "Authorization": f"Bearer {self.token}",
            "Accept": "text/event-stream",
        }
        deadline = time.time() + 900
        while time.time() < deadline and not self.terminal_seen:
            if self.cursor:
                headers["Last-Event-ID"] = str(self.cursor)
            try:
                async with httpx.AsyncClient(
                        # trust_env=False：压测机常配了 HTTP_PROXY（实测 127.0.0.1:7897），
                        # 默认读环境代理会让每个本地连接都走代理握手（首字节从 0.3s 涨到 3s）。
                        # 这里测的是本机服务端能力，必须直连。
                        timeout=httpx.Timeout(30.0, read=120.0),
                        trust_env=False) as client:
                    # 闸门只包住"建连"这一步：100 个长连接不能互相排队，
                    # 否则后面的客户端要等前面的连接结束才拿得到事件（实测延迟被放大到分钟级）。
                    await _CONNECT_GATE.acquire()
                    try:
                        request = client.build_request(
                            "GET", url, headers=headers,
                            params={"afterSequence": self.cursor})
                        self._connected_at = time.time()
                        response = await client.send(request, stream=True)
                    finally:
                        _CONNECT_GATE.release()
                    try:
                        await self._consume(response)
                    finally:
                        await response.aclose()
            except (httpx.HTTPError, OSError, RuntimeError) as exc:  # 断线/连接错误：重连
                self.error = f"{type(exc).__name__}"
                self.reconnects += 1
                await asyncio.sleep(random.uniform(0.05, 0.3))
        if not self.terminal_seen:
            self.error = self.error or "terminal_not_reached"

    async def _consume(self, response) -> None:
        """读取一条 SSE 连接，按计划在事件边界处真实断开。"""
        if response.status_code != 200:
            self.error = f"HTTP {response.status_code}"
            await asyncio.sleep(0.5)
            return
        self.connected.set()
        self._events_since_connect = 0
        buffer = ""
        async for chunk in response.aiter_text():
            buffer += chunk.replace("\r\n", "\n")
            while "\n\n" in buffer:
                frame, buffer = buffer.split("\n\n", 1)
                if self._handle(frame):
                    return
                # 真实断线：关闭响应流（TCP 断开），下一次循环重连。
                if (self._breaks_done < self._planned_breaks
                        and self._events_since_connect >= self._next_break_at
                        and not self.terminal_seen):
                    self._breaks_done += 1
                    self.reconnects += 1
                    self._next_break_at = random.randint(8, 20)
                    await response.aclose()
                    return
        # 连接结束：处理残留帧。服务端"发终态事件后立即 close"时，
        # 最后一帧可能仍留在 buffer 里——丢掉它就会误报事件丢失。
        if buffer.strip():
            self._handle(buffer)
        # 服务端正常 EOF（终态收口）但客户端尚未看到终态事件：以数据库为准判定
        # "已追平"，避免用过期快照导致空转重连（实测会空转到 300s 硬超时）。
        if not self.terminal_seen and _run_terminal_and_caught_up(self.run_id, self.cursor):
            self.terminal_seen = True

    def _handle(self, frame: str) -> bool:
        event_id = None
        data_lines: list[str] = []
        for line in frame.split("\n"):
            if line.startswith("id:"):
                event_id = line[3:].strip()
            elif line.startswith("data:"):
                data_lines.append(line[5:].strip())
        if not data_lines:
            return False
        try:
            payload = json.loads("\n".join(data_lines))
        except json.JSONDecodeError:
            return False
        if not isinstance(payload, dict):
            return False
        seq = payload.get("sequence")
        if not isinstance(seq, int):
            try:
                seq = int(event_id) if event_id else None
            except ValueError:
                seq = None
        if seq is None:
            return False
        now = time.time()
        self.delivered.setdefault(seq, []).append(now)
        # 首次送达时判定：事件产生时刻早于本次连接建立 → 补发；否则实时增量。
        # （created_at 由 db_event_times 提供；缺失时保守归为实时。）
        if seq not in self.live and seq not in self.replay:
            created = _event_created.get(seq)
            if created is not None and created < self._connected_at:
                self.replay[seq] = now
            else:
                self.live[seq] = now
        self.cursor = max(self.cursor, seq)
        self._events_since_connect += 1
        event_type = payload.get("type") or ""
        if event_type in TERMINAL_TYPES:
            self.terminal_seen = True
            self.saw_terminal_event = True
            return True
        return False


def percentile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, round(q * (len(ordered) - 1))))
    return round(ordered[index], 2)


async def main_async(clients_count: int, wait_trigger: bool) -> dict:
    global _event_created
    token, project, run_id = load_seed()
    # 单一后台轮询 run 状态（避免每个客户端各自 docker exec psql 阻塞事件循环）。
    stop_poll = asyncio.Event()
    poller = asyncio.create_task(_poll_run_state(run_id, stop_poll))
    clients = [SseClient(i, run_id, project, token) for i in range(clients_count)]
    t_start = time.time()
    tasks = [asyncio.create_task(client.run()) for client in clients]

    if wait_trigger:
        # 等全部订阅真正建立后再放行模型：事件才一定落在观察窗口内。
        # 上限 60s，超时也放行（否则闸门永远不开，整轮作废）。
        deadline = time.time() + 60
        while time.time() < deadline:
            if all(client.connected.is_set() for client in clients):
                break
            await asyncio.sleep(0.1)
        connected = sum(1 for client in clients if client.connected.is_set())
        status, _ = p4_env.http_json(
            "http://127.0.0.1:19090", "/control/release", method="POST", body={})
        if status >= 300:
            raise RuntimeError(f"放行 mock 失败 status={status}")
        print(f"released after {connected}/{clients_count} subscriptions connected")
    # 总闸：run 终态 + 所有客户端游标到顶即收工（避免个别连接被服务端延迟关闭时卡住）。
    hard_deadline = time.time() + 180
    while True:
        done = sum(1 for task in tasks if task.done())
        if done == len(tasks):
            break
        if time.time() > hard_deadline:
            break
        await asyncio.sleep(0.5)
        if _run_state["terminal"] and all(
                client.cursor >= int(_run_state["maxSeq"]) for client in clients):
            break
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)
    stop_poll.set()
    await asyncio.gather(poller, return_exceptions=True)
    duration = time.time() - t_start

    rows = event_rows(run_id)
    _event_created = {seq: ts for seq, _type, ts in rows}
    expected = {seq for seq, _type, _ts in rows}
    created = _event_created
    terminal = any(kind in TERMINAL_TYPES for _seq, kind, _ts in rows)

    lost: set[int] = set()
    duplicates = 0
    live_latencies: list[float] = []
    replay_latencies: list[float] = []
    for client in clients:
        delivered = set(client.delivered)
        lost |= (expected - delivered)
        duplicates += sum(max(0, len(times) - 1) for times in client.delivered.values())
        for seq, at in client.live.items():
            if seq in created:
                live_latencies.append((at - created[seq]) * 1000.0)
        for seq, at in client.replay.items():
            if seq in created:
                replay_latencies.append((at - created[seq]) * 1000.0)

    return {
        "clients": clients_count,
        "expectedEvents": len(expected),
        "terminalObserved": terminal,
        "lostCount": len(lost),
        "lostEvents": sorted(lost)[:50],
        "duplicateDeliveries": duplicates,
        "reconnectsTotal": sum(c.reconnects for c in clients),
        "clientsWithReconnect": sum(1 for c in clients if c.reconnects > 0),
        "clientsCompleted": sum(1 for c in clients if c.terminal_seen),
        "clientErrors": sorted({str(c.error) for c in clients if c.error}),
        "liveSamples": len(live_latencies),
        "liveLatencyP50Ms": percentile(live_latencies, 0.50),
        "liveLatencyP99Ms": percentile(live_latencies, 0.99),
        "replaySamples": len(replay_latencies),
        "replayLatencyP50Ms": percentile(replay_latencies, 0.50),
        "replayLatencyP99Ms": percentile(replay_latencies, 0.99),
        "durationSeconds": round(duration, 2),
        "assertions": {
            "allClientsReconnected": all(c.reconnects > 0 for c in clients),
            "zeroLost": len(lost) == 0,
            "zeroDuplicate": duplicates == 0,
            "allClientsCompleted": all(c.terminal_seen for c in clients),
        },
        "timestamp": datetime.now().isoformat(),
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--clients", type=int, default=100)
    parser.add_argument("--out", default="e4-run.json")
    parser.add_argument("--no-wait-trigger", action="store_true")
    args = parser.parse_args()
    report = asyncio.run(main_async(args.clients, not args.no_wait_trigger))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=2),
                             encoding="utf-8")


if __name__ == "__main__":
    main()
