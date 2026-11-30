# P6-REDIS-COLLABORATION-01 交付报告（2026-11-30）

## 交付状态与基线

- 开工基线：`dev == origin/dev == 28159c03`；本轮 33 项 P6 变更原先均未提交，全部保留并收口。
- 交付分支：`dev`。按仓库约定直接提交 `dev`，不合并 `main`、不 force push。
- 状态：`IMPLEMENTED / LOCAL_PASS`。远端同 SHA CI 结果以推送后的回执为准，不在本报告预先声明。
- 本报告与代码、证据、复现脚本同批提交；报告无法自包含自身提交 SHA，最终 SHA 由交付回执给出。

## 1. 审批事务一致性

### 问题

RocketMQ 事务生产者会在 `sendMessageInTransaction` 调用内同步执行本地事务回调。Agent 审批入口本身有 `@Transactional`，Spring 默认传播让回调加入审批外层事务，Broker 因而在 PostgreSQL 提交之前就收到 COMMIT。

### 修复

- `ProjectEventMessenger` 增加 `stage / confirm / abort / supportsStagedTransaction` 能力。
- `RocketMQProjectEventMessenger` 以半消息发送，提交后用
  `MessageAccessor.putProperty(MessageConst.PROPERTY_TRANSACTION_PREPARED)` 与
  `getDefaultMQProducerImpl().endTransaction(...)` 确认。
- `ProjectEventPublicationService.publish` 检测到调用方活动事务且门面支持 staged 时，改为
  「发半消息 → 本地写加入调用方事务 → afterCommit 确认」，回滚时 abort。
- 原有语义保留：发送失败仍返回 **503** 且不执行本地事务；Broker 回查仍以
  `project_event` 事实源裁决；消费侧幂等不变。

### 实测证据

回归：`AgentApprovalTransactionMqIntegrationTest`（真实 PostgreSQL 17 + RocketMQ 5.3.3），2/2 通过。

| 用例 | 断言 |
| --- | --- |
| 业务写完成后强制外层回滚 | 任务/里程碑、提案、账本、审计、事件行全部不可见；8s 内无任何消费痕迹 |
| 正常批准 | 业务写 1 行、提案 `APPROVED`、账本 `SUCCEEDED`、审计 1 行、事件 1 行；三个消费组各消费 1 次 |
| 同幂等键重试 | 业务写仍 1 行，审计/事件不增，通知与未读不重复 |

负向验证：临时把发布路径退回同步回调后，回滚用例失败并残留 1 行，确认该修复必要。

## 2. E5–E8 实测

> 隔离栈：独立 `p6-*` 容器、独立端口与数据卷；PG 17 + Redis 7 + RocketMQ 5.3.3 + 双 Java 实例。
> 脱敏证据：`docs/acceptance-evidence/2026-11-30/p6-redis-collaboration-01/`。

### E5 一次上传 50 份文档

| 指标 | 实测 |
| --- | --- |
| 上传受理耗时 | 5.415 s |
| 全部索引完成 | 849.406 s（50/50 READY，残留 0） |
| 旁路只读接口空闲 P99 | 27.90 ms |
| 旁路只读接口负载 P99 | 38.83 ms |

### E6 双实例看板热 key 过期（200 并发）

| 档位 | 回源次数 | P99 | 成功 |
| --- | --- | --- | --- |
| none | 2 | 501.83 ms | 200/200 |
| in-process | 2 | 504.04 ms | 200/200 |
| redisson | 1 | 574.51 ms | 200/200 |

本轮修复：删除异步重建路径重复的 `source_load` 计数；脚本改为读取 Redis 信封
`logicalExpireAtMillis` 精确等待逻辑过期，并按档位新建项目。另修复熔断打开后仍抢
Redisson 锁导致停机首调用 11.1s 的问题（现在熔断期直接短路锁）。

### E7 50 人项目每秒写 10 个事件

| 指标 | 实测 |
| --- | --- |
| 事件数 | 200 |
| 扇出吞吐 | 7.44 事件/s（26.883 s） |
| 收件箱读 P99 | 94.80 ms |
| 分页完整性 | 200 条 / 0 重复 / 0 遗漏（8 页） |

### E8 事务消息故障注入

| 项 | 实测 |
| --- | --- |
| Broker 停机写 | 503；任务行 5→5、事件行 10→10（均未落库） |
| 恢复后重试 | 201 |
| 注入 eventId 的 Broker 回查 | `checkBackConsumed=true`；未读消费行 51 |
| 孤儿记录 / 孤儿消息 | 0 / 0（限定本次运行窗口） |

本轮修复：E8 helper 改为独立 producer group 但**保持在线等待 Broker 回查**，回查后打印状态；
孤儿核对限定本次运行时间窗。helper 运行时依赖改由后端 Maven
`dependency:copy-dependencies` 解析到 `target/`，仓库不提交 jar/class。

## 3. 全量门禁

| 门禁 | 结果 |
| --- | --- |
| 后端 `mvnw verify` | **BUILD SUCCESS**；2131 项，0 失败 / 0 错误 / 53 跳过（31:00） |
| Python pytest | 1038 passed / 4 skipped（缺少 golden fixture / golden DB，属既有跳过） |
| 前端 lint | 0 error（67 warning，存量） |
| 前端 typecheck | 通过 |
| 前端 test | 76 文件 / 546 用例通过 |
| 前端 build | 通过（chunk 体积告警为存量） |

本轮新增门禁相关修复：

- 协作恢复任务在 `collaboration.recovery.enabled=true` 时装配 Redisson，恢复用例可执行；
- 项目事件消费者启动改到后台串行接入，Broker 不可达不再阻塞 Spring 启动与测试上下文；
- 看板集成测试关闭项目事件 MQ（测试环境无 Broker），审批回滚单测改为断言零副作用；
- 动态页「刷新」同时刷新列表与未读/在线元数据，并新增组件测试。
- 新增 `ProjectEventComposeContractTest`：锁定 local/staging/prod 的 topic、三个消费组与 DLQ，
  并防止映射键重复/缩进错误（本轮实际修掉了 staging 的一处 YAML 缩进错误）。

## 4. Compose 与配置

- `compose.local.yml`、`compose.staging.yml`、`compose.prod.yml` 均补充
  `project-events` topic、三个消费组（`feed-fanout` / `unread-counter` / `notification`）
  及各自 `%DLQ%`，并下发 `ROCKETMQ_PROJECT_EVENT_*` 环境变量。
- `docker-compose.yml` 原有配置已含上述内容，本轮清理了重复的 `ROCKETMQ_PROJECT_EVENT_*` 键。

## 5. 页面验收（bsk）

- 登录 → 项目动态：列表、时间、事件文案渲染正常；
- 分页：28 条时出现「加载更多」，点击后追加且按钮消失；
- 未读清零：成员项目未读 1 → 点击「标为已读」→ 0（数据库 `unread_count=0`，版本递增）。

截图归档（仓库外，不提交 Git）：

- `E:\project\_archive\ai-collab-archive\2026-11-30\p6-redis-collaboration\screenshots\project-activity.png`
  （SHA-256 `3BD92AE0F3378FDA3904518383EEC67B648731B37E30299F500452808DFEAC0D`）
- `E:\project\_archive\ai-collab-archive\2026-11-30\p6-redis-collaboration\screenshots\project-activity-final.png`
  （SHA-256 `B628BA811E41028FB35F84E35FBA7B460DB04E583DCBBAFBBA8496AC95D61EFD`）

## 6. 证据清单与 SHA-256

| 文件 | SHA-256 |
| --- | --- |
| `e5.json` | `3BDFC0983C898543985169C627EE443FE0F811C1BDFB035216C2B846374E1A31` |
| `e6.json` | `8457B2AE247AAAEDB7801527167D66DF79A93E91ECB6CCC58945EDBCF7AD059C` |
| `e7.json` | `9B14F2E03A1E1D3F88856D29AF687CB69174EFA55B7006831DFF44DBFBFAF2E58` |
| `e8.json` | `46CE820410CB81F0E4B7FB1E0AE82EE15CDC1AA25281F437E57CFB95840758DB` |

> 哈希口径与 P4 一致：取 Git 入库字节（LF 规范化）计算，Windows 工作区 CRLF 副本哈希不同。

## 7. 剩余限制

- 日活使用 HyperLogLog，**近似**统计（标准误差约 0.81%），Redis 清空后当日历史不可回补。
- 在线状态为 TTL 心跳，是**有界最终一致**，不是强一致；读时裁掉过期成员。
- E6 的 Redisson 档回源最少（1 次），但 P99 未优于另外两档（574.51ms vs 501.83/504.04ms），
  跨实例锁本身有固定开销；这是用延迟换回源次数的取舍，不是性能优势。
- E5 全量索引 849.406s 受本机 Ollama 1024 维 embedding 吞吐限制，属隔离栈实测，不代表生产容量。
- E8 helper 依赖本地 Maven 仓库缓存；离线且未构建过后端时需先执行一次后端构建。
- 前端 lint 仍有 67 条存量 warning；构建仍有存量 chunk 体积告警，本轮未扩大范围处理。
