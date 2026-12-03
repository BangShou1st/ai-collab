<script setup lang="ts">
import { computed } from 'vue'
import { capabilityLabel } from './capability-labels'
import CapabilitySuitePanel from './CapabilitySuitePanel.vue'
import type { AiProviderModel } from './user-ai-api'

const props = defineProps<{
  mode?: 'personal' | 'admin'
  connectionId: string
  providerName: string
  model: AiProviderModel
  busyAction?: 'toggle' | 'publish' | 'revoke' | 'delete' | null
}>()
const emit = defineEmits<{
  'toggle-enabled': [enabled: boolean]
  edit: []
  delete: []
  publish: []
  revoke: []
}>()

const isAdmin = computed(() => props.mode === 'admin')
const canManageModel = computed(
  () => !isAdmin.value || props.model.canManage !== false,
)
const windowLabel = computed(() => {
  const value = props.model.contextWindowTokens
  if (!value) return '窗口未设置'
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1).replace('.0', '')}M`
  return `${Math.round(value / 1000)}K`
})
const sharedLabel = computed(() => {
  if (props.model.shared) return '全站共享'
  if (props.model.sharedStatus === 'REVOKED') return '共享已撤销'
  return '仅私有'
})
const canPublish = computed(() => !props.model.shared && props.model.sharedStatus !== 'PUBLISHED')

function onToggle(value: string | number | boolean): void {
  emit('toggle-enabled', Boolean(value))
}
</script>

<template>
  <article class="model-tile" :class="{ 'is-disabled': !model.enabled, 'is-shared': model.shared }">
    <header class="model-tile__head">
      <div class="model-title">
        <strong>{{ model.name }}</strong>
        <code>{{ model.modelName }}</code>
      </div>
      <el-switch
        v-if="canManageModel"
        :model-value="model.enabled"
        size="small"
        :loading="busyAction === 'toggle'"
        :disabled="busyAction === 'toggle'"
        :aria-label="`${model.name} 启用状态`"
        @update:model-value="onToggle"
      />
      <span v-else class="read-only-tag">只读</span>
    </header>

    <div class="model-flags">
      <span class="window-chip">{{ windowLabel }}</span>
      <span class="flag">{{ model.maxOutputTokens.toLocaleString('zh-CN') }} 输出</span>
      <span class="flag">温度 {{ model.temperature }}</span>
      <span v-if="isAdmin" class="shared-flag" :class="{ 'is-live': model.shared }">{{
        sharedLabel
      }}</span>
    </div>

    <div class="capability-row">
      <el-tag v-for="cap in model.capabilities" :key="cap" size="small" type="info" effect="plain">
        {{ capabilityLabel(cap) }}
      </el-tag>
      <span v-if="!model.capabilities.length" class="cap-none">未声明能力</span>
    </div>

    <CapabilitySuitePanel
      v-if="canManageModel"
      :mode="mode"
      :connection-id="connectionId"
      :model="model"
      :provider-name="providerName"
    />

    <footer class="model-actions">
      <el-button v-if="canManageModel" size="small" text @click="emit('edit')">编辑</el-button>
      <el-button
        v-if="isAdmin && canManageModel && canPublish"
        size="small"
        type="primary"
        plain
        :disabled="!model.enabled"
        :loading="busyAction === 'publish'"
        @click="emit('publish')"
      >
        发布共享
      </el-button>
      <el-button
        v-if="isAdmin && canManageModel && model.shared"
        size="small"
        :loading="busyAction === 'revoke'"
        @click="emit('revoke')"
      >
        撤销共享
      </el-button>
      <el-button
        v-if="canManageModel"
        size="small"
        type="danger"
        text
        :loading="busyAction === 'delete'"
        @click="emit('delete')"
      >
        删除
      </el-button>
    </footer>
  </article>
</template>

<style scoped>
.model-tile {
  display: flex;
  flex-direction: column;
  gap: 9px;
  min-width: 0;
  padding: 11px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
  transition:
    border-color var(--transition-duration),
    background var(--transition-duration);
}
.model-tile:hover {
  border-color: var(--color-border-strong);
}
.model-tile.is-disabled {
  background: var(--color-surface);
}
.model-tile.is-shared {
  border-color: var(--color-border-strong);
}
.model-tile__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}
.model-title {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.model-title strong {
  color: var(--color-text);
  font-size: 13px;
  line-height: 1.25;
}
.model-title code {
  color: var(--color-text-muted);
  font-size: 10px;
  overflow-wrap: anywhere;
}
.model-flags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  color: var(--color-text-secondary);
  font-size: 10px;
}
.window-chip {
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--color-primary-soft);
  color: var(--color-primary-hover);
  font-weight: 650;
  font-variant-numeric: tabular-nums;
}
.flag {
  font-variant-numeric: tabular-nums;
}
.shared-flag {
  padding: 2px 6px;
  border: 1px solid var(--color-border);
  border-radius: 999px;
  color: var(--color-text-muted);
}
.shared-flag.is-live {
  border-color: var(--color-success);
  background: var(--color-success-soft);
  color: var(--color-success);
}
.capability-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  min-height: 20px;
}
.cap-none {
  color: var(--color-text-muted);
  font-size: 10px;
}
.model-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 2px;
  margin-top: auto;
  padding-top: 3px;
}
.read-only-tag {
  flex: none;
  color: var(--color-text-muted);
  font-size: 11px;
}
</style>
