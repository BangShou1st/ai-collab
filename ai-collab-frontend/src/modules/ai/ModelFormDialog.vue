<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { adminAiProviderApi } from '../../api/admin-ai-provider-api'
import { capabilityLabel } from './capability-labels'
import {
  DEFAULT_MAX_OUTPUT_TOKENS,
  formatDiscoveredModelOption,
  resolveAutoMaxOutputTokens,
} from './model-output-defaults'
import { profileByType } from './provider-profiles'
import {
  userAiApi,
  type AiProviderConnection,
  type AiProviderModel,
  type AiProviderModelPayload,
  type DiscoveredModelMetadata,
  type ProviderProfile,
} from './user-ai-api'

/**
 * 单个模型表单：默认全部展开，不折叠藏参数。
 * 布局固定为 模型 ID + 显示名 / 窗口 + 输出 / 温度 + 启用 / 通栏能力胶囊。
 */
const props = defineProps<{
  visible: boolean
  mode?: 'personal' | 'admin'
  connection: AiProviderConnection
  editing: AiProviderModel | null
  profiles: ProviderProfile[]
}>()
const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const saving = ref(false)
const discovering = ref(false)
const discoveredModels = ref<DiscoveredModelMetadata[]>([])
const isAdmin = computed(() => props.mode === 'admin')
const providerProfile = computed(() => profileByType(props.profiles, props.connection.providerType))
const candidateCapabilities = computed(() => {
  const values = [...providerProfile.value.candidateCapabilities]
  for (const capability of props.editing?.capabilities ?? []) {
    if (!values.includes(capability)) values.push(capability)
  }
  return values
})

const form = reactive({
  name: '',
  modelName: '',
  contextWindowTokens: null as number | null,
  maxOutputTokens: DEFAULT_MAX_OUTPUT_TOKENS,
  temperature: 0.2,
  enabled: true,
  capabilities: [] as string[],
  pricePer1kInput: null as number | null,
  pricePer1kOutput: null as number | null,
})
let maxOutputManual = false
let contextWindowManual = false

const dialogTitle = computed(() => {
  if (props.editing) return '编辑模型'
  return isAdmin.value ? '添加全站模型' : '添加模型'
})
const contextPresets = [32_000, 64_000, 128_000, 200_000]
const contextWindowText = computed({
  get: () => (form.contextWindowTokens ? form.contextWindowTokens.toLocaleString('zh-CN') : ''),
  set: (value: string) => {
    const digits = value.replace(/[^\d]/g, '')
    form.contextWindowTokens = digits ? Number(digits) : null
    contextWindowManual = true
  },
})
const selectedMetadata = computed(
  () => discoveredModels.value.find((item) => item.id === form.modelName.trim()) ?? null,
)
const canDiscover = computed(() => Boolean(props.connection.hasApiKey && !discovering.value))
const canSave = computed(() =>
  Boolean(
    form.name.trim() &&
    form.modelName.trim() &&
    form.capabilities.length &&
    form.maxOutputTokens > 0,
  ),
)

function resetForm(): void {
  Object.assign(form, {
    name: '',
    modelName: '',
    contextWindowTokens: null,
    maxOutputTokens: DEFAULT_MAX_OUTPUT_TOKENS,
    temperature: 0.2,
    enabled: true,
    capabilities: [...providerProfile.value.candidateCapabilities],
    pricePer1kInput: null,
    pricePer1kOutput: null,
  })
  maxOutputManual = false
  contextWindowManual = false
  discoveredModels.value = []
}

watch(
  () => props.visible,
  (open) => {
    if (!open) return
    if (props.editing) {
      Object.assign(form, {
        name: props.editing.name,
        modelName: props.editing.modelName,
        contextWindowTokens: props.editing.contextWindowTokens,
        maxOutputTokens: props.editing.maxOutputTokens,
        temperature: props.editing.temperature,
        enabled: props.editing.enabled,
        capabilities: [...props.editing.capabilities],
        pricePer1kInput: props.editing.pricePer1kInput,
        pricePer1kOutput: props.editing.pricePer1kOutput,
      })
      maxOutputManual = true
      contextWindowManual = true
      discoveredModels.value = []
    } else {
      resetForm()
    }
  },
  { immediate: true },
)

watch(
  () => form.modelName,
  (next) => {
    const metadata = discoveredModels.value.find((item) => item.id === next.trim())
    if (!metadata) return
    if (metadata.contextWindowTokens && !contextWindowManual) {
      form.contextWindowTokens = metadata.contextWindowTokens
    }
    if (!maxOutputManual) form.maxOutputTokens = resolveAutoMaxOutputTokens(metadata)
    if (metadata.supportsTools && !form.capabilities.includes('NATIVE_TOOLS')) {
      form.capabilities = [...form.capabilities, 'NATIVE_TOOLS']
    }
  },
)

function applyContextPreset(value: number): void {
  form.contextWindowTokens = value
  contextWindowManual = true
}

function markMaxOutputManual(): void {
  maxOutputManual = true
}

function toggleCapability(capability: string): void {
  form.capabilities = form.capabilities.includes(capability)
    ? form.capabilities.filter((item) => item !== capability)
    : [...form.capabilities, capability]
}

async function discoverModels(): Promise<void> {
  if (!canDiscover.value) {
    ElMessage.warning('该连接尚未保存 API Key，请先编辑连接补充')
    return
  }
  discovering.value = true
  try {
    const result = isAdmin.value
      ? await adminAiProviderApi.discoverConnectionModelMetadata(props.connection.id)
      : await userAiApi.discoverConnectionModelMetadata(props.connection.id)
    discoveredModels.value = result.data ?? []
    if (!discoveredModels.value.length) {
      ElMessage.warning('模型列表为空，请手动填写模型 ID')
    } else {
      ElMessage.success(`发现 ${discoveredModels.value.length} 个模型`)
    }
  } catch (error) {
    showApiError(error, '模型列表获取，可手动填写模型 ID')
  } finally {
    discovering.value = false
  }
}

async function save(): Promise<void> {
  if (!canSave.value || saving.value) return
  saving.value = true
  try {
    const payload: AiProviderModelPayload = {
      name: form.name.trim(),
      modelName: form.modelName.trim(),
      enabled: form.enabled,
      temperature: form.temperature,
      maxOutputTokens: Math.round(form.maxOutputTokens),
      capabilities: [...form.capabilities],
      contextWindowTokens: form.contextWindowTokens ? Math.round(form.contextWindowTokens) : null,
      pricePer1kInput: form.pricePer1kInput,
      pricePer1kOutput: form.pricePer1kOutput,
    }
    if (isAdmin.value) {
      if (props.editing) {
        await adminAiProviderApi.updateConnectionModel(
          props.connection.id,
          props.editing.id,
          payload,
        )
      } else {
        await adminAiProviderApi.createConnectionModel(props.connection.id, payload)
      }
    } else if (props.editing) {
      await userAiApi.updateConnectionModel(props.connection.id, props.editing.id, payload)
    } else {
      await userAiApi.createConnectionModel(props.connection.id, payload)
    }
    ElMessage.success(props.editing ? '模型已更新' : '模型已添加')
    emit('update:visible', false)
    emit('saved')
  } catch (error) {
    showApiError(error, '模型保存')
  } finally {
    saving.value = false
  }
}

function close(): void {
  emit('update:visible', false)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    :title="dialogTitle"
    width="min(700px, calc(100vw - 32px))"
    class="model-form-dialog"
    @update:model-value="close"
  >
    <el-form label-position="top" @submit.prevent>
      <p class="connection-context">
        <span>所属连接</span>
        <strong>{{ connection.name }}</strong>
        <code>{{ connection.baseUrl }}{{ connection.apiPath }}</code>
      </p>

      <div class="form-grid">
        <el-form-item label="模型 ID" required>
          <div class="model-id-row">
            <el-select
              v-if="discoveredModels.length"
              v-model="form.modelName"
              data-test="model-id"
              filterable
              allow-create
              default-first-option
              placeholder="选择或输入模型 ID"
            >
              <el-option
                v-for="item in discoveredModels"
                :key="item.id"
                :label="formatDiscoveredModelOption(item)"
                :value="item.id"
              />
            </el-select>
            <el-input
              v-else
              v-model="form.modelName"
              data-test="model-id"
              maxlength="160"
              placeholder="模型 ID，可手动填写"
            />
            <el-button
              text
              :icon="Refresh"
              :loading="discovering"
              :disabled="!canDiscover"
              aria-label="拉取模型列表"
              title="拉取模型列表"
              @click="discoverModels"
            />
          </div>
          <span v-if="selectedMetadata?.contextWindowTokens" class="field-hint">
            元数据窗口 {{ selectedMetadata.contextWindowTokens.toLocaleString('zh-CN') }} tokens
          </span>
        </el-form-item>
        <el-form-item label="显示名称" required>
          <el-input
            v-model="form.name"
            data-test="model-name"
            maxlength="80"
            placeholder="如 书生 · 快速版"
          />
        </el-form-item>

        <el-form-item label="上下文窗口">
          <div class="preset-row">
            <button
              v-for="preset in contextPresets"
              :key="preset"
              type="button"
              class="preset-pill"
              :class="{ 'is-active': form.contextWindowTokens === preset }"
              :aria-pressed="form.contextWindowTokens === preset"
              @click="applyContextPreset(preset)"
            >
              {{ preset / 1000 }}K
            </button>
          </div>
          <el-input v-model="contextWindowText" placeholder="如 128,000" />
          <span class="field-hint">留空时按模型档案或保守窗口运行。</span>
        </el-form-item>
        <el-form-item label="最大输出（tokens）">
          <el-input-number
            v-model="form.maxOutputTokens"
            data-test="model-max-output"
            :min="1"
            :max="131072"
            :step="256"
            controls-position="right"
            @update:model-value="markMaxOutputManual"
          />
          <span v-if="form.maxOutputTokens < 2048" class="field-warning"
            >低于 2,048 时长回答易被截断。</span
          >
        </el-form-item>

        <el-form-item label="采样温度">
          <div class="temperature-row">
            <el-slider
              v-model="form.temperature"
              :min="0"
              :max="2"
              :step="0.1"
              :show-tooltip="false"
              data-test="model-temperature"
            />
            <span>{{ form.temperature.toFixed(1) }}</span>
          </div>
        </el-form-item>
        <el-form-item label="启用状态">
          <div class="switch-line">
            <el-switch v-model="form.enabled" data-test="model-enabled" />
            <span>{{ form.enabled ? '可被模型选择器选用' : '保留配置但不参与选择' }}</span>
          </div>
        </el-form-item>

        <el-form-item label="模型能力" class="form-span-2" required>
          <div class="capability-pills" data-test="capability-pills">
            <button
              v-for="capability in candidateCapabilities"
              :key="capability"
              type="button"
              class="capability-pill"
              :class="{ 'is-active': form.capabilities.includes(capability) }"
              :aria-pressed="form.capabilities.includes(capability)"
              :data-test="`capability-${capability}`"
              @click="toggleCapability(capability)"
            >
              {{ capabilityLabel(capability) }}
            </button>
          </div>
          <span class="field-hint"
            >新建模型默认全选；探针会验证真实可用性，不会替代这里的声明。</span
          >
        </el-form-item>
      </div>
    </el-form>

    <template #footer>
      <div class="dialog-footer">
        <el-button @click="close">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canSave" @click="save">
          {{ editing ? '保存模型' : '添加模型' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.connection-context {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 0 0 14px;
  padding: 9px 11px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
  color: var(--color-text-secondary);
  font-size: 12px;
}
.connection-context strong {
  color: var(--color-text);
  font-weight: 600;
}
.connection-context code {
  min-width: 0;
  color: var(--color-text-muted);
  font-size: 11px;
  overflow-wrap: anywhere;
}
.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 2px 16px;
}
.form-span-2 {
  grid-column: 1 / -1;
}
.model-id-row {
  display: flex;
  align-items: center;
  gap: 6px;
  width: 100%;
}
.model-id-row :deep(.el-select),
.model-id-row :deep(.el-input) {
  flex: 1;
  min-width: 0;
}
.field-hint,
.field-warning {
  margin-top: 4px;
  color: var(--color-text-secondary);
  font-size: 11px;
  line-height: 1.45;
}
.field-warning {
  color: var(--color-warning);
}
.preset-row {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-bottom: 7px;
}
.preset-pill,
.capability-pill {
  border: 1px solid var(--color-border);
  border-radius: 999px;
  background: var(--color-surface);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition:
    border-color var(--transition-duration),
    background var(--transition-duration),
    color var(--transition-duration);
}
.preset-pill {
  min-height: 25px;
  padding: 2px 10px;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.preset-pill:hover,
.capability-pill:hover {
  border-color: var(--color-focus);
  color: var(--color-text);
}
.preset-pill.is-active,
.capability-pill.is-active {
  border-color: var(--color-primary);
  background: var(--color-primary-soft);
  color: var(--color-primary-hover);
}
.preset-pill:focus-visible,
.capability-pill:focus-visible {
  outline: 2px solid var(--color-focus);
  outline-offset: 2px;
}
.temperature-row {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
}
.temperature-row :deep(.el-slider) {
  flex: 1;
}
.temperature-row span {
  min-width: 28px;
  color: var(--color-text);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  text-align: right;
}
.switch-line {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 32px;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.capability-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
}
.capability-pill {
  min-height: 30px;
  padding: 5px 13px;
  font-size: 12px;
}
.dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
.model-form-dialog :deep(.el-dialog) {
  border: 1px solid var(--color-border);
  background: var(--color-surface-raised);
  border-radius: var(--radius-dialog);
  box-shadow: var(--shadow-float);
}
.model-form-dialog :deep(.el-dialog__header) {
  padding-bottom: 10px;
  border-bottom: 1px solid var(--color-border);
}
.model-form-dialog :deep(.el-dialog__title) {
  color: var(--color-text);
  font-size: 16px;
  font-weight: 650;
}
.model-form-dialog :deep(.el-dialog__body) {
  max-height: min(73dvh, 680px);
  overflow-y: auto;
  padding-top: 16px;
}
.model-form-dialog :deep(.el-dialog__footer) {
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}
@media (max-width: 580px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
  .form-span-2 {
    grid-column: auto;
  }
}
</style>
