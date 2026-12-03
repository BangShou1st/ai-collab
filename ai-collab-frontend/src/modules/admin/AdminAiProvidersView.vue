<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { showApiError } from '../../api/api-result'
import { adminAiProviderApi } from '../../api/admin-ai-provider-api'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import ModelFormDialog from '../ai/ModelFormDialog.vue'
import ProviderConnectionGroup from '../ai/ProviderConnectionGroup.vue'
import ProviderFormDialog from '../ai/ProviderFormDialog.vue'
import { loadProviderProfiles } from '../ai/provider-profiles'
import type {
  AiProviderConnection,
  AiProviderModel,
  AiProviderModelPayload,
  ProviderProfile,
} from '../ai/user-ai-api'
import EmbeddingAdminContent from './components/EmbeddingAdminContent.vue'
import RerankerAdminContent from './components/RerankerAdminContent.vue'

const route = useRoute()
const router = useRouter()

const activeTab = ref<'shared' | 'embedding' | 'reranker'>('shared')
const loading = ref(false)
const loadFailed = ref(false)
const connections = ref<AiProviderConnection[]>([])
const profiles = ref<ProviderProfile[]>([])
const connectionDialogVisible = ref(false)
const editingConnection = ref<AiProviderConnection | null>(null)
const modelDialogVisible = ref(false)
const modelConnection = ref<AiProviderConnection | null>(null)
const editingModel = ref<AiProviderModel | null>(null)
const busyModelId = ref<string | null>(null)
const modelBusyAction = ref<'toggle' | 'publish' | 'revoke' | 'delete' | null>(null)
const connectionBusyId = ref<string | null>(null)

const allModels = computed(() => connections.value.flatMap((connection) => connection.models))
const publishedCount = computed(() => allModels.value.filter((model) => model.shared).length)

watch(
  () => route.query.tab,
  (tab) => {
    if (tab === 'embedding') activeTab.value = 'embedding'
    else if (tab === 'reranker') activeTab.value = 'reranker'
    else activeTab.value = 'shared'
  },
  { immediate: true },
)

function onTabChange(tabName: string | number): void {
  router.replace({ query: { ...route.query, tab: String(tabName) } })
}

async function loadProviders(): Promise<void> {
  loading.value = true
  loadFailed.value = false
  try {
    const [connectionResult, providerProfiles] = await Promise.all([
      adminAiProviderApi.listConnections(),
      loadProviderProfiles().catch(() => [] as ProviderProfile[]),
    ])
    connections.value = connectionResult.data ?? []
    profiles.value = providerProfiles
  } catch (error) {
    loadFailed.value = true
    showApiError(error, 'AI 供应商列表加载')
  } finally {
    loading.value = false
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
    await adminAiProviderApi.updateConnectionModel(
      connection.id,
      model.id,
      payloadOf(model, enabled),
    )
    ElMessage.success(enabled ? `已启用「${model.name}」` : `已停用「${model.name}」`)
    await loadProviders()
  } catch (error) {
    showApiError(error, '模型启停')
  } finally {
    busyModelId.value = null
    modelBusyAction.value = null
  }
}

async function publishShared(model: AiProviderModel): Promise<void> {
  if (busyModelId.value) return
  busyModelId.value = model.id
  modelBusyAction.value = 'publish'
  try {
    await adminAiProviderApi.publish(model.id)
    ElMessage.success(`「${model.name}」已发布为全站共享`)
    await loadProviders()
  } catch (error) {
    showApiError(error, '发布全站共享')
  } finally {
    busyModelId.value = null
    modelBusyAction.value = null
  }
}

async function revokeShared(model: AiProviderModel): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `撤销后普通用户将无法继续选择「${model.name}」，正在运行的会话不受影响。`,
      '撤销全站共享',
      { confirmButtonText: '确认撤销', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  busyModelId.value = model.id
  modelBusyAction.value = 'revoke'
  try {
    await adminAiProviderApi.revoke(model.id)
    ElMessage.success(`「${model.name}」的全站共享已撤销`)
    await loadProviders()
  } catch (error) {
    showApiError(error, '撤销全站共享')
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
    await ElMessageBox.confirm(
      `删除「${model.name}」会同时撤销其全站共享，此操作不可恢复。`,
      '删除模型',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  busyModelId.value = model.id
  modelBusyAction.value = 'delete'
  try {
    await adminAiProviderApi.deleteConnectionModel(connection.id, model.id)
    ElMessage.success('模型已删除')
    await loadProviders()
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
      `删除「${connection.name}」会移除其下 ${connection.models.length} 个模型并撤销相关共享。`,
      '删除服务商连接',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  connectionBusyId.value = connection.id
  try {
    await adminAiProviderApi.deleteConnection(connection.id)
    ElMessage.success('服务商连接已删除')
    await loadProviders()
  } catch (error) {
    showApiError(error, '服务商连接删除')
  } finally {
    connectionBusyId.value = null
  }
}

async function onDialogSaved(): Promise<void> {
  await loadProviders()
}

onMounted(loadProviders)
</script>

<template>
  <div class="workspace-page providers-page">
    <PageHeader
      title="AI 供应商"
      description="管理服务商连接与全站对话模型；向量和重排模型在各自标签中配置"
    >
      <template #actions>
        <el-button :icon="Refresh" @click="loadProviders">刷新</el-button>
        <el-button
          v-if="activeTab === 'shared'"
          type="primary"
          :icon="Plus"
          @click="openCreateConnection"
        >
          添加服务商
        </el-button>
      </template>
    </PageHeader>

    <el-tabs v-model="activeTab" class="admin-tabs" @tab-change="onTabChange">
      <el-tab-pane label="对话模型" name="shared">
        <div v-loading="loading" class="tab-body">
          <div v-if="loadFailed" class="state-panel state-panel--error" role="alert">
            <div>
              <strong>供应商列表加载失败</strong>
              <span>当前状态未知，请重试。</span>
            </div>
            <el-button size="small" @click="loadProviders">重试</el-button>
          </div>

          <template v-else-if="!loading">
            <div class="summary-strip">
              <span
                ><strong>{{ connections.length }}</strong> 个服务商连接</span
              >
              <span
                ><strong>{{ allModels.length }}</strong> 个对话模型</span
              >
              <span
                ><strong>{{ publishedCount }}</strong> 个全站共享中</span
              >
            </div>

            <EmptyState
              v-if="connections.length === 0"
              title="还没有 AI 服务商"
              description="先添加服务商连接，再逐个添加模型并发布需要的模型。"
            >
              <el-button type="primary" :icon="Plus" @click="openCreateConnection"
                >添加首个服务商</el-button
              >
            </EmptyState>

            <div v-else class="connection-stack">
              <ProviderConnectionGroup
                v-for="connection in connections"
                :key="connection.id"
                mode="admin"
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
                @publish-model="publishShared"
                @revoke-model="revokeShared"
              />
            </div>
          </template>
        </div>
      </el-tab-pane>

      <el-tab-pane label="向量模型" name="embedding">
        <EmbeddingAdminContent />
      </el-tab-pane>

      <el-tab-pane label="重排模型" name="reranker">
        <RerankerAdminContent />
      </el-tab-pane>
    </el-tabs>

    <ProviderFormDialog
      v-model:visible="connectionDialogVisible"
      mode="admin"
      :editing="editingConnection"
      :profiles="profiles"
      @saved="onDialogSaved"
    />
    <ModelFormDialog
      v-if="modelConnection"
      v-model:visible="modelDialogVisible"
      mode="admin"
      :connection="modelConnection"
      :editing="editingModel"
      :profiles="profiles"
      @saved="onDialogSaved"
    />
  </div>
</template>

<style scoped>
.providers-page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.tab-body {
  padding-top: 2px;
}
.summary-strip {
  display: flex;
  align-items: center;
  gap: 8px 22px;
  flex-wrap: wrap;
  padding: 9px 2px 11px;
  border-bottom: 1px solid var(--color-border);
  color: var(--color-text-secondary);
  font-size: 12px;
}
.summary-strip strong {
  color: var(--color-text);
  font-size: 15px;
  font-variant-numeric: tabular-nums;
}
.state-panel {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface-raised);
}
.state-panel--error {
  border-color: var(--color-danger-border);
  background: var(--color-danger-soft);
}
.state-panel strong {
  display: block;
  color: var(--color-text);
}
.state-panel span {
  display: block;
  margin-top: 2px;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.connection-stack {
  display: flex;
  flex-direction: column;
  gap: 13px;
}
@media (max-width: 560px) {
  .state-panel {
    align-items: flex-start;
    flex-direction: column;
  }
}
</style>
