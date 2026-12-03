<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { userAiApi, type SharedAiProviderItem } from './user-ai-api'
import { readModelSelection, writeModelSelection } from './model-selection-storage'

interface SelectorModel {
  modelConfigId: string
  name: string
  modelName: string
  providerName: string
  contextWindowTokens: number | null
  capabilities: string[]
  shared: boolean
}

const props = withDefaults(
  defineProps<{
    modelValue: string | null
    preferStoredSelection?: boolean
    disabled?: boolean
    disabledReason?: string
    contextTokensUsed?: number | null
    ariaLabel?: string
    placeholder?: string
    inline?: boolean
  }>(),
  {
    disabled: false,
    preferStoredSelection: true,
    disabledReason: '',
    contextTokensUsed: null,
    ariaLabel: '选择对话模型',
    placeholder: '选择本次使用的模型',
    inline: false,
  },
)
const emit = defineEmits<{
  'update:modelValue': [value: string | null]
}>()

const sharedModels = ref<SelectorModel[]>([])
const personalModels = ref<SelectorModel[]>([])
const loading = ref(false)
const loaded = ref(false)
const loadFailed = ref(false)

const availableModels = computed(() => [...sharedModels.value, ...personalModels.value])
const selectedModel = computed(
  () => availableModels.value.find((model) => model.modelConfigId === props.modelValue) ?? null,
)
const tooltipContent = computed(() => props.disabledReason || '当前运行进行中，结束后可切换模型')
const compressionHint = computed(() => {
  const windowTokens = selectedModel.value?.contextWindowTokens
  const used = props.contextTokensUsed
  return Boolean(windowTokens && used && used > windowTokens * 0.8)
})

function formatModelWindow(value: number | null | undefined): string {
  if (!value) return '窗口未知'
  if (value >= 1_000_000) return `${(value / 1_000_000).toFixed(1).replace('.0', '')}M`
  return `${Math.round(value / 1000)}K`
}

function modelTitle(model: SelectorModel): string {
  return `${model.name} · ${model.modelName} · ${formatModelWindow(model.contextWindowTokens)}`
}

function toSharedModel(item: SharedAiProviderItem): SelectorModel {
  return {
    modelConfigId: item.id,
    name: item.name,
    modelName: item.modelName,
    providerName: '全站共享',
    contextWindowTokens: item.contextWindowTokens ?? null,
    capabilities: item.capabilities,
    shared: true,
  }
}

async function load(): Promise<void> {
  loading.value = true
  loadFailed.value = false
  const [connectionResult, sharedResult] = await Promise.allSettled([
    userAiApi.connections(),
    userAiApi.sharedProviders(),
  ])
  if (connectionResult.status === 'fulfilled') {
    personalModels.value = (connectionResult.value.data ?? [])
      .filter((connection) => connection.enabled)
      .flatMap((connection) =>
        connection.models
          .filter((model) => model.enabled)
          .map(
            (model) =>
              ({
                modelConfigId: model.modelConfigId,
                name: model.name,
                modelName: model.modelName,
                providerName: connection.name,
                contextWindowTokens: model.contextWindowTokens,
                capabilities: model.capabilities,
                shared: false,
              }) satisfies SelectorModel,
          ),
      )
  } else {
    personalModels.value = []
  }
  if (sharedResult.status === 'fulfilled') {
    sharedModels.value = (sharedResult.value.data ?? [])
      .filter((item) => item.enabled && item.status === 'PUBLISHED')
      .map(toSharedModel)
  } else {
    sharedModels.value = []
  }
  loadFailed.value = connectionResult.status === 'rejected' && sharedResult.status === 'rejected'
  loaded.value = true
  syncStoredSelection()
  loading.value = false
}

function syncStoredSelection(): void {
  if (!loaded.value) return
  const ids = new Set(availableModels.value.map((model) => model.modelConfigId))
  if (props.modelValue && !ids.has(props.modelValue)) {
    emit('update:modelValue', null)
    return
  }
  const stored = props.preferStoredSelection ? readModelSelection() : null
  if (!props.modelValue && stored && ids.has(stored)) {
    emit('update:modelValue', stored)
  }
}

function selectModel(value: string): void {
  emit('update:modelValue', value)
  writeModelSelection(value)
}

watch(() => [props.modelValue, props.preferStoredSelection], syncStoredSelection)

onMounted(() => {
  void load()
})
</script>

<template>
  <div class="ai-model-selector" :class="{ 'is-disabled': disabled, 'is-inline': inline }">
    <el-tooltip :content="tooltipContent" placement="top" :disabled="!disabled">
      <el-select
        :model-value="modelValue"
        data-test="ai-model-selector"
        :aria-label="ariaLabel"
        :placeholder="placeholder"
        :disabled="disabled"
        :loading="loading"
        filterable
        placement="top"
        :fallback-placements="['top']"
        popper-class="ai-model-selector-popper"
        @update:model-value="selectModel"
      >
        <el-option-group v-if="sharedModels.length" label="全站共享">
          <el-option
            v-for="model in sharedModels"
            :key="`shared-${model.modelConfigId}`"
            :label="modelTitle(model)"
            :value="model.modelConfigId"
          />
        </el-option-group>
        <el-option-group v-if="personalModels.length" label="我的模型">
          <el-option
            v-for="model in personalModels"
            :key="`personal-${model.modelConfigId}`"
            :label="modelTitle(model)"
            :value="model.modelConfigId"
          />
        </el-option-group>
      </el-select>
    </el-tooltip>

    <p v-if="compressionHint && !inline" class="compression-hint" role="status">
      当前会话较长，发送时将自动压缩早期对话以适配目标模型窗口。
    </p>
    <el-tooltip
      v-else-if="compressionHint"
      content="当前会话较长，发送时将自动压缩早期对话以适配目标模型窗口。"
      placement="top"
    >
      <span class="inline-compression-hint" role="status">自动压缩适配</span>
    </el-tooltip>
    <div v-else-if="loaded && !availableModels.length" class="selector-empty" role="status">
      <span>{{ loadFailed ? '模型列表暂时无法加载。' : '还没有可用模型。' }}</span>
      <router-link to="/settings/ai">去 AI 设置添加模型</router-link>
    </div>
  </div>
</template>

<style scoped>
.ai-model-selector {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.ai-model-selector :deep(.el-select) {
  width: 100%;
}
.ai-model-selector.is-inline {
  display: inline-flex;
  width: 220px;
  max-width: min(220px, 100%);
  flex: 0 1 220px;
  flex-direction: row;
  align-items: center;
  gap: 6px;
}
.ai-model-selector.is-inline :deep(.el-select) {
  width: 100%;
  min-width: 0;
  max-width: 100%;
  flex: 1 1 auto;
}
.ai-model-selector.is-inline :deep(.el-select__wrapper) {
  min-height: 30px;
  padding: 2px 5px;
  border: 0;
  background: transparent;
  box-shadow: none;
}
.ai-model-selector.is-inline :deep(.el-select__wrapper:hover) {
  background: var(--color-surface);
}
.ai-model-selector.is-inline :deep(.el-select__wrapper.is-focused) {
  background: var(--color-surface);
  box-shadow: none;
}
.ai-model-selector :deep(.el-select__wrapper:focus-visible),
.ai-model-selector :deep(.el-select__wrapper.is-focused) {
  outline: none;
  box-shadow: none;
}
.ai-model-selector :deep(.el-select__input:focus-visible),
.ai-model-selector :deep(.el-select__input) {
  outline: none;
  box-shadow: none;
}
.ai-model-selector :deep(.el-select__selected-item) {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ai-model-selector.is-inline :deep(.el-select__selected-item) {
  flex: 1 1 auto;
  color: var(--color-text-secondary);
  font-size: 12px;
  justify-content: flex-end;
  text-align: right;
}
.ai-model-selector.is-inline :deep(.el-select__placeholder) {
  width: 100%;
  justify-content: flex-end;
  text-align: right;
}
.ai-model-selector.is-inline :deep(.el-select__suffix) {
  flex: none;
  margin-left: auto;
}
.ai-model-selector.is-disabled :deep(.el-select__selected-item) {
  opacity: 1;
  color: var(--color-text-secondary);
}
.inline-compression-hint {
  flex: none;
  color: var(--color-warning);
  font-size: 10px;
  white-space: nowrap;
}
:global(.ai-model-selector-popper.el-popper) {
  overflow: hidden;
  border-radius: var(--radius-dialog);
}
:global(.ai-model-selector-popper .el-select-dropdown__list) {
  padding: 6px;
}
:global(.ai-model-selector-popper .el-select-dropdown__item) {
  height: 34px;
  padding: 0 10px;
  border-radius: 9px;
  line-height: 34px;
}
:global(.ai-model-selector-popper .el-select-group + .el-select-group) {
  margin-top: 3px;
}
.compression-hint {
  margin: 0;
  color: var(--color-warning);
  font-size: 11px;
  line-height: 1.4;
}
.selector-empty {
  display: flex;
  align-items: baseline;
  gap: 7px;
  flex-wrap: wrap;
  color: var(--color-text-secondary);
  font-size: 11px;
}
.selector-empty a {
  color: var(--color-primary);
  text-underline-offset: 3px;
}
.selector-empty a:hover {
  color: var(--color-primary-hover);
}
@media (max-width: 640px) {
  .ai-model-selector.is-inline {
    width: min(220px, 100%);
    max-width: 100%;
    flex: 0 1 220px;
  }
  .ai-model-selector.is-inline :deep(.el-select) {
    width: 100%;
    min-width: 0;
    max-width: 100%;
  }
  .inline-compression-hint {
    display: none;
  }
}
</style>
