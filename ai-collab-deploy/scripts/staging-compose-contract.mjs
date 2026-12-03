// 从 docker compose config --format json 的标准输入检查 staging 安全边界与双实例拓扑。
import { assertAppDbRole, dbInitSql } from './db-role-contract.mjs'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

const config = JSON.parse(readFileSync(0, 'utf8'))
const services = config.services
const apps = ['app-1', 'app-2']

// 双实例：单实例服务名 app 已拆除；两实例同镜像、同 env（仅 APP_INSTANCE_ID 不同）、各自健康检查。
assert.equal(services.app, undefined, '单实例 app 服务必须拆为 app-1/app-2')
for (const name of ['postgres', 'redis', 'minio', ...apps, 'db-init',
  'rocketmq-namesrv', 'rocketmq-broker', 'rocketmq-topic-init', 'ai-worker']) {
  assert.ok(services[name], `${name} 必须存在`)
  assert.ok(!services[name].ports?.length, `${name} 不得发布宿主端口`)
}
assert.equal(services.proxy.ports.length, 1)
assert.equal(Number(services.proxy.ports[0].target), 80)
assert.equal(Number(services.proxy.ports[0].published), 8443)
assert.equal(config.networks.data.internal, true)

const [a1, a2] = apps.map(name => services[name])
assert.equal(a1.image, a2.image, '两实例必须使用同一镜像')
const stripInstance = env => Object.fromEntries(Object.entries(env).filter(([k]) => k !== 'APP_INSTANCE_ID'))
assert.deepEqual(stripInstance(a1.environment), stripInstance(a2.environment), '两实例 env 必须一致')
assert.equal(a1.environment.APP_INSTANCE_ID, 'app-1')
assert.equal(a2.environment.APP_INSTANCE_ID, 'app-2')
for (const [index, app] of [a1, a2].entries()) {
  const name = apps[index]
  assert.equal(app.container_name, undefined, `${name} 不得固定 container_name`)
  assert.match(String(app.healthcheck?.test ?? ''), /8081\/actuator\/health/, `${name} 健康检查必须走 8081`)
  assert.deepEqual(app.networks.edge.aliases, [`${name}-edge`], `${name} 必须有 edge 别名供 nginx upstream 使用`)
  assert.ok(app.networks.data.aliases.includes('app-internal'), `${name} 必须加入 data 别名 app-internal`)
  for (const [dep, condition] of [['postgres', 'service_healthy'], ['db-init', 'service_completed_successfully'],
    ['rocketmq-broker', 'service_healthy'], ['rocketmq-topic-init', 'service_completed_successfully']]) {
    assert.equal(app.depends_on[dep]?.condition, condition, `${name} 必须依赖 ${dep} ${condition}`)
  }
  const env = app.environment
  assert.equal(env.SPRING_PROFILES_ACTIVE, 'production')
  assert.equal(env.REFRESH_COOKIE_SECURE, 'true')
  assert.equal(env.REFRESH_COOKIE_ALLOW_INSECURE, 'false')
  assert.equal(env.MQ_ENABLED, 'true', 'MQ_ENABLED 默认 true（false 仅限运维紧急关闭）')
  assert.equal(env.AGENT_MCP_GATEWAY_ENABLED, undefined)
  assert.ok(env.INTERNAL_AI_ED25519_PRIVATE_KEY, 'app 必须注入 Ed25519 私钥')
  assert.equal(env.MEMORY_JOB_ENABLED, undefined, `${name} 不得再注入已删除的 MEMORY_JOB_ENABLED`)
  assert.equal(env.QUERY_PLAN_WORKER_BASE_URL, undefined, `${name} 不得再注入已删除的 QUERY_PLAN_*`)
  assert.equal(env.PROMPT_REGISTRY_ENABLED, undefined, `${name} 不得再注入已删除的 PROMPT_REGISTRY_ENABLED`)
  assert.equal(env.PROMPT_REGISTRY_BASE_URL, 'http://ai-worker:9100')
  assert.equal(env.KNOWLEDGE_SEARCH_WORKER_BASE_URL, 'http://ai-worker:9100')
  assert.equal(env.AI_INDEX_WORKER_BASE_URL, 'http://ai-worker:9100')
}
assert.ok(!services.proxy.depends_on.app, 'proxy 不得再依赖单实例 app')
for (const name of apps) assert.ok(services.proxy.depends_on[name], `proxy 必须依赖 ${name}`)

// RocketMQ 常驻（无 profile），topic-init 只声明文档注册 topic。
for (const name of ['rocketmq-namesrv', 'rocketmq-broker', 'rocketmq-topic-init']) {
  assert.ok(!services[name].profiles?.length, `${name} 不得挂 profile`)
}
assert.match(String(services['rocketmq-broker'].environment.JAVA_OPT_EXT), /-Xms256m -Xmx512m/)
assert.ok(!/AGENT_RUN|PLANNING/.test(JSON.stringify(services['rocketmq-topic-init'])), 'topic-init 不得声明 agent/planning topic')

// ai-worker：只持公钥、内存上限 1g；P2 仅持 ai_worker 角色的 AI_INDEX_DATABASE_URL（严禁超级用户/业务角色凭据）。
const worker = services['ai-worker']
assert.ok(worker.environment.AI_WORKER_ED25519_PUBLIC_KEYS, 'worker 必须注入 Ed25519 公钥')
// P1（契约 §8）：worker 只认 JAVA_INTERNAL_BASE_URL / REDIS_URL；旧名出现即拒绝启动。
assert.equal(worker.environment.JAVA_INTERNAL_BASE_URL, 'http://app-internal:8080')
assert.ok(!('AI_WORKER_JAVA_GATEWAY_URL' in worker.environment), 'ai-worker 不得再注入已删除的 AI_WORKER_JAVA_GATEWAY_URL')
{
  const redisUrl = new URL(String(worker.environment.REDIS_URL ?? ''))
  assert.equal(redisUrl.protocol, 'redis:', 'ai-worker REDIS_URL 必须是 redis:// URL')
  assert.equal(redisUrl.hostname, a1.environment.SPRING_DATA_REDIS_HOST, 'ai-worker 与 app 必须使用同一 Redis 主机')
  assert.equal(redisUrl.port || '6379', String(a1.environment.SPRING_DATA_REDIS_PORT ?? '6379'), 'ai-worker 与 app 必须使用同一 Redis 端口')
  assert.ok(redisUrl.password, 'ai-worker REDIS_URL 必须带密码')
  assert.equal(decodeURIComponent(redisUrl.password), a1.environment.SPRING_DATA_REDIS_PASSWORD,
    'ai-worker REDIS_URL 密码必须与 app 段同源')
}
// P2（契约 §5.2）：ai-worker 必须注入 AI_INDEX_DATABASE_URL，且仅用 db-init 的 ai_worker 角色与密码。
{
  const dbInitEnv = services['db-init'].environment
  const pgEnv = services.postgres.environment
  const rawDbUrl = String(worker.environment.AI_INDEX_DATABASE_URL ?? '')
  assert.ok(rawDbUrl, 'ai-worker 必须注入 AI_INDEX_DATABASE_URL')
  const indexDbUrl = new URL(rawDbUrl)
  assert.equal(indexDbUrl.protocol, 'postgresql:', 'ai-worker AI_INDEX_DATABASE_URL 必须是 postgresql:// URL')
  assert.equal(decodeURIComponent(indexDbUrl.username), 'ai_worker', 'ai-worker AI_INDEX_DATABASE_URL 必须使用 ai_worker 角色')
  const workerDbPassword = decodeURIComponent(indexDbUrl.password)
  assert.ok(workerDbPassword, 'ai-worker AI_INDEX_DATABASE_URL 必须带密码')
  assert.equal(workerDbPassword, dbInitEnv.AI_WORKER_DB_PASSWORD,
    'ai-worker AI_INDEX_DATABASE_URL 密码必须与 db-init 的 AI_WORKER_DB_PASSWORD 一致')
  assert.notEqual(workerDbPassword, dbInitEnv.APP_DB_PASSWORD,
    'ai-worker AI_INDEX_DATABASE_URL 密码不得等于 APP_DB_PASSWORD')
  assert.notEqual(workerDbPassword, pgEnv.POSTGRES_PASSWORD,
    'ai-worker AI_INDEX_DATABASE_URL 密码不得等于 POSTGRES_PASSWORD')
  assert.notEqual(workerDbPassword, a1.environment.SPRING_DATASOURCE_PASSWORD,
    'ai-worker 不得与 app 共用数据库密码')
  assert.equal(indexDbUrl.hostname, 'postgres', 'ai-worker AI_INDEX_DATABASE_URL host 必须为 postgres')
  assert.equal(indexDbUrl.port || '5432', '5432', 'ai-worker AI_INDEX_DATABASE_URL 端口必须为 5432')
  assert.equal(indexDbUrl.pathname.replace(/^\//, ''), pgEnv.POSTGRES_DB,
    'ai-worker AI_INDEX_DATABASE_URL 库名必须等于 POSTGRES_DB')
}

// 2026-11-27 决策：worker 不进 edge，公网出口只有白名单代理 egress-proxy。
assert.deepEqual(Object.keys(worker.networks ?? {}).sort(), ['data'], 'ai-worker 只能接入 data 网络')
const egress = services['egress-proxy']
assert.ok(egress, 'egress-proxy 必须存在')
assert.deepEqual(Object.keys(egress.networks ?? {}).sort(), ['data', 'edge'], 'egress-proxy 必须同时接入 data 与 edge')
assert.ok(!egress.ports?.length, 'egress-proxy 不得发布宿主端口')
assert.equal(Number(egress.mem_limit), 64 * 1024 ** 2, 'egress-proxy 内存上限必须为 64m')
assert.ok(egress.healthcheck?.test, 'egress-proxy 必须带 healthcheck')
assert.ok(!/:latest$/.test(String(egress.image)) && /:[^/]+$/.test(String(egress.image)), 'egress-proxy 镜像必须固定 tag')
assert.ok((egress.volumes ?? []).some(v => String(v.target) === '/etc/egress/allowlist' && v.read_only),
  'egress-proxy 必须只读挂载白名单')
assert.equal(worker.environment.HTTPS_PROXY, 'http://egress-proxy:8888', 'ai-worker 必须经 egress-proxy 出网')
assert.equal(worker.environment.HTTP_PROXY, 'http://egress-proxy:8888')
for (const [dep, condition] of [
  ['postgres', 'service_healthy'],
  ['db-init', 'service_completed_successfully'],
  ['redis', 'service_healthy'],
  ['egress-proxy', 'service_healthy'],
]) {
  assert.equal(worker.depends_on?.[dep]?.condition, condition, `ai-worker 必须依赖 ${dep} ${condition}`)
}
{
  const noProxy = new Set(String(worker.environment.NO_PROXY ?? '').split(',').map(s => s.trim()).filter(Boolean))
  const internalHosts = new Set(['localhost', '127.0.0.1'])
  for (const [name, service] of Object.entries(services)) {
    // `networks: [data]` 渲染为 {data: null}，只能按键判断是否接入。
    if (!service.networks || !Object.hasOwn(service.networks, 'data')) continue
    internalHosts.add(name)
    for (const alias of service.networks.data?.aliases ?? []) internalHosts.add(alias)
  }
  for (const host of internalHosts) assert.ok(noProxy.has(host), `ai-worker NO_PROXY 必须包含内部主机 ${host}`)
}
const allowlist = readFileSync(fileURLToPath(new URL('../egress/allowlist', import.meta.url)), 'utf8')
  .split('\n').map(l => l.replace(/#.*/, '').trim()).filter(Boolean)
assert.ok(allowlist.length > 0, 'egress 白名单不能为空')
for (const host of allowlist) {
  assert.match(host, /^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$/, `白名单条目必须是纯域名：${host}`)
}
assert.equal(Number(worker.mem_limit), 1024 ** 3, 'ai-worker 内存上限必须为 1g')
assert.ok(
  !Object.keys(worker.environment).some(k =>
    /PRIVATE_KEY|POSTGRES_|^PG|DATASOURCE|APP_DB|REDIS_PASSWORD|DB_|_API_KEY$|^JWT_SECRET/.test(k)
  ),
  'ai-worker 严禁持有私钥、POSTGRES_*/PG*/DATASOURCE/APP_DB* 或 REDIS_PASSWORD 等单独凭据'
)
assert.ok(
  !Object.values(worker.environment).includes(services.postgres.environment.POSTGRES_PASSWORD) &&
  !Object.values(worker.environment).includes(services['db-init'].environment.APP_DB_PASSWORD),
  'ai-worker 不得通过任何环境变量携带超级用户或业务应用数据库密码'
)

// 已删除的 mode/shadow/static 变量不得回流到任何服务。
const removedKey = /^(RERANK_(MODE|SERVICE_TOKEN|MODEL_USER_ID|SHADOW_.*)|DECIDE_.*|PLANNING_DRAFT_.*|INTERNAL_AI_TOKEN_MODE|PLANNING_MQ_ENABLED|AGENT_MQ_ENABLED|AI_WORKER_TOKEN_MODE|AI_WORKER_SERVICE_TOKEN|ROCKETMQ_(AGENT_RUN|PLANNING)_.*|AGENT_MQ_FALLBACK_POLL_MS|AI_WORKER_ALLOW_INSECURE_INTERNAL|AI_WORKER_MODEL_ALIAS|AI_WORKER_DECIDE_.*|AI_WORKER_PLANNING_.*)$/
for (const [name, service] of Object.entries(services)) {
  for (const key of Object.keys(service.environment || {})) {
    assert.ok(!removedKey.test(key), `${name} 仍引用已删除变量 ${key}`)
  }
}

// db-init：密码只经环境变量，不进命令行；ai_worker 拥有 ai_index 且隔离于 public 业务表。
const dbInit = services['db-init']
assert.ok(dbInit.environment.AI_WORKER_DB_PASSWORD)
assert.ok(!(dbInit.command || []).join(' ').includes('AI_WORKER_DB_PASSWORD'))
assert.ok(dbInitSql.includes('CREATE SCHEMA IF NOT EXISTS ai_index AUTHORIZATION ai_worker;'), 'db-init 必须授权 ai_worker 拥有 ai_index')
assert.ok(dbInitSql.includes('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM ai_worker;'), 'db-init 必须撤销 ai_worker 对 public 表的权限')

// Prometheus 抓取两个实例；nginx 显式 upstream 含两实例、SSE 不缓冲、无会话粘性。
const prom = readFileSync(fileURLToPath(new URL('../observability/prometheus.staging.yml', import.meta.url)), 'utf8')
for (const name of apps) assert.ok(prom.includes(`${name}:8081`), `prometheus 必须抓取 ${name}`)
const nginx = readFileSync(fileURLToPath(new URL('../nginx/staging.conf', import.meta.url)), 'utf8')
assert.match(nginx, /upstream app_backend \{[^}]*server app-1-edge:8080 resolve[^}]*server app-2-edge:8080 resolve/s)
assert.ok(!/\bip_hash\b|\bsticky\b|\bhash\s+\$/.test(nginx), '不得配置会话粘性')
assert.ok(!nginx.includes('app-edge'), 'nginx 不得再引用单实例别名 app-edge')
const sse = /location \/api\/v1\/ \{([^}]*)\}/.exec(nginx)?.[1] ?? ''
for (const directive of ['proxy_buffering off', 'proxy_cache off', 'proxy_read_timeout 3600s']) {
  assert.ok(sse.includes(directive), `/api/v1/ 必须保留 ${directive}`)
}

// ===== C0.1：应用数据库角色非超级用户，超级用户凭据不进应用实例 =====
assertAppDbRole(config.services, apps)

console.log('staging compose dual-instance, network, data-plane, MQ, token and db-init contract: OK')
