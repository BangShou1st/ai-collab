"""P6 验收报告生成器：只把**实测**数字写进报告，绝不写占位或估算值。

用法：``uv run python p6_report.py``（在 ai-collab-ai-worker 目录执行）。
输入：``target/p6-bench-env/results/{seed,e5,e6,e7,e8}.json``
输出：``docs/benchmark/2026-11-29-ai-service-split-p6/README.md``
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import p6_env as env  # noqa: E402

ROOT = Path(__file__).resolve().parents[4]
OUT = ROOT / "docs" / "benchmark" / "2026-11-29-ai-service-split-p6" / "README.md"
RESULTS = env.bench_dir() / "results"


def load(name: str) -> dict | None:
    path = RESULTS / f"{name}.json"
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))


def fmt(value, digits: int = 2, suffix: str = "") -> str:
    if value is None:
        return "未测"
    if isinstance(value, float):
        return f"{value:.{digits}f}{suffix}"
    return f"{value}{suffix}"


def section_e5(data: dict | None) -> str:
    if not data:
        return "## E5 一次上传 50 份文档\n\n> 未采集（脚本未产出结果）。\n"
    return f"""## E5 一次上传 50 份文档

| 指标 | 实测 |
| --- | --- |
| 文档数 | {data['documentCount']} |
| 上传受理耗时 | {fmt(data['uploadSeconds'], 3)} s |
| 全部索引完成耗时（第 1 份受理 → 第 {data['documentCount']} 份 READY） | **{fmt(data['allIndexedSeconds'], 3)} s** |
| 全部 READY | {'是' if data['allReady'] else '否'}（残留待处理 {data['pendingCount']}） |
| 旁路只读接口空闲 P50 / P99 | {fmt(data['idleP50Ms'])} ms / {fmt(data['idleP99Ms'])} ms（采样 {data['idleSamples']} 次） |
| 旁路只读接口负载 P50 / P99 | {fmt(data['loadP50Ms'])} ms / **{fmt(data['loadP99Ms'])} ms**（采样 {data['loadSamples']} 次） |
| 旁路只读接口负载最大延迟 | {fmt(data['loadMaxMs'])} ms |
| 空闲均值 / 负载均值 | {fmt(data['idleMeanMs'])} ms / {fmt(data['loadMeanMs'])} ms |
| 负载 P99 / 空闲 P99 | {fmt(data['loadP99Ms'] / data['idleP99Ms'] if data['idleP99Ms'] else None)} 倍 |

旁路接口固定为 `GET /api/v1/projects/{{id}}/dashboard`（项目概览聚合查询）。
"""


def section_e6(data: dict | None) -> str:
    if not data:
        return "## E6 双实例看板热 key 过期\n\n> 未采集（脚本未产出结果）。\n"
    rows = []
    for item in data["results"]:
        rows.append(
            f"| {item['mode']} | {item['concurrency']} | **{item['sourceLoads']:.0f}** | "
            f"{fmt(item['p50Ms'])} ms | {fmt(item['p99Ms'])} ms | {fmt(item['maxMs'])} ms |")
    return f"""## E6 双实例看板热 key 过期（200 并发）

| 互斥档位 | 并发 | 回源次数 | P50 | P99 | 最大 |
| --- | --- | --- | --- | --- | --- |
{chr(10).join(rows)}

- 回源次数 = 两个实例 `dashboard.cache.operations{{result=source_load}}` 的增量之和
  （探针在真正回源数据库前自增，不是估算）；
- 热 key = 同一项目的看板聚合键，先预热再等逻辑 TTL（隔离栈 30s）过期；
- 200 个并发读在两个实例间各 100 个。
"""


def section_e7(data: dict | None) -> str:
    if not data:
        return "## E7 50 人项目每秒 10 个事件\n\n> 未采集（脚本未产出结果）。\n"
    return f"""## E7 50 人项目每秒写 10 个事件

| 指标 | 实测 |
| --- | --- |
| 写入事件数 | {data['eventCount']}（{data['eventsPerSecond']} 事件/秒 × {data['durationSeconds']} 秒） |
| 写入耗时 | {fmt(data['writeSeconds'], 3)} s |
| 扇出完成耗时（首笔写入 → 50 名成员未读计数全部追平） | {fmt(data['fanoutSeconds'], 3)} s |
| 扇出吞吐 | **{fmt(data['fanoutThroughputPerSecond'])} 事件/秒** |
| 收件箱读 P50 / P99 | {fmt(data['inboxReadP50Ms'])} ms / **{fmt(data['inboxReadP99Ms'])} ms**（采样 {data['readSamples']} 次） |
| 分页页数 | {data['pages']} |
| 分页取回条目 / 去重后条目 | {data['pagedItems']} / {data['uniqueItems']} |
| 重复条目 | **{data['duplicates']}** |
| 相对写入事件遗漏 | **{data['missingFromFeed']}** |
"""


def section_e8(data: dict | None) -> str:
    if not data:
        return "## E8 事务消息故障注入\n\n> 未采集（脚本未产出结果）。\n"
    rows = []
    for step in data.get("steps", []):
        detail = ""
        if step["step"] == "broker-down-write":
            detail = (f"业务写落库={step['businessWriteLanded']}"
                      f"（task 行 {step['taskRowsBefore']} → {step['taskRowsAfter']}，"
                      f"event 行 {step['eventRowsBefore']} → {step['eventRowsAfter']}）")
        rows.append(f"| {step['step']} | {step['status']} | {step['expectedStatus']} | {detail} |")
    return f"""## E8 事务消息故障注入

| 步骤 | 实际状态码 | 期望 | 说明 |
| --- | --- | --- | --- |
{chr(10).join(rows)}

| 指标 | 实测 |
| --- | --- |
| 孤儿记录（有事件行但无消费组结果） | **{data.get('orphanRecords')}** |
| 孤儿消息（有通知行但无事件行） | **{data.get('orphanMessages')}** |

「本地事务已提交、broker 确认前崩溃」这一精确注入点由后端集成测试
`ProjectEventMqIntegrationTest#brokerCheckBackCommitsEventWhenAckWasLost` 覆盖：
独立生产者提交事件行后立刻关闭，使 COMMIT 回执丢失，由 broker 回查裁决。
"""


def main() -> None:
    seed = load("seed")
    e5 = load("e5")
    e6 = load("e6")
    e7 = load("e7")
    e8 = load("e8")
    body = f"""# P6 Redis 协作能力与 RocketMQ 项目事务消息：隔离栈与复现脚本（2026-11-29）

> 契约：[p6-redis-collaboration-and-project-events-2026-11-29.md](../../design/p6-redis-collaboration-and-project-events-2026-11-29.md)
> 验收证据目录：`docs/acceptance-evidence/2026-11-30/p6-redis-collaboration-01/`（本目录只放脚本与实测数字）

本目录只放可复现脚本与**实测**数字。所有一次性凭据由 `p6_env.py` 生成到
`target/p6-bench-env/p6.env`（git 忽略），不读写仓库根 `.env`。

## 端口分配（与 P4 / P5 隔离栈并存）

| 组件 | 端口 |
| --- | --- |
| PostgreSQL 17 + pgvector | `27432`（容器 `p6-postgres`） |
| Redis 7 | `27439`（容器 `p6-redis`） |
| MinIO | `29300` / 控制台 `29301` |
| RocketMQ Nameserver | `39880`（容器 `p6-rocketmq-namesrv`，自定义网络 `p6-net`） |
| RocketMQ Broker | `40920`（容器 `p6-rocketmq-broker`，注册地址 `127.0.0.1:40920`） |
| Java 实例 A / B | `18094` / `18096`（管理端口 `18095` / `18097`） |
| Python worker | `19104` |
| mock LLM | `19094` |

## 脚本

| 脚本 | 用途 |
| --- | --- |
| `p6_env.py` | 生成一次性 PG/Redis/MinIO/JWT/Ed25519 凭据与测试账号 |
| `p6_stack.ps1` | 启停隔离容器与 Java 实例（`up` / `down` / `status` / `logs`），启动前核对 JDBC / Redis / RocketMQ 指向 |
| `p6_java.ps1` | 单独启停实例 A 或 B，并切换看板缓存互斥档位（`redisson` / `in-process` / `none`） |
| `run_mock.py` | 复用 P5 的确定性 mock LLM |
| `p6_seed.py` | 管理员登录、Embedding 供应商（Ollama 1024 维）、E5 项目、E7 的 50 人项目 |
| `e5_documents.py` | E5：50 份文档批量上传与索引耗时、旁路接口空闲/负载 P99 |
| `e6_dashboard.py` | E6：双实例热 key 过期、200 并发、三档互斥对照 |
| `e7_feed.py` | E7：50 人项目每秒 10 个事件的扇出吞吐、收件箱读 P99、分页完整性 |
| `e8_transaction.py` | E8：broker 停机注入（503 且业务写不落库）与孤儿核对 |
| `p6_report.py` | 汇总实测结果生成本报告（只写实测数字） |

## 顺序

```powershell
pwsh docs/benchmark/2026-11-29-ai-service-split-p6/scripts/p6_stack.ps1 up
pwsh docs/benchmark/2026-11-29-ai-service-split-p6/scripts/p6_java.ps1 -Instance B -RebuildMutex redisson -Action start
cd ai-collab-ai-worker
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\p6_seed.py
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\e5_documents.py
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\e6_dashboard.py
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\e7_feed.py
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\e8_transaction.py
uv run python ..\\docs\\benchmark\\2026-11-29-ai-service-split-p6\\scripts\\p6_report.py
```

## 实测结果

{section_e5(e5)}
{section_e6(e6)}
{section_e7(e7)}
{section_e8(e8)}
## 隔离栈事实

| 项 | 值 |
| --- | --- |
| E5 项目 | `{(seed or {}).get('e5ProjectId', '未测')}` |
| E7 项目（50 人） | `{(seed or {}).get('e7ProjectId', '未测')}` |
| Flyway 版本 | `110`（`V110__p6_project_event_and_notification_source.sql`） |
| 故障注入范围 | 仅隔离实例（`p6-*` 容器 + `p6-bench-env` 数据卷），未触碰用户 dev 栈 |

## 注意事项

- E5 语料**不能以 `P6 ` 开头**：Tika 的 PPM（`image/x-portable-pixmap`）魔数是
  `P6 <宽> <高> <最大值>`，首行命中该魔数会被判成图片，上传策略以
  「文件内容与文件类型不匹配」拒绝（400）。语料因此以 `AI Collab` 开头。
- 索引 Embedding 必须是 **1024 维**（Java `SystemEmbeddingService.reindex` 的硬约束），
  本次用本机 Ollama 的 `qwen3-embedding:0.6b`；且必须走 `reindex` 通道建索引代，
  普通的 `update` 不会建代，文档会停在 `INDEXING`。
- `p6_java.ps1` 的互斥档位只影响看板缓存的跨实例互斥强度，生产恒为 `redisson`。
"""
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(body, encoding="utf-8")
    print(f"[p6_report] wrote {OUT}")


if __name__ == "__main__":
    main()
