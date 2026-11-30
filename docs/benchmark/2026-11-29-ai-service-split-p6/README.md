# P6 Redis 协作能力与 RocketMQ 项目事务消息：隔离栈与复现脚本（2026-11-29）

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
| `e8_transaction.py` | E8：broker 停机注入（503 且业务写不落库）、注入 eventId 回查与消费核对、孤儿核对 |
| `p6_report.py` | 汇总实测结果生成本报告（只写实测数字） |

## 顺序

```powershell
pwsh docs/benchmark/2026-11-29-ai-service-split-p6/scripts/p6_stack.ps1 up
pwsh docs/benchmark/2026-11-29-ai-service-split-p6/scripts/p6_java.ps1 -Instance B -RebuildMutex redisson -Action start
cd ai-collab-ai-worker
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\p6_seed.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\e5_documents.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\e6_dashboard.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\e7_feed.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\e8_transaction.py
uv run python ..\docs\benchmark\2026-11-29-ai-service-split-p6\scripts\p6_report.py
```

> E8 的 Java helper 依赖由 `e8_transaction.py` 通过后端 Maven
> `dependency:copy-dependencies` 复制到 `target/p6-bench-env/lib/`（git 忽略）；
> 仓库不提交任何 jar / class。

## 实测结果

> 以下为 **2026-11-30 隔离栈最终复跑**的实测值；对应脱敏证据见
> `docs/acceptance-evidence/2026-11-30/p6-redis-collaboration-01/`。

## E5 一次上传 50 份文档

| 指标 | 实测 |
| --- | --- |
| 文档数 | 50 |
| 上传受理耗时 | 5.415 s |
| 全部索引完成耗时（第 1 份受理 → 第 50 份 READY） | **849.406 s** |
| 全部 READY | 是（残留待处理 0） |
| 旁路只读接口空闲 P50 / P99 | 20.30 ms / 27.90 ms（采样 61 次） |
| 旁路只读接口负载 P50 / P99 | 29.97 ms / **38.83 ms**（采样 10517 次） |
| 旁路只读接口负载最大延迟 | 65.83 ms |
| 空闲均值 / 负载均值 | 21.03 ms / 30.22 ms |
| 负载 P99 / 空闲 P99 | 1.39 倍 |

旁路接口固定为 `GET /api/v1/projects/{id}/dashboard`（项目概览聚合查询）。

## E6 双实例看板热 key 过期（200 并发）

| 互斥档位 | 并发 | 回源次数 | P50 | P99 | 最大 |
| --- | --- | --- | --- | --- | --- |
| none | 200 | **2** | 344.28 ms | 501.83 ms | 517.48 ms |
| in-process | 200 | **2** | 337.35 ms | 504.04 ms | 520.30 ms |
| redisson | 200 | **1** | 298.32 ms | 574.51 ms | 603.32 ms |

- 回源次数 = 两个实例 `dashboard.cache.operations{result=source_load}` 的增量之和
  （探针在真正回源数据库前自增，不是估算）；
- 热 key = 同一项目的看板聚合键，先预热再等逻辑 TTL（隔离栈 30s）过期；
- 200 个并发读在两个实例间各 100 个。

## E7 50 人项目每秒写 10 个事件

| 指标 | 实测 |
| --- | --- |
| 写入事件数 | 200（10 事件/秒 × 20 秒） |
| 写入耗时 | 25.499 s |
| 扇出完成耗时（首笔写入 → 50 名成员未读计数全部追平） | 26.883 s |
| 扇出吞吐 | **7.44 事件/秒** |
| 收件箱读 P50 / P99 | 31.34 ms / **94.80 ms**（采样 200 次） |
| 分页页数 | 8 |
| 分页取回条目 / 去重后条目 | 200 / 200 |
| 重复条目 | **0** |
| 相对写入事件遗漏 | **0** |

## E8 事务消息故障注入

| 步骤 | 实际状态码 | 期望 | 说明 |
| --- | --- | --- | --- |
| broker-down-write | 503 | 503 | 业务写落库=False（task 行 5 → 5，event 行 10 → 10） |
| broker-recovered-retry | 201 | 201 |  |

| 指标 | 实测 |
| --- | --- |
| 孤儿记录（有事件行但无消费组结果） | **0** |
| 孤儿消息（有通知行但无事件行） | **0** |
| 注入 eventId 的 Broker 回查与消费 | `checkBackConsumed=true`（未读消费行 51） |

「本地事务已提交、broker 确认前崩溃」这一精确注入点由后端集成测试
`ProjectEventMqIntegrationTest#brokerCheckBackCommitsEventWhenAckWasLost` 覆盖：
独立生产者提交事件行后立刻关闭，使 COMMIT 回执丢失，由 broker 回查裁决。

## 隔离栈事实

| 项 | 值 |
| --- | --- |
| E5 项目 | `39bb1ece-a517-42f9-8840-6cc6ebd97d17` |
| E7 项目（50 人） | `49739908-3b5a-47d0-830a-4696644d6d44` |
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
