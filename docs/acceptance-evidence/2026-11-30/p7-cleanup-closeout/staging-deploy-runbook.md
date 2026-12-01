# P7 Staging 部署与验收 Runbook（InstaBox box-aae54f）

> 本手册用于服务商解除锁定后，将 origin/dev 的已验收 P7 提交部署到独立 staging。候选源码、Compose 文件、前端产物和自建镜像必须来自同一个完整 SHA。本轮只完成部署准备与本地合成配置复核；不连接、不部署、不清理远端 box。

## 0. 已核对的环境与门禁

| 项 | 最近一次只读证据 |
| --- | --- |
| Box | box-aae54f，Debian 13；/data 20 GiB |
| Compose 项目 | ai-collab-staging；17 个容器；不承载正式站、不与正式站共库 |
| 数据库 | ai_collab_staging，角色 ai_collab_staging；Flyway 最高 V104 |
| 当前镜像 | ai-collab-backend:p1-a0cfa44f、ai-collab-ai-worker:p1-459208bb |
| 前端 | Nginx bind-mount Compose 文件同一 checkout 下的 ../ai-collab-frontend/dist |
| 数据持久化 | /data/ai-collab-staging/{postgres,redis,minio} 与 Compose 命名卷 |
| 目标迁移 | V105–V111；V111 删除 19 张退役表 |
| 锁定 | cooldownReason=abuse_proxy，截至 2026-12-01 01:55:16 UTC；服务商复核中 |

P7 隔离库证据见同目录 README.md：V1–V110 备份、异库恢复、在恢复库执行 V111、19 张退役表删除、14 张业务表保留、引用完整性和 V1–V111 全新库演练均通过。该证据不替代本手册部署时对 staging 最新数据所做的备份。

### 不可越过的保护条件

- 不运行 docker system prune、docker image prune -a、docker volume prune、docker compose down -v。
- 不删除 /data/ai-collab-staging/{postgres,redis,minio}、Compose 命名卷、backups/**、.env 或 .env.* 回滚快照。
- P1 当前镜像、P0 回滚镜像及 *-rollback-pre-p0 镜像族保留到 P7 验收结束；P1 镜像在回滚窗口内继续保留。
- V111 不可逆。应用回退必须同时恢复旧版镜像与 V111 前的整库备份；只切回代码不构成回滚。
- 任何步骤失败或备份 / 校验不完整时停止，不开始迁移。

## 1. 解锁后准备主机与回收磁盘

先由 Instabox 控制面确认 cooldown 已解除，再启动并检查 box-aae54f。以下命令在 box 内执行：

~~~bash
set -euo pipefail
df -h /data
docker compose ls
docker compose -p ai-collab-staging -f /data/home/repo/ai-collab-deploy/compose.staging.yml ps
docker image ls --format '{{.Repository}}:{{.Tag}} {{.ID}}' | sort -u
docker volume ls
~~~

此前只读观察到 /data 约剩 1.7 GiB、未使用构建缓存约 4.4 GB。先清理可重建缓存和悬空镜像；这两项不会删除已标记的回滚镜像或持久化卷：

~~~bash
docker builder prune -af
docker image ls --filter dangling=true --format '{{.ID}} {{.Repository}}:{{.Tag}}'
docker image prune -f
df -h /data
~~~

确需清理旧 staging 镜像标签时，仅核对并处理以下历史构建标签。每个标签都先检查是否存在、是否被任何（含停止的）容器引用；有引用就跳过。docker image rm 仅移除列出的标签，不删除其他项目镜像：

~~~bash
for image in \
  ai-collab-backend:local \
  ai-collab-backend:w3 \
  ai-collab-ai-worker:dev \
  ai-collab-ai-worker:w3
do
  if ! docker image inspect "$image" >/dev/null 2>&1; then
    printf 'absent, skip: %s\n' "$image"
  elif [ -n "$(docker ps -aq --filter "ancestor=$image")" ]; then
    printf 'container still references it, skip: %s\n' "$image"
  else
    docker image rm "$image"
  fi
done
~~~

删除以上历史标签前再次核对并保留：

- ai-collab-backend:p1-a0cfa44f、ai-collab-ai-worker:p1-459208bb（当前旧版回滚镜像）
- ai-collab-backend:p0-75accdb4、ai-collab-ai-worker:p0-75accdb4（若存在）
- backend / worker 的 *-rollback-pre-p0 标签
- 本次构建的 ai-collab-backend:p7-$SHORT_SHA、ai-collab-ai-worker:p7-$SHORT_SHA、ai-collab-egress-proxy:p7-$SHORT_SHA

若精确镜像标签与最近盘点不符，停下并更新退役清单；不要扩大删除范围。绝不触碰其它项目的容器、镜像或卷。W3 目录只在最后验收与清理阶段处理。

## 2. 固定一个候选 SHA，在独立目录构建

从本节到回滚步骤在同一个 Bash 会话中执行，保留 CANDIDATE_SHA、BACKUP_DIR、DUMP_FILE、ENV_SNAPSHOT 等变量；不要开启 set -x。若会话中断，从本次受控记录恢复这些值，并重新核对路径，不要重跑已完成的迁移。

登录 GitHub 的主机凭据按原方式使用；不把 Token 写入命令、仓库或日志。本轮已验收候选固定为 dev 提交 `8667ce1958956198485d27db811406aecb66a1d6`；正式 main 发布提交为 `6cc4a6a2986ff311407aaa2c4701fb972c941b71`。两者 Git tree 相同，前者 PR 全量 CI 通过，后者 main CI 与 GHCR 发布通过。若远端 main 已出现不同 tree，停止并重新完成候选 CI / 发布确认，不要自动改用新 HEAD：

~~~bash
set -euo pipefail
REPO=/data/home/repo
CANDIDATE_SHA=8667ce1958956198485d27db811406aecb66a1d6
MAIN_RELEASE_SHA=6cc4a6a2986ff311407aaa2c4701fb972c941b71
git -C "$REPO" fetch origin
git -C "$REPO" cat-file -e "$CANDIDATE_SHA^{commit}"
git -C "$REPO" merge-base --is-ancestor "$CANDIDATE_SHA" origin/dev
test "$(git -C "$REPO" rev-parse "$CANDIDATE_SHA^{tree}")" = "$(git -C "$REPO" rev-parse "$MAIN_RELEASE_SHA^{tree}")"
test "$(git -C "$REPO" rev-parse origin/main^{tree})" = "$(git -C "$REPO" rev-parse "$CANDIDATE_SHA^{tree}")"
SHORT_SHA="$(printf '%s' "$CANDIDATE_SHA" | cut -c1-12)"
CANDIDATE_DIR="/data/ai-collab-staging/candidates/$CANDIDATE_SHA"
git -C "$REPO" worktree add --detach "$CANDIDATE_DIR" "$CANDIDATE_SHA"
test "$(git -C "$CANDIDATE_DIR" rev-parse HEAD)" = "$CANDIDATE_SHA"
COMPOSE_FILE="$CANDIDATE_DIR/ai-collab-deploy/compose.staging.yml"
~~~

CANDIDATE_DIR 必须是新的独立工作树。不要在 /data/home/repo 上 checkout、不要覆盖它的 dist/。Compose 文件、前端 dist/、Docker build context 和版本标签都从 CANDIDATE_DIR 读取。

在独立工作树构建前端和三个 staging 自建镜像。CI 已证明后端 Dockerfile 可构建并通过容器冒烟；这里仍须按将部署的 SHA 在目标主机本地构建，避免引用其他提交的镜像：

~~~bash
(
  cd "$CANDIDATE_DIR/ai-collab-frontend"
  pnpm install --frozen-lockfile
  pnpm build
)
test -s "$CANDIDATE_DIR/ai-collab-frontend/dist/index.html"

BACKEND_IMAGE="ai-collab-backend:p7-$SHORT_SHA"
AI_WORKER_IMAGE="ai-collab-ai-worker:p7-$SHORT_SHA"
EGRESS_PROXY_IMAGE="ai-collab-egress-proxy:p7-$SHORT_SHA"

docker build --label "org.opencontainers.image.revision=$CANDIDATE_SHA" \
  -f "$CANDIDATE_DIR/ai-collab-backend/Dockerfile" \
  -t "$BACKEND_IMAGE" "$CANDIDATE_DIR"
docker build --label "org.opencontainers.image.revision=$CANDIDATE_SHA" \
  -f "$CANDIDATE_DIR/ai-collab-ai-worker/Dockerfile" \
  -t "$AI_WORKER_IMAGE" "$CANDIDATE_DIR/ai-collab-ai-worker"
docker build --label "org.opencontainers.image.revision=$CANDIDATE_SHA" \
  -f "$CANDIDATE_DIR/ai-collab-deploy/egress/Dockerfile" \
  -t "$EGRESS_PROXY_IMAGE" "$CANDIDATE_DIR/ai-collab-deploy/egress"

for image in "$BACKEND_IMAGE" "$AI_WORKER_IMAGE" "$EGRESS_PROXY_IMAGE"; do
  test "$(docker image inspect --format '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")" = "$CANDIDATE_SHA"
done
~~~

镜像准备阶段不要启动服务或改数据库。前端仍由 Nginx 挂载该候选工作树的 dist/；不使用另一 SHA 的 dist 或前端镜像。

## 3. 迁移前备份、隔离恢复与哈希核验

先确认 staging 当前数据库仍为 V104、没有失败迁移，再创建唯一备份目录变量。同一个 BACKUP_DIR 会贯穿数据库与 MinIO 导出、隔离恢复演练和 SHA-256 校验。快照与配置都留在回滚资产目录：

~~~bash
set -euo pipefail
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
BACKUP_DIR="/data/ai-collab-staging/backups/p7-deploy-$STAMP"
ENV_FILE=/data/ai-collab-staging/config/.env
mkdir -m 700 -p "$BACKUP_DIR"
umask 077

# 先只打印版本信息，不打印凭据。
docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT coalesce(max(version::int),0) FROM flyway_schema_history WHERE success"
docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT count(*) FROM flyway_schema_history WHERE success=false"
test "$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT coalesce(max(version::int),0) FROM flyway_schema_history WHERE success")" = 104
test "$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT count(*) FROM flyway_schema_history WHERE success=false")" = 0
~~~

第一条必须输出 104，第二条必须输出 0。安排维护窗口，停止入口和所有请求处理 / 数据写入服务；先让在途请求与 RocketMQ 消费任务收敛，确认没有外部写入者。数据库、Redis、MinIO、RocketMQ 与所有持久化卷保持运行。之后执行：

~~~bash
OLD_COMPOSE=/data/home/repo/ai-collab-deploy/compose.staging.yml
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$OLD_COMPOSE" \
  stop proxy app-1 app-2 ai-worker
ACTIVE_DB_CLIENTS="$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT count(*) FROM pg_stat_activity WHERE datname='ai_collab_staging' AND backend_type='client backend' AND pid <> pg_backend_pid()")"
test "$ACTIVE_DB_CLIENTS" = 0
CITATION_COUNT_BEFORE="$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT count(*) FROM knowledge_citation")"
printf 'ACTIVE_DB_CLIENTS=%s\nCITATION_COUNT_BEFORE=%s\n' "$ACTIVE_DB_CLIENTS" "$CITATION_COUNT_BEFORE"

set -a
. "$ENV_FILE"
set +a

POSTGRES_CONTAINER=ai-collab-staging-postgres-1 \
POSTGRES_DB=ai_collab_staging \
POSTGRES_USER=ai_collab_staging \
MINIO_CONTAINER=ai-collab-staging-minio-1 \
MINIO_BUCKET="$MINIO_BUCKET" \
BACKUP_ROOT="$BACKUP_DIR" \
VERIFY_KEY_TABLES="app_user project project_member project_task milestone task_comment project_document document_body document_body_chunk ai_task_plan audit_log knowledge_session knowledge_message knowledge_citation document_chunk embedding_index_generation embedding_index_document project_embedding_config knowledge_eval_run knowledge_eval_result agent_evaluation_template agent_evaluation_case agent_evaluation_run agent_evaluation_result agent_schedule agent_schedule_fire model_configuration model_purpose_assignment agent_project_mcp_binding ai_task_plan_task ai_task_plan_milestone ai_task_plan_dependency idempotency_record" \
bash "$CANDIDATE_DIR/ai-collab-deploy/backup/run-restore-drill.sh"
~~~

run-restore-drill.sh 调用现有 backup-postgres.sh、backup-minio.sh、restore-postgres.sh、restore-minio.sh 与 verify-restore-consistency.sh：pg_dump 有 pg_restore --list 完整性检查，MinIO 有 mc diff，恢复使用新建且 --network none 的临时容器并核对关键表行数和 DB→对象引用。任何一个步骤失败都不继续。

对同一个目录中的数据库 dump 与 MinIO 文件再做哈希清单并复核。确认此处只有一个新 dump：

~~~bash
DUMP_FILE="$(find "$BACKUP_DIR/postgres" -maxdepth 1 -type f -name '*.dump' -print -quit)"
test -n "$DUMP_FILE"
test "$(find "$BACKUP_DIR/postgres" -maxdepth 1 -type f -name '*.dump' | wc -l)" -eq 1
(cd "$(dirname "$DUMP_FILE")" && sha256sum -c "$(basename "$DUMP_FILE").sha256" --status)
(
  cd "$BACKUP_DIR"
  find "minio/$MINIO_BUCKET" -type f -print0 | sort -z | xargs -0 -r sha256sum > minio.sha256
  sha256sum -c minio.sha256 --status
)
BACKUP_BYTES="$(wc -c < "$DUMP_FILE" | tr -d '[:space:]')"
DUMP_SHA256="$(cut -d ' ' -f1 "$DUMP_FILE.sha256")"
OBJECT_COUNT="$(wc -l < "$BACKUP_DIR/minio/$MINIO_BUCKET.manifest.txt" | tr -d '[:space:]')"
printf 'BACKUP_DIR=%s\nDUMP_FILE=%s\nBACKUP_BYTES=%s\nDUMP_SHA256=%s\nOBJECT_COUNT=%s\nCITATION_COUNT_BEFORE=%s\n' \
  "$BACKUP_DIR" "$DUMP_FILE" "$BACKUP_BYTES" "$DUMP_SHA256" "$OBJECT_COUNT" "$CITATION_COUNT_BEFORE"
~~~

把 BACKUP_DIR、dump 路径、备份字节数、数据库 SHA-256、对象数量和本地复核结果写入受控部署记录；不复制或打印 .env 内容。不要覆盖或清理之前的备份目录。

## 4. 同一 SHA 切换 Compose 与镜像

先保全当前环境文件，再只改三个镜像引用。Compose 文件仍来自候选 checkout，前端静态目录则由该 Compose 文件相对路径解析到同一个候选 checkout。下方 Python 只替换 / 追加指定键，不输出其它配置：

~~~bash
ENV_SNAPSHOT="$ENV_FILE.pre-p7-$STAMP"
cp -p "$ENV_FILE" "$ENV_SNAPSHOT"

python3 - "$ENV_FILE" "$BACKEND_IMAGE" "$AI_WORKER_IMAGE" "$EGRESS_PROXY_IMAGE" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
updates = {
    "APP_IMAGE": sys.argv[2],
    "AI_WORKER_IMAGE": sys.argv[3],
    "EGRESS_PROXY_IMAGE": sys.argv[4],
}
lines = path.read_text().splitlines()
for key, value in updates.items():
    matches = [i for i, line in enumerate(lines) if line.startswith(f"{key}=")]
    if len(matches) > 1:
        raise SystemExit(f"duplicate config key: {key}")
    if matches:
        lines[matches[0]] = f"{key}={value}"
    else:
        lines.append(f"{key}={value}")
path.write_text("\n".join(lines) + "\n")
PY

test "$(git -C "$CANDIDATE_DIR" rev-parse HEAD)" = "$CANDIDATE_SHA"
grep -qx "APP_IMAGE=$BACKEND_IMAGE" "$ENV_FILE"
grep -qx "AI_WORKER_IMAGE=$AI_WORKER_IMAGE" "$ENV_FILE"
grep -qx "EGRESS_PROXY_IMAGE=$EGRESS_PROXY_IMAGE" "$ENV_FILE"
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" config -q
~~~

确认 APP_IMAGE、AI_WORKER_IMAGE、EGRESS_PROXY_IMAGE 均以同一 p7-$SHORT_SHA 结尾，且 COMPOSE_FILE 与 CANDIDATE_DIR 中的 HEAD 同属 CANDIDATE_SHA。不要改任何密钥、数据库配置、端口、网络或数据卷。

入口与写入服务已在备份前停机并保持停止。为了只让一个新 Java 实例执行 Flyway，不要在第一条 up 中并行启动两个新 app；用新 Compose 启动 app-1 并等到 V111 成功，再启动完整候选栈：

~~~bash
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" \
  up -d --no-deps app-1

for attempt in $(seq 1 120); do
  HEALTH="$(docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" \
    ps --format '{{.Health}}' app-1)"
  [ "$HEALTH" = healthy ] && break
  [ "$attempt" -lt 120 ] || { printf 'app-1 did not become healthy\n' >&2; exit 1; }
  sleep 5
done
test "$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT max(version::int) FROM flyway_schema_history WHERE success")" = 111
~~~

app-1 健康且 V105–V111 检查通过后再执行：

~~~bash
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" \
  up -d --remove-orphans
~~~

不要传 -v / --volumes。持久化目录、Compose 命名卷、MinIO 对象和备份都保留。

## 5. 健康门禁与 V104→V111 核对

先查看 Compose 状态和 Java/worker 健康：

~~~bash
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" ps
docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -P pager=off -c \
  "SELECT version, description, success FROM flyway_schema_history WHERE version::int BETWEEN 104 AND 111 ORDER BY installed_rank"
~~~

必须满足：

1. V104 仍有成功记录；V105、V106、V107、V108、V109、V110、V111 各恰好一条且 success=true；最高成功版本为 111，失败记录数为 0。
2. 运行下列查询返回 0 行：document_chunk、embedding_index_generation、embedding_index_document、project_embedding_config、knowledge_eval_result、knowledge_eval_run、agent_evaluation_result、agent_evaluation_run、agent_evaluation_case、agent_evaluation_template、agent_schedule_fire、agent_schedule、model_purpose_assignment、model_configuration、agent_project_mcp_binding、ai_task_plan_dependency、ai_task_plan_task、ai_task_plan_milestone、idempotency_record。
3. 验证 document_body、document_body_chunk、system_embedding_config、ai_job、agent_run、project_event、project_unread_counter 仍存在；system_embedding_config.generation_id 已不存在。
4. knowledge_citation 行数与备份前一致，历史引用身份列仍有值；V111 不删除 MinIO 对象。

对迁移版本的机器可判定检查（在目标库执行）：

~~~sql
SELECT
  count(*) FILTER (WHERE version::int = 104 AND success) = 1
    AND count(DISTINCT version::int) FILTER (WHERE version::int BETWEEN 105 AND 111 AND success) = 7
    AND count(*) FILTER (WHERE version::int BETWEEN 105 AND 111 AND NOT success) = 0
    AND count(*) FILTER (WHERE NOT success) = 0
    AND max(version::int) FILTER (WHERE success) = 111 AS v105_to_v111_ok
FROM flyway_schema_history;

SELECT count(*) AS retired_tables_remaining
FROM (VALUES
  ('document_chunk'), ('embedding_index_generation'), ('embedding_index_document'),
  ('project_embedding_config'), ('knowledge_eval_result'), ('knowledge_eval_run'),
  ('agent_evaluation_result'), ('agent_evaluation_run'), ('agent_evaluation_case'),
  ('agent_evaluation_template'), ('agent_schedule_fire'), ('agent_schedule'),
  ('model_purpose_assignment'), ('model_configuration'), ('agent_project_mcp_binding'),
  ('ai_task_plan_dependency'), ('ai_task_plan_task'), ('ai_task_plan_milestone'),
  ('idempotency_record')
) AS retired(name)
WHERE to_regclass('public.' || quote_ident(name)) IS NOT NULL;

SELECT to_regclass('public.document_body') IS NOT NULL
   AND to_regclass('public.document_body_chunk') IS NOT NULL
   AND to_regclass('public.system_embedding_config') IS NOT NULL
   AND to_regclass('public.ai_job') IS NOT NULL
   AND to_regclass('public.agent_run') IS NOT NULL
   AND to_regclass('public.project_event') IS NOT NULL
   AND to_regclass('public.project_unread_counter') IS NOT NULL
   AND NOT EXISTS (
     SELECT 1 FROM information_schema.columns
     WHERE table_schema='public' AND table_name='system_embedding_config' AND column_name='generation_id'
   ) AS business_schema_ok;
~~~

retired_tables_remaining 必须为 0，其余布尔结果必须是 t。用迁移前记录的引用数作精确对比：

~~~bash
CITATION_COUNT_AFTER="$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT count(*) FROM knowledge_citation")"
test "$CITATION_COUNT_AFTER" = "$CITATION_COUNT_BEFORE"
printf 'knowledge_citation before=%s after=%s\n' "$CITATION_COUNT_BEFORE" "$CITATION_COUNT_AFTER"
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" \
  exec -T ai-worker python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:9100/healthz', timeout=2)"
curl -fsS --max-time 10 http://127.0.0.1:8443/ >/dev/null
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8443/actuator)" = 404
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8443/internal/)" = 404
~~~

另外确认双 app 健康、ai-worker /healthz、RocketMQ broker 已注册、http://127.0.0.1:8443/ 返回成功、nginx 外侧的 /actuator 与 /internal/ 为 404、维护模式关闭。

## 6. 回滚（旧镜像 + V111 前整库恢复）

任何业务或健康门禁失败时，停止新 app / worker / proxy 写流量；不要只回退代码。确认 BACKUP_DIR 指向本次目录、dump 的 .sha256 校验通过、P1 镜像与旧 Compose / 前端工作树均在，再由值班人明确执行覆盖恢复。

~~~bash
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" stop proxy app-1 app-2 ai-worker

# 旧 checkout 保持原样；旧 .env 快照包含原 APP_IMAGE / AI_WORKER_IMAGE / EGRESS_PROXY_IMAGE。
POSTGRES_CONTAINER=ai-collab-staging-postgres-1 \
POSTGRES_USER=ai_collab_staging \
POSTGRES_RESTORE_USER=ai_collab_staging \
POSTGRES_PASSWORD_RESTORE="$POSTGRES_PASSWORD" \
ALLOW_SOURCE_OVERWRITE=1 \
bash "$CANDIDATE_DIR/ai-collab-deploy/backup/restore-postgres.sh" \
  --file "$DUMP_FILE" \
  --container ai-collab-staging-postgres-1 \
  --db ai_collab_staging

test "$(docker exec ai-collab-staging-postgres-1 psql -U ai_collab_staging -d ai_collab_staging -Atc \
  "SELECT max(version::int) FROM flyway_schema_history WHERE success")" = 104
# 幂等修复 public 对象所有权给 ai_collab_app，再启动旧应用执行恢复版代码。
docker compose -p ai-collab-staging --env-file "$ENV_FILE" -f "$COMPOSE_FILE" \
  run --rm --no-deps db-init
docker compose -p ai-collab-staging --env-file "$ENV_SNAPSHOT" -f "$OLD_COMPOSE" up -d
~~~

ALLOW_SOURCE_OVERWRITE=1 只允许在上述停写、备份校验、目标容器与数据库三项都确认后使用；它会删除并重建目标数据库。恢复后核对最高 Flyway 版本回到 104、旧版健康门禁通过、数据库关键表计数与 MinIO 引用一致。任何一步不匹配就保持维护状态并升级处理，不清理备份。

## 7. bsk 验收与最终清理

入口：https://8443-agqyc3kteqehqgazwefpmhwulu.instabox.tech/ ，按仓库统一 browser-skill 使用：

~~~text
bsk open "https://8443-agqyc3kteqehqgazwefpmhwulu.instabox.tech/"
~~~

完成登录、项目/任务、文档上传至 READY、流式知识问答与引用、Agent 审批批准/拒绝、SSE Last-Event-ID 续读、规划编辑确认落库、项目动态分页和未读清零；每次交互后 bsk sync。不要在本轮 lock 未解除时启动浏览器验收。

验收完成后，二进制截图/录屏存至仓库外受控归档 E:\project\_archive\ai-collab-archive\2026-11-30\p7-staging\screenshots，登记文件名与 SHA-256；仓库只保留文本报告。

只有八项 bsk 验收通过后，才清理已确认退役的 W3 工作目录。下面的守卫会拒绝仍被 Compose 容器或挂载引用的目录：

~~~bash
LEGACY_DIR=/data/workspace/ai-collab-devstaging
if [ -d "$LEGACY_DIR" ]; then
  test "$(realpath -m "$LEGACY_DIR")" = "$LEGACY_DIR"
  if docker ps -aq | xargs -r docker inspect --format '{{ index .Config.Labels "com.docker.compose.project" }}' | grep -qx ai-collab-devstaging; then
    printf 'legacy Compose project still has containers; keep %s\n' "$LEGACY_DIR" >&2
    exit 1
  fi
  if docker ps -aq | xargs -r docker inspect --format '{{range .Mounts}}{{println .Source}}{{end}}' | grep -Fq "$LEGACY_DIR"; then
    printf 'a container still mounts %s; keep it\n' "$LEGACY_DIR" >&2
    exit 1
  fi
  rm -rf -- "$LEGACY_DIR"
fi
~~~

### 服务器恢复后的执行清单

- [ ] 服务商解除 cooldown；确认 /data 空间和 compose 拓扑。
- [ ] 仅清理本手册列出的退役标签、dangling 镜像与可重建缓存；保留 rollback 镜像、卷、配置和历史备份。
- [ ] 记录候选完整 SHA、候选目录、镜像标签 / image ID、部署操作者与 UTC 时间。
- [ ] 建立本次 BACKUP_DIR，完成 PostgreSQL + MinIO 导出、SHA-256 复核与隔离恢复演练。
- [ ] 用同一 SHA 的独立 checkout 构建前端和镜像；按同一 SHA 切换 Compose 与三条镜像引用。
- [ ] 核对 V104→V111、健康门禁；失败时走旧镜像 + 整库恢复步骤。
- [ ] 完成 8 项 bsk 验收并归档报告和截图哈希。
- [ ] 验收后再清理 /data/workspace/ai-collab-devstaging 与经核实无容器引用的退役标签；不删除 rollback 镜像、backups/**、配置快照、Postgres/Redis/MinIO 数据目录或 Compose 命名卷。
- [ ] 记录远端最终镜像、数据库版本、容器状态、备份目录与剩余磁盘，更新本目录验收记录。
