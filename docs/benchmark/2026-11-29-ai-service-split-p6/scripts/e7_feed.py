"""E7：50 人项目每秒写 10 个事件，测扇出吞吐、收件箱读 P99 与分页完整性。

口径：
- 扇出吞吐 = 从第一笔事件写入到「全部 50 名成员的未读计数都达到事件总数」的平均每秒事件数；
- 收件箱读 P99 = 读取成员收件箱（GET /activity）连续采样的 P99；
- 分页完整性 = 遍历收件箱全部分页后的条目数、重复数与遗漏数（与事件总数比对）。
"""

from __future__ import annotations

import json
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import httpx  # noqa: E402

import p6_env as env  # noqa: E402

EVENTS_PER_SECOND = 10
DURATION_SECONDS = 20
MEMBER_COUNT = 50


def percentile(values: list[float], ratio: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round(ratio * (len(ordered) - 1)))))
    return ordered[index]


def main() -> None:
    seed = json.loads((env.bench_dir() / "results" / "seed.json").read_text(encoding="utf-8"))
    base = seed["baseA"]
    # 访问令牌只有 15 分钟有效期（与生产一致），压测前重新登录取新令牌
    cfg = env.load_env()
    token = env.login(base, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
    member_token = env.login(base, "p6member00", cfg["P6_RUNNER_PASSWORD"])
    project_id = seed["e7ProjectId"]

    total_events = EVENTS_PER_SECOND * DURATION_SECONDS
    created: list[str] = []
    interval = 1.0 / EVENTS_PER_SECOND
    started = time.perf_counter()
    with httpx.Client(base_url=base, timeout=60.0) as client:
        for index in range(total_events):
            target = started + index * interval
            sleep_for = target - time.perf_counter()
            if sleep_for > 0:
                time.sleep(sleep_for)
            response = client.post(
                f"/api/v1/projects/{project_id}/tasks",
                headers={"Authorization": f"Bearer {token}"},
                json={
                    "title": f"E7 事件 {index:04d}",
                    "description": "E7 扇出压测事件",
                    "status": "TODO",
                    "priority": "MEDIUM",
                },
            )
            if response.status_code not in (200, 201, 202):
                raise SystemExit(f"创建任务失败 index={index} status={response.status_code} {response.text[:200]}")
            created.append(str(response.json()["data"]["id"]))
    write_finished = time.perf_counter()

    # 扇出：等待全部 50 名成员的未读计数达到事件总数
    fanout_seconds = None
    deadline = time.time() + 300
    while time.time() < deadline:
        rows = env.psql(
            f"select count(*) from project_unread_counter "
            f"where project_id = '{project_id}' and unread_count >= {total_events};"
        )
        reached = int(rows[0][0]) if rows else 0
        if reached >= MEMBER_COUNT:
            fanout_seconds = time.perf_counter() - started
            break
        time.sleep(1.0)

    # 收件箱读 P99
    read_samples: list[float] = []
    with httpx.Client(base_url=base, timeout=30.0) as client:
        for _ in range(200):
            started_read = time.perf_counter()
            client.get(f"/api/v1/projects/{project_id}/activity?size=20",
                       headers={"Authorization": f"Bearer {member_token}"})
            read_samples.append((time.perf_counter() - started_read) * 1000.0)
            time.sleep(0.02)

    # 分页完整性
    seen: list[str] = []
    cursor = None
    pages = 0
    with httpx.Client(base_url=base, timeout=30.0) as client:
        while True:
            params = {"size": "25"}
            if cursor:
                params["cursor"] = cursor
            response = client.get(f"/api/v1/projects/{project_id}/activity",
                                  params=params, headers={"Authorization": f"Bearer {member_token}"})
            response.raise_for_status()
            page = response.json()["data"]
            pages += 1
            for item in page["items"]:
                seen.append(item["eventId"])
            if not page.get("hasMore"):
                break
            cursor = page.get("nextCursor")
            if not cursor or pages > 500:
                break

    unique = set(seen)
    duplicates = len(seen) - len(unique)
    # 遗漏口径：拿数据库里该项目的**事件 ID**与收件箱取回的条目比对。
    # （收件箱条目是 eventId，不是任务 ID；两者不能直接比。）
    expected_event_ids = {
        row[0] for row in env.psql(
            f"select id from project_event where project_id = '{project_id}';")
    }
    missing = len(expected_event_ids - unique)
    unexpected = len(unique - expected_event_ids)

    payload = {
        "eventsPerSecond": EVENTS_PER_SECOND,
        "durationSeconds": DURATION_SECONDS,
        "eventCount": total_events,
        "writeSeconds": round(write_finished - started, 3),
        "fanoutSeconds": round(fanout_seconds, 3) if fanout_seconds else None,
        "fanoutThroughputPerSecond": round(total_events / fanout_seconds, 2) if fanout_seconds else None,
        "readSamples": len(read_samples),
        "inboxReadP99Ms": round(percentile(read_samples, 0.99), 2),
        "inboxReadP50Ms": round(percentile(read_samples, 0.5), 2),
        "pages": pages,
        "pagedItems": len(seen),
        "uniqueItems": len(unique),
        "duplicates": duplicates,
        "expectedEventIds": len(expected_event_ids),
        "missingFromFeed": missing,
        "unexpectedInFeed": unexpected,
        "finishedAt": time.time(),
    }
    out = env.bench_dir() / "results" / "e7.json"
    out.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(payload, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()