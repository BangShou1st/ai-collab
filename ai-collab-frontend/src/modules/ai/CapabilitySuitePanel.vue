<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { Loading } from '@element-plus/icons-vue'
import { showApiError } from '../../api/api-result'
import { adminAiProviderApi } from '../../api/admin-ai-provider-api'
import {
  CAPABILITY_EVIDENCE_LABELS,
  CAPABILITY_EVIDENCE_ROWS,
  PROBE_MODES,
  PROBE_STATUS_LABELS,
  capabilityEvidence,
  emptyProbeResults,
  probeResultsFromViews,
  type CapabilityEvidenceStatus,
  type ProbeMode,
  type ProbeResultState,
} from './ai-purpose-status'
import { userAiApi, type AiProviderModel, type UserAiProvider } from './user-ai-api'

/**
 * 单模型能力探针：每次只对当前模型发起一类真实请求，结果落库后按模型独立展示。
 * updatedAt 变化只刷新证据，不会清掉用户刚结束的检测结论。
 */
const props = defineProps<{
  mode?: 'personal' | 'admin'
  connectionId: string
  model: AiProviderModel
  providerName?: string
}>()
const emit = defineEmits<{ completed: [] }>()

const reportOpen = ref(false)
const selectedMode = ref<ProbeMode>('CONNECTIVITY')
const persisted = ref<Record<ProbeMode, ProbeResultState | null>>(emptyProbeResults())
const persistedLoading = ref(false)
const runState = reactive({
  running: false,
  mode: null as ProbeMode | null,
  detail: '',
  error: '',
  latencyMs: null as number | null,
})

const provider = computed<UserAiProvider>(() => ({
  id: props.model.modelConfigId,
  name: props.model.name,
  shared: props.model.shared,
  providerType: props.model.shared ? 'OPENAI_COMPATIBLE' : 'OPENAI_COMPATIBLE',
  baseUrl: '',
  apiPath: '',
  hasApiKey: props.model.hasApiKey,
  modelName: props.model.modelName,
  enabled: props.model.enabled,
  isDefault: false,
  temperature: props.model.temperature,
  maxOutputTokens: props.model.maxOutputTokens,
  contextWindowTokens: props.model.contextWindowTokens,
  capabilities: props.model.capabilities,
  updatedAt: props.model.updatedAt,
}))
const verifiedCount = computed(
  () =>
    CAPABILITY_EVIDENCE_ROWS.filter(
      (row) => capabilityEvidence(row, provider.value, persisted.value) === 'VERIFIED',
    ).length,
)
const modeLabel = computed(
  () => PROBE_MODES.find((item) => item.value === selectedMode.value)?.label ?? selectedMode.value,
)
const currentEvidence = computed(() => persisted.value[selectedMode.value])

async function loadPersisted(): Promise<void> {
  const connectionId = props.connectionId
  const modelId = props.model.id
  persistedLoading.value = true
  try {
    const result =
      props.mode === 'admin'
        ? await adminAiProviderApi.connectionModelProbeResults(connectionId, modelId)
        : await userAiApi.connectionModelProbeResults(connectionId, modelId)
    if (connectionId === props.connectionId && modelId === props.model.id) {
      persisted.value = probeResultsFromViews(result.data ?? [])
    }
  } catch {
    // 历史证据读取失败不阻断探针动作。
  } finally {
    if (connectionId === props.connectionId && modelId === props.model.id)
      persistedLoading.value = false
  }
}

watch(
  () => [props.connectionId, props.model.id],
  () => {
    runState.running = false
    runState.mode = null
    runState.detail = ''
    runState.error = ''
    runState.latencyMs = null
    persisted.value = emptyProbeResults()
    void loadPersisted()
  },
  { immediate: true },
)

async function runProbe(mode: ProbeMode = selectedMode.value): Promise<void> {
  if (runState.running) return
  selectedMode.value = mode
  runState.running = true
  runState.mode = mode
  runState.detail = ''
  runState.error = ''
  runState.latencyMs = null
  try {
    if (props.mode === 'admin') {
      await adminAiProviderApi.testConnectionModelCapability(
        props.connectionId,
        props.model.id,
        mode,
      )
    } else {
      await userAiApi.testConnectionModelCapability(props.connectionId, props.model.id, mode)
    }
    await loadPersisted()
    const evidence = persisted.value[mode]
    runState.detail = evidence?.detail ?? (evidence?.status === 'PASS' ? '真实请求已通过。' : '')
    runState.latencyMs = evidence?.latencyMs ?? null
    emit('completed')
  } catch (error) {
    runState.error = showApiError(error, '模型能力探针')
  } finally {
    runState.running = false
  }
}

function openProbe(): void {
  reportOpen.value = true
  if (!currentEvidence.value && !runState.running) void runProbe('CONNECTIVITY')
}

function statusType(status: string): 'success' | 'danger' | 'warning' | 'info' {
  if (status === 'PASS' || status === 'VERIFIED') return 'success'
  if (status === 'FAIL' || status === 'NOT_SUPPORTED') return 'danger'
  if (status === 'INCONCLUSIVE' || status === 'STALE' || status === 'DECLARED_UNVERIFIED')
    return 'warning'
  return 'info'
}

function statusText(status: string): string {
  if (status === 'RUNNING') return '测试中…'
  return (
    PROBE_STATUS_LABELS[status as keyof typeof PROBE_STATUS_LABELS] ??
    CAPABILITY_EVIDENCE_LABELS[status as CapabilityEvidenceStatus] ??
    status
  )
}

function evidenceStatus(
  key: (typeof CAPABILITY_EVIDENCE_ROWS)[number]['key'],
): CapabilityEvidenceStatus {
  const row = CAPABILITY_EVIDENCE_ROWS.find((item) => item.key === key)!
  return capabilityEvidence(row, provider.value, persisted.value)
}

function compactCapabilityLabel(key: (typeof CAPABILITY_EVIDENCE_ROWS)[number]['key']): string {
  if (key === 'CHAT') return '对话'
  if (key === 'STREAMING') return '流式'
  if (key === 'PLANNING') return '规划'
  return '工具'
}
</script>

<template>
  <div class="probe-panel">
    <div class="probe-compact" aria-label="模型能力探针摘要">
      <div class="capability-dots" role="list">
        <span
          v-for="row in CAPABILITY_EVIDENCE_ROWS"
          :key="row.key"
          class="capability-dot-item"
          :class="`is-${statusType(evidenceStatus(row.key))}`"
          role="listitem"
          :title="`${row.label}：${statusText(evidenceStatus(row.key))}`"
        >
          <span class="capability-dot" aria-hidden="true" />
          <span>{{ compactCapabilityLabel(row.key) }}</span>
        </span>
      </div>
      <button type="button" class="probe-link" data-test="model-probe" @click="openProbe">
        {{ runState.running ? '探针中' : '单模型探针' }}
      </button>
    </div>

    <el-drawer
      v-model="reportOpen"
      :title="`单模型探针 · ${model.name}`"
      direction="rtl"
      size="min(560px, 92vw)"
    >
      <div class="drawer-content">
        <section class="probe-hero">
          <div>
            <span class="probe-scope">所属连接</span>
            <strong>{{ providerName || '当前服务商' }}</strong>
            <code>{{ model.modelName }}</code>
          </div>
          <el-tag v-if="persistedLoading" size="small" effect="plain">读取证据中</el-tag>
          <el-tag v-else size="small" type="success" effect="plain"
            >已验证 {{ verifiedCount }} / 4</el-tag
          >
        </section>

        <section class="probe-control">
          <div class="probe-control__head">
            <div>
              <h3>选择一项真实能力请求</h3>
              <p>每次只测试当前模型的一种能力，结果写入该模型自己的探针记录。</p>
            </div>
            <el-tag
              size="small"
              :type="statusType(currentEvidence?.status ?? 'NOT_TESTED')"
              effect="plain"
            >
              {{ statusText(currentEvidence?.status ?? 'NOT_TESTED') }}
            </el-tag>
          </div>
          <div class="probe-mode-row">
            <button
              v-for="item in PROBE_MODES"
              :key="item.value"
              type="button"
              class="probe-mode"
              :class="{ 'is-active': selectedMode === item.value }"
              :aria-pressed="selectedMode === item.value"
              :disabled="runState.running"
              @click="selectedMode = item.value"
            >
              {{ item.label }}
            </button>
            <el-button
              type="primary"
              size="small"
              :loading="runState.running"
              data-test="run-model-probe"
              @click="runProbe()"
            >
              {{ runState.running ? '请求中' : `检测 ${modeLabel}` }}
            </el-button>
          </div>
          <div v-if="runState.running" class="probe-running" role="status">
            <el-icon class="probe-spinner"><Loading /></el-icon>
            正在向 {{ model.modelName }} 发起真实请求…
          </div>
          <p v-if="runState.error" class="probe-error" role="alert">{{ runState.error }}</p>
          <p v-else-if="runState.detail" class="probe-detail">
            {{ runState.detail }}
            <span v-if="runState.latencyMs"> · {{ runState.latencyMs }}ms</span>
          </p>
        </section>

        <section class="evidence-section">
          <div class="evidence-head">
            <h3>能力证据</h3>
            <span>按最近一次配置计算</span>
          </div>
          <article v-for="row in CAPABILITY_EVIDENCE_ROWS" :key="row.key" class="evidence-row">
            <div class="evidence-row__head">
              <strong>{{ row.label }}</strong>
              <el-tag :type="statusType(evidenceStatus(row.key))" size="small">
                {{ statusText(evidenceStatus(row.key)) }}
              </el-tag>
            </div>
            <p>{{ persisted[row.probe]?.detail || row.description }}</p>
            <span v-if="persisted[row.probe]?.latencyMs" class="evidence-latency">
              响应 {{ persisted[row.probe]?.latencyMs }}ms
            </span>
          </article>
        </section>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.probe-panel {
  min-width: 0;
  border-top: 1px dashed var(--color-border);
  padding-top: 8px;
}
.probe-compact {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}
.capability-dots {
  display: flex;
  align-items: center;
  gap: 7px 9px;
  min-width: 0;
  flex-wrap: wrap;
}
.capability-dot-item {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--color-text-secondary);
  font-size: 10px;
  white-space: nowrap;
}
.capability-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-text-muted);
}
.capability-dot-item.is-success .capability-dot {
  background: var(--color-success);
}
.capability-dot-item.is-danger .capability-dot {
  background: var(--color-danger);
}
.capability-dot-item.is-warning .capability-dot {
  background: var(--color-warning);
}
.probe-link {
  flex: none;
  padding: 3px 0;
  border: 0;
  background: transparent;
  color: var(--color-primary);
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.probe-link:hover {
  color: var(--color-primary-hover);
  text-decoration: underline;
  text-underline-offset: 3px;
}
.probe-link:focus-visible {
  outline: 2px solid var(--color-focus);
  outline-offset: 2px;
  border-radius: 4px;
}
.drawer-content {
  display: flex;
  flex-direction: column;
  gap: 16px;
  padding-bottom: 12px;
}
.probe-hero {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}
.probe-hero > div {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.probe-scope {
  color: var(--color-text-muted);
  font-size: 10px;
  letter-spacing: 0.04em;
}
.probe-hero strong {
  color: var(--color-text);
  font-size: 14px;
}
.probe-hero code {
  color: var(--color-text-secondary);
  font-size: 11px;
  overflow-wrap: anywhere;
}
.probe-control,
.evidence-section {
  display: flex;
  flex-direction: column;
  gap: 11px;
  padding: 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}
.probe-control__head,
.evidence-head,
.evidence-row__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
}
.probe-control h3,
.evidence-section h3 {
  margin: 0;
  color: var(--color-text);
  font-size: 13px;
}
.probe-control p {
  margin: 3px 0 0;
  color: var(--color-text-secondary);
  font-size: 11px;
  line-height: 1.45;
}
.probe-mode-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.probe-mode {
  min-height: 27px;
  padding: 4px 10px;
  border: 1px solid var(--color-border);
  border-radius: 999px;
  background: var(--color-surface-raised);
  color: var(--color-text-secondary);
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.probe-mode.is-active {
  border-color: var(--color-primary);
  background: var(--color-primary-soft);
  color: var(--color-primary-hover);
}
.probe-mode:disabled {
  cursor: wait;
  opacity: 0.65;
}
.probe-mode:focus-visible {
  outline: 2px solid var(--color-focus);
  outline-offset: 2px;
}
.probe-running,
.probe-detail,
.probe-error {
  margin: 0;
  padding: 9px 11px;
  border-radius: var(--radius-surface);
  font-size: 11px;
  line-height: 1.45;
}
.probe-running {
  display: flex;
  align-items: center;
  gap: 7px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-raised);
  color: var(--color-text-secondary);
}
.probe-spinner {
  color: var(--color-primary);
  animation: probe-spin 1s linear infinite;
}
.probe-detail {
  border: 1px solid var(--color-border);
  background: var(--color-surface-raised);
  color: var(--color-text-secondary);
}
.probe-error {
  border: 1px solid var(--color-danger-border);
  background: var(--color-danger-soft);
  color: var(--color-danger);
}
.evidence-head {
  align-items: baseline;
}
.evidence-head span {
  color: var(--color-text-muted);
  font-size: 10px;
}
.evidence-row {
  padding: 10px 11px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
}
.evidence-row__head strong {
  color: var(--color-text);
  font-size: 12px;
}
.evidence-row p {
  margin: 5px 0 0;
  color: var(--color-text-secondary);
  font-size: 11px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.evidence-latency {
  display: inline-block;
  margin-top: 5px;
  color: var(--color-text-muted);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
@keyframes probe-spin {
  to {
    transform: rotate(360deg);
  }
}
@media (max-width: 640px) {
  .probe-compact {
    align-items: flex-start;
    flex-direction: column;
  }
}
@media (prefers-reduced-motion: reduce) {
  .probe-spinner {
    animation: none;
  }
}
</style>
