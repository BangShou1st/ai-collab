# P7 Staging 部署与验收 Runbook（InstaBox `box-aae54f`）

> 目标：把 `dev` 的 P7 提交部署到 `box-aae54f` 上的 `ai-collab-staging` compose 项目，
> 并用 `bsk` 做端到端验收。**部署提交必须与 `dev` 上同一提交一致。**

---

## 0. 前置事实（2026-11-30 只读核对结论）

| 项 | 值 |
| --- | --- |
| Box | `box-aae54f` / `m_agqyc3kteqehqgazwefpmhwulu`，Debian 13，4 vCPU / 8192 MiB，root 16G，`/data` 20G |
| CLI | `instabox` 不在 PATH，用 `npx --yes instabox@latest <cmd>` |
| Compose 项目 | **只有一个** `ai-collab-staging`（17 个容器），无任何生产项目 |
| 数据库 | 只有一个 PostgreSQL 实例、只有一个库 `ai_collab_staging`（角色 `ai_collab_staging`）；`ai_index` / `ai_runtime` schema 已存在但为空 |
| 公网入口 | Instabox edge → box `:8443` → `docker-proxy` → nginx `proxy` 容器 `:80` → `upstream app_backend { app-1-edge:8080; app-2-edge:8080; }`；宿主机**没有** nginx/caddy/traefik |
| 宿主机监听端口 | `22`(sshd)、`8443`(staging)、`3425`(magpie 网关，与本项目无关)、`6080`(desktop, private)；`9443`("devstaging") 已发布但**无人监听**（历史残留，建议 unpublish） |
| 现行版本 | 镜像 `ai-collab-backend:p1-a0cfa44f` + `ai-collab-ai-worker:p1-459208bb`（P1 期）；DB Flyway 最高 **V104** |
| 目标版本 | `dev` 的 P7 提交；迁移 **V105 → V111**；拓扑不变（14 个常驻服务 + `edge`/`data` 网络） |
| 远端仓库 | `/data/home/repo`（当前分支 `p1-staging-fix` @ 459208bb），origin = `github.com:BangShou1st/ai-collab.git`，GitHub 可达 |
| 前端产物 | SPA 由 nginx 直接 bind-mount `/data/home/repo/ai-collab-frontend/dist` ⇒ **必须重建前端**，否则界面仍是旧版 |

**独立性判定**：staging **不承载正式站、也不与正式站共库** ⇒ 允许在远端执行写操作（备份 / 构建 / 部署 / 迁移）。

---

## 1. 当前阻塞（2026-11-30 11:0x）

Instabox 对该 box 下了 **自动滥用锁定**：

```
cooldownReason: abuse_proxy
cooldownUntil:  2026-12-01T01:55:16Z
```

原因描述为「停止通知后仍在运行 tinyproxy（端口 8443）」。实际 8443 是 staging 的 nginx
反向代理端口（`egress-proxy` 的 tinyproxy 只在容器内网 8888，不发布宿主机端口），
但**锁定是服务商侧判定，本地无法绕过**。`instabox start` / `instabox exec` 均返回
`machine_cooldown`；已按 skill 指引提交人工复核工单（`feedback` id
`a564eba4-5124-4a98-9592-caf6257b5a12`）。

账号 `maxMachines = 1`，无法新建替代 box 接管 staging。

---

## 2. 解除锁定后的执行顺序（可直接照做）

### 2.1 磁盘回收（`/data` 仅剩 ~1.7 GiB，必须先腾空间）

```bash
docker builder prune -af                       # 释放 ~4.4 GB 构建缓存
docker image prune -a                          # 释放悬空/已退役镜像
rm -rf /data/workspace/ai-collab-devstaging    # 569 MB 已退役 W3 期目录（无容器、无 compose 项目）
df -h /data
```

保留：`*-rollback-pre-p0` 镜像族、`p0-75accdb4`、`p1-a0cfa44f`、`p1-459208bb`、
`/data/ai-collab-staging/backups/**` 全部 dump、`/data/ai-collab-staging/config/.env` 及其
`.env.bak` / `.env.pre-*` 快照（回滚资产）。

### 2.2 切到交付提交

```bash
cd /data/home/repo
git fetch origin
git checkout --detach <DEV_COMMIT>       # 与 dev 上同一提交
git rev-parse HEAD                       # 记录，验收报告要写
```

### 2.3 构建镜像与前端产物

沿用 `/data/ai-collab-staging/build/p1-44eb8963/build.sh` 的做法（backend + ai-worker + egress-proxy），
镜像 tag 建议 `<short-sha>`；前端在 `/data/home/repo/ai-collab-frontend` 执行
`pnpm install --frozen-lockfile && pnpm build`，产物落在 `dist/`（compose 已 bind-mount）。

### 2.4 备份（迁移前必须）

```bash
mkdir -p /data/ai-collab-staging/backups/p7-deploy-$(date -u +%Y%m%dT%H%M%SZ)
docker exec ai-collab-staging-postgres-1 \
  pg_dump -U ai_collab_staging -d ai_collab_staging -Fc \
  -f /tmp/p7-pre.dump
docker cp ai-collab-staging-postgres-1:/tmp/p7-pre.dump \
  /data/ai-collab-staging/backups/p7-deploy-*/p7-pre.dump
sha256sum /data/ai-collab-staging/backups/p7-deploy-*/p7-pre.dump
```

恢复演练（同一台机器，临时库）：`createdb p7_restore` → `pg_restore` → 逐表行数比对
（关键表：`app_user project project_member project_task milestone task_comment
project_document document_body_chunk ai_task_plan audit_log`）。

### 2.5 切换

```bash
cp /data/ai-collab-staging/config/.env \
   /data/ai-collab-staging/config/.env.pre-p7-$(date -u +%Y%m%dT%H%M%SZ)
# 只改 APP_IMAGE / AI_WORKER_IMAGE 两个键；不动任何密钥
docker compose -p ai-collab-staging \
  --env-file /data/ai-collab-staging/config/.env \
  -f /data/home/repo/ai-collab-deploy/compose.staging.yml \
  up -d --remove-orphans
```

Flyway 由 app 在启动时自动执行（V105 → V111）。**V111 会删除 19 张废弃表，不可逆**：
回滚只能「回滚代码 + 整库恢复」，必须提前备份。

### 2.6 健康门禁

```bash
docker compose -p ai-collab-staging --env-file /data/ai-collab-staging/config/.env \
  -f /data/home/repo/ai-collab-deploy/compose.staging.yml ps
curl -sf http://127.0.0.1:8443/ >/dev/null && echo "edge ok"
docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging \
  -tAc "select max(version) from flyway_schema_history where success"   # 期望 111
```

要核对：双 Java 实例（`app-1` / `app-2`）、`ai-worker` 的 `/healthz`、
RocketMQ namesrv/broker 已注册、`/actuator` 与 `/internal/` 在 nginx 层 404（设计如此）、
维护模式已关闭。

---

## 3. `bsk` 验收清单

统一入口：`bsk open "https://8443-agqyc3kteqehqgazwefpmhwulu.instabox.tech/"`

| # | 场景 | 期望 |
| --- | --- | --- |
| 1 | 登录 | 演示账号登录成功，导航可见 |
| 2 | 项目与任务 | 项目列表 / 任务看板正常读写 |
| 3 | 文档上传 | 上传后进入索引流水线，最终 READY |
| 4 | 知识问答 | 流式回答 + 引用可点，引用落在上传文档上 |
| 5 | Agent 审批 | 写工具触发审批 → 批准 → 落库；拒绝路径同样可用 |
| 6 | SSE 重连 | 断线后 `Last-Event-ID` 续读，事件不丢不重 |
| 7 | 规划生成到确认 | 生成 → 人工编辑 → 确认落库为正式任务 |
| 8 | 动态流与未读清零 | 项目动态分页完整；未读计数可归零 |

每次交互后用 `bsk sync` 刷新快照，**不要复用旧标号**。

截图/录屏**不入库**：外置到
`E:\project\_archive\ai-collab-archive\2026-11-30\p7-staging\screenshots`，
在报告中登记文件清单与 SHA-256。

---

## 4. 证据归档

- 仓库内：`docs/acceptance-evidence/2026-11-30/p7-cleanup-closeout/`（文本报告、脱敏数据、断言基准）
- 仓库外：`E:\project\_archive\ai-collab-archive\2026-11-30\p7-staging\`（截图 / 录屏 / 原始日志）