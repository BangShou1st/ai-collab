<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { useAuthStore } from '../../stores/auth-store'
import PageHeader from '../../shared/PageHeader.vue'
import EmptyState from '../../shared/EmptyState.vue'
import {
  userAiApi,
  type AiProviderConnection,
  type AiProviderModel,
  type AiProviderModelPayload,
  type ProviderProfile,
  type SharedAiProviderItem,
} from './user-ai-api'
import { loadProviderProfiles } from './provider-profiles'
import ProviderFormDialog from './ProviderFormDialog.vue'
import ModelFormDialog from './ModelFormDialog.vue'
import ProviderConnectionGroup from './ProviderConnectionGroup.vue'
import { capabilityLabel, providerTypeLabel } from './capability-labels'

const auth = useAuthStore()
const connections = ref<AiProviderConnection[]>([])
const sharedProviders = ref<SharedAiProviderItem[]>([])
const profiles = ref<ProviderProfile[]>([])
const loading = ref(false)
const loadFailed = ref(false)
let loadToken = 0
let ownerUserId: string | null = null

const connectionDialogVisible = ref(false)
const editingConnection = ref<AiProviderConnection | null>(null)
const modelDialogVisible = ref(false)
const modelConnection = ref<AiProviderConnection | null>(null)
const editingModel = ref<AiProviderModel | null>(null)
const busyModelId = ref<string | null>(null)
const modelBusyAction = ref<'toggle' | 'publish' | 'revoke' | 'delete' | null>(null)
const connectionBusyId = ref<string | null>(null)

const allModels = computed(() => connections.value.flatMap((connection) => connection.models))
const enabledModelCount = computed(() => allModels.value.filter((model) => model.enabled).length)
const sharedByProvider = computed(() => {
  const groups = new Map<
    string,
    { key: string; name: string; providerType: string; models: SharedAiProviderItem[] }
  >()
  for (const item of sharedProviders.value) {
    const key = `${item.name}::${item.providerType}`
    const group = groups.get(key) ?? {
      key,
      name: item.name,
      providerType: item.providerType,
      models: [],
    }
    group.models.push(item)
    groups.set(key, group)
  }
  return [...groups.values()]
})

function formatWindow(value: number | null | undefined): string {
  if (!value) return '窗口未知'
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1).replace('.0', '')}M`
  return `${Math.round(value / 1000)}K`
}

function sharedUsability(shared: SharedAiProviderItem): {
  label: string
  type: 'success' | 'info'
} {
  if (shared.enabled && shared.status === 'PUBLISHED') return { label: '可用', type: 'success' }
  if (shared.status === 'REVOKED') return { label: '共享已撤销', type: 'info' }
  return { label: '暂不可用', type: 'info' }
}

async function load(): Promise<void> {
  const token = ++loadToken
  loading.value = true
  loadFailed.value = false
  try {
    const [connectionResult, sharedResult, profileList] = await Promise.all([
      userAiApi.connections(),
      userAiApi.sharedProviders().catch(() => ({ data: [] as SharedAiProviderItem[] })),
      loadProviderProfiles(),
    ])
    if (token !== loadToken) return
    connections.value = connectionResult.data ?? []
    sharedProviders.value = sharedResult.data ?? []
    profiles.value = profileList
  } catch (error) {
    if (token !== loadToken) return
    loadFailed.value = true
    showApiError(error, 'AI 配置加载')
  } finally {
    if (token === loadToken) loading.value = false
  }
}

function openCreateConnection(): void {
  editingConnection.value = null
  connectionDialogVisible.value = true
}

function openEditConnection(connection: AiProviderConnection): void {
  editingConnection.value = connection
  connectionDialogVisible.value = true
}

function openCreateModel(connection: AiProviderConnection): void {
  modelConnection.value = connection
  editingModel.value = null
  modelDialogVisible.value = true
}

function openEditModel(connection: AiProviderConnection, model: AiProviderModel): void {
  modelConnection.value = connection
  editingModel.value = model
  modelDialogVisible.value = true
}

function payloadOf(model: AiProviderModel, enabled = model.enabled): AiProviderModelPayload {
  return {
    name: model.name,
    modelName: model.modelName,
    enabled,
    temperature: model.temperature,
    maxOutputTokens: model.maxOutputTokens,
    capabilities: [...model.capabilities],
    contextWindowTokens: model.contextWindowTokens,
    pricePer1kInput: model.pricePer1kInput,
    pricePer1kOutput: model.pricePer1kOutput,
  }
}

async function toggleModel(
  connection: AiProviderConnection,
  model: AiProviderModel,
  enabled: boolean,
): Promise<void> {
  if (busyModelId.value) return
  busyModelId.value = model.id
  modelBusyAction.value = 'toggle'
  try {
    await userAiApi.updateConnectionModel(connection.id, model.id, payloadOf(model, enabled))
    ElMessage.success(enabled ? `已启用「${model.name}」` : `已停用「${model.name}」`)
    await load()
  } catch (error) {
    showApiError(error, '模型启停')
  } finally {
    busyModelId.value = null
    modelBusyAction.value = null
  }
}

async function deleteModel(
  connection: AiProviderConnection,
  model: AiProviderModel,
): Promise<void> {
  try {
    await ElMessageBox.confirm(`删除「${model.name}」后，模型选择器将不能再选到它。`, '删除模型', {
      confirmButtonText: '确认删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  busyModelId.value = model.id
  modelBusyAction.value = 'delete'
  try {
    await userAiApi.deleteConnectionModel(connection.id, model.id)
    ElMessage.success('模型已删除')
    await load()
  } catch (error) {
    showApiError(error, '模型删除')
  } finally {
    busyModelId.value = null
    modelBusyAction.value = null
  }
}

async function deleteConnection(connection: AiProviderConnection): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `删除「${connection.name}」会同时移除其下 ${connection.models.length} 个模型。`,
      '删除服务商连接',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  connectionBusyId.value = connection.id
  try {
    await userAiApi.deleteConnection(connection.id)
    ElMessage.success('服务商连接已删除')
    await load()
  } catch (error) {
    showApiError(error, '服务商连接删除')
  } finally {
    connectionBusyId.value = null
  }
}

async function onDialogSaved(): Promise<void> {
  await load()
}

onMounted(() => {
  ownerUserId = auth.currentUser?.id ?? null
  void load()
})

auth.$subscribe(() => {
  const currentId = auth.currentUser?.id ?? null
  if (currentId === ownerUserId) return
  ownerUserId = currentId
  loadToken += 1
  connections.value = []
  sharedProviders.value = []
  connectionDialogVisible.value = false
  modelDialogVisible.value = false
  editingConnection.value = null
  modelConnection.value = null
  editingModel.value = null
  if (currentId) void load()
})
</script>

<template>
  <main class="workspace-page ai-settings-page">
    <PageHeader
      title="AI 设置"
      description="管理自己的服务商连接与模型；对话时在具体页面选择本次模型"
    >
      <template #actions>
        <el-button type="primary" @click="openCreateConnection">添加服务商连接</el-button>
      </template>
    </PageHeader>

    <section v-loading="loading" class="ai-settings-stack">
      <div v-if="loadFailed" class="load-error" role="alert">
        <div>
          <strong>AI 配置加载失败，当前状态未知</strong>
          <p>请重试后再判断模型是否可用。</p>
        </div>
        <el-button @click="load">重试</el-button>
      </div>

      <template v-else>
        <div class="summary-strip">
          <span
            ><strong>{{ connections.length }}</strong> 个服务商连接</span
          >
          <span
            ><strong>{{ allModels.length }}</strong> 个模型</span
          >
          <span
            ><strong>{{ enabledModelCount }}</strong> 个已启用</span
          >
          <span
            ><strong>{{ sharedProviders.length }}</strong> 个全站共享</span
          >
        </div>

        <section class="shared-section">
          <div class="section-head">
            <div>
              <h2>全站共享模型</h2>
              <p>管理员已发布，可直接在 Agent、知识问答与规划中选用，无需个人密钥。</p>
            </div>
            <span class="section-count">{{ sharedProviders.length }} 个</span>
          </div>
          <EmptyState
            v-if="!sharedProviders.length"
            compact
            title="暂无全站共享模型"
            description="管理员发布后会出现在这里。"
          />
          <div v-else class="shared-grid">
            <article v-for="group in sharedByProvider" :key="group.key" class="shared-group">
              <header class="shared-group__head">
                <strong>{{ group.name }}</strong>
                <span>{{ providerTypeLabel(group.providerType) }}</span>
              </header>
              <div class="shared-model-list">
                <div
                  v-for="shared in group.models"
                  :key="shared.id"
                  class="shared-model"
                  :class="{ 'is-unavailable': sharedUsability(shared).type !== 'success' }"
                >
                  <div class="shared-model__head">
                    <code>{{ shared.modelName }}</code>
                    <el-tag :type="sharedUsability(shared).type" size="small" effect="plain">
                      {{ sharedUsability(shared).label }}
                    </el-tag>
                  </div>
                  <div class="shared-facts">
                    <span class="window-chip">{{ formatWindow(shared.contextWindowTokens) }}</span>
                    <span>{{ shared.maxOutputTokens.toLocaleString('zh-CN') }} 输出</span>
                    <span>温度 {{ shared.temperature }}</span>
                  </div>
                  <div class="shared-caps">
                    <el-tag
                      v-for="cap in shared.capabilities"
                      :key="cap"
                      size="small"
                      type="info"
                      effect="plain"
                    >
                      {{ capabilityLabel(cap) }}
                    </el-tag>
                    <span v-if="!shared.capabilities.length" class="muted">未声明能力</span>
                  </div>
                </div>
              </div>
            </article>
          </div>
        </section>

        <section class="connections-section">
          <div class="section-head">
            <div>
              <h2>我的服务商连接</h2>
              <p>每个连接下可挂多个模型，模型各自拥有窗口、输出、温度、能力与启停。</p>
            </div>
            <span class="section-count">{{ connections.length }} 个连接</span>
          </div>
          <EmptyState
            v-if="!connections.length"
            title="还没有服务商连接"
            description="先添加一个连接，再为它添加模型。"
          >
            <el-button type="primary" @click="openCreateConnection">添加第一个连接</el-button>
          </EmptyState>
          <div v-else class="connection-stack">
            <ProviderConnectionGroup
              v-for="connection in connections"
              :key="connection.id"
              mode="personal"
              :connection="connection"
              :busy-model-id="busyModelId"
              :busy-action="modelBusyAction"
              :connection-busy="connectionBusyId === connection.id"
              @add-model="openCreateModel(connection)"
              @edit-connection="openEditConnection(connection)"
              @delete-connection="deleteConnection(connection)"
              @toggle-model="(model, enabled) => toggleModel(connection, model, enabled)"
              @edit-model="(model) => openEditModel(connection, model)"
              @delete-model="(model) => deleteModel(connection, model)"
            />
          </div>
        </section>

        <div class="inline-notice">
          <strong>文档检索向量模型由系统统一配置</strong>
          <span>个人连接只影响对话、规划与 Agent，不改变知识库索引。</span>
        </div>
        <p v-if="auth.currentUser?.systemAdmin" class="admin-link">
          <router-link to="/admin/embedding">管理向量模型</router-link>
        </p>
      </template>
    </section>

    <ProviderFormDialog
      v-model:visible="connectionDialogVisible"
      :editing="editingConnection"
      :profiles="profiles"
      @saved="onDialogSaved"
    />
    <ModelFormDialog
      v-if="modelConnection"
      v-model:visible="modelDialogVisible"
      :connection="modelConnection"
      :editing="editingModel"
      :profiles="profiles"
      @saved="onDialogSaved"
    />
  </main>
</template>

<style scoped>
.ai-settings-stack {
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.load-error {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  max-width: 720px;
  padding: 16px 20px;
  border: 1px solid var(--color-danger-border);
  border-radius: var(--radius-card);
  background: var(--color-danger-soft);
}
.load-error strong {
  color: var(--color-text);
  font-size: 14px;
}
.load-error p {
  margin: 2px 0 0;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.summary-strip {
  display: flex;
  align-items: center;
  gap: 8px 22px;
  flex-wrap: wrap;
  padding: 9px 2px 10px;
  border-bottom: 1px solid var(--color-border);
  color: var(--color-text-secondary);
  font-size: 12px;
}
.summary-strip strong {
  color: var(--color-text);
  font-size: 15px;
  font-variant-numeric: tabular-nums;
}
.shared-section,
.connections-section {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.section-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
}
.section-head h2 {
  margin: 0 0 3px;
  color: var(--color-text);
  font-size: 16px;
  font-weight: 650;
}
.section-head p {
  margin: 0;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.section-count {
  flex: none;
  color: var(--color-text-muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.shared-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(300px, 1fr));
  gap: 10px;
}
.shared-group {
  min-width: 0;
  padding: 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}
.shared-group__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 9px;
}
.shared-group__head strong {
  color: var(--color-text);
  font-size: 13px;
}
.shared-group__head span {
  color: var(--color-text-muted);
  font-size: 10px;
}
.shared-model-list {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.shared-model {
  padding: 9px 10px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
}
.shared-model.is-unavailable {
  background: var(--color-surface);
  opacity: 0.8;
}
.shared-model__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.shared-model__head code {
  min-width: 0;
  color: var(--color-text);
  font-size: 11px;
  overflow-wrap: anywhere;
}
.shared-facts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 9px;
  margin-top: 5px;
  color: var(--color-text-secondary);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
.window-chip {
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--color-primary-soft);
  color: var(--color-primary-hover);
  font-weight: 650;
}
.shared-caps {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 7px;
}
.muted {
  color: var(--color-text-muted);
  font-size: 10px;
}
.connection-stack {
  display: flex;
  flex-direction: column;
  gap: 13px;
}
.inline-notice {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
  font-size: 12px;
}
.inline-notice strong {
  color: var(--color-text);
  font-weight: 600;
}
.inline-notice span {
  color: var(--color-text-secondary);
}
.admin-link {
  margin: 0;
  font-size: 12px;
}
.admin-link a {
  color: var(--color-primary);
  text-underline-offset: 3px;
}
@media (max-width: 760px) {
  .load-error {
    align-items: flex-start;
    flex-direction: column;
  }
  .shared-grid {
    grid-template-columns: 1fr;
  }
  .section-head {
    flex-direction: column;
  }
}
</style>
