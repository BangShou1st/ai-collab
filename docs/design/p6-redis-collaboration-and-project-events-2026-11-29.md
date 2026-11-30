# P6：Redis 协作能力与 RocketMQ 项目事务消息设计

> **文档状态**：APPROVED FOR IMPLEMENTATION
> **编制日期**：2026-11-29
> **上游方案**：[ai-service-split-and-redis-2026-11-25.md](ai-service-split-and-redis-2026-11-25.md) §9、§10、§13–15
> **源码基线**：`dev @ 28159c03`，Flyway `V1–V109`，本阶段新增迁移 **`V110`**
> **阶段定位**：P6 = Redis 协作功能（§10 中的 Redisson、Feed、未读、在线、日活、限流）+ `project-events` 事务消息

---

## 0. 一句话

**Redis 是协作能力的读模型（可丢、可重建），PostgreSQL 是唯一事实源（不可丢）；`project-events` 事务消息把「业务写 + 审计」和「协作读模型刷新」之间的原子性交给 broker。**

P6 交付三块能力：

1. 看板聚合缓存从「进程内单飞」升级为「逻辑过期 + Redisson 跨实例互斥重建」，Redis 故障时整链路直读数据库。
2. 项目动态（Feed）、未读、在线、日活、AI 调用限流五类协作读模型落到 Redis，阈值与策略全部写进配置。
3. 新增 RocketMQ `project-events` 事务消息主题，三个消费组（`feed-fanout` / `unread-counter` / `notification`）消费，幂等以**数据库条件更新 + 唯一约束**兜底，Redis 去重标记只做性能优化。

---

## 1. 现状盘点（`dev @ 28159c03`）

### 1.1 已有实现

| 能力 | 现状 | 位置 | P6 差距 |
|---|---|---|---|
| 看板缓存 | Cache Aside + 逻辑过期 + **进程内**单飞 + 熔断降级 | `project/application/service/DashboardCacheService` | 无跨实例互斥；双实例下热 key 过期会各回源一次 |
| 定时任务互斥 | Redisson `RLock` + 看门狗（补偿扫描、索引裁剪、Agent 补偿） | `agent/job/*`、`AiJobConfiguration` | 协作侧（未读回刷、Feed 重建）尚无任务 |
| 限流 | **固定窗口** `INCR` + `EXPIRE`（认证、知识问答） | `auth/ratelimit/AuthRateLimiter`、`knowledge/.../KnowledgeRateLimiter` | 非滑动窗口；无「按用途」维度；无 429 语义验证 |
| 审计日志 | `audit_log` 表，`AuditService.write` 写入 | `project/application/service/AuditService` | `audit_log.id` 未被用作事件 ID；无法作为事务回查的事实源 |
| 通知 | `notification` 表 + `is_read`；应用内直接 `notifications.create` | `notification/*` | 无来源事件标识，无法做消费幂等；无 Redis 未读计数 |
| 文档事务消息 | RocketMQ 事务消息 + 半消息 + 状态行回查 | `document/infrastructure/mq/*` | 机制成熟，P6 直接复用 |
| 动态流 | 仅 `audit_log` 的「最近活动」列表 | `ProjectDashboardQueryService` | 无 ZSET、无游标分页、无推/拉策略 |
| 在线 / 日活 | 无 | — | 全新能力 |

### 1.2 可直接复用的既有资产

| 资产 | 复用方式 |
|---|---|
| `RocketMqProducerLifecycle` | 事务生产者懒启动 + `START_FAILED` 重建，直接复用 |
| `RocketMqConsumerLifecycle` | Push 消费者懒启动 + 周期重连，直接复用 |
| `DocumentRegistrationTransactionListener` | 事务回查「以状态行为事实源」的裁决范式，P6 换成「以 `audit_log.id` 为事实源」 |
| `AiJobConfiguration` 的 `RedissonClient` | 地址/认证/库号复用 `spring.data.redis.*`，不引入第二套连接配置 |
| `ProjectAccessGuard` | 项目级资源一律后端强制校验 |
| `GlobalExceptionHandler` + `ErrorCode` | `BusinessException(ErrorCode.X)` → 统一 `ApiResponse`；429 / 503 由错误码自带 HTTP 状态 |

---

## 2. 数据归属（谁是真源）

> 这是 P6 最关键的一条边界：**Redis 里的一切都可以被清空后重建，PostgreSQL 里的一切不能丢。**

| 数据 | 事实源 | Redis 角色 | 丢失后的恢复 |
|---|---|---|---|
| 项目事件（动态条目） | `project_event` 表 | ZSET 读模型（项目级 + 成员级） | `CollaborationRecoveryJob` 从 `project_event` 全量重建 |
| 事件是否已提交 | `audit_log.id = eventId` | 无 | 事务回查按 `eventId` 查 `audit_log` 裁决 |
| 未读状态 | `notification.is_read` | Hash 计数缓存 | 从 `notification` 表重算并 `SET` 回 Redis |
| 未读通知行 | `notification` 表 | 无 | 通知消费组按 `source_event_id` 唯一约束补投 |
| 在线状态 | 无（纯瞬时） | String + TTL / ZSET | 心跳自然重建；无需回放 |
| 日活（DAU） | 无（近似统计） | HyperLogLog | 历史不可回补；当日内随访问自然累积 |
| 看板聚合 | `task` / `milestone` 表 | Cache Aside 缓存 | 回源数据库重建 |
| 限流计数 | 无（瞬时） | ZSET 滑动窗口 | Redis 不可用时降级放行（见 §7.4） |
| 消费去重 | `notification` 唯一约束 + 条件更新 | `aicollab:evt:{group}:{eventId}` | Redis 标记丢失只是退回一次 DB 往返，正确性不变 |

**推论**：任何「Redis 计数 +1」的动作都必须有一条等价的数据库事实，且数据库事实必须先成立。禁止把 Redis 当计数器的唯一来源。

---

## 3. 消息契约（`project-events`）

### 3.1 Topic / 消费组

| 项 | 值 |
|---|---|
| Topic | `project-events` |
| Producer Group | `project-events-producer` |
| Consumer Group A | `feed-fanout` |
| Consumer Group B | `unread-counter` |
| Consumer Group C | `notification` |
| 死信 | `%DLQ%<group>`（compose 预建） |

### 3.2 消息体

```json
{
  "eventId": "uuid",
  "projectId": "uuid",
  "actorId": "uuid|null",
  "eventType": "TASK_CREATED",
  "entityType": "TASK",
  "entityId": "uuid|null",
  "title": "创建了任务「xxx」",
  "occurredAt": "2026-11-29T12:00:00Z",
  "occurredAtMillis": 1793265600000
}
```

RocketMQ 消息键 = `eventId`；UserProperty 同时携带 `projectId` / `eventType` / `actorId` / `entityType` / `entityId`，便于 broker 侧排查与回查。

### 3.3 事件类型

`TASK_CREATED` / `TASK_UPDATED` / `TASK_DELETED` / `MILESTONE_CREATED` / `MILESTONE_UPDATED` / `MILESTONE_DELETED` / `MEMBER_JOINED`

### 3.4 本地事务与回查

```
半消息发出 -> executeLocalTransaction
                   |
                   +-- 业务写（task / milestone / project_member）
                   +-- INSERT audit_log(id = eventId, ...)      <- 事实源
                   +-- INSERT project_event(id = eventId, ...)
                   |
                   +-- 全部提交成功 --> COMMIT_MESSAGE（消息对消费者可见）
                   +-- 任一步失败   --> ROLLBACK_MESSAGE（半消息丢弃，事务已回滚）

broker 回查 -> checkLocalTransaction
                   +-- SELECT 1 FROM project_event WHERE id = eventId --> 存在 --> COMMIT_MESSAGE
                   +-- 不存在                                       --> ROLLBACK_MESSAGE
```

**关键约束**：本地事务必须**在 `executeLocalTransaction` 返回前提交**。因此

- 写路径入口方法**不能**带 `@Transactional`（否则外层事务与内层本地事务的提交时机会分裂）；
- 本地事务由独立 Bean 的 `@Transactional` 方法承载（与 `DocumentRegistrationTransaction` 同范式），
  在 MQ 回调线程上以新事务提交，提交完成后才返回 `COMMIT_MESSAGE`。

**发送失败**（broker 不可用）：本地事务**不执行**，业务写不落库，接口返回 **503**
（`ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE`），由前端重试。

> 「本地事务已提交、但 broker 未确认」的情形（E8 注入点）由 broker 回查兜底：
> `project_event` 里已有 `eventId` -> 提交半消息 -> 消息最终可见，零孤儿。

**回查事实源取 `project_event` 而不是 `audit_log`**（与总方案 §9 的表述有偏差，已在 §12 记录）：
事件行与业务写、`audit_log` 行在**同一个事务**里提交，「事件行存在」等价于「整笔本地事务已提交」；
把事实源放在 `project_event` 可以让审计行保留自己的 action 语义（例如任务状态变更写
`TASK_STATUS_CHANGED` 而不是 `TASK_UPDATED`），而不必强行让 `audit_log.id` 等于事件 ID。

---

## 4. 消费幂等：标记与副作用的顺序

> **红线：禁止「先写去重标记、再做副作用」。**
> 若先写标记，标记写入后副作用失败 -> 消息被重投时会被标记拦下 -> 事件永久漏处理。

P6 采用**「副作用先行 + 幂等副作用 + 后置标记」**三段式：

```
1. 读标记（纯优化，命中即跳过 —— 允许重复执行副作用，不允许漏执行）
2. 执行副作用（必须自身幂等）
3. 写标记 SET aicollab:evt:{group}:{eventId} 1 EX 86400
```

步骤 2 失败 -> 步骤 3 不执行 -> 重投时步骤 1 不命中 -> 重新执行副作用。

### 4.1 三个消费组的副作用幂等手段

| 消费组 | 副作用 | 幂等手段 |
|---|---|---|
| `feed-fanout` | ZSET 追加动态条目 | `ZADD` 同 member 同 score 天然幂等（覆盖写） |
| `unread-counter` | 未读计数 +1 | Lua 原子脚本：`SADD` 已计数集合 + `HINCRBY` 计数；DB 侧用 `notification.unread_counted` 条件更新裁决 |
| `notification` | 插入 `notification` 行 | 唯一约束 `(user_id, source_event_id)` + `ON CONFLICT DO NOTHING` |

### 4.2 `unread-counter` 的数据库条件更新

```sql
-- 第一步：插入通知行（唯一约束挡住重复投递）
INSERT INTO notification (..., source_event_id) VALUES (...)
ON CONFLICT (user_id, source_event_id) DO NOTHING;

-- 第二步：条件更新裁决「本次是否真的产生了新的未读」
UPDATE notification SET unread_counted = true
 WHERE id = :id AND unread_counted = false AND is_read = false
RETURNING id;
```

只有第二步返回了行，才允许 `HINCRBY` Redis 未读计数。

---

## 5. 未读计数的一致性语义

### 5.1 读时清零与新事件并发

清零路径 = **数据库条件更新 + Redis 计数从数据库重算后 `SET`（不是 `DECR`）**：

```
UPDATE notification SET is_read = true, unread_counted = false
 WHERE project_id = :p AND user_id = :u AND is_read = false;
SELECT count(*) FROM notification WHERE project_id = :p AND user_id = :u AND is_read = false;
HSET unread:{p} {u} <上面这个 count>
```

因为清零用 `SET`（覆盖）而不是 `DECR`（递减），与并发到达的新事件**不会产生漂移**：

| 时序 | 结果 |
|---|---|
| 新事件插入 -> 计数 +1 -> 清零 | 清零把该事件一并置为已读，计数归 0 |
| 新事件插入 -> 清零（DB 已置已读）-> 计数 +1 | 计数步骤的 `is_read = false` 条件不成立 -> 不计数 |
| 清零 -> 新事件插入 -> 计数 +1 | 清零之后到达的事件计入未读 |

### 5.2 Redis 数据清空后的恢复

`CollaborationRecoveryJob`（Redisson 锁 `aicollab:lock:collaboration-recovery`）按项目重算：

- 未读计数：从 `notification` 表 `count(*)` 重算并 `SET` 回 Redis；
- Feed ZSET：从 `project_event` 表按 `(created_at, id)` 重建。

### 5.3 定期回刷

同一把 Redisson 锁下，另有一个周期任务把 Redis 未读计数与数据库对齐（防止长期漂移）。

---

## 6. Feed（项目动态）设计

### 6.1 数据结构

| 键 | 类型 | 内容 |
|---|---|---|
| `ai-collab:feed:p:{projectId}` | ZSET | 项目级动态；member = `eventId`，score = `occurredAtMillis` |
| `ai-collab:feed:u:{projectId}:{userId}` | ZSET | 成员级动态（写扩散模式的投递目标） |

每个 ZSET 只保留最近 `feed.max-entries`（默认 1000）条，超出按 rank 裁剪。

### 6.2 稳定游标

**问题**：ZSET 的 score 是毫秒时间戳，同一毫秒内的多条事件 score 相同，纯 score 游标会漏读或重读。

**方案**：游标是 **`(score, member)` 二元组**，member 是 UUID（唯一且稳定）。

游标编码：`base64url("{score}|{member}")`，不透明字符串，解析失败一律当作首页。

翻页由 **Lua 脚本**原子完成（`ZRANGEBYSCORE` 无法在同一 score 内按 member 过滤）：

```lua
-- 首页
ZREVRANGE key 0 limit-1 WITHSCORES
-- 后续页：(score, member) 严格之前
--   1) 同 score 且 member < cursor.member 的部分（ZREVRANGEBYSCORE 取整桶后按 member 过滤）
--   2) score < cursor.score 的部分（ZREVRANGEBYSCORE key (score -inf LIMIT 0 remaining）
```

ZSET 对同 score 的 `ZREVRANGEBYSCORE` 返回顺序是 **member 逆字典序**，与「`(score, member)` 严格降序」的定义一致，因此分页**不漏不重**。

### 6.3 推 / 拉策略

阈值 `collaboration.feed.push-threshold`（默认 **200**，可配置）。

| 成员数 | 模式 | 写入 | 读取 |
|---|---|---|---|
| <= 200 | **推（写扩散）** | 事件同时写入项目级 ZSET 与**每个成员**的个人 ZSET | 只读个人 ZSET |
| > 200 | **拉（读扩散）** | 只写项目级 ZSET | 读项目级 ZSET，按游标合并过滤 |

两种模式下最终都经过同一个 Lua 游标分页脚本，读接口形态一致。

### 6.4 访问隔离

- 读接口**先** `access.requireMember(projectId, userId)`，再读 Redis —— 权限在服务端强制，Redis 命中不构成越权。
- 个人 ZSET 的 key 含 `userId`，不存在跨用户串用。
- 成员被移除时：删除其个人 ZSET 与未读计数，并清除其在线标记；此后 `requireMember` 直接拒绝。
- 成员加入时：从项目级 ZSET 回填其个人 ZSET（推模式）。

---

## 7. 在线、日活与限流

### 7.1 在线心跳（TTL）

| 键 | 类型 | TTL | 用途 |
|---|---|---|---|
| `ai-collab:online:u:{userId}` | String | 60s | 全站在线判定（存在即在线） |
| `ai-collab:online:p:{projectId}` | ZSET | — | 项目在线成员；score = 最后心跳毫秒，读时裁掉过期成员 |

心跳由认证后的请求拦截器刷新；不额外引入后台任务。

### 7.2 项目日活（HyperLogLog）

`ai-collab:dau:p:{projectId}:{yyyyMMdd}` -> `PFADD userId`，`PFCOUNT` 取基数。

**如实声明**：HyperLogLog 是**近似**统计（标准误差约 0.81%），不是精确计数；
Redis 清空后当日历史不可回补。验收只断言「同一用户重复访问不重复增长」与「跨用户正确增长」。

### 7.3 Lua 滑动窗口限流

按 **用户 + 用途** 维度，key = `ai-collab:rl:{purpose}:{userId}`。

```lua
-- KEYS[1] = 窗口 ZSET
-- ARGV[1] = nowMillis, ARGV[2] = windowMillis, ARGV[3] = limit, ARGV[4] = member
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)   -- 清掉窗口外的记录
local count = redis.call('ZCARD', KEYS[1])
if count >= limit then
  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
  return {0, limit, oldest_score}                              -- 拒绝，并给出最早占用时刻
end
redis.call('ZADD', KEYS[1], now, member)
redis.call('PEXPIRE', KEYS[1], window)
return {1, count + 1, 0}
```

`member` 必须唯一（`nowMillis-随机数`），否则同毫秒请求会互相覆盖导致**少计**。

用途（purpose）：`qa`（知识问答）、`agent`（协作 Agent）、`planning`（AI 规划）、`feed`（动态读取）。

超限抛 `BusinessException(ErrorCode.COLLABORATION_RATE_LIMITED)`，HTTP **429**。

### 7.4 Redis 故障降级

| 能力 | Redis 不可用时的行为 |
|---|---|
| 限流 | **放行**（fail-open）+ 进程内滑动窗口兜底。理由：限流是成本保护，完全关闭会让刷模型费用无上界；保留同实例内的保护能力 |
| Feed | 直接读数据库 `project_event`（按游标分页） |
| 未读 | 直接读数据库 `notification` 计数 |
| 在线 | 判定为离线（无心跳数据） |
| 日活 | 跳过当日统计 |
| 看板缓存 | 熔断打开 -> 直读数据库（既有行为） |

---

## 8. 看板缓存的跨实例互斥

### 8.1 三层结构

```
读请求
  +-- 命中且未逻辑过期 -------------> 直接返回
  +-- 命中但逻辑过期 --> 返回旧值(stale) + 异步重建
  |                        +-- 进程内单飞占槽 -> 抢 Redisson 锁 -> 回源 -> 回填 -> 释放锁
  +-- 未命中 ----------> 同步回源（进程内单飞 -> Redisson 锁 -> 双检 -> 回源 -> 回填）
```

### 8.2 锁

- Redisson `RLock`，键 `aicollab:lock:dashboard:rebuild:{cacheKey}`；
- `tryLock(waitTime, -1, MILLISECONDS)`：`leaseTime = -1` 启用**看门狗续期**，实例崩溃后锁自动释放；
- 逻辑过期路径 `waitTime = 0`（抢不到就返回旧值，不阻塞读）；
- 冷 miss 路径 `waitTime` 有限（默认 2s），抢不到则直接回源（保可用性，允许偶发重复回源）。

### 8.3 互斥强度可配置

`dashboard.cache.rebuild-mutex`：

| 值 | 语义 | 用途 |
|---|---|---|
| `redisson`（默认） | 进程内单飞 + Redisson 跨实例互斥 | 生产 |
| `in-process` | 仅进程内单飞 | E6 对照组 |
| `none` | 无互斥 | E6 对照组 |

> **为什么保留这个配置**：总方案 §15 的 E6 明确要求「无锁 / 进程内单飞 / Redisson」三组同口径对比。
> 这三档不是「功能模式开关组合」，而是**同一互斥语义的三档强度**，只在验收与压测中切换，
> 生产恒为 `redisson`。与总方案 §10「推/拉阈值写进配置，不做开关组合」的约束不冲突。

### 8.4 一致性边界（如实声明）

- 失效（写）走**物理 DEL**，刷新（TTL 到期）走**逻辑过期 + 异步重建**；写后立即可见。
- 提交后 DEL 与并发回填之间存在竞态：读者可能在写提交后把旧查询结果写回缓存，
  该条目从回填起最多保留「逻辑 TTL + 300s 物理宽限」。
- 主从切换可能导致锁丢失：此时可能出现**两个实例同时回源**（回源是只读聚合查询，重复无害），
  但缓存值仍然一致 —— 这是「有界最终一致」，不是强一致。

---

## 9. 定时任务与分布式锁

| 任务 | 锁键 | 周期 | 职责 |
|---|---|---|---|
| `CollaborationRecoveryJob` | `aicollab:lock:collaboration-recovery` | 60s | Redis 数据重建、未读计数回刷、Feed 重建 |
| `ProjectEventReconcileJob` | `aicollab:lock:project-event-reconcile` | 5min | 对账 `project_event` 与 Redis Feed，修复漏投 |

锁统一 `tryLock(0, -1, MILLISECONDS)`（不等待 + 看门狗续期）：抢不到就跳过本轮，多实例下只有一台执行。

**一致性兜底**：锁只保证「不并发执行」，不保证「一定执行」。每个任务都必须能**重复执行且幂等**
（条件更新 / 唯一约束 / epoch），锁丢失最多导致重复扫描，不允许导致数据错误。

---

## 10. 验收口径（E5–E8）

> 数字只写实测值。隔离栈（独立 compose project、独立端口、独立数据卷）与日常开发栈物理隔离，
> 故障注入只作用于隔离实例。

### E5：一次上传 50 份文档

| 指标 | 口径 |
|---|---|
| 全部索引耗时 | 从第 1 份上传受理到第 50 份 `READY` 的墙钟时间 |
| 其他接口 P99（空闲） | 索引期间轮询一个只读接口的 P99（空闲基线） |
| 其他接口 P99（负载） | 索引期间同一只读接口的 P99 |

### E6：双实例看板热 key 过期，200 并发

| 组 | 配置 | 指标 |
|---|---|---|
| 无锁 | `dashboard.cache.rebuild-mutex=none` | 回源次数、P99 |
| 进程内单飞 | `=in-process` | 回源次数、P99 |
| Redisson | `=redisson` | 回源次数、P99 |

回源次数 = DB 侧聚合查询实际执行次数（用计数探针），不是估算。

### E7：50 人项目每秒写 10 个事件

| 指标 | 口径 |
|---|---|
| 扇出吞吐 | 每秒消费并落库的事件数 |
| 收件箱读 P99 | 读收件箱接口的 P99 |
| 分页完整性 | 遍历全部分页，条目数 == 事件数，无重复无遗漏 |

### E8：事务消息故障注入

注入点：**本地事务提交后、broker 确认前**。

| 指标 | 口径 |
|---|---|
| 孤儿记录 | `audit_log`/`project_event` 有行但对应事件未出现在任何消费组的结果中 |
| 孤儿消息 | 消息已被消费组处理但没有对应 `audit_log` 行 |
| 回查生效 | broker 回查后消息最终可见 |

### 通用判定

- E5–E8 任一项不达标 -> 定位 -> 修复 -> 重跑，报告只写重跑后的实测数字。
- 全量后端 `mvnw verify`、Python `pytest`、前端 `lint/typecheck/test/build` 全绿。
- 涉及用户入口的页面走 `bsk` 验收。

---

## 11. 数据库变更（`V110`）

```sql
-- 项目事件（Feed 的事实源 + 事务回查的辅助表）
CREATE TABLE project_event (
    id uuid PRIMARY KEY,                       -- = audit_log.id = 事件 ID
    project_id uuid NOT NULL REFERENCES project(id) ON DELETE CASCADE,
    actor_id uuid REFERENCES app_user(id) ON DELETE SET NULL,
    event_type varchar(60) NOT NULL,
    entity_type varchar(60),
    entity_id uuid,
    title varchar(200) NOT NULL,
    payload jsonb NOT NULL DEFAULT '{}'::jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_project_event_type CHECK (event_type IN (
        'TASK_CREATED','TASK_UPDATED','TASK_DELETED',
        'MILESTONE_CREATED','MILESTONE_UPDATED','MILESTONE_DELETED','MEMBER_JOINED'))
);
CREATE INDEX idx_project_event_project_time ON project_event(project_id, created_at DESC, id DESC);

-- 通知：来源事件 + 未读计数裁决位
ALTER TABLE notification ADD COLUMN source_event_id uuid;
ALTER TABLE notification ADD COLUMN unread_counted boolean NOT NULL DEFAULT false;
CREATE UNIQUE INDEX uq_notification_source_event
    ON notification(user_id, source_event_id) WHERE source_event_id IS NOT NULL;
```

`notification.source_event_id` 不建外键：通知行的生命周期独立于事件行，事件删除不应级联删通知。

---

## 12. 与上游方案的对齐与偏离

| 上游条款 | 本设计 | 说明 |
|---|---|---|
| §9 `project-events` 事务消息 | 一致 | topic / 消费组 / 幂等标记格式均按 §9 |
| §9 回查按 `eventId` 查已提交记录 | **偏离（已记录）** | 事实源取 `project_event.id`（与业务写、审计行同事务提交）；这样审计行可以保留自己的 action 语义，总方案 §9「按 eventId 查已提交记录」的要求仍然满足 |
| §10 ZSET 动态流 + 游标分页 | 一致 | 游标细化为 `(score, member)` 二元组，解决同毫秒重复 score |
| §10 Hash 未读计数 | 一致 | 但用「DB 条件更新裁决 + Redis 覆盖式回写」保证并发一致性 |
| §10 推/拉阈值 200 | 一致 | 阈值写进配置 `collaboration.feed.push-threshold` |
| §10 Redisson 互斥重建 | 一致 | 增加 `rebuild-mutex` 三档强度供 E6 对照 |
| §10 Lua 滑动窗口 | 范围收敛 | 认证 / 问答的**既有**固定窗口限流**不改**（不属 P6 范围，且改动会波及登录路径）；P6 新增的协作限流按滑动窗口实现 |

### 实施期补充的两条记录

1. **配置写法**：P6 新增的配置项在 `application.yml` 里写成 `"${ENV:default}"` 形式，与仓库既有风格一致；
   环境变量优先由 Spring Boot 的宽松绑定直接覆盖同名属性（如 `COLLABORATION_FEED_MAX_ENTRIES`）。
2. **压测语料不能以 `P6 ` 开头**：Tika 的 PPM（`image/x-portable-pixmap`）魔数是
   `P6 <宽> <高> <最大值>`，正文首行以 `P6 ` 开头会被判成图片，上传策略按
   「文件内容与文件类型不匹配」拒绝（400）。E5 语料因此以 `AI Collab` 开头。

---

## 13. 已知限制（如实声明）

1. **日活是近似值**：HyperLogLog 标准误差约 0.81%，不能当精确 DAU 用。
2. **在线状态是最终一致的**：心跳 TTL 60s，被移除成员的在线标记最长 60s 才消失。
3. **推模式写扩散有上限**：成员数 <= 200 时每事件写 200 个 ZSET；超过阈值自动切拉模式。
4. **未读计数是缓存**：Redis 里的计数可能与数据库短暂漂移，周期任务会回刷对齐。
5. **限流在 Redis 故障时降级为进程内窗口**：跨实例保护能力下降，需结合告警观察。
6. **历史 DAU 不可回补**：Redis 清空后当日之前的统计丢失。
