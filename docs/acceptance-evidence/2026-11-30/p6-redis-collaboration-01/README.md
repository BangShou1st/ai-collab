# P6 Redis 协作与项目事件验收证据（2026-11-30）

> 任务：P6 = Redis 协作读模型 + RocketMQ `project-events` 事务消息
> 环境：隔离栈（独立 compose project / 端口 / 卷），PG 17 + Redis 7 + RocketMQ 5.3.3 + 双 Java 实例
> 设计：[docs/design/p6-redis-collaboration-and-project-events-2026-11-29.md](../../../design/p6-redis-collaboration-and-project-events-2026-11-29.md)

## 1. 本轮修复

| 缺陷 | 现象 | 修复 |
| --- | --- | --- |
| 审批事务边界 | 审批入口 `@Transactional` + MQ 回调同步执行本地事务，回调加入外层事务；Broker 在 PG 提交前收到 COMMIT。业务写后回滚会留下「已提交业务行 + 半消息已消费」 | `ProjectEventPublicationService.publish` 检测活动事务后改为：发半消息 → 本地写加入调用方事务 → `afterCommit` 确认。新增 `ProjectEventMessenger.stage/confirm/abort` |
| E6 重复计数 | 异步重建路径连续两次 `record("source_load")`，回源次数虚高 | 删除重复计数 |
| E6 过期判定 | 用 `stale` 指标等待过期，但无读请求时指标不自增，导致以混合命中样本压测 | 直接读 Redis 信封 `logicalExpireAtMillis`，精确等待；每档新建项目 |
| E8 回查无人应答 | helper 用独立 producer group 且发完即退出，Broker 回查落到离线实例 | helper 保持在线等待回查，回查后打印状态；孤儿核对限定本次运行窗口 |
| 双实例启动竞态 | 两个实例并发执行演示账号「先查后插」，实例 B 唯一键冲突启动失败 | 捕获 `DuplicateKeyException` 按已存在处理 |
| Redisson 装配回归 | 协作恢复任务依赖 Redisson，但装配条件只覆盖 AI 作业开关，恢复测试拿不到客户端 | 条件增加 `collaboration.recovery.enabled`；切片测试保持显式开关 |
| MQ 消费者阻塞启动 | 项目事件消费者在 `start()` 内同步拉路由，Broker 不可达时拖住 Spring 启动与测试上下文 | 启动改到后台串行接入，失败由周期重连兜底 |
| 看板停机首调用 | 熔断打开后仍去抢 Redisson 锁，客户端重试把首次降级调用拖到 11s | 熔断打开时直接短路跨实例锁 |
| 动态页刷新 | 「刷新」只重载列表，不刷新未读数，新事件后看不到「标为已读」 | 刷新同时更新列表与未读/在线元数据，并补组件测试 |
| E5 令牌过期 | 50 份真实索引超过 15 分钟令牌窗口，轮询 401 | 等待期间自动重登 |
| E5 项目上限 | 复用旧项目已达 100 份上限 | 每次新建 E5 项目 |
| 前端 API 单测 | 缺少 Pinia 激活，`http-client` 拦截器报错 | 测试内 `setActivePinia` |

## 2. 审批事务一致性（真实 PG + RocketMQ）

回归测试：`AgentApprovalTransactionMqIntegrationTest`（2/2 通过）

| 用例 | 断言 |
| --- | --- |
| 业务写后强制回滚 | 任务/提案/账本/审计/事件行一起不可见；8s 内无任何消费痕迹 |
| 正常批准 | 任务 1 行、提案 APPROVED、账本 SUCCEEDED、审计 1 行、事件 1 行；三消费组各 1 |
| 同幂等键重试 | 业务写仍 1 行，审计/事件不增，通知/未读不重复 |

负向验证：临时把发布路径退回同步回调后，回滚用例失败（残留 1 行），确认修复必要。

## 3. E5–E8 实测

| 项 | 指标 | 实测 |
| --- | --- | --- |
| E5 | 50 份全部 READY | 849.4s（上传 5.4s） |
| E5 | 空闲 / 负载 P99 | 27.9ms / 38.83ms |
| E6 | 回源次数（none / in-process / redisson） | 2 / 2 / 1 |
| E6 | P99（none / in-process / redisson） | 501.83ms / 504.04ms / 574.51ms |
| E6 | 成功请求 | 三档均 200/200 |
| E7 | 扇出吞吐 | 7.44 事件/s（200 事件，26.9s） |
| E7 | 收件箱读 P99 | 94.8ms |
| E7 | 分页完整性 | 200 条，0 重复，0 遗漏 |
| E8 | Broker 不可用写 | 503，业务写/事件行均不落库 |
| E8 | 恢复后重试 | 201 |
| E8 | 注入 eventId 回查 | `checkBackConsumed=true`，未读 51 行 |
| E8 | 孤儿记录 / 孤儿消息 | 0 / 0 |

## 4. 全量门禁

| 门禁 | 结果 |
| --- | --- |
| 后端 `mvnw verify` | 2131 项，0 失败 / 0 错误 / 53 跳过，`BUILD SUCCESS`（31:00） |
| Python pytest | 1038 passed / 4 skipped（跳过项为未提供 golden fixture / 数据库） |
| 前端 lint | 0 error（67 warning，存量） |
| 前端 typecheck | 通过 |
| 前端 test | 76 文件 / 546 用例通过 |
| 前端 build | 通过（chunk 体积告警为存量） |

## 5. 页面验收（bsk）

- 登录 → 项目动态：列表渲染、时间与文案正确；
- 分页：28 条时「加载更多」出现，点击后追加且按钮消失；
- 未读清零：成员项目未读 1 → 点击「标为已读」→ 0（数据库计数 0、版本递增）。

截图归档（仓库外）：

- `E:\project\_archive\ai-collab-archive\2026-11-30\p6-redis-collaboration\screenshots\project-activity.png`
- `E:\project\_archive\ai-collab-archive\2026-11-30\p6-redis-collaboration\screenshots\project-activity-final.png`

## 6. 文件清单与 SHA-256

| 文件 | SHA-256 |
| --- | --- |
| `e5.json` | `3BDFC0983C898543985169C627EE443FE0F811C1BDFB035216C2B846374E1A31` |
| `e6.json` | `8457B2AE247AAAEDB7801527167D66DF79A93E91ECB6CCC58945EDBCF7AD059C` |
| `e7.json` | `9B14F2E03A1E1D3F88856D29AF687CB69174EFA55B7006831DFF44DBFBFAF2E58` |
| `e8.json` | `46CE820410CB81F0E4B7FB1E0AE82EE15CDC1AA25281F437E57CFB95840758DB` |
| `project-activity.png`（仓库外归档） | `3BD92AE0F3378FDA3904518383EEC67B648731B37E30299F500452808DFEAC0D` |
| `project-activity-final.png`（仓库外归档） | `B628BA811E41028FB35F84E35FBA7B460DB04E583DCBBAFBBA8496AC95D61EFD` |

截图不提交 Git，归档目录：`E:\project\_archive\ai-collab-archive\2026-11-30\p6-redis-collaboration\screenshots\`。

> 哈希口径：与 P4 一致，取 **Git 入库字节**（`.gitattributes` 规范化为 LF）计算，
> 即 `git archive HEAD docs/acceptance-evidence/2026-11-30/p6-redis-collaboration-01` 取出后的真实字节；
> Windows 工作区 CRLF 副本的哈希与本表不同，不要按工作区文件复算。
