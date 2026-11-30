"""E5：一次上传 50 份文档，测全部索引耗时与其他接口空闲／负载 P99。

口径：
- 全部索引耗时 = 第 1 份上传受理到第 50 份进入 READY 的墙钟时间；
- 空闲 P99 = 索引开始前，同一只读接口连续采样的 P99；
- 负载 P99 = 索引期间，同一只读接口连续采样的 P99；
- 只读接口固定为「项目概览」GET /api/v1/projects/{id}/dashboard。
"""

from __future__ import annotations

import json
import random
import statistics
import sys
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import httpx  # noqa: E402

import p6_env as env  # noqa: E402

DOC_COUNT = 50
PROBE_PATH = "/api/v1/projects/{project_id}/dashboard"


def percentile(values: list[float], ratio: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round(ratio * (len(ordered) - 1)))))
    return ordered[index]


def sample_probe(base: str, token: str, project_id: str, duration: float,
                 stop: threading.Event, out: list[float]) -> None:
    path = PROBE_PATH.format(project_id=project_id)
    with httpx.Client(base_url=base, timeout=30.0) as client:
        while not stop.is_set():
            started = time.perf_counter()
            try:
                response = client.get(path, headers={"Authorization": f"Bearer {token}"})
                response.raise_for_status()
            except Exception:  # noqa: BLE001 - 压测采样需要吞掉瞬时错误
                pass
            out.append((time.perf_counter() - started) * 1000.0)
            time.sleep(0.05)


def build_document(index: int) -> tuple[str, bytes]:
    """构造一份可解析的 UTF-8 文本文档（TXT 由 Tika 直接解析为纯文本）。

    注意：正文必须有足够的字符多样性 —— Tika 的文本启发式会把「高度重复的行」
    判成二进制（octet-stream），随后被上传策略以「文件内容与文件类型不匹配」拒绝。
    """
    generator = random.Random(20261129 + index)
    words = ["alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel",
             "india", "juliet", "kilo", "lima", "mike", "november", "oscar", "papa"]
    # 注意：正文**不能**以 "P6 " 开头 —— Tika 的 PPM（image/x-portable-pixmap）魔数是
    # "P6 <宽> <高> <最大值>"，首行以 "P6 " 开头会被判成图片，上传策略按
    # 「文件内容与文件类型不匹配」拒绝。这里用 "AI Collab" 开头避开该魔数。
    lines = [f"AI Collab P6 E5 压测文档 {index}",
             "本文件用于测量 50 份文档批量上传时的索引耗时与旁路接口延迟。"]
    for line in range(60):
        picked = " ".join(generator.choice(words) for _ in range(5))
        lines.append(f"第 {line} 行：{picked} {generator.random():.6f} {index}")
    return f"p6-e5-doc-{index:03d}.txt", ("\n".join(lines) + "\n").encode("utf-8")


def main() -> None:
    seed = json.loads((env.bench_dir() / "results" / "seed.json").read_text(encoding="utf-8"))
    base = seed["baseA"]
    # 访问令牌只有 15 分钟有效期（与生产一致）：不能复用 seed 时的旧令牌，
    # 否则上传在第一步就 401，压测无法开始。
    cfg = env.load_env()
    token = env.login(base, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
    project_id = seed["e5ProjectId"]

    # 项目文档上限 100 份；隔离栈复用数据卷时上一轮已占满，
    # 这里新建一个独立 E5 项目，保证本次 50 份上传不受历史数据影响。
    status, payload = env.http_json(
        base, "/api/v1/projects", method="POST", token=token,
        body={"name": f"P6-E5-文档索引-{int(time.time())}", "type": "OTHER",
              "description": "E5 重跑项目"},
    )
    if status not in (200, 201):
        raise SystemExit(f"创建 E5 项目失败 status={status} {payload}")
    project_id = str(env.data_of(payload)["id"])
    print(f"[e5] using project {project_id}", flush=True)

    # 1) 空闲基线
    idle_samples: list[float] = []
    idle_stop = threading.Event()
    idle_thread = threading.Thread(target=sample_probe,
                                   args=(base, token, project_id, 0.0, idle_stop, idle_samples))
    idle_thread.start()
    time.sleep(6.0)
    idle_stop.set()
    idle_thread.join(timeout=10)
    idle_p99 = percentile(idle_samples, 0.99)

    # 2) 索引期间采样同一个只读接口
    load_samples: list[float] = []
    load_stop = threading.Event()
    load_thread = threading.Thread(target=sample_probe,
                                   args=(base, token, project_id, 0.0, load_stop, load_samples))
    load_thread.start()

    document_ids: list[str] = []
    upload_started = time.perf_counter()
    with httpx.Client(base_url=base, timeout=180.0) as client:
        for index in range(DOC_COUNT):
            name, payload = build_document(index)
            response = client.post(
                f"/api/v1/projects/{project_id}/documents",
                files={"file": (name, payload, "text/plain")},
                headers={"Authorization": f"Bearer {token}"},
            )
            if response.status_code not in (200, 201, 202):
                raise SystemExit(f"上传失败 index={index} status={response.status_code} {response.text[:200]}")
            print(f"[e5] uploaded {index + 1}/{DOC_COUNT}", flush=True)
            body = response.json()
            document_ids.append(str(body["data"]["id"]))
        upload_finished = time.perf_counter()

        # 3) 等待全部 READY
        ready_deadline = time.time() + 1800
        token_refreshed_at = time.time()
        pending = set(document_ids)
        ready_at = None
        while time.time() < ready_deadline:
            # 访问令牌 15 分钟过期；50 份真实索引可能超过该窗口，
            # 等待期间定期重登，避免最后几份轮询被 401 打断。
            if time.time() - token_refreshed_at > 600:
                token = env.login(base, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
                token_refreshed_at = time.time()
            listing = client.get(f"/api/v1/projects/{project_id}/documents",
                                 headers={"Authorization": f"Bearer {token}"})
            if listing.status_code == 401:
                token = env.login(base, cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
                token_refreshed_at = time.time()
                continue
            listing.raise_for_status()
            documents = listing.json()["data"]
            pending = {d["id"] for d in documents if d.get("status") != "READY"}
            if not pending:
                ready_at = time.perf_counter()
                break
            time.sleep(2.0)

    load_stop.set()
    load_thread.join(timeout=10)

    result = {
        "documentCount": DOC_COUNT,
        "uploadSeconds": round(upload_finished - upload_started, 3),
        "allIndexedSeconds": round((ready_at or time.perf_counter()) - upload_started, 3),
        "allReady": ready_at is not None,
        "pendingCount": len(pending),
        "idleSamples": len(idle_samples),
        "idleP99Ms": round(idle_p99, 2),
        "idleP50Ms": round(percentile(idle_samples, 0.5), 2),
        "loadSamples": len(load_samples),
        "loadP99Ms": round(percentile(load_samples, 0.99), 2),
        "loadP50Ms": round(percentile(load_samples, 0.5), 2),
        "loadMaxMs": round(max(load_samples) if load_samples else 0.0, 2),
        "idleMeanMs": round(statistics.fmean(idle_samples) if idle_samples else 0.0, 2),
        "loadMeanMs": round(statistics.fmean(load_samples) if load_samples else 0.0, 2),
        "finishedAt": time.time(),
    }
    out = env.bench_dir() / "results" / "e5.json"
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
