<script setup lang="ts">
import { computed } from 'vue'
import { providerTypeLabel } from './capability-labels'
import AiModelCard from './AiModelCard.vue'
import type { AiProviderConnection, AiProviderModel } from './user-ai-api'

const props = defineProps<{
  mode?: 'personal' | 'admin'
  connection: AiProviderConnection
  busyModelId?: string | null
  busyAction?: 'toggle' | 'publish' | 'revoke' | 'delete' | null
  connectionBusy?: boolean
}>()
const emit = defineEmits<{
  'edit-connection': []
  'delete-connection': []
  'add-model': []
  'toggle-model': [model: AiProviderModel, enabled: boolean]
  'edit-model': [model: AiProviderModel]
  'delete-model': [model: AiProviderModel]
  'publish-model': [model: AiProviderModel]
  'revoke-model': [model: AiProviderModel]
}>()

const isAdmin = computed(() => props.mode === 'admin')
const canManageConnection = computed(
  () => !isAdmin.value || props.connection.canManageConnection !== false,
)
const enabledModels = computed(
  () => props.connection.models.filter((model) => model.enabled).length,
)
const sharedModels = computed(() => props.connection.models.filter((model) => model.shared).length)
const endpoint = computed(() => `${props.connection.baseUrl}${props.connection.apiPath}`)

function busyFor(
  model: AiProviderModel,
  action: 'toggle' | 'publish' | 'revoke' | 'delete',
): typeof props.busyAction {
  return props.busyModelId === model.id && props.busyAction === action ? action : null
}
</script>

<template>
  <article class="connection-group" :class="{ 'is-disabled': !connection.enabled }">
    <header class="connection-head">
      <div class="connection-title">
        <div class="connection-name-line">
          <strong>{{ connection.name }}</strong>
          <el-tag size="small" effect="plain">{{
            providerTypeLabel(connection.providerType)
          }}</el-tag>
          <el-tag :type="connection.enabled ? 'success' : 'info'" size="small" effect="plain">
            {{ connection.enabled ? '连接启用' : '连接停用' }}
          </el-tag>
          <el-tag v-if="isAdmin && sharedModels" type="success" size="small">
            {{ sharedModels }} 个共享中
          </el-tag>
        </div>
        <code class="connection-endpoint">{{ endpoint }}</code>
      </div>
      <div class="connection-facts">
        <span>{{ connection.models.length }} 个模型 · {{ enabledModels }} 个启用</span>
        <span>{{ connection.hasApiKey ? 'Key 已配置' : 'Key 未配置' }}</span>
      </div>
    </header>

    <div class="connection-actions">
      <template v-if="canManageConnection">
        <el-button size="small" type="primary" plain @click="emit('add-model')">添加模型</el-button>
        <el-button size="small" text :disabled="connectionBusy" @click="emit('edit-connection')"
          >编辑连接</el-button
        >
        <el-button
          size="small"
          type="danger"
          text
          :loading="connectionBusy"
          @click="emit('delete-connection')"
        >
          删除连接
        </el-button>
      </template>
      <span v-else class="connection-readonly-note">
        整条连接还含有未共享模型；可管理共享模型，连接设置由 owner 管理
      </span>
    </div>

    <div v-if="connection.models.length" class="model-grid">
      <AiModelCard
        v-for="model in connection.models"
        :key="model.id"
        :mode="mode"
        :connection-id="connection.id"
        :provider-name="connection.name"
        :model="model"
        :busy-action="
          busyFor(model, 'toggle') ??
          busyFor(model, 'publish') ??
          busyFor(model, 'revoke') ??
          busyFor(model, 'delete')
        "
        @toggle-enabled="emit('toggle-model', model, $event)"
        @edit="emit('edit-model', model)"
        @delete="emit('delete-model', model)"
        @publish="emit('publish-model', model)"
        @revoke="emit('revoke-model', model)"
      />
    </div>
    <div v-else class="models-empty">
      <p>这个连接还没有模型。</p>
      <el-button size="small" type="primary" plain @click="emit('add-model')"
        >添加第一个模型</el-button
      >
    </div>
  </article>
</template>

<style scoped>
.connection-group {
  min-width: 0;
  padding: 14px 15px 15px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
  box-shadow: var(--shadow-card);
}
.connection-group.is-disabled {
  background: var(--color-page);
}
.connection-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}
.connection-title {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.connection-name-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.connection-name-line strong {
  color: var(--color-text);
  font-size: 15px;
  font-weight: 650;
}
.connection-endpoint {
  color: var(--color-text-muted);
  font-size: 10px;
  overflow-wrap: anywhere;
}
.connection-facts {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 2px;
  flex: none;
  color: var(--color-text-secondary);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
.connection-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  margin: 10px 0 11px;
  padding-top: 9px;
  border-top: 1px dashed var(--color-border);
}
.connection-readonly-note {
  color: var(--color-text-muted);
  font-size: 11px;
}
.model-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(238px, 1fr));
  gap: 9px;
  align-items: stretch;
}
.models-empty {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 14px;
  border: 1px dashed var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
}
.models-empty p {
  margin: 0;
  color: var(--color-text-secondary);
  font-size: 12px;
}
@media (max-width: 640px) {
  .connection-head {
    flex-direction: column;
  }
  .connection-facts {
    align-items: flex-start;
  }
  .connection-actions {
    flex-wrap: wrap;
  }
  .model-grid {
    grid-template-columns: 1fr;
  }
}
</style>
