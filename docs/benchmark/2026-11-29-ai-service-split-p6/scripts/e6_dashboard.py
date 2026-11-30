"""E6：双实例看板热 key 过期，200 并发，无锁 / 进程内单飞 / Redisson 三组对照。

口径：
- 回源次数 = 两个实例 ``dashboard.cache.operations{result=source_load}`` 的增量之和
  （探针在真正回源数据库前自增，不是估算）；
- P99 = 200 个并发读请求的墙钟延迟 P99（两个实例各 100 个）；
- 热 key = 同一项目的看板聚合键，先预热再等**两个实例**都观察到逻辑 TTL 过期。
  逻辑 TTL 带 ±10% 抖动（隔离栈基础 5s，实际窗口 4.5~5.5s），
  单看一个实例的 stale 计数会把「另一个实例还没过期」误判成「热 key 已过期」，
  压测就会混入 cache hit。这里按实例分别记录过期等待时长与 stale 增量。

每组开始前用 ``p6_java.ps1`` 重启两个实例并切换互斥档位。
"""

from __future__ import annotations

import json
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import httpx  # noqa: E402

import p6_env as env  # noqa: E402

CONCURRENCY = 200
MODES = ["none", "in-process", "redisson"]
SCRIPTS = Path(__file__).resolve().parent
STATS_KEY_PREFIX = "ai-collab:dashboard:stats:v1:"


def logical_expire_at(project_id: str, cfg: dict) -> float | None:
    """直接读 Redis 信封里的逻辑过期时间戳（毫秒）。

    不能用 ``stale`` 指标等待过期：该指标只在有读请求时才自增，
    等待期间不发请求就永远不会增长。读信封是纯观测，不会触发重建。
    """
    key = STATS_KEY_PREFIX + project_id
    result = subprocess.run(
        ["docker", "exec", "p6-redis", "redis-cli", "--no-auth-warning",
         "-a", cfg["REDIS_PASSWORD"], "GET", key],
        capture_output=True, text=True, timeout=30,
    )
    raw = result.stdout.strip()
    if not raw or raw == "(nil)":
        return None
    try:
        envelope = json.loads(raw)
    except json.JSONDecodeError:
        return None
    millis = envelope.get("logicalExpireAtMillis") or 0
    return float(millis) if millis else None


def percentile(values: list[float], ratio: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = min(len(ordered) - 1, max(0, int(round(ratio * (len(ordered) - 1)))))
    return ordered[index]


def metric_by_instance(base_urls: list[str], tag: str) -> list[float]:
    """读取指定 result 标签的累计值；按实例求和。"""
    values: list[float] = []
    for base in base_urls:
        total = 0.0
        url = base.replace(str(env.JAVA_A_PORT), str(env.JAVA_A_MGMT_PORT)).replace(
            str(env.JAVA_B_PORT), str(env.JAVA_B_MGMT_PORT)) + \
            f"/actuator/metrics/dashboard.cache.operations?tag=result:{tag}"
        for _ in range(5):
            try:
                with httpx.Client(timeout=30.0) as client:
                    response = client.get(url)
                    if response.status_code not in (200, 404):
                        time.sleep(2)
                        continue
                    if response.status_code == 200:
                        for measurement in response.json().get("measurements", []):
                            total += float(measurement.get("value", 0.0))
                    break
            except Exception:  # noqa: BLE001 - 指标端点偶发不可用不应中断压测
                time.sleep(2)
        values.append(total)
    return values


def metric_total(base_urls: list[str], tag: str) -> float:
    return sum(metric_by_instance(base_urls, tag))


def restart_instances(mode: str) -> None:
    for instance in ("A", "B"):
        subprocess.run(
            ["pwsh", "-NoProfile", "-File", str(SCRIPTS / "p6_java.ps1"),
             "-Instance", instance, "-RebuildMutex", mode, "-Action", "restart"],
            check=True, timeout=900,
            # 不用 capture_output：Python 的管道写端会被 pwsh 继承，再被 pwsh 启动的
            # Java 子进程继承，管道永远等不到 EOF，subprocess.run 会一直阻塞。
            # 重启日志写在实例自己的日志文件里。
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def run_mode(mode: str, bases: list[str], cfg: dict, project_id: str) -> dict:
    restart_instances(mode)
    time.sleep(3)
    # 每档重新登录：访问令牌只有 15 分钟有效期，重启实例会消耗数分钟
    token = env.login(bases[0], cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])

    path = f"/api/v1/projects/{project_id}/dashboard"
    # 预热热 key（两个实例都预热，确保是「热 key」而不是冷启动）
    for base in bases:
        with httpx.Client(base_url=base, timeout=30.0) as client:
            client.get(path, headers={"Authorization": f"Bearer {token}"}).raise_for_status()
    time.sleep(2)

    # 等待热 key **确定**越过逻辑过期：直接读 Redis 信封的时间戳，
    # 逻辑 TTL 带 ±10% 抖动（隔离栈 5s → 4.5~5.5s），按真实时间戳等待。
    expire_started = time.time()
    deadline = time.time() + 60
    expire_at = None
    while time.time() < deadline:
        expire_at = logical_expire_at(project_id, cfg)
        if expire_at is not None and time.time() * 1000 >= expire_at:
            break
        time.sleep(0.1)
    if expire_at is None or time.time() * 1000 < expire_at:
        raise SystemExit(f"[e6] mode={mode} 未观察到逻辑过期时间戳，拒绝以混合命中样本压测")
    expire_wait = round(time.time() - expire_started, 2)

    before_by_instance = metric_by_instance(bases, "source_load")
    before = sum(before_by_instance)
    stale_before = metric_total(bases, "stale")
    print(f"[e6] mode={mode} 热 key 已逻辑过期（等待 {expire_wait}s）")

    latencies: list[float] = []
    successes = 0

    # 每个实例**复用同一个** httpx.Client：每个请求新建 client 会带来 200 次连接建立，
    # 测到的是连接排队而不是服务端延迟。
    limits = httpx.Limits(max_connections=CONCURRENCY, max_keepalive_connections=CONCURRENCY)
    clients = [httpx.Client(base_url=base, timeout=180.0, limits=limits) for base in bases]
    headers = {"Authorization": f"Bearer {token}"}
    failures: list[str] = []

    def hit(index: int) -> None:
        client = clients[index % len(clients)]
        started = time.perf_counter()
        try:
            response = client.get(path, headers=headers)
            response.raise_for_status()
            nonlocal successes
            successes += 1
        except Exception as failure:  # noqa: BLE001 - 压测需要记录失败但不中断
            failures.append(f"{type(failure).__name__}:{failure}"[:200])
        latencies.append((time.perf_counter() - started) * 1000.0)

    try:
        with ThreadPoolExecutor(max_workers=CONCURRENCY) as pool:
            futures = [pool.submit(hit, index) for index in range(CONCURRENCY)]
            for future in futures:
                future.result()
    finally:
        for client in clients:
            client.close()

    time.sleep(2)
    after_by_instance = metric_by_instance(bases, "source_load")
    after = sum(after_by_instance)
    return {
        "mode": mode,
        "concurrency": CONCURRENCY,
        "sourceLoads": after - before,
        "sourceLoadsBefore": before,
        "sourceLoadsAfter": after,
        "sourceLoadsPerInstance": [after_by_instance[i] - before_by_instance[i]
                                   for i in range(len(bases))],
        "logicalExpireWaitSeconds": expire_wait,
        "logicalTtlSeconds": 5,
        "staleBefore": stale_before,
        "staleAfter": metric_total(bases, "stale"),
        "successfulRequests": successes,
        "failedRequests": len(failures),
        "failureSamples": failures[:5],
        "p50Ms": round(percentile(latencies, 0.5), 2),
        "p99Ms": round(percentile(latencies, 0.99), 2),
        "maxMs": round(max(latencies) if latencies else 0.0, 2),
        "samples": len(latencies),
    }


def main() -> None:
    seed = json.loads((env.bench_dir() / "results" / "seed.json").read_text(encoding="utf-8"))
    # 访问令牌只有 15 分钟有效期（与生产一致），每档压测前重新登录取新令牌
    cfg = env.load_env()
    # 每个档位用**新建项目**做热 key：seed.json 可能指向已被重建的旧库，
    # 旧项目不存在会让 200 个请求全部 401，测出来的“延迟”毫无意义。
    project_id = None
    bases = [seed["baseA"], seed["baseB"]]

    results = []
    for mode in MODES:
        token = env.login(bases[0], cfg["P6_ADMIN_USER"], cfg["P6_ADMIN_PASSWORD"])
        status, payload = env.http_json(
            bases[0], "/api/v1/projects", method="POST", token=token,
            body={"name": f"P6-E6-看板-{mode}-{int(time.time())}", "type": "OTHER",
                  "description": "E6 热 key 压测"},
        )
        if status not in (200, 201):
            raise SystemExit(f"[e6] 创建项目失败 status={status} {payload}")
        project_id = str(env.data_of(payload)["id"])
        results.append(run_mode(mode, bases, cfg, project_id))
        if results[-1]["successfulRequests"] != CONCURRENCY:
            raise SystemExit(
                f"[e6] mode={mode} 只有 {results[-1]['successfulRequests']}/{CONCURRENCY} 成功："
                f"{results[-1]['failureSamples']}"
            )
        print(json.dumps(results[-1], ensure_ascii=False))

    payload = {"results": results, "finishedAt": time.time()}
    out = env.bench_dir() / "results" / "e6.json"
    out.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(payload, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
