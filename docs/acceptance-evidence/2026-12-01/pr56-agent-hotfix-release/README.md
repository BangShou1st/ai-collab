# PR #56 Agent 修复发布记录

日期：2026-12-01（Asia/Shanghai）

结论：PR 已合并，PR 与 main CI、GHCR 发布成功。两次 staging 新镜像部署均因受控验收登录未成功而按要求回退；Agent 在线验收尚未进入应用，PR #56 修复当前未在线生效。

## PR 与 CI

- PR #56：`dev` → `main`，合并提交 `dbb6e5fca1ffae3e350bd8237ef8fd79c302dc4a`。
- 合并前最终 PR head：`22a8d5952208ca0c5138f81d2e6617e3525e518c`。为满足 main 的严格分支保护，先将最新 main 合入 dev；没有改写历史。
- PR 全量 CI（运行 `46614708356` 最终尝试）成功；Backend verify aggregate 与 3 个 shard、Frontend、P0 contracts、image build/smoke、Python worker、Cloudflare Pages 均通过。所需 Backend/Frontend checks 全绿；可选 P2 golden fixture 未运行。
- main CI（运行 `46619414273`）成功，包含 GHCR 发布任务（job `142550080657`）。长期分支仍为 `main` 与 `dev`。
- 发布镜像实际 digest：
  - Backend：`ghcr.io/bangshou1st/ai-collab/ai-collab-backend@sha256:42a7a40ac3710b2d7f19c90913f4aa05025906f470f3474159e02f31e3275c93`
  - Frontend：`ghcr.io/bangshou1st/ai-collab/ai-collab-frontend@sha256:aba42c9ebe7fbeba3a4658d0818ce7e9508d65668557a8b41c64e348063cf700`

## 目标 InstaBox 部署与回退

- 入口：<https://8443-agrc7jeh5qqimlcpzt25ygbqxi.instabox.tech>
- 两次均使用既有 `ai-collab-staging` Compose、数据库和存储卷；按 app-1 → 健康 → app-2 → 健康 → Web 的顺序部署新 digest。Worker 与基础设施未更新。
- 原镜像：Backend `sha256:cc9fc889fde638ea6b4c6f7f4d699b554122aaaa970f8e705fd29a5a26685a08`；Frontend `sha256:c6b3084f0700f1f34f9d0d1f5890a2ba832488957873237afae2fe5a145f6190`。
- 两次部署期间，新 app-1/app-2 均达到 healthy；Flyway V112 持续为 `success=true`、checksum `1647317494`，没有应用更高版本迁移。V112 SQL SHA-256：`f651c0bb97f49a78ae96112afa4145d7eb636cf32db91efbd90b2a9707f0c9f3`；只读目录挂载与 `classpath:db/migration,filesystem:/opt/ai-collab-hotfix-migrations` locations 保持原样。
- 每次启动前检查最终 Compose：没有 egress-proxy、Tinyproxy 或代理环境变量；唯一宿主机映射为 Web `8443 → 80`。Magpie 未接入盒子。
- 两次回退均恢复原后端/前端 digest 和 Compose 覆盖文件。原 `.env` SHA-256 为 `075af11e095aaa5797bb324388b7499981430c4e5f9c0b1a2b6c4af9eec395f4`，回退后与该值完全一致；备份位于盒子受控目录 `/data/ai-collab-staging/backups/pr56-dbb6e5f-predeploy/`。
- 最终 app-1/app-2 使用原 Backend digest 且健康，Web 使用原 Frontend digest 且运行；Worker、Postgres、Redis、MinIO、Reranker、RocketMQ 等容器 ID 与部署前一致。公网入口 HTTP 200，匿名注册接口返回 `enabled:true`。这是原版本在线状态，不代表 PR #56 修复仍在线。

## Edge 与 Agent 验收

- Edge + BrowserSkill 首次尝试使用本机受控文件中的账号；该账号不存在于 staging 的 `app_user`，登录未成功。
- 用户补充的另一组凭据对应 staging 中 active 账号，但只读认证核验显示提供的密码与该账号存储的认证凭据不匹配；再次通过 Edge + BrowserSkill 登录仍停留在 `/login`，未建立会话。报告不包含账号名、密码或其 hash。
- 两次均未提交 Agent 请求；未验证场景选项可见、自动识别终态、迭代规划提案、审批前零写入或批准后恰好创建一次。验收项目任务数基线与最终值均为 0；无业务写入，无 Agent 任务需要清理。
- 需提供 staging 中 active、具备验收项目权限且密码匹配的受控账号，再重新部署并完成在线验收。

未保存截图或其他二进制证据；未触碰 Cloudflare 域名切换。
