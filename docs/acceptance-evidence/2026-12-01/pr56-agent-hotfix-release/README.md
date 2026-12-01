# PR #56 Agent 修复发布记录

日期：2026-12-01（Asia/Shanghai）

结论：PR 已合并，main CI 与 GHCR 发布成功；staging 曾短暂部署新镜像，随后因受控验收账号无法登录而按要求完整回退。Agent 在线验收未能进入应用，修复当前未在 staging 生效。

## PR 与 CI

- PR #56：`dev` → `main`，合并提交 `dbb6e5fca1ffae3e350bd8237ef8fd79c302dc4a`。
- 合并前最终 PR head：`22a8d5952208ca0c5138f81d2e6617e3525e518c`。为满足 main 的严格分支保护，先将最新 main 合入 dev；没有改写历史。
- PR 全量 CI（运行 `46614708356` 最终尝试）成功；Backend verify aggregate 与 3 个 shard、Frontend、P0 contracts、image build/smoke、Python worker、Cloudflare Pages 均通过。所需 Backend/Frontend checks 全绿；可选 P2 golden fixture 未运行。
- main CI（运行 `46619414273`）成功，包含 GHCR 发布任务（job `142550080657`）。长期分支仍为 `main` 与 `dev`。
- 发布镜像实际 digest：
  - Backend：`ghcr.io/bangshou1st/ai-collab/ai-collab-backend@sha256:42a7a40ac3710b2d7f19c90913f4aa05025906f470f3474159e02f31e3275c93`
  - Frontend：`ghcr.io/bangshou1st/ai-collab/ai-collab-frontend@sha256:aba42c9ebe7fbeba3a4658d0818ce7e9508d65668557a8b41c64e348063cf700`

## `shitulelv` 部署与回退

- 入口：<https://8443-agrc7jeh5qqimlcpzt25ygbqxi.instabox.tech>
- 使用既有 `ai-collab-staging` Compose、数据库与存储卷；按 app-1 → 健康 → app-2 → 健康 → Web 的顺序部署新 digest。Worker 与基础设施未更新。
- 部署前记录的原镜像：Backend `sha256:cc9fc889fde638ea6b4c6f7f4d699b554122aaaa970f8e705fd29a5a26685a08`；Frontend `sha256:c6b3084f0700f1f34f9d0d1f5890a2ba832488957873237afae2fe5a145f6190`。
- 新镜像启动后，app-1/app-2 均健康，Flyway V112 为 `success=true`、checksum `1647317494`，没有应用更高版本迁移。迁移 SQL SHA-256：`f651c0bb97f49a78ae96112afa4145d7eb636cf32db91efbd90b2a9707f0c9f3`；只读目录挂载和 `classpath:db/migration,filesystem:/opt/ai-collab-hotfix-migrations` locations 均保留。
- 用 Edge + BrowserSkill 启动受限验收会话，并从本机受控文件填写账号。提交后页面停留在 `/login`；对 staging 数据库的只读核对确认该受控账号不存在于 `app_user`。报告不记录账号名或凭据。未重放登录，也未提交任何 Agent 请求或项目写操作。
- 按预先授权的失败处理恢复原后端、前端 digest 及全部原 Compose 覆盖文件。原 `.env` SHA-256 恢复为 `075af11e095aaa5797bb324388b7499981430c4e5f9c0b1a2b6c4af9eec395f4`；备份及回退清单位于盒子受控目录 `/data/ai-collab-staging/backups/pr56-dbb6e5f-predeploy/`。
- 回退后 app-1/app-2 为原 Backend digest 且健康；Web 为原 Frontend digest 且运行；Worker、Postgres、Redis、MinIO、Reranker、RocketMQ 等容器 ID 与部署前一致。最终 Compose 检查确认没有 egress-proxy、Tinyproxy 或代理环境变量，唯一宿主机映射为 Web `8443 → 80`。
- 回退后的匿名注册接口仍返回 `enabled:true`，入口 HTTP 200。此状态验证的是原版本在线，不代表 PR #56 修复仍在线。

## 验收结果与待继续条件

由于受控账号在目标库中不存在，Agent 页面验收停在登录前置条件，未验证场景选项可见、自动识别终态、迭代规划提案、审批前零写入或批准后恰好创建一次。没有确认或产生任何业务写入；无需清理 Agent 任务。需提供与 staging 数据库匹配的受控账号文件，或先按既有账号管理流程配置可用账号，再重新部署并完成这些在线验收项。

未保存截图或其他二进制证据；未触碰 Cloudflare 域名切换。`n