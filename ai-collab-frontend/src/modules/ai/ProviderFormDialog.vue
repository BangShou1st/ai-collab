<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { adminAiProviderApi } from '../../api/admin-ai-provider-api'
import {
  userAiApi,
  type AiProviderConnection,
  type AiProviderConnectionPayload,
  type AiProviderType,
  type ProviderProfile,
} from './user-ai-api'
import { profileByCode, profileByType } from './provider-profiles'
import { duplicateVersionJunction, endpointFixSuggestions } from './endpoint-rules'

/**
 * 服务商连接表单：个人与管理员共用。
 *
 * 一个连接只保存协议、端点与只写密钥；模型参数在独立模型表单中维护。
 * API Key 永不回显，编辑时留空表示沿用已保存凭据。
 */
const props = defineProps<{
  visible: boolean
  mode?: 'personal' | 'admin'
  editing: AiProviderConnection | null
  profiles: ProviderProfile[]
}>()
const emit = defineEmits<{
  'update:visible': [value: boolean]
  saved: []
}>()

const saving = ref(false)
const isAdmin = computed(() => props.mode === 'admin')
const form = reactive({
  name: '',
  profileCode: 'OPENAI_COMPATIBLE',
  providerType: 'OPENAI_COMPATIBLE' as AiProviderType,
  baseUrl: '',
  apiPath: '',
  apiKey: '',
  enabled: true,
})
let appliedProfileCode = 'OPENAI_COMPATIBLE'

const dialogTitle = computed(() => {
  if (isAdmin.value) return props.editing ? '编辑全站服务商' : '添加全站服务商'
  return props.editing ? '编辑服务商连接' : '添加服务商连接'
})
const profile = computed(
  () =>
    profileByCode(props.profiles, form.profileCode) ??
    profileByType(props.profiles, form.providerType),
)
const baseUrlValidationMessage = computed(() => (form.baseUrl.trim() ? '' : '必填，请填写网关地址'))
const apiPathValidationMessage = computed(() => {
  const path = form.apiPath.trim()
  if (!path) return '必填，请填写接口路径'
  if (!path.startsWith('/')) return '接口路径需以 / 开头'
  return ''
})
const apiKeyRequired = computed(() => !props.editing || !props.editing.hasApiKey)
const canSave = computed(() =>
  Boolean(
    form.name.trim() &&
    !baseUrlValidationMessage.value &&
    !apiPathValidationMessage.value &&
    (!apiKeyRequired.value || form.apiKey.trim()),
  ),
)
const duplicateVersion = computed(() => duplicateVersionJunction(form.baseUrl, form.apiPath))
const fixSuggestions = computed(() => endpointFixSuggestions(form.baseUrl, form.apiPath))

function detectProfileCode(connection: AiProviderConnection): string {
  if (
    connection.providerType === 'OPENAI_COMPATIBLE' &&
    connection.baseUrl.includes('modelscope.cn')
  ) {
    return 'MODELSCOPE'
  }
  return connection.providerType
}

function resetForm(): void {
  const defaults =
    profileByCode(props.profiles, 'OPENAI_COMPATIBLE') ??
    profileByType(props.profiles, 'OPENAI_COMPATIBLE')
  Object.assign(form, {
    name: '',
    profileCode: 'OPENAI_COMPATIBLE',
    providerType: 'OPENAI_COMPATIBLE',
    baseUrl: defaults.defaultBaseUrl,
    apiPath: defaults.defaultApiPath,
    apiKey: '',
    enabled: true,
  })
  appliedProfileCode = 'OPENAI_COMPATIBLE'
}

watch(
  () => props.visible,
  (open) => {
    if (!open) return
    if (props.editing) {
      const code = detectProfileCode(props.editing)
      Object.assign(form, {
        name: props.editing.name,
        profileCode: code,
        providerType: props.editing.providerType,
        baseUrl: props.editing.baseUrl,
        apiPath: props.editing.apiPath,
        apiKey: '',
        enabled: props.editing.enabled,
      })
      appliedProfileCode = code
    } else {
      resetForm()
    }
  },
  { immediate: true },
)

function onProfileChange(): void {
  const previous =
    profileByCode(props.profiles, appliedProfileCode) ??
    profileByType(props.profiles, form.providerType)
  const next = profile.value
  if (form.baseUrl.trim() === previous.defaultBaseUrl) form.baseUrl = next.defaultBaseUrl
  if (form.apiPath.trim() === previous.defaultApiPath) form.apiPath = next.defaultApiPath
  form.providerType = next.providerType
  appliedProfileCode = next.code
}

function applyFix(kind: 'base' | 'path'): void {
  if (kind === 'base' && fixSuggestions.value.fixedBaseUrl)
    form.baseUrl = fixSuggestions.value.fixedBaseUrl
  if (kind === 'path' && fixSuggestions.value.fixedApiPath)
    form.apiPath = fixSuggestions.value.fixedApiPath
}

async function save(): Promise<void> {
  if (!canSave.value || saving.value) return
  saving.value = true
  try {
    const payload: AiProviderConnectionPayload = {
      name: form.name.trim(),
      providerType: form.providerType,
      baseUrl: form.baseUrl.trim(),
      apiPath: form.apiPath.trim(),
      apiKey: form.apiKey.trim() || null,
      enabled: form.enabled,
    }
    if (isAdmin.value) {
      if (props.editing) await adminAiProviderApi.updateConnection(props.editing.id, payload)
      else await adminAiProviderApi.createConnection(payload)
      ElMessage.success(props.editing ? '服务商连接已更新' : '服务商连接已创建，继续添加模型')
    } else if (props.editing) {
      await userAiApi.updateConnection(props.editing.id, payload)
      ElMessage.success('服务商连接已更新')
    } else {
      await userAiApi.createConnection(payload)
      ElMessage.success('服务商连接已创建，继续添加模型')
    }
    emit('update:visible', false)
    emit('saved')
  } catch (error) {
    showApiError(error, '服务商连接保存')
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
    width="min(620px, calc(100vw - 32px))"
    class="connection-form-dialog"
    @update:model-value="close"
  >
    <el-form label-position="top" @submit.prevent>
      <div class="form-intro">
        <p>先接入一个服务商，再在它下面添加任意多个模型。</p>
        <span>{{
          isAdmin
            ? '管理员连接可逐模型发布为全站共享。'
            : '这个连接只属于你，不会改变知识库向量模型。'
        }}</span>
      </div>

      <div class="form-grid">
        <el-form-item label="连接名称" required>
          <el-input
            v-model="form.name"
            data-test="provider-name"
            maxlength="80"
            placeholder="如 书生 · 生产"
          />
        </el-form-item>
        <el-form-item label="服务商" required>
          <el-select
            v-model="form.profileCode"
            data-test="provider-profile"
            @change="onProfileChange"
          >
            <el-option
              v-for="item in profiles"
              :key="item.code"
              :label="item.label"
              :value="item.code"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="网关地址" required>
          <el-input v-model="form.baseUrl" data-test="provider-base-url" placeholder="https://…" />
          <span v-if="baseUrlValidationMessage" class="field-error" role="alert">{{
            baseUrlValidationMessage
          }}</span>
        </el-form-item>
        <el-form-item label="接口路径" required>
          <el-input
            v-model="form.apiPath"
            data-test="provider-api-path"
            placeholder="/v1/chat/completions"
          />
          <span v-if="apiPathValidationMessage" class="field-error" role="alert">{{
            apiPathValidationMessage
          }}</span>
        </el-form-item>

        <div v-if="duplicateVersion" class="endpoint-warning form-span-2" role="status">
          <div>
            <strong>地址拼接处包含重复版本号 /{{ duplicateVersion }}</strong>
            <span>可修正网关地址或接口路径中的一处。</span>
          </div>
          <div class="fix-row">
            <el-button v-if="fixSuggestions.fixedBaseUrl" size="small" @click="applyFix('base')"
              >修正网关</el-button
            >
            <el-button v-if="fixSuggestions.fixedApiPath" size="small" @click="applyFix('path')"
              >修正路径</el-button
            >
          </div>
        </div>

        <el-form-item label="API Key" :required="apiKeyRequired">
          <el-input
            v-model="form.apiKey"
            data-test="provider-api-key"
            type="password"
            show-password
            autocomplete="new-password"
            :placeholder="editing ? '留空则沿用已保存密钥' : '填写服务商 API Key'"
          />
          <span class="field-hint">密钥只写不读；保存后不会在任何接口或页面回显。</span>
        </el-form-item>
        <el-form-item label="连接状态">
          <div class="switch-line">
            <el-switch v-model="form.enabled" data-test="provider-enabled" />
            <span>{{ form.enabled ? '启用，可用于对话' : '停用，暂不参与模型选择' }}</span>
          </div>
        </el-form-item>
      </div>
    </el-form>

    <template #footer>
      <div class="dialog-footer">
        <el-button @click="close">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canSave" @click="save">
          {{ editing ? '保存连接' : '创建连接' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-intro {
  margin-bottom: 16px;
  padding: 11px 13px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
}
.form-intro p {
  margin: 0;
  color: var(--color-text);
  font-size: 13px;
  font-weight: 600;
}
.form-intro span {
  display: block;
  margin-top: 3px;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 2px 16px;
}
.form-span-2 {
  grid-column: 1 / -1;
}
.field-error {
  margin-top: 4px;
  color: var(--color-danger);
  font-size: 11px;
}
.field-hint {
  margin-top: 4px;
  color: var(--color-text-secondary);
  font-size: 11px;
  line-height: 1.45;
}
.switch-line {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 32px;
  color: var(--color-text-secondary);
  font-size: 12px;
}
.endpoint-warning {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin: 0 0 14px;
  padding: 10px 12px;
  border: 1px solid var(--color-warning);
  border-radius: var(--radius-surface);
  background: var(--color-warning-soft);
  font-size: 12px;
}
.endpoint-warning strong {
  display: block;
  color: var(--color-text);
  font-weight: 600;
}
.endpoint-warning span {
  display: block;
  margin-top: 2px;
  color: var(--color-warning);
}
.fix-row {
  display: flex;
  flex: none;
  gap: 6px;
}
.dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
.connection-form-dialog :deep(.el-dialog) {
  border: 1px solid var(--color-border);
  background: var(--color-surface-raised);
  border-radius: var(--radius-dialog);
  box-shadow: var(--shadow-float);
}
.connection-form-dialog :deep(.el-dialog__header) {
  padding-bottom: 10px;
  border-bottom: 1px solid var(--color-border);
}
.connection-form-dialog :deep(.el-dialog__title) {
  color: var(--color-text);
  font-size: 16px;
  font-weight: 650;
}
.connection-form-dialog :deep(.el-dialog__body) {
  max-height: min(70dvh, 620px);
  overflow-y: auto;
  padding-top: 16px;
}
.connection-form-dialog :deep(.el-dialog__footer) {
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}
@media (max-width: 560px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
  .form-span-2 {
    grid-column: auto;
  }
}
</style>
