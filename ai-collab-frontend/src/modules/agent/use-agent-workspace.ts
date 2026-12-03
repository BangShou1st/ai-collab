import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { agentApi } from './agent-api'
import { projectApi } from '../project/project-api'
import { workApi } from '../work/work-api'
import { documentApi } from '../document/document-api'
import { planningApi } from '../planning/planning-api'
import type { ProjectMember } from '../project/types'
import { streamAgentEvents } from './agent-event-stream'
import { applyAgentEvent, emptyAgentTimeline, reconcileAgentRun, reconcileRunProgress, type AgentTimelineState } from './agent-run-store'
import { agentRunPresentation } from './agent-run-state'
import { reduceAgentActivities, currentModelFromEvents, toolCallCountOf } from './agent-activity'
import { buildConversationBlocks, type ConversationBlock } from './conversation-blocks'
import { RUN_STATUS_LABEL } from './agent-labels'
import { useAuthStore } from '../../stores/auth-store'
import { AgentSseDiagnosticTracker, describeAgentSseDisconnect, emitAgentSseDiagnostic, type AgentSseDiagnosticSnapshot } from './agent-sse-diagnostics'
import { shouldPollApprovalInbox, useApprovalInbox } from './use-approval-inbox'
import { userAiApi } from '../ai/user-ai-api'
import { readModelSelection } from '../ai/model-selection-storage'
import type { AgentApproval, AgentContentFrame, AgentMessage, AgentPageContext, AgentPlanView, AgentRun, AgentRunDetail, AgentRunEvent, AgentSession, AgentSessionSummary, AgentSkill } from './types'
import type { ProjectDocument } from '../document/types'

/** 正文预览展示上限：到限仅停止追加展示，不影响后台生成与持久化。 */
const CONTENT_PREVIEW_MAX_CHARS = 8000

/** 流可正常结束的运行状态：这些状态下服务端送出终态事件后关闭连接，不算意外断线。 */
const SETTLED_RUN_STATUSES = new Set([
  'SUCCEEDED', 'FAILED', 'FAILED_RETRYABLE', 'CANCELED', 'BUDGET_EXCEEDED',
  'WAITING_FOR_APPROVAL', 'WAITING_FOR_USER_INPUT', 'PAUSED',
])
const MODEL_LOCKED_RUN_STATUSES = new Set([
  'QUEUED', 'RUNNING', 'WAITING_FOR_APPROVAL', 'WAITING_FOR_USER_INPUT', 'PAUSED',
])

export function isAgentModelSelectionLocked(status: string | null | undefined): boolean {
  return MODEL_LOCKED_RUN_STATUSES.has(status ?? '')
}

const DRAFT_SESSION_KEY = '__draft__'

interface AgentSessionUiState {
  question: string
  focusedDocuments: Array<{ id: string; filename: string }>
  selectedSkillCode: string | null
  modelConfigId: string | null
}

function normalizeRunEventsById(raw: unknown, fallbackRunId: string | null): Record<string, AgentRunEvent[]> {
  if (Array.isArray(raw)) return fallbackRunId ? { [fallbackRunId]: raw as AgentRunEvent[] } : {}
  if (!raw || typeof raw !== 'object') return {}
  const grouped: Record<string, AgentRunEvent[]> = {}
  for (const [runId, events] of Object.entries(raw)) {
    if (Array.isArray(events)) grouped[runId] = events as AgentRunEvent[]
  }
  return grouped
}

function mergeRunEvents(history: AgentRunEvent[], live: AgentRunEvent[]): AgentRunEvent[] {
  const bySequence = new Map<number, AgentRunEvent>()
  for (const event of [...history, ...live]) bySequence.set(event.sequence, event)
  return [...bySequence.values()].sort((left, right) => left.sequence - right.sequence)
}

export interface ContentPreviewState {
  runId: string
  modelCallId: string
  text: string
  revision: number
  truncated: boolean
  /** 该请求的 MODEL_COMPLETED 已到达（纯文本轮等待最终消息落库后收口） */
  finalized: boolean
  /** 只有最终文本轮完成后，持久助手消息才能替换预览。 */
  finalAnswerReady: boolean
}

/**
 * 项目协作 Agent 工作区的状态与业务逻辑。
 * 从 AgentView.vue 下沉：会话管理、SSE 事件流、上下文注入、审批与续答都在这里，
 * 视图层只负责渲染与编排。
 */
export function useAgentWorkspace() {
  const route = useRoute()
  const router = useRouter()
  const auth = useAuthStore()
  const projectId = computed(() => String(route.params.projectId ?? ''))
  const currentUserId = computed(() => String(auth.currentUser?.id ?? ''))
  const mobileView = ref<'sessions' | 'chat' | 'inspector'>('chat')
  const showInspector = ref(false)
  const pendingApprovals = computed(() => approvals.value.filter((x) => x.status === 'PENDING'))
  const resolvedApprovals = computed(() => approvals.value.filter((x) => x.status !== 'PENDING'))
  const sessions = ref<AgentSession[]>([])
  const summaries = ref<AgentSessionSummary[]>([])
  const sessionId = ref('')
  const draftMode = ref(false)
  const messages = ref<AgentMessage[]>([])
  const approvals = ref<AgentApproval[]>([])
  const runDetail = ref<AgentRunDetail | null>(null)
  const historicalRunEvents = ref<Record<string, AgentRunEvent[]>>({})
  const activities = computed(() => reduceAgentActivities(timeline.value.events))
  // 当前实际使用的模型：模型轮次事件优先（换模型后下一轮即更新），回退到运行详情快照
  const activeModel = computed(() => currentModelFromEvents(timeline.value.events)
    ?? (runDetail.value?.modelConfiguration
      ? { provider: runDetail.value.modelConfiguration.provider, model: runDetail.value.modelConfiguration.model, live: false }
      : null))
  const activeRunIsInFlight = computed(() => Boolean(activeRun.value
    && !['SUCCEEDED', 'FAILED', 'FAILED_RETRYABLE', 'CANCELED', 'BUDGET_EXCEEDED'].includes(activeRun.value.status)))
  const activitiesByRunId = computed<Record<string, ReturnType<typeof reduceAgentActivities>>>(() => {
    const events = { ...historicalRunEvents.value }
    const liveRunId = timeline.value.run?.id
    if (liveRunId) events[liveRunId] = mergeRunEvents(events[liveRunId] ?? [], timeline.value.events)
    return Object.fromEntries(Object.entries(events).map(([runId, runEvents]) => [
      runId,
      // Clarification prompts are rendered as conversation messages, not technical trace rows.
      reduceAgentActivities(runEvents).filter(activity => activity.kind !== 'waiting'),
    ]))
  })
  const conversationBlocks = computed<ConversationBlock[]>(() =>
    buildConversationBlocks(messages.value, activitiesByRunId.value,
      activeRun.value?.id ?? null, activeRunIsInFlight.value),
  )
  const summaryOf = (id: string) => {
    const summary = summaries.value.find((s) => s.id === id)
    const run = activeRun.value
    if (!summary || !run || run.sessionId !== id) return summary
    return { ...summary, latestRunId: run.id, latestRunStatus: run.status,
      latestActivityAt: timeline.value.events.at(-1)?.createdAt ?? summary.latestActivityAt }
  }
  const isCreator = (item: AgentSession) => !currentUserId.value || item.creatorId === currentUserId.value
  const relativeTime = (value: string | null | undefined) => {
    if (!value) return ''
    const ms = Date.now() - new Date(value).getTime()
    if (ms < 60_000) return '刚刚'
    if (ms < 3_600_000) return `${Math.floor(ms / 60_000)} 分钟前`
    if (ms < 86_400_000) return `${Math.floor(ms / 3_600_000)} 小时前`
    return new Date(value).toLocaleString('zh-CN')
  }
  const runStatusLabel = (status: string) => RUN_STATUS_LABEL[status as keyof typeof RUN_STATUS_LABEL] ?? status
  function evidenceTitle(item: unknown, fallback: string): string {
    if (item && typeof item === 'object') {
      const o = item as Record<string, unknown>
      for (const k of ['title', 'name', 'label', 'source', 'reason']) {
        if (typeof o[k] === 'string' && (o[k] as string).trim()) return (o[k] as string).trim()
      }
    }
    if (typeof item === 'string' && item.trim()) return item.trim().slice(0, 80)
    return fallback
  }
  function evidenceDetail(item: unknown): string | null {
    if (item && typeof item === 'object') {
      const o = item as Record<string, unknown>
      for (const k of ['url', 'content', 'text', 'summary', 'detail']) {
        if (typeof o[k] === 'string' && (o[k] as string).trim()) return (o[k] as string).trim().slice(0, 300)
      }
      return null
    }
    return null
  }
  const statusDot = (status: string | null | undefined): 'run' | 'wait' | 'fail' | 'done' | 'idle' => {
    if (status === 'RUNNING' || status === 'QUEUED') return 'run'
    if (status === 'PAUSED' || status === 'WAITING_FOR_APPROVAL' || status === 'WAITING_FOR_USER_INPUT') return 'wait'
    if (status === 'FAILED' || status === 'FAILED_RETRYABLE' || status === 'BUDGET_EXCEEDED') return 'fail'
    if (status === 'SUCCEEDED') return 'done'
    return 'idle'
  }
  // 暂停请求已发出、服务端尚未确认（RUNNING + pauseRequestedAt）：界面区分"正在暂停"与"已暂停"
  const pausePending = computed(() => {
    const run = activeRun.value
    return Boolean(run && run.status === 'RUNNING' && run.pauseRequestedAt)
  })
  const canPause = computed(() => {
    const run = activeRun.value
    return Boolean(run && !pausePending.value
      && (run.status === 'QUEUED' || run.status === 'RUNNING' || run.status === 'FAILED_RETRYABLE'))
  })
  const members = ref<ProjectMember[]>([])
  const skills = ref<AgentSkill[]>([])
  const selectedSkillCode = ref<string | null>(null)
  const documents = ref<ProjectDocument[]>([])
  const focusedDocuments = ref<Array<{ id: string; filename: string }>>([])
  const focusedDocumentIds = computed(() => focusedDocuments.value.map(document => document.id))
  const question = ref('')
  const modelConfigId = ref<string | null>(readModelSelection())
  const sessionUiStates = new Map<string, AgentSessionUiState>()
  const sessionKey = computed(() => sessionId.value || DRAFT_SESSION_KEY)
  let restoringSessionUiState = false
  const snapshotSessionUiState = (): AgentSessionUiState => ({
    question: question.value,
    focusedDocuments: focusedDocuments.value.map(document => ({ ...document })),
    selectedSkillCode: selectedSkillCode.value,
    modelConfigId: modelConfigId.value,
  })
  sessionUiStates.set(DRAFT_SESSION_KEY, snapshotSessionUiState())
  function saveSessionUiState(key = sessionKey.value): void {
    if (!restoringSessionUiState) sessionUiStates.set(key, snapshotSessionUiState())
  }
  function restoreSessionUiState(key: string): void {
    const saved = sessionUiStates.get(key) ?? {
      question: '',
      focusedDocuments: [],
      selectedSkillCode: null,
      modelConfigId: key === DRAFT_SESSION_KEY ? readModelSelection() : null,
    }
    sessionUiStates.set(key, {
      ...saved,
      focusedDocuments: saved.focusedDocuments.map(document => ({ ...document })),
    })
    restoringSessionUiState = true
    question.value = saved.question
    focusedDocuments.value = saved.focusedDocuments.map(document => ({ ...document }))
    selectedSkillCode.value = saved.selectedSkillCode
    modelConfigId.value = saved.modelConfigId
    restoringSessionUiState = false
  }
  watch([question, focusedDocuments, selectedSkillCode, modelConfigId], () => saveSessionUiState(), {
    deep: true,
    flush: 'sync',
  })
  watch(sessionId, (id, previousId) => {
    saveSessionUiState(previousId || DRAFT_SESSION_KEY)
    restoreSessionUiState(id || DRAFT_SESSION_KEY)
  }, { flush: 'sync' })
  const modelContextWindows = ref<Record<string, number | null>>({})
  const busy = ref(false)
  const restoringSession = ref(false)
  const sendingSessionKeys = ref(new Set<string>())
  const sending = computed(() => sendingSessionKeys.value.has(sessionKey.value))
  function setSessionSending(key: string, isSending: boolean): void {
    const next = new Set(sendingSessionKeys.value)
    if (isSending) next.add(key)
    else next.delete(key)
    sendingSessionKeys.value = next
  }
  function consumeSessionSubmission(
    key: string,
    content: string,
    skillCode: string | null,
    submittedDocuments: Array<{ id: string; filename: string }>,
  ): void {
    const current = sessionUiStates.get(key) ?? {
      question: '', focusedDocuments: [], selectedSkillCode: null, modelConfigId: null,
    }
    const sameDocuments = current.focusedDocuments.length === submittedDocuments.length
      && current.focusedDocuments.every((document, index) =>
        document.id === submittedDocuments[index]?.id && document.filename === submittedDocuments[index]?.filename)
    const next: AgentSessionUiState = {
      ...current,
      question: current.question.trim() === content ? '' : current.question,
      selectedSkillCode: current.selectedSkillCode === skillCode ? null : current.selectedSkillCode,
      focusedDocuments: sameDocuments ? [] : current.focusedDocuments.map(document => ({ ...document })),
    }
    sessionUiStates.set(key, next)
    if (sessionKey.value !== key) return
    question.value = next.question
    selectedSkillCode.value = next.selectedSkillCode
    focusedDocuments.value = next.focusedDocuments.map(document => ({ ...document }))
  }
  const timeline = ref<AgentTimelineState>(emptyAgentTimeline())
  const activeRun = computed(() => timeline.value.run)
  const activeModelConfigId = computed(() =>
    runDetail.value?.modelConfigId
    ?? runDetail.value?.modelConfiguration?.configurationId
    ?? null,
  )
  const autoCompressHint = computed(() => {
    const targetId = modelConfigId.value
    if (!targetId) return false
    const targetWindow = modelContextWindows.value[targetId]
    const used = activeRun.value?.contextTokensUsed ?? runDetail.value?.run.contextTokensUsed ?? null
    if (!targetWindow || targetWindow <= 0 || !used || used <= 0) return false
    const currentId = activeModelConfigId.value
    if (currentId && currentId === targetId) return false
    const currentWindow = activeRun.value?.contextWindowTokens ?? runDetail.value?.run.contextWindowTokens ?? null
    if (currentWindow && targetWindow >= currentWindow) return false
    return used / targetWindow > 0.8
  })
  const modelSelectionLocked = computed(() =>
    sending.value || isAgentModelSelectionLocked(activeRun.value?.status),
  )
  const modelSelectionDisabledReason = computed(() =>
    modelSelectionLocked.value ? '当前运行进行中，结束后可切换模型' : '',
  )
  async function loadModelContextWindows(): Promise<void> {
    try {
      const [connections, shared] = await Promise.all([
        userAiApi.connections(),
        userAiApi.sharedProviders(),
      ])
      const windows: Record<string, number | null> = {}
      for (const connection of connections.data) {
        for (const model of connection.models) {
          windows[model.modelConfigId] = model.contextWindowTokens
        }
      }
      for (const model of shared.data) {
        windows[model.id] = model.contextWindowTokens ?? null
      }
      modelContextWindows.value = windows
    } catch {
      // 上下文窗口只用于切换模型前的软提示，读取失败不阻断对话。
    }
  }
  function mergeApprovalInbox(items: AgentApproval[]) {
    const merged = new Map(approvals.value.map(item => [item.id, item]))
    for (const item of items) merged.set(item.id, item)
    approvals.value = [...merged.values()].sort((left, right) =>
      Date.parse(right.createdAt) - Date.parse(left.createdAt) || left.id.localeCompare(right.id))
  }
  const approvalInbox = useApprovalInbox({
    projectId: () => projectId.value,
    runId: () => activeRun.value?.id ?? null,
    enabled: () => shouldPollApprovalInbox(activeRun.value?.status, approvals.value),
    approvals: () => approvals.value,
    merge: mergeApprovalInbox,
    onError: reason => fail(reason, 'Agent 审批收件箱刷新'),
  })
  // 当前请求的临时正文预览：由 MODEL_STARTED(modelCallId) 开启，按累计快照帧幂等替换，
  // 由请求结束事件或最终消息落库收口；不参与时间线/持久事件，切会话/切运行即丢弃
  const contentPreview = ref<ContentPreviewState | null>(null)
  function hasPersistedAssistant(runId: string, list: AgentMessage[] = messages.value): boolean {
    return list.some(message => message.role === 'ASSISTANT' && (message.runId ?? null) === runId)
  }
  /**
   * 持久 ASSISTANT 消息已经进入当前消息列表时，原子释放预览。
   * 返回是否完成释放；未找到持久回答时保留预览，避免「先消失、再闪回」。
   */
  function releasePreviewWhenPersisted(runId: string, list: AgentMessage[] = messages.value): boolean {
    const preview = contentPreview.value
    if (!preview || preview.runId !== runId || !hasPersistedAssistant(runId, list)) return false
    contentPreview.value = null
    return true
  }
  function applyPreviewEvent(event: AgentRunEvent) {
    const payload = (event.payload ?? {}) as Record<string, unknown>
    if (event.type === 'MODEL_STARTED') {
      const modelCallId = typeof payload.modelCallId === 'string' ? payload.modelCallId : null
      const run = timeline.value.run
      if (modelCallId && run) {
        const previous = contentPreview.value
        const sameRun = previous?.runId === run.id
        contentPreview.value = {
          runId: run.id,
          modelCallId,
          // 一个 run 可能跨多轮模型调用执行工具。沿用上一轮可见正文，
          // 新一轮首个非空快照到来前不卸载预览卡片。
          text: sameRun ? previous.text : '',
          revision: 0,
          truncated: sameRun ? previous.truncated : false,
          finalized: false,
          finalAnswerReady: false,
        }
      }
      return
    }
    const preview = contentPreview.value
    if (!preview) return
    if (event.type === 'MODEL_COMPLETED') {
      const modelCallId = typeof payload.modelCallId === 'string' ? payload.modelCallId : ''
      if (modelCallId !== preview.modelCallId) return
      // 工具轮和最终文本轮都保留预览；工具轮会由后续 MODEL_STARTED 接续，
      // 纯文本最终轮则等待持久 ASSISTANT 消息落库后一次性替换。
      preview.finalized = true
      preview.finalAnswerReady = toolCallCountOf(payload) === 0
      return
    }
    if (event.type === 'RUN_SUCCEEDED') {
      if (preview.text) {
        preview.finalized = true
        preview.finalAnswerReady = true
        // 消息可能已先于事件落库：只有确认持久回答存在时才允许释放。
        releasePreviewWhenPersisted(preview.runId)
      }
      else contentPreview.value = null
      return
    }
    if (event.type === 'RUN_FAILED' || event.type === 'RUN_CANCELED'
      || event.type === 'RUN_BUDGET_EXCEEDED') {
      // 终态失败只在没有最终持久回答时清预览；已有持久回答则让消息卡接管。
      if (!releasePreviewWhenPersisted(preview.runId)) contentPreview.value = null
      return
    }
    if (event.type === 'RUN_PAUSED' || event.type === 'WAITING_FOR_USER_INPUT'
      || event.type === 'RUN_RESUMED' || event.type === 'RUN_RETRY_SCHEDULED') {
      // 暂停/恢复/等待输入不保留未提交正文，避免旧文本混入新请求或冒充成功答案
      if (!releasePreviewWhenPersisted(preview.runId)) contentPreview.value = null
    }
  }
  function applyContentFrame(frame: AgentContentFrame, isCurrent: () => boolean) {
    if (!isCurrent()) return
    const preview = contentPreview.value
    if (!preview || frame.modelCallId !== preview.modelCallId) return
    // 请求已结束（MODEL_COMPLETED 已提交）：保留已定格文字等待最终消息替换，
    // 只接受同一请求的 final 快照，不再接收迟到的新增正文
    if (preview.finalized && !frame.final) return
    if (frame.revision <= preview.revision) return
    // 新模型轮的空初始快照不能抹掉上一轮仍供用户阅读的正文。
    if (!frame.text && preview.text) {
      preview.revision = frame.revision
      return
    }
    if (frame.text.length >= CONTENT_PREVIEW_MAX_CHARS) {
      preview.text = frame.text.slice(0, CONTENT_PREVIEW_MAX_CHARS)
      preview.truncated = true
    } else {
      preview.text = frame.text
      preview.truncated = false
    }
    preview.revision = frame.revision
    if (frame.final) preview.finalized = true
  }
  // 最终回答落库后立即收口预览：消息列表出现本运行的 ASSISTANT 消息即在同一同步周期释放。
  // flush:'sync' 保证 loadMessages 赋值消息的同一微任务内完成交接，预览不会先消失再闪回。
  watch(messages, (list) => {
    const preview = contentPreview.value
    if (!preview) return
    if (hasPersistedAssistant(preview.runId, list)) {
      contentPreview.value = null
    }
  }, { flush: 'sync' })
  const activeRunState = computed(() => activeRun.value ? agentRunPresentation(activeRun.value) : null)
  const runTone = computed(() => {
    const severity = activeRunState.value?.severity
    return severity === 'error' ? 'danger' : (severity ?? 'info')
  })
  const removedContextKeys = ref(new Set<keyof AgentPageContext>())
  const strictDocumentScope = ref(false)
  const selectedTaskTitle = ref<string | null>(null)
  const selectedMilestoneName = ref<string | null>(null)
  const selectedDocumentName = ref<string | null>(null)
  const selectedPlanTitle = ref<string | null>(null)
  let timer: number | undefined
  let summariesPollTimer: number | undefined
  let summariesRefreshSeq = 0
  let streamController: AbortController | undefined
  // 组件卸载后到达的响应不得再触碰任何页面状态或重启事件订阅
  let disposed = false
  // SSE 断线诊断（脱敏）：记录意外断线的类别、断线前序号、重连尝试与恢复结果。
  // 归因规则（P3-OBS-02 修正）：缺少诊断记录本身不构成证据——"无记录 + 网络 ERR_ABORTED"
  // 不得判定为客户端主动取消。只有显式的本地取消证据（本端 AbortController 被中止 / 页面
  // 生命周期 / 用户操作）才算 CLIENT_ABORT，其余证据不足的一律 UNKNOWN。历史 ERR_ABORTED 保持未归因。
  const sseTracker = new AgentSseDiagnosticTracker()
  const sseDiagnostics = ref<AgentSseDiagnosticSnapshot>(sseTracker.snapshot())
  function resetSseDiagnostics(): void {
    sseTracker.reset()
    sseDiagnostics.value = sseTracker.snapshot()
  }

  function fail(reason: unknown, action: string): void {
    showApiError(reason, action)
  }
  async function refreshSessionSummaries() {
    const requestedProjectId = projectId.value
    const request = ++summariesRefreshSeq
    if (!requestedProjectId || disposed) return
    try {
      const latest = (await agentApi.sessionSummaries(requestedProjectId)).data
      if (disposed || request !== summariesRefreshSeq || projectId.value !== requestedProjectId) return
      summaries.value = latest
    } catch {
      // 会话摘要只作列表状态投影；失败时保留最后一次权威快照，后续轮询或重新聚焦再更新。
    }
  }
  function syncSummaryPolling() {
    if (summariesPollTimer !== undefined) window.clearInterval(summariesPollTimer)
    summariesPollTimer = undefined
    const hasUnsettledSession = summaries.value.some(summary =>
      summary.latestRunStatus === 'QUEUED' || summary.latestRunStatus === 'RUNNING')
    if (!hasUnsettledSession || disposed) return
    summariesPollTimer = window.setInterval(() => {
      if (document.visibilityState === 'visible') void refreshSessionSummaries()
    }, 4000)
  }
  function refreshSummariesWhenVisible() {
    if (document.visibilityState === 'visible') void refreshSessionSummaries()
  }
  watch(summaries, syncSummaryPolling, { deep: true })
  onMounted(() => {
    document.addEventListener('visibilitychange', refreshSummariesWhenVisible)
    window.addEventListener('focus', refreshSummariesWhenVisible)
    void loadModelContextWindows()
  })
  async function load() {
    if (!projectId.value) return
    const contextKeys = routeContextKeys()
    if (!sessionId.value && contextKeys.length > 0) {
      draftMode.value = true
      consumedContextKeys.value = new Set(contextKeys)
    }
    busy.value = true
    try {
      const [s, sum, skillList, m] = await Promise.all([
        agentApi.sessions(projectId.value), agentApi.sessionSummaries(projectId.value),
        agentApi.skills(projectId.value), projectApi.listMembers(projectId.value),
      ])
      sessions.value = s.data; summaries.value = sum.data; skills.value = skillList.data; members.value = m.data
      void documentApi.list(projectId.value)
        .then(result => { documents.value = result.data.filter(document => document.status === 'READY') })
        .catch(() => { documents.value = [] })
      if (draftMode.value) return
      if (sessionId.value && !sessions.value.some((x) => x.id === sessionId.value)) {
        sessionId.value = sessions.value[0]?.id ?? ''
      } else if (!sessionId.value && sessions.value[0]) {
        sessionId.value = sessions.value[0].id
      } else if (sessionId.value) {
        await restoreSession(sessionId.value)
      }
    } catch (reason) { fail(reason, 'Agent 工作区加载') } finally { busy.value = false }
  }
  async function loadMessages() {
    const requestedProjectId = projectId.value
    const requestedSessionId = sessionId.value
    const requestedToken = restoreSeq
    const loaded = requestedSessionId
      ? (await agentApi.messages(requestedProjectId, requestedSessionId)).data : []
    // 消息加载返回时页面可能已切换或被重新恢复（A→B→A 后项目/会话相同、恢复代次已变）：
    // 迟到的消息加载不得覆盖当前视图
    if (disposed || projectId.value !== requestedProjectId
      || sessionId.value !== requestedSessionId || restoreSeq !== requestedToken) return
    messages.value = loaded
    // 成功态：消息已在本同步周期写入，若包含该运行的持久 ASSISTANT 回答则立即交接预览。
    const preview = contentPreview.value
    if (preview && hasPersistedAssistant(preview.runId, loaded)) {
      contentPreview.value = null
    }
  }
  function toPlanView(plan: unknown): AgentPlanView | null {
    if (!plan || typeof plan !== 'object') return null
    const p = plan as Record<string, unknown>
    const steps = Array.isArray(p.steps) ? (p.steps as Record<string, unknown>[]).map((s, i) => ({
      id: typeof s.id === 'string' ? s.id : `step-${i}`,
      title: typeof s.title === 'string' ? s.title : `步骤 ${i + 1}`,
      purpose: typeof s.purpose === 'string' ? s.purpose : undefined,
      status: typeof s.status === 'string' ? s.status : 'PENDING',
    })) : []
    return {
      version: typeof p.version === 'number' ? p.version : 1,
      objective: typeof p.objective === 'string' ? p.objective : (typeof p.goal === 'string' ? p.goal : ''),
      steps,
      successCriteria: Array.isArray(p.successCriteria) ? (p.successCriteria as unknown[]).map(String) : undefined,
    }
  }
  let restoreSeq = 0
  let suppressNextSessionWatch = false
  async function restoreSession(id: string) {
    const token = ++restoreSeq
    const pid = projectId.value
    const fresh = () => token === restoreSeq && projectId.value === pid && sessionId.value === id
    restoringSession.value = true
    try {
      streamController?.abort()
      resetSseDiagnostics()
      runDetail.value = null
      approvals.value = []
      timeline.value = emptyAgentTimeline()
      historicalRunEvents.value = {}
      contentPreview.value = null
      const [msgs, latest] = await Promise.all([
        agentApi.messages(pid, id),
        agentApi.latestRun(pid, id),
      ])
      if (!fresh()) return
      messages.value = msgs.data
      runDetail.value = latest.data
      try {
        const history = (await agentApi.runEvents(pid, id)).data
        if (!fresh()) return
        historicalRunEvents.value = normalizeRunEventsById(history, latest.data?.run?.id ?? null)
      } catch (reason) {
        if (fresh()) fail(reason, 'Agent 历史恢复')
      }
      const lockedModelId = latest.data?.modelConfigId
        ?? latest.data?.modelConfiguration?.configurationId
        ?? null
      if (lockedModelId) modelConfigId.value = lockedModelId
      const run = latest.data?.run
      if (!run) return
      if (latest.data?.pauseRequestedAt) run.pauseRequestedAt = latest.data.pauseRequestedAt
      timeline.value = emptyAgentTimeline(run)
      timeline.value.plan = toPlanView(latest.data?.plan)
      const history = historicalRunEvents.value[run.id] ?? []
      for (const event of history) applyAgentEvent(timeline.value, event)
      const planEvent = [...history].reverse().find((event) => event.type === 'PLAN_CREATED' || event.type === 'PLAN_UPDATED')
      const planFromEvents = toPlanView((planEvent?.payload as Record<string, unknown> | undefined)?.plan)
      if (planFromEvents) timeline.value.plan = planFromEvents
      if (!fresh()) return
      timeline.value.lastSequence = Math.max(latest.data?.lastEventSequence ?? 0, timeline.value.lastSequence)
      if (['SUCCEEDED', 'FAILED', 'FAILED_RETRYABLE', 'CANCELED', 'BUDGET_EXCEEDED'].includes(run.status))
        reconcileAgentRun(timeline.value, run)
      if (!fresh()) return
      await refreshApprovals({ projectId: pid, sessionId: id, runId: run.id, token })
      if (!fresh()) return
      if (run.status === 'RUNNING' || run.status === 'QUEUED') {
        resumeEventStream()
      }
    } finally {
      if (token === restoreSeq) restoringSession.value = false
    }
  }
  function resumeEventStream() {
    if (!activeRun.value) return
    streamController?.abort()
    streamController = new AbortController()
    void consumeEventStream(activeRun.value.id, streamController, 250)
  }
  async function newSession() {
    ++restoreSeq
    restoringSession.value = false
    streamController?.abort()
    streamController = undefined
    resetSseDiagnostics()
    sessionId.value = ''
    draftMode.value = true
    messages.value = []
    approvals.value = []
    runDetail.value = null
    historicalRunEvents.value = {}
    timeline.value = emptyAgentTimeline()
    question.value = ''
    selectedSkillCode.value = null
    focusedDocuments.value = []
  }
  const AUTO_TITLE_PATTERN = /^项目协作 \d{4}\/\d{1,2}\/\d{1,2}$/
  function autoTitleFromQuestion(content: string): string {
    const normalized = content.replace(/\s+/g, ' ').trim()
    const chars = Array.from(normalized)
    return chars.length > 30 ? `${chars.slice(0, 30).join('')}…` : normalized
  }
  /** 首条问题自动命名：只改仍叫默认模板的会话（手动重命名过的不动），成功后标题不再匹配模板，天然只发生一次 */
  async function maybeAutoNameSession(targetProjectId: string, targetSessionId: string, content: string): Promise<void> {
    const session = sessions.value.find((item) => item.id === targetSessionId)
    if (!session || !AUTO_TITLE_PATTERN.test(session.title)) return
    const title = autoTitleFromQuestion(content)
    if (!title) return
    try {
      const updated = (await agentApi.renameSession(targetProjectId, targetSessionId, title)).data
      sessions.value = sessions.value.map((item) => item.id === targetSessionId ? { ...item, ...updated } : item)
    } catch { /* 命名失败不打断对话：保留默认标题，下次发送时可再尝试 */ }
  }
  async function renameSession(item: { id: string; title: string }, title: string): Promise<boolean> {
    if (!title.trim()) return false
    try {
      const updated = (await agentApi.renameSession(projectId.value, item.id, title.trim())).data
      sessions.value = sessions.value.map(session =>
        session.id === item.id ? { ...session, ...updated } : session)
      return true
    } catch (reason) {
      fail(reason, 'Agent 会话重命名')
      return false
    }
  }
  async function deleteSession(item: { id: string; title: string }) {
    try {
      await ElMessageBox.confirm(
        `确认删除会话"${item.title}"及其全部消息吗？`,
        '删除会话',
        {
          type: 'warning',
          confirmButtonText: '删除',
          cancelButtonText: '取消',
        },
      )
      await agentApi.deleteSession(projectId.value, item.id)
      sessions.value = sessions.value.filter(session => session.id !== item.id)
      if (sessionId.value === item.id) {
        timeline.value = emptyAgentTimeline()
        messages.value = []
        sessionId.value = sessions.value[0]?.id ?? ''
        if (!sessionId.value) draftMode.value = true
      }
      ElMessage.success('会话已删除')
    } catch (reason) {
      if (reason === 'cancel' || reason === 'close') return
      fail(reason, 'Agent 会话删除')
    }
  }
  async function send() {
    const content = question.value.trim()
    const requestedSessionKey = sessionKey.value
    if (!content || sendingSessionKeys.value.has(requestedSessionKey)) return
    const sentModelConfigId = modelConfigId.value
    const sentSkillCode = selectedSkillCode.value
    const sentFocusedDocuments = focusedDocuments.value.map(document => ({ ...document }))
    if (!sentModelConfigId) {
      ElMessage.warning('请先选择可用模型')
      return
    }
    if (!sessionId.value || draftMode.value) {
      setSessionSending(requestedSessionKey, true)
      const requestedProjectId = projectId.value
      try {
        const started = (await agentApi.startSession(requestedProjectId, {
          content,
          skillCode: sentSkillCode,
          pageContext: currentPageContext(),
          focusedDocumentIds: focusedDocumentIds.value,
          modelConfigId: sentModelConfigId,
        })).data
        if (disposed || projectId.value !== requestedProjectId) return
        if (!sessions.value.some(item => item.id === started.session.id)) sessions.value.unshift(started.session)
        if (!summaries.value.some(item => item.id === started.session.id)) {
          summaries.value.unshift({
            ...started.session,
            creatorName: null,
            latestRunId: started.run.id,
            latestRunStatus: started.run.status,
            latestActivityAt: new Date().toISOString(),
          })
        }
        const submittedDraft = sessionUiStates.get(requestedSessionKey) ?? snapshotSessionUiState()
        const sameFocusedDocuments = submittedDraft.focusedDocuments.length === sentFocusedDocuments.length
          && submittedDraft.focusedDocuments.every((document, index) =>
            document.id === sentFocusedDocuments[index]?.id && document.filename === sentFocusedDocuments[index]?.filename)
        const nextDraftState: AgentSessionUiState = {
          ...submittedDraft,
          question: submittedDraft.question.trim() === content ? '' : submittedDraft.question,
          selectedSkillCode: submittedDraft.selectedSkillCode === sentSkillCode ? null : submittedDraft.selectedSkillCode,
          focusedDocuments: sameFocusedDocuments ? [] : submittedDraft.focusedDocuments.map(document => ({ ...document })),
        }
        sessionUiStates.set(requestedSessionKey, nextDraftState)
        sessionUiStates.set(started.session.id, {
          ...nextDraftState,
          focusedDocuments: nextDraftState.focusedDocuments.map(document => ({ ...document })),
          modelConfigId: sentModelConfigId,
        })
        if (sessionKey.value !== requestedSessionKey) return
        draftMode.value = false
        question.value = nextDraftState.question
        selectedSkillCode.value = nextDraftState.selectedSkillCode
        focusedDocuments.value = nextDraftState.focusedDocuments.map(document => ({ ...document }))
        suppressNextSessionWatch = true
        sessionId.value = started.session.id
        ++restoreSeq
        restoringSession.value = false
        runDetail.value = null
        timeline.value = emptyAgentTimeline(started.run)
        await loadMessages()
        if (sessionId.value === started.session.id && !disposed) startEventStream(started.run)
      } catch (reason) {
        if (!disposed) fail(reason, 'Agent 消息发送')
      } finally {
        setSessionSending(requestedSessionKey, false)
      }
      return
    }
    // 从暂停/正在暂停的界面发出：显式绑定当前 runId，由后端统一入口识别续跑意图
    const scopedRun = activeRun.value
    const pausedRunId = scopedRun && (scopedRun.status === 'PAUSED' || pausePending.value)
      ? scopedRun.id
      : null
    // 发送时捕获页面作用域：响应（含其后续消息加载）只属于发起时的页面。
    // 切项目/会话、页面被其他恢复重建（restoreSeq 变化）、当前运行已换或组件卸载后，
    // 迟到的成功/失败响应都不得修改新页面状态、清草稿、换订阅或显示旧请求错误。
    const requestedProjectId = projectId.value
    const requestedSessionId = sessionId.value
    // 期望代次：本响应自己重建视图（新任务分支递增 restoreSeq）后随之更新，
    // 不永久豁免代次核对——A→B→A 后 ID 相同但代次已变，旧副作用必须失效
    let expectedToken = restoreSeq
    const sentContent = content
    const stale = () => disposed
      || projectId.value !== requestedProjectId || sessionId.value !== requestedSessionId
      || restoreSeq !== expectedToken
      || (pausedRunId ? activeRun.value?.id !== pausedRunId : false)
    setSessionSending(requestedSessionKey, true)
    try {
      const run = (await agentApi.submit(projectId.value, sessionId.value, {
        content,
        skillCode: sentSkillCode,
        pageContext: currentPageContext(),
        pausedRunId,
        focusedDocumentIds: sentFocusedDocuments.map(document => document.id),
        modelConfigId: sentModelConfigId,
      })).data
      void maybeAutoNameSession(requestedProjectId, requestedSessionId, sentContent)
      consumeSessionSubmission(requestedSessionKey, sentContent, sentSkillCode, sentFocusedDocuments)
      if (stale()) return
      if (pausedRunId && run.id === pausedRunId) {
        // 同一个运行被恢复：不重建时间线、不追加新任务消息。事件流已推进
        // （RUN_RESUMED 及之后已应用）时不回退状态、不重启订阅；发送后新增的
        // 草稿不属于本次输入，不清空。
        const current = timeline.value.run
        const alreadyAdvanced = Boolean(current && current.id === run.id && current.status !== 'PAUSED')
        if (question.value === sentContent) {
          question.value = ''
          selectedSkillCode.value = null
          focusedDocuments.value = []
        }
        if (!alreadyAdvanced) {
          if (current && current.id === run.id) {
            timeline.value.run = { ...current, status: run.status, pauseRequestedAt: null }
          }
          resumeEventStream()
        }
        await loadMessages()
        return
      }
      ++restoreSeq
      expectedToken = restoreSeq
      runDetail.value = null
      timeline.value = emptyAgentTimeline(run)
      if (question.value === sentContent) {
        question.value = ''
        selectedSkillCode.value = null
        focusedDocuments.value = []
      }
      await loadMessages()
      // 消息加载期间页面可能已切换或被重新恢复（含 A→B→A 后 ID 相同）：
      // 不把本次运行的订阅强加给代次已变化的页面
      if (stale()) return
      startEventStream(run)
    } catch (reason) {
      if (!stale()) fail(reason, 'Agent 消息发送')
    } finally { setSessionSending(requestedSessionKey, false) }
  }
  function queryId(key: string): string | null {
    const value = route.query[key]
    const raw = Array.isArray(value) ? value[0] : value
    return typeof raw === 'string' && /^[0-9a-f-]{36}$/i.test(raw) ? raw : null
  }
  function routeContextKeys(): string[] {
    const keys: string[] = []
    for (const key of ['document', 'task', 'plan', 'milestone'] as const) {
      const value = route.query?.[key]
      const normalized = Array.isArray(value) ? value[0] : value
      if (typeof normalized === 'string' && normalized.trim()) keys.push(`${key}:${normalized.trim()}`)
    }
    const handoff = route.query?.handoff
    const normalizedHandoff = Array.isArray(handoff) ? handoff[0] : handoff
    if (typeof normalizedHandoff === 'string' && normalizedHandoff.trim()) {
      keys.push(`handoff:${normalizedHandoff.trim()}`)
    }
    return keys.sort()
  }
  function enterContextDraft(): void {
    newSession()
    removedContextKeys.value = new Set()
    strictDocumentScope.value = false
    mobileView.value = 'chat'
  }
  const consumedContextKeys = ref(new Set(routeContextKeys()))
  watch(
    () => routeContextKeys().join('|'),
    value => {
      const next = new Set(value ? value.split('|') : [])
      const previous = consumedContextKeys.value
      const hasNewContext = [...next].some(key => !previous.has(key))
      consumedContextKeys.value = next
      if (!hasNewContext) return
      if (draftMode.value && !sessionId.value) {
        removedContextKeys.value = new Set()
        strictDocumentScope.value = false
        return
      }
      enterContextDraft()
    },
  )
  function currentPageContext(): AgentPageContext {
    const paramId = (key: string) => {
      const value = route.params[key]
      return typeof value === 'string' && /^[0-9a-f-]{36}$/i.test(value) ? value : null
    }
    const selectedDocumentId = removedContextKeys.value.has('selectedDocumentId')
      ? null
      : (queryId('document') ?? paramId('documentId'))
    return {
      route: String(route.name ?? route.path).slice(0, 80),
      selectedTaskId: removedContextKeys.value.has('selectedTaskId') ? null : (queryId('task') ?? paramId('taskId')),
      selectedMilestoneId: removedContextKeys.value.has('selectedMilestoneId') ? null : (queryId('milestone') ?? paramId('milestoneId')),
      selectedDocumentId,
      selectedPlanId: removedContextKeys.value.has('selectedPlanId') ? null : (queryId('plan') ?? paramId('planId')),
      strictDocumentScope: Boolean(selectedDocumentId && strictDocumentScope.value),
      filters: {},
    }
  }
  function toggleFocusedDocument(document: ProjectDocument): void {
    const index = focusedDocuments.value.findIndex(item => item.id === document.id)
    if (index >= 0) {
      focusedDocuments.value.splice(index, 1)
    } else if (focusedDocuments.value.length < 20) {
      focusedDocuments.value.push({
        id: document.id,
        filename: document.displayName || document.originalFilename,
      })
    }
  }
  function removeFocusedDocument(id: string): void {
    focusedDocuments.value = focusedDocuments.value.filter(item => item.id !== id)
  }
  function dropQueryKey(key: string) {
    const next = { ...route.query }
    delete next[key]
    void router.replace({ query: next })
  }
  const pageContext = computed(currentPageContext)
  const hasPageContext = computed(() => {
    const c = pageContext.value
    return Boolean(c.selectedTaskId ?? c.selectedMilestoneId ?? c.selectedDocumentId ?? c.selectedPlanId)
  })
  let contextLabelSeq = 0
  watch(
    () => [
      projectId.value,
      pageContext.value.selectedTaskId ?? null,
      pageContext.value.selectedMilestoneId ?? null,
      pageContext.value.selectedDocumentId ?? null,
      pageContext.value.selectedPlanId ?? null,
    ] as const,
    async ([pid, taskId, milestoneId, documentId, planId]) => {
      const seq = ++contextLabelSeq
      if (!documentId) strictDocumentScope.value = false
      if (!pid || (!taskId && !milestoneId && !documentId && !planId)) {
        selectedTaskTitle.value = null
        selectedMilestoneName.value = null
        selectedDocumentName.value = null
        selectedPlanTitle.value = null
        return
      }
      const [taskRes, milestoneRes, documentRes, planRes] = await Promise.allSettled([
        taskId ? workApi.task(pid, taskId) : Promise.resolve(null),
        milestoneId ? workApi.milestones(pid) : Promise.resolve(null),
        documentId ? documentApi.get(pid, documentId) : Promise.resolve(null),
        planId ? planningApi.detail(pid, planId) : Promise.resolve(null),
      ])
      if (disposed || seq !== contextLabelSeq) return
      selectedTaskTitle.value = taskId && taskRes.status === 'fulfilled' ? (taskRes.value?.data?.title ?? null) : null
      selectedMilestoneName.value = milestoneId && milestoneRes.status === 'fulfilled'
        ? (milestoneRes.value?.data?.find(m => m.id === milestoneId)?.name ?? null)
        : null
      selectedDocumentName.value = documentId && documentRes.status === 'fulfilled'
        ? (documentRes.value?.data?.displayName ?? null)
        : null
      selectedPlanTitle.value = planId && planRes.status === 'fulfilled'
        ? (planRes.value?.data?.data?.plan?.title ?? null)
        : null
    },
    { immediate: true },
  )
  function toggleStrictDocumentScope() {
    if (!pageContext.value.selectedDocumentId) return
    strictDocumentScope.value = !strictDocumentScope.value
  }
  function removeContext(key: keyof AgentPageContext) {
    removedContextKeys.value = new Set([...removedContextKeys.value, key])
    if (key === 'selectedDocumentId') strictDocumentScope.value = false
    const queryKey = key === 'selectedTaskId' ? 'task' : key === 'selectedDocumentId' ? 'document' : key === 'selectedPlanId' ? 'plan' : key === 'selectedMilestoneId' ? 'milestone' : null
    if (queryKey) dropQueryKey(queryKey)
  }
  function clearContext() {
    removedContextKeys.value = new Set(['selectedTaskId', 'selectedMilestoneId', 'selectedDocumentId', 'selectedPlanId'])
    strictDocumentScope.value = false
    const next = { ...route.query }
    delete next.task
    delete next.document
    delete next.plan
    delete next.milestone
    void router.replace({ query: next })
  }
  function startEventStream(run: AgentRun) {
    streamController?.abort()
    resetSseDiagnostics()
    streamController = new AbortController()
    timeline.value = emptyAgentTimeline(run)
    contentPreview.value = null
    void consumeEventStream(run.id, streamController, 250)
  }
  async function consumeEventStream(runId: string, controller: AbortController, delayMs: number) {
    const fresh = () => !controller.signal.aborted && timeline.value.run?.id === runId
    // SSE 打开期间服务端只推送事件：若首个模型轮次迟迟不产出事件（辅助摘要或慢模型），
    // 领取后已翻转为 RUNNING 的权威状态与模型解析快照不会到达前端，页面会一直显示「排队中」。
    // 周期对账权威运行详情：仅单向前进（QUEUED→RUNNING）并刷新详情，不回退事件已推进的状态。
    let authorityPoller: number | undefined
    const stopAuthorityPoller = () => {
      if (authorityPoller !== undefined) {
        window.clearInterval(authorityPoller)
        authorityPoller = undefined
      }
    }
    try {
      if (!fresh()) return
      authorityPoller = window.setInterval(() => {
        if (!fresh()) { stopAuthorityPoller(); return }
        void agentApi.run(projectId.value, runId).then((result) => {
          if (!fresh()) return
          const persisted = result.data
          runDetail.value = persisted
          reconcileRunProgress(timeline.value, persisted.run, persisted.lastEventSequence)
          if (!timeline.value.plan && persisted.plan) {
            timeline.value.plan = toPlanView(persisted.plan)
          }
        }).catch(() => { /* 对账失败留待下一次轮询与断线收口路径 */ })
      }, 3000)
      try {
        await streamAgentEvents(
          `/api/v1/projects/${projectId.value}/agent/runs/${runId}/events`,
          timeline.value.lastSequence,
          controller.signal,
          event => {
            if (!fresh()) return
            // 只有本次被时间线接受的持久事件才推进预览生命周期：
            // 旧序号/重复序号/其他运行的事件由同一套接受判断拒绝，预览不得被其回退
            if (applyAgentEvent(timeline.value, event)) {
              applyPreviewEvent(event)
              // 持久事件续接成功＝断线区间真正恢复；仅拿到 HTTP 200 只算传输已重连，不在此判定
              const recovered = sseTracker.aligned()
              if (recovered) {
                emitAgentSseDiagnostic(recovered)
                sseDiagnostics.value = sseTracker.snapshot()
              }
            }
          },
          frame => applyContentFrame(frame, fresh),
          () => {
            // 流已建立：只有拿到响应才标记"已连接"。断线区间内重新建立只记"传输已重连"，
            // 是否恢复取决于后续持久事件能否成功续接
            if (!fresh()) return
            const opened = sseTracker.opened(runId, timeline.value.lastSequence)
            if (opened) emitAgentSseDiagnostic(opened)
            timeline.value.connected = true
            sseDiagnostics.value = sseTracker.snapshot()
          },
        )
      } finally {
        stopAuthorityPoller()
      }
      if (!fresh()) return
      timeline.value.connected = false
      // 运行尚未进入可正常结束的状态却收到流正常结束：服务端/代理提前关闭连接，也按意外断线记录
      if (!controller.signal.aborted && !SETTLED_RUN_STATUSES.has(timeline.value.run?.status ?? '')) {
        const ended = sseTracker.endedUnexpectedly(runId, timeline.value.lastSequence)
        if (ended) emitAgentSseDiagnostic(ended)
        sseDiagnostics.value = sseTracker.snapshot()
      }
      if (!controller.signal.aborted) {
        const persisted = (await agentApi.run(projectId.value, runId)).data
        if (!fresh()) return
        runDetail.value = persisted
        reconcileAgentRun(timeline.value, persisted.run)
      }
      if (controller.signal.aborted || timeline.value.run?.status === 'SUCCEEDED'
        || timeline.value.run?.status === 'FAILED' || timeline.value.run?.status === 'CANCELED'
        || timeline.value.run?.status === 'BUDGET_EXCEEDED'
        || timeline.value.run?.status === 'WAITING_FOR_APPROVAL'
        || timeline.value.run?.status === 'WAITING_FOR_USER_INPUT'
        || timeline.value.run?.status === 'PAUSED') {
        await Promise.all([
          loadMessages(),
          refreshApprovals({ projectId: projectId.value, sessionId: sessionId.value, runId }),
        ])
        if (!fresh()) return
        // 成功态必须等持久 ASSISTANT 消息进入 messages 后由 sync watch 释放预览；
        // 失败/取消/暂停仅在确认没有最终持久回答时才清掉未提交正文。
        if (timeline.value.run?.status !== 'SUCCEEDED') {
          releasePreviewWhenPersisted(runId)
        }
        return
      }
      await new Promise(resolve => window.setTimeout(resolve, delayMs))
      if (!controller.signal.aborted) void consumeEventStream(runId, controller, Math.min(delayMs * 2, 5000))
    } catch (reason) {
      timeline.value.connected = false
      // 本端 AbortController 被中止＝显式本地取消证据，属正常控制流，不产生诊断记录；
      // 其余（含无记录的浏览器 ERR_ABORTED）不得据此判定客户端取消，只记录实际观察到的类别
      if (controller.signal.aborted) return
      const diagnostic = sseTracker.disconnected(runId, reason, false, timeline.value.lastSequence)
      if (diagnostic) emitAgentSseDiagnostic(diagnostic)
      sseDiagnostics.value = sseTracker.snapshot()
      await new Promise(resolve => window.setTimeout(resolve, delayMs))
      if (!controller.signal.aborted) void consumeEventStream(runId, controller, Math.min(delayMs * 2, 5000))
    }
  }
  interface ApprovalScope {
    projectId: string
    sessionId: string
    runId: string
    token?: number
  }

  function currentApprovalScope(): ApprovalScope | null {
    const runId = activeRun.value?.id
    if (!runId) return null
    return { projectId: projectId.value, sessionId: sessionId.value, runId }
  }

  async function refreshApprovals(scope?: ApprovalScope) {
    const pid = scope?.projectId ?? projectId.value
    const sid = scope?.sessionId ?? sessionId.value
    const rid = scope?.runId ?? activeRun.value?.id
    if (!rid) {
      if (projectId.value === pid && sessionId.value === sid) approvals.value = []
      return
    }
    // Fetch into a local first; attribute the response only to still-current context.
    // Never re-read activeRun to decide an old response's ownership.
    const data = (await agentApi.runApprovals(pid, rid)).data
    if (projectId.value !== pid || sessionId.value !== sid) return
    if (scope?.token !== undefined && scope.token !== restoreSeq) return
    if ((activeRun.value?.id ?? null) !== rid) return
    approvals.value = data
  }
  /** 正在提交的审批操作（卡片 ID + 动作）；打开弹窗前即占用，取消、失败、成功统一释放，防止重复进入。 */
  const approvalBusy = ref<{ id: string; action: 'approve' | 'reject' } | null>(null)
  /**
   * 审批失败后拉取服务端最新审批状态：提案已修订但当前版本仍待审批时，
   * 待审批列表展示最新版本供重新确认；已批准、已拒绝、已过期等
   * 不再待审批的记录自动移出待审批列表。刷新失败不能覆盖原始审批错误。
   */
  async function refreshApprovalsAfterFailure() {
    const scope = currentApprovalScope()
    try {
      if (scope) await refreshApprovals(scope)
      else await refreshApprovals()
    } catch (refreshReason) { fail(refreshReason, 'Agent 审批状态刷新') }
  }
  async function approve(item: AgentApproval) {
    if (approvalBusy.value) return
    approvalBusy.value = { id: item.id, action: 'approve' }
    try {
      try {
        await ElMessageBox.confirm('确认按此差异写入项目数据？操作将记录审批人和结果。', '批准 Agent 提案', { type: 'warning' })
      } catch { return }
      await agentApi.approve(projectId.value, item)
      await approvalInbox.refreshNow(true)
      await restoreSession(sessionId.value)
      ElMessage.success('已批准并执行')
    }
    catch (reason) {
      fail(reason, 'Agent 提案批准')
      await refreshApprovalsAfterFailure()
    }
    finally { approvalBusy.value = null }
  }
  async function continueRun(content: string) {
    const requestedSessionKey = sessionKey.value
    const runId = activeRun.value?.id
    if (!runId || activeRun.value?.status !== 'WAITING_FOR_USER_INPUT'
      || sendingSessionKeys.value.has(requestedSessionKey)) return
    const sentSkillCode = selectedSkillCode.value
    const sentDocuments = focusedDocuments.value.map(document => ({ ...document }))
    setSessionSending(requestedSessionKey, true)
    try {
      await agentApi.continueRun(projectId.value, runId, content)
      consumeSessionSubmission(requestedSessionKey, content, sentSkillCode, sentDocuments)
      if (sessionKey.value !== requestedSessionKey) return
      await restoreSession(sessionId.value)
    } catch (reason) {
      if (sessionKey.value === requestedSessionKey) fail(reason, 'Agent 回复')
    } finally { setSessionSending(requestedSessionKey, false) }
  }
  function continueRunHandler() {
    const content = question.value.trim()
    if (!content || sending.value) return
    continueRun(content)
  }
  async function retryActiveRun() {
    const requestedSessionKey = sessionKey.value
    if (!activeRun.value || sendingSessionKeys.value.has(requestedSessionKey)) return
    const sourceRunId = activeRun.value.id
    // 记录请求作用域：响应返回时用户可能已切换项目/会话，或页面已被其他恢复重建；
    // 迟到响应不得覆盖已切换的视图、不得启动不属于当前作用域的事件订阅
    const requestedProjectId = projectId.value
    const requestedSessionId = sessionId.value
    const requestedToken = restoreSeq
    setSessionSending(requestedSessionKey, true)
    try {
      const run = (await agentApi.retry(requestedProjectId, sourceRunId)).data
      if (projectId.value !== requestedProjectId || sessionId.value !== requestedSessionId
        || restoreSeq !== requestedToken) {
        return
      }
      if (run.id !== sourceRunId) {
        // 终态重新尝试返回新运行：切换过去并恢复事件订阅；旧运行记录保留可回看
        ++restoreSeq
        runDetail.value = null
        startEventStream(run)
        await loadMessages()
      } else {
        // 运行内自动重试路径：原地恢复当前会话状态
        await restoreSession(sessionId.value)
      }
    } catch (reason) {
      if (sessionKey.value === requestedSessionKey) fail(reason, 'Agent 重试')
    } finally { setSessionSending(requestedSessionKey, false) }
  }
  async function cancelActiveRun() {
    if (!activeRun.value) return
    try {
      await agentApi.cancel(projectId.value, activeRun.value.id)
      ElMessage.success('已请求结束本次运行')
    } catch (reason) { fail(reason, 'Agent 取消') }
  }
  /**
   * 请求暂停当前运行。响应按作用域核对：切项目/会话、当前 run 已换或页面被其他
   * 恢复重建后，迟到响应不覆盖视图、不停止不属于当前作用域的订阅。
   */
  const pauseBusy = ref(false)
  async function pauseActiveRun() {
    const run = activeRun.value
    if (!run || pauseBusy.value || sending.value || !canPause.value) return
    const requestedProjectId = projectId.value
    const requestedSessionId = sessionId.value
    const requestedRunId = run.id
    const requestedToken = restoreSeq
    pauseBusy.value = true
    try {
      const detail = (await agentApi.pause(requestedProjectId, requestedRunId)).data
      if (projectId.value !== requestedProjectId || sessionId.value !== requestedSessionId
        || restoreSeq !== requestedToken || activeRun.value?.id !== requestedRunId) {
        return
      }
      // 作用域正确 ≠ 快照仍然最新：回包快照落后于已应用到时间线的事件
      // （如 RUN_SUCCEEDED 已先行到达）时，旧快照不得覆盖状态、暂停标记或订阅决定。
      // 暂停/恢复/完成的状态迁移都伴随事件序号，序号核对覆盖所有非终态之间的顺序。
      if ((detail.lastEventSequence ?? 0) < timeline.value.lastSequence) return
      if (detail.run) {
        timeline.value.run = { ...detail.run, pauseRequestedAt: detail.pauseRequestedAt ?? null }
        if (detail.run.status === 'PAUSED') {
          // 已确认暂停：停止执行流的无意义重连；SSE 不活跃是暂停期的正常状态
          streamController?.abort()
          streamController = undefined
          timeline.value.connected = false
          await loadMessages()
        }
      }
    } catch (reason) { fail(reason, 'Agent 暂停') } finally { pauseBusy.value = false }
  }
  async function reject(item: AgentApproval) {
    if (approvalBusy.value) return
    approvalBusy.value = { id: item.id, action: 'reject' }
    try {
      let reason_text: string
      try {
        const result = await ElMessageBox.prompt('请输入拒绝原因', '拒绝 Agent 提案', { inputValidator: value => Boolean(value.trim()) })
        reason_text = result.value
      } catch { return }
      const scope = currentApprovalScope()
      await agentApi.reject(projectId.value, item, reason_text)
      await approvalInbox.refreshNow(true)
      if (scope) await refreshApprovals(scope)
      else await refreshApprovals()
      await restoreSession(sessionId.value)
    }
    catch (reason) {
      fail(reason, 'Agent 提案拒绝')
      await refreshApprovalsAfterFailure()
    }
    finally { approvalBusy.value = null }
  }
  const time = (value: string) => new Date(value).toLocaleString('zh-CN')
  watch(projectId, (next, prev) => {
    if (!next) return
    if (prev !== undefined && next !== prev) {
      ++restoreSeq
      restoringSession.value = false
      streamController?.abort()
      resetSseDiagnostics()
      sessionId.value = ''
      messages.value = []
      runDetail.value = null
      approvals.value = []
      timeline.value = emptyAgentTimeline()
      draftMode.value = false
      focusedDocuments.value = []
      removedContextKeys.value = new Set()
      strictDocumentScope.value = false
      selectedTaskTitle.value = null
      selectedMilestoneName.value = null
      selectedDocumentName.value = null
      selectedPlanTitle.value = null
    }
    void load()
  }, { immediate: true })
  watch(sessionId, (id) => {
    if (!id) return
    if (suppressNextSessionWatch) {
      suppressNextSessionWatch = false
      return
    }
    restoreSession(id).catch(reason => fail(reason, 'Agent 会话恢复'))
  })
  onUnmounted(() => {
    disposed = true
    window.clearTimeout(timer)
    if (summariesPollTimer !== undefined) window.clearInterval(summariesPollTimer)
    ++summariesRefreshSeq
    document.removeEventListener('visibilitychange', refreshSummariesWhenVisible)
    window.removeEventListener('focus', refreshSummariesWhenVisible)
    streamController?.abort()
  })

  return {
    projectId, currentUserId, mobileView, showInspector, runTone,
    pendingApprovals, resolvedApprovals, sessions, summaries, sessionId, draftMode, messages,
    approvals, runDetail, activities, conversationBlocks, activeModel,
    summaryOf, isCreator, relativeTime, runStatusLabel, evidenceTitle, evidenceDetail,
    statusDot, members, skills, selectedSkillCode, question, busy, restoringSession, sending,
    documents, focusedDocuments, focusedDocumentIds, toggleFocusedDocument, removeFocusedDocument,
    modelConfigId, modelSelectionLocked, modelSelectionDisabledReason, autoCompressHint,
    activeRun, timeline, activeRunState, pageContext, hasPageContext, contentPreview,
    strictDocumentScope, selectedTaskTitle, selectedMilestoneName, selectedDocumentName, selectedPlanTitle,
    sseDiagnostics, describeAgentSseDisconnect,
    load, newSession, renameSession, deleteSession, send, removeContext, clearContext, toggleStrictDocumentScope,
    approve, reject, approvalBusy, continueRunHandler, retryActiveRun, cancelActiveRun,
    pauseActiveRun, pauseBusy, pausePending, canPause, time,
  }
}
