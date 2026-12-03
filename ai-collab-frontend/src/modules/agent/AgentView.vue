<script setup lang="ts">
import {
  ArrowUp, CircleCheck, CircleClose, Close, DataAnalysis, Document, EditPen,
  Expand, Loading, Search, VideoPause, WarningFilled,
} from '@element-plus/icons-vue'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import DocumentBodyReader from '../document/DocumentBodyReader.vue'
import AgentPlanningCards from './AgentPlanningCards.vue'
import AgentContextChips from './AgentContextChips.vue'
import AgentApprovalCard from './AgentApprovalCard.vue'
import AgentMemoryDrawer from './AgentMemoryDrawer.vue'
import ActivitySummaryBar from './ActivitySummaryBar.vue'
import ActivityGroupList from './ActivityGroupList.vue'
import ToolWorkspaceHeader from '../../shared/ToolWorkspaceHeader.vue'
import SessionRail, { type SessionRailItem } from '../../shared/SessionRail.vue'
import { submitComposerOnEnter } from '../../shared/chat-composer-keyboard'
import { markdown } from '../knowledge/knowledge-render'
import AiModelSelector from '../ai/AiModelSelector.vue'
import { parseAgentProse, agentQuestionLines } from './agent-prose'
import { agentMemoryApi, type AgentMemory } from './agent-memory-api'
import type { AgentActivity } from './agent-activity'
import { useAgentWorkspace } from './use-agent-workspace'

const {
  projectId, currentUserId, mobileView, showInspector,
  pendingApprovals, resolvedApprovals, sessions, sessionId, messages,
  runDetail, activities, conversationBlocks, activeModel, contentPreview,
  summaryOf, isCreator, relativeTime, runStatusLabel, evidenceTitle, evidenceDetail,
  statusDot, members, skills, selectedSkillCode, question, busy, restoringSession, sending,
  activeRun, timeline, activeRunState, pageContext, hasPageContext,
  selectedTaskTitle, selectedMilestoneName, selectedDocumentName, selectedPlanTitle,
  sseDiagnostics, describeAgentSseDisconnect,
  newSession, renameSession, deleteSession, send, removeContext, clearContext, toggleStrictDocumentScope,
  approve, reject, approvalBusy, continueRunHandler, retryActiveRun,
  pauseActiveRun, pauseBusy, pausePending, canPause,
  draftMode, documents, focusedDocuments, toggleFocusedDocument, removeFocusedDocument,
  modelConfigId, modelSelectionLocked, modelSelectionDisabledReason, autoCompressHint,
} = useAgentWorkspace()
const source = ref<{ documentId: string; chunkId: string } | null>(null)
const showMemoryDrawer = ref(false)
const canManageMemory = computed(() => {
  const current = members.value.find((member) => member.userId === currentUserId.value)
  return current?.role === 'OWNER' || current?.role === 'ADMIN'
})
const projectMemories = ref<AgentMemory[]>([])
const pendingMemoryCandidateCount = ref<number | null>(null)
const memoryMetricsGeneration = ref(0)
const memoryBadgeLabel = computed(() => {
  if (memoryMetricsGeneration.value === 0) return '同步中'
  const parts = [`${projectMemories.value.length} 条`]
  if (canManageMemory.value && pendingMemoryCandidateCount.value !== null) {
    parts.push(`${pendingMemoryCandidateCount.value} 待审`)
  }
  return parts.join(' · ')
})
let memoryMetricsRequest = 0
async function refreshMemoryMetrics() {
  const requestId = ++memoryMetricsRequest
  const currentProjectId = projectId.value
  if (!currentProjectId) return
  try {
    const result = await agentMemoryApi.listMemories(currentProjectId, true)
    if (requestId !== memoryMetricsRequest) return
    projectMemories.value = result.data
  } catch {
    if (requestId === memoryMetricsRequest) projectMemories.value = []
  }
  if (canManageMemory.value) {
    try {
      const result = await agentMemoryApi.listCandidates(currentProjectId, 'PENDING_REVIEW')
      if (requestId === memoryMetricsRequest) pendingMemoryCandidateCount.value = result.data.length
    } catch {
      if (requestId === memoryMetricsRequest) pendingMemoryCandidateCount.value = null
    }
  } else {
    pendingMemoryCandidateCount.value = null
  }
  if (requestId === memoryMetricsRequest) memoryMetricsGeneration.value += 1
}
watch([projectId, canManageMemory], () => { void refreshMemoryMetrics() }, { immediate: true })
watch(showMemoryDrawer, (open, wasOpen) => {
  if (wasOpen && !open) void refreshMemoryMetrics()
})
onBeforeUnmount(() => { memoryMetricsRequest += 1 })
// 会话栏收起状态：视图层本地状态，不进入运行状态投影
const showSessions = ref(true)
const inspectorTab = ref<'context' | 'trace' | 'artifacts'>('context')
const showSkillMenu = ref(false)
const showDocumentMenu = ref(false)
const composerTools = ref<HTMLDivElement | null>(null)
function sourceIdentity(c: unknown): { documentId: string; chunkId: string } | null {
  if (!c || typeof c !== 'object') return null
  const value = c as Record<string, unknown>
  return typeof value.documentId === 'string' && typeof value.chunkId === 'string' ? { documentId: value.documentId, chunkId: value.chunkId } : null
}

// 最终回答用 Markdown 渲染（marked + DOMPurify 严格净化，禁外链/图片/脚本）；
// 同一展示 helper 解析协议区域：正文去掉控制标记，追问区域独立返回、单独渲染（不并入正文编号列表）
const answerHtmlById = computed<Record<string, string>>(() => {
  const out: Record<string, string> = {}
  for (const m of messages.value) {
    if (m.role === 'ASSISTANT') {
      const parsed = parseAgentProse(m.content)
      out[m.id] = markdown(parsed.questions == null ? parsed.text : parsed.text + (parsed.text ? '\n\n' : '') + '（待确认事项见下方）')
    }
  }
  return out
})
// 追问区域按消息独立成块：问题行 + 从 1 开始的选项列表（R11：与正文步骤分开编号）
const questionLinesById = computed<Record<string, string[]>>(() => {
  const out: Record<string, string[]> = {}
  for (const m of messages.value) if (m.role === 'ASSISTANT') out[m.id] = agentQuestionLines(m.content)
  return out
})
// 临时预览同样只展示可读正文：控制标记前缀（含未判明的短前缀）不出现在页面上。
// 预览走与最终回答同一条 marked + DOMPurify 渲染管线：流式过程中 Markdown 即时成型，
// 避免先闪出 #/表格/加粗源码再跳变为排好版的结果；渲染失败回退为纯文本插值
const previewParsed = computed(() => parseAgentProse(contentPreview.value?.text ?? ''))
const previewProse = computed(() => previewParsed.value.text)
const previewQuestions = computed(() => {
  const questions = previewParsed.value.questions
  return questions == null ? [] : questions.split('\n').map(line => line.trim()).filter(Boolean)
})
const previewHtml = computed(() => {
  if (!previewProse.value) return ''
  try {
    return markdown(previewProse.value)
  } catch {
    return ''
  }
})

/**
 * SSE 连接状态说明：区分「已连接 / 重连中 / 传输已重连（等待事件续接）/ 已恢复」。
 * "已恢复"只在持久事件或运行状态对齐后才显示——仅收到 HTTP 200 只算"传输已重连"，
 * 避免把传输重建误报成完整事件恢复；证据不足的情形不在此给出确定性归因。
 */
const sseStatusLine = computed(() => {
  const d = sseDiagnostics.value
  const detail = d.category
    ? `${describeAgentSseDisconnect(d.category)} · 断线前 seq ${d.lastSequence}`
    : ''
  if (d.state === 'RECONNECTING') return `重连中（${detail} · 第 ${d.attempts} 次尝试）`
  if (d.state === 'TRANSPORT_RECONNECTED') return `传输已重连 · 等待事件续接（${detail}）`
  if (d.state === 'RECOVERED') return `已恢复（${detail}）`
  if (timeline.value.connected) return '实时流已连接'
  if (activeRunState.value?.terminal) return '运行已结束'
  if (activeRun.value && (activeRun.value.status === 'RUNNING' || activeRun.value.status === 'QUEUED')) {
    return '正在建立实时连接…'
  }
  return '未连接'
})
const livePhase = computed(() => {
  const run = activeRun.value
  if (!run || activeRunState.value?.terminal) return null
  if (pausePending.value) return null
  if (run.status === 'QUEUED' || run.status === 'WAITING_FOR_APPROVAL'
    || run.status === 'WAITING_FOR_USER_INPUT' || run.status === 'PAUSED') return null
  const last = timeline.value.events.at(-1)
  if (!last) return '正在准备上下文…'
  if (last.type === 'TOOL_CALL_STARTED') {
    const toolName = typeof last.payload?.toolName === 'string' ? last.payload.toolName : '工具'
    return `正在执行工具：${toolName}`
  }
  if (last.type === 'MODEL_STARTED') {
    return contentPreview.value?.text ? '正在流式生成回答…' : '模型正在思考…'
  }
  if (last.type === 'TOOL_CALL_COMPLETED' || last.type === 'TOOL_CALL_FAILED') {
    const toolName = typeof last.payload?.toolName === 'string' ? last.payload.toolName : '工具'
    return `已完成 ${toolName}，准备下一步…`
  }
  if (last.type === 'MODEL_COMPLETED') return '模型已返回结果，调度下一步…'
  return 'Agent 正在推进…'
})
const currentSessionTitle = computed(() => sessions.value.find((item) => item.id === sessionId.value)?.title ?? '')
const workspaceTitle = computed(() => draftMode.value ? '新会话' : (currentSessionTitle.value || '协作 Agent'))
const activeModelName = computed(() => activeModel.value?.model
  ?? runDetail.value?.modelConfiguration?.model
  ?? null)
function assistantModelName(message: { runId: string | null; modelName?: string | null }): string | null {
  if (message.modelName?.trim()) return message.modelName.trim()
  return message.runId && message.runId === activeRun.value?.id ? activeModel.value?.model ?? null : null
}
// 等待澄清是对话的一部分，而不是执行过程里的一行技术记录：从主对话流直接展示问题。
const waitingQuestion = computed(() => {
  if (activeRun.value?.status !== 'WAITING_FOR_USER_INPUT') return null
  const waiting = activities.value.find(activity => activity.kind === 'waiting')
  return waiting?.detail?.trim() || null
})
const sessionRailItems = computed<SessionRailItem[]>(() =>
  sessions.value.map((item) => {
    const summary = summaryOf(item.id)
    return {
      id: item.id,
      title: item.title,
      updatedAt: summary?.latestActivityAt ?? item.updatedAt,
      timeLabel: relativeTime(summary?.latestActivityAt ?? item.updatedAt),
      statusTone: statusDot(summary?.latestRunStatus),
      statusLabel: summary?.latestRunStatus ? runStatusLabel(summary.latestRunStatus) : null,
      canManage: isCreator(item),
    }
  }),
)
const contextPercent = computed(() => {
  const run = activeRun.value
  if (!run?.contextWindowTokens || !run.contextTokensUsed) return 0
  return Math.min(100, Math.round((run.contextTokensUsed / run.contextWindowTokens) * 100))
})
const injectedMemoryIds = computed<string[]>(() => {
  const raw = activeRun.value?.injectedMemoryIdsJson
  if (!raw) return []
  try {
    const parsed = JSON.parse(raw)
    return Array.isArray(parsed) ? parsed.map(String) : []
  } catch { return [] }
})
const memoryById = computed(() => new Map(projectMemories.value.map(memory => [memory.id, memory])))
const injectedMemories = computed(() => injectedMemoryIds.value.flatMap(id => {
  const memory = memoryById.value.get(id)
  return memory ? [{
    id: memory.id,
    title: memory.title,
    verificationState: memory.verificationState === 'VERIFIED' ? 'VERIFIED' : '未复核',
  }] : []
}))
function traceIcon(activity: AgentActivity) {
  if (activity.status === 'running') return Loading
  if (activity.status === 'failed') return CircleClose
  if (activity.status === 'waiting') return WarningFilled
  if (activity.kind === 'search') return Search
  if (activity.kind === 'read') return Document
  if (activity.kind === 'proposal' || activity.kind === 'approval') return EditPen
  return CircleCheck
}
function traceStatusLabel(status: AgentActivity['status']) {
  return status === 'running' ? '进行中'
    : status === 'failed' ? '失败'
      : status === 'waiting' ? '待确认' : '完成'
}
function traceDuration(durationMs: number | null | undefined) {
  if (durationMs == null || !Number.isFinite(durationMs)) return '—'
  return durationMs < 1000 ? `${Math.max(0, Math.round(durationMs))} ms`
    : `${(durationMs / 1000).toFixed(durationMs < 10_000 ? 1 : 0)} s`
}
function traceSummary(activity: AgentActivity) {
  if (activity.detail?.trim()) return activity.detail.trim().slice(0, 280)
  const payload = activity.raw.at(-1)?.payload as Record<string, unknown> | undefined
  const summary = [payload?.summary, payload?.resultSummary, payload?.message, payload?.error]
    .find((value): value is string => typeof value === 'string' && value.trim().length > 0)
  return summary?.trim().slice(0, 280) ?? '无其他摘要'
}
const skillName = computed(() => skills.value.find(item => item.code === selectedSkillCode.value)?.displayName ?? selectedSkillCode.value)
const canSubmit = computed(() => Boolean(question.value.trim()) && !sending.value
  && (activeRun.value?.status === 'WAITING_FOR_USER_INPUT' || Boolean(modelConfigId.value)))
const hasRunningAgent = computed(() => Boolean(activeRun.value && ['QUEUED', 'RUNNING'].includes(activeRun.value.status)))
const primaryActionIsPause = computed(() => canPause.value || hasRunningAgent.value)
function primaryComposerAction() {
  if (primaryActionIsPause.value) {
    if (canPause.value) void pauseActiveRun()
    return
  }
  if (activeRun.value?.status === 'WAITING_FOR_USER_INPUT') continueRunHandler()
  else void send()
}
function onComposerKeydown(event: KeyboardEvent) {
  submitComposerOnEnter(event, () => {
    if (!primaryActionIsPause.value) primaryComposerAction()
  })
}
function closeComposerMenus(event: PointerEvent) {
  if (!showSkillMenu.value && !showDocumentMenu.value) return
  if (event.target instanceof Node && composerTools.value?.contains(event.target)) return
  showSkillMenu.value = false
  showDocumentMenu.value = false
}
function chooseSkill(code: string) {
  selectedSkillCode.value = code || null
  showSkillMenu.value = false
}
function chooseDocument(id: string, filename: string) {
  const doc = documents.value.find(item => item.id === id)
  if (doc) toggleFocusedDocument(doc)
  else focusedDocuments.value.push({ id, filename })
  showDocumentMenu.value = false
}
function selectSession(id: string) {
  draftMode.value = false
  sessionId.value = id
  mobileView.value = 'chat'
}
function createSession() {
  newSession()
  mobileView.value = 'chat'
}

/** 主区轻量状态行：只放摘要条覆盖不到、或审批入口在右栏可能被收起的状态；
 *  失败详情、重试与诊断仍以右栏为准，这里不重复技术信息 */
const mainStateLine = computed(() => {
  const run = activeRun.value
  if (!run) return null
  switch (run.status) {
    case 'QUEUED': return null
    // 运行中的状态已由暂停操作和执行过程表达，不再在主区重复提示。
    case 'RUNNING': return null
    case 'FAILED_RETRYABLE':
    case 'FAILED':
    case 'BUDGET_EXCEEDED': return activeRunState.value?.title ?? null
    case 'CANCELED': return '本次运行已取消'
    case 'WAITING_FOR_APPROVAL': return null
    default: return null
  }
})
const mainStateTone = computed(() => {
  const severity = activeRunState.value?.severity
  return severity === 'error' ? 'error' : severity === 'warning' ? 'warning' : 'info'
})

/** SSE 异常态轻提示：断线重连在主区只给一行，诊断细节仍留在右栏 */
const ssePill = computed(() => {
  const state = sseDiagnostics.value.state
  if (state === 'RECONNECTING') return '连接中断，重连中'
  if (state === 'TRANSPORT_RECONNECTED') return '正在恢复连接'
  return null
})

// 滚动跟随：用户停在底部时自动跟随新内容；向上翻看历史时不打断，只提示新内容
const messagesEl = ref<HTMLElement | null>(null)
const pinnedToBottom = ref(true)
const hasNewContent = ref(false)
function onMessagesScroll() {
  const el = messagesEl.value
  if (!el) return
  pinnedToBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 80
  if (pinnedToBottom.value) hasNewContent.value = false
}
async function scrollToBottom(smooth = false) {
  await nextTick()
  const el = messagesEl.value
  if (el) {
    if (smooth && typeof el.scrollTo === 'function') {
      el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
    } else {
      el.scrollTop = el.scrollHeight
    }
  }
  hasNewContent.value = false
  pinnedToBottom.value = true
}
watch(conversationBlocks, () => {
  if (pinnedToBottom.value) void scrollToBottom(false)
  else hasNewContent.value = true
})
// 流式正文预览与对话块同等对待：底部跟随新内容，向上阅读不打断
watch(contentPreview, () => {
  if (!contentPreview.value?.text) return
  if (pinnedToBottom.value) void scrollToBottom(false)
  else hasNewContent.value = true
}, { deep: true })
watch(sessionId, () => {
  pinnedToBottom.value = true
  hasNewContent.value = false
  void scrollToBottom(false)
})
</script>

<template>
  <section class="workspace-page agent-page" @pointerdown.capture="closeComposerMenus">
    <ToolWorkspaceHeader title="协作 Agent" subtitle="把问题转成可审批的项目行动" />
    <p v-if="sseDiagnostics.category && !showInspector" class="sr-only" data-test="agent-sse-diagnostic">
      断线诊断：{{ sseStatusLine }}
    </p>
    <div class="mobile-switch">
      <el-segmented v-model="mobileView" :options="[{ label: '会话', value: 'sessions' }, { label: '对话', value: 'chat' }, { label: '详情', value: 'inspector' }]" />
    </div>
    <div class="agent-layout agent-workspace" :class="{ 'hide-inspector': !showInspector, 'hide-sessions': !showSessions }" :data-view="mobileView">
      <SessionRail
        v-if="showSessions"
        class="agent-sessions"
        :items="sessionRailItems"
        :active-id="sessionId"
        :data-view="mobileView"
        :loading="busy"
        loading-test-id="agent-session-loading"
        :on-rename="renameSession"
        :on-delete="deleteSession"
        empty-title="还没有协作会话"
        empty-description="从右侧任意意图开始，首条消息发送时才创建会话"
        @select="selectSession"
        @create="createSession"
        @toggle="showSessions = false"
      >
        <template #footer>
          <button class="memory-entry" type="button" @click="showMemoryDrawer = true">
            <span>项目记忆</span>
            <span class="badge">{{ memoryBadgeLabel }}</span>
          </button>
        </template>
      </SessionRail>
          <main class="agent-main conversation" :data-view="mobileView">
            <div class="conversation-head">
              <button v-if="!showSessions" class="icon-button subtle" type="button" title="展开会话" data-test="agent-sessions-toggle" @click="showSessions = true"><el-icon><Expand /></el-icon></button>
              <span class="conversation-title">{{ workspaceTitle }}</span>
              <span v-if="livePhase" class="live-phase-chip">{{ livePhase }}</span>
              <span v-if="ssePill" class="sse-pill" data-test="agent-sse-status">{{ ssePill }}</span>
              <span class="head-spacer" />
              <button class="icon-button subtle" type="button" :title="showInspector ? '收起检查器' : '运行检查器'" data-test="agent-inspector-toggle" @click="showInspector = !showInspector"><el-icon><DataAnalysis /></el-icon></button>
              <div v-if="mainStateLine || (activeRun && (!activeRunState?.terminal || activeRun.stepsUsed > 0 || activeRun.toolCallsUsed > 0))" class="agent-run-status" aria-label="当前运行状态">
                <div v-if="activeRun && (!activeRunState?.terminal || activeRun.stepsUsed > 0 || activeRun.toolCallsUsed > 0)" class="run-progress-line" data-test="agent-run-progress" aria-live="polite">
                  <strong :class="{ 'sr-only': activeRun.status === 'RUNNING' && !pausePending }">
                    运行 · {{ pausePending ? '正在暂停' : runStatusLabel(activeRun.status) }}
                  </strong>
                  <span class="run-progress-metric">第 {{ activeRun.stepsUsed }} 步 <small>/ 共 {{ activeRun.maxSteps }} 步</small></span>
                  <span class="run-progress-metric">工具调用 {{ activeRun.toolCallsUsed }} 次</span>
                  <span v-if="activeRun.compactionCount" class="run-progress-metric">上下文压缩 {{ activeRun.compactionCount }} 次</span>
                </div>
                <div v-if="mainStateLine" class="run-state-line" :class="mainStateTone" data-test="agent-main-state">
                  <i class="dot" :class="statusDot(activeRun?.status)" aria-hidden="true" />{{ mainStateLine }}
                  <el-button v-if="activeRun && activeRunState?.canRetry" size="small" text type="primary" class="state-retry" data-test="agent-retry" @click="retryActiveRun">重试</el-button>
                </div>
              </div>
            </div>
            <div class="messages-wrap">
              <div ref="messagesEl" class="messages" @scroll="onMessagesScroll">
                <div class="messages-content" data-test="agent-message-content">
                <div v-if="(busy || restoringSession) && !conversationBlocks.length" class="conversation-loading-state" data-test="agent-restore-loading" role="status">
                  <span class="loading-line wide" /><span class="loading-line medium" /><span class="loading-line short" />
                  <span>正在恢复会话…</span>
                </div>
                <div v-else-if="!conversationBlocks.length" class="conversation-empty">
                  <div class="welcome-mark">AI</div>
                  <h3>{{ draftMode ? '开始一段新的协作' : '从一个问题开始' }}</h3>
                  <p>无需先选场景。直接描述目标，Agent 会按需调用工具并自动进入人工审批。</p>
                  <div class="intent-grid">
                    <button type="button" @click="question = '/周报 生成本周项目周报，列出风险与下一步'"><strong>周报</strong><span>汇总进展、风险与计划</span></button>
                    <button type="button" @click="question = '/纪要转任务 把会议纪要拆成可执行任务'"><strong>纪要转任务</strong><span>识别行动项与负责人</span></button>
                    <button type="button" @click="question = '检查项目风险、阻塞和逾期事项，并给出证据'"><strong>风险检查</strong><span>定位阻塞与逾期信号</span></button>
                    <button type="button" @click="question = '/迭代规划 根据当前目标生成下个迭代计划'"><strong>迭代规划</strong><span>生成可审批的规划草稿</span></button>
                  </div>
                </div>
                <template v-for="block in conversationBlocks" :key="block.kind === 'message' ? block.message.id : `activities-${block.runId}`">
                <article v-if="block.kind === 'message'" :class="['msg', block.message.role.toLowerCase()]">
                  <div v-if="block.message.role === 'ASSISTANT'" class="answer-body" v-html="answerHtmlById[block.message.id]" />
                  <div v-if="block.message.role === 'ASSISTANT' && (questionLinesById[block.message.id]?.length ?? 0) > 0" class="question-block" data-test="agent-question-block">
                    <p class="question-label">需要你的确认</p>
                    <ol class="question-options">
                      <li v-for="(line, i) in questionLinesById[block.message.id]" :key="i">{{ line.replace(/^\d+[.、]\s*/, '') }}</li>
                    </ol>
                  </div>
                  <p v-if="block.message.role !== 'ASSISTANT'" class="user-text">{{ block.message.content }}</p>
                  <details v-if="block.message.citations?.length" class="evidence">
                    <summary>来源（{{ block.message.citations.length }}）</summary>
                    <ul class="evidence-list">
                      <li v-for="(c, i) in block.message.citations" :key="i"><strong>{{ evidenceTitle(c, `来源 ${i + 1}`) }}</strong><p v-if="evidenceDetail(c)">{{ evidenceDetail(c) }}</p><el-button v-if="sourceIdentity(c)" text @click="source = sourceIdentity(c)">查看原文片段</el-button></li>
                    </ul>
                    <details class="tech-details"><summary>技术详情</summary><pre>{{ JSON.stringify(block.message.citations, null, 2) }}</pre></details>
                  </details>
                  <details v-if="block.message.inferences?.length" class="evidence">
                    <summary>推断依据（{{ block.message.inferences.length }}）</summary>
                    <ul class="evidence-list">
                      <li v-for="(f, i) in block.message.inferences" :key="i"><strong>{{ evidenceTitle(f, `推断 ${i + 1}`) }}</strong><p v-if="evidenceDetail(f)">{{ evidenceDetail(f) }}</p></li>
                    </ul>
                    <details class="tech-details"><summary>技术详情</summary><pre>{{ JSON.stringify(block.message.inferences, null, 2) }}</pre></details>
                  </details>
                  <div v-if="block.message.role === 'ASSISTANT' && assistantModelName(block.message)" class="message-model" data-test="agent-message-model">
                    {{ assistantModelName(block.message) }}
                  </div>
                </article>
                <div v-else class="activity-group" aria-label="执行过程">
                  <details
                    class="activity-detail-toggle"
                    :open="block.active"
                    :data-run-id="block.runId"
                    data-test="agent-activity-details"
                  >
                    <summary>
                      <span class="detail-toggle-label">执行过程</span>
                      <span class="activity-step-count">{{ block.items.length }} 步</span>
                      <ActivitySummaryBar :items="block.items" :run-status="block.active ? activeRun?.status ?? null : null" />
                      <span class="detail-toggle-caret" aria-hidden="true" />
                    </summary>
                    <div class="execution-details">
                      <ActivityGroupList :items="block.items" />
                    </div>
                  </details>
                </div>
                </template>
                <!-- 临时正文预览：与持久 ASSISTANT 消息卡完全同构（白底、间距、Markdown 管线一致）；
                     最终回答落库后由持久消息原子接管，回答只出现一次 -->
                <article v-if="previewProse || previewQuestions.length" class="msg assistant streaming-preview" data-test="agent-content-preview">
                  <div class="answer-body">
                    <div v-if="previewHtml" class="preview-html" v-html="previewHtml" />
                    <p v-else-if="previewProse">{{ previewProse }}</p>
                    <span v-if="previewProse && !contentPreview?.finalized" class="preview-cursor" aria-hidden="true">▍</span>
                    <span v-if="contentPreview?.truncated" class="preview-note">内容较长，已停止预览追加，后台仍在继续生成</span>
                  </div>
                  <div v-if="previewQuestions.length" class="question-block" data-test="agent-preview-question-block">
                    <p class="question-label">需要你的确认</p>
                    <ol class="question-options">
                      <li v-for="(line, i) in previewQuestions" :key="i">{{ line.replace(/^\d+[.、]\s*/, '') }}</li>
                    </ol>
                  </div>
                  <div v-if="activeModel?.model" class="message-model" data-test="agent-stream-model">
                    {{ activeModel.model }}
                  </div>
                </article>
                <section v-if="waitingQuestion" class="msg assistant agent-waiting-question" data-test="agent-waiting-question" role="status">
                  <p class="waiting-question-label">需要你确认</p>
                  <p class="waiting-question-text">{{ waitingQuestion }}</p>
                </section>
                <section v-if="pendingApprovals.length" class="inline-approvals" aria-label="待审批提案">
                  <header>
                    <strong>等待你确认</strong>
                    <span>{{ pendingApprovals.length }} 个写操作尚未落库</span>
                  </header>
                  <AgentApprovalCard v-for="item in pendingApprovals" :key="item.id" :approval="item" :members="members" :busy-action="approvalBusy?.id === item.id ? approvalBusy.action : null" @approve="approve" @reject="reject" />
                </section>
                <section v-if="resolvedApprovals.length" class="inline-approvals resolved" aria-label="已处理审批">
                  <header>
                    <strong>已处理提案</strong>
                    <span>{{ resolvedApprovals.length }} 个结果已归档</span>
                  </header>
                  <AgentApprovalCard v-for="item in resolvedApprovals" :key="item.id" :approval="item" :members="members" :busy-action="approvalBusy?.id === item.id ? approvalBusy.action : null" @approve="approve" @reject="reject" />
                </section>
                </div>
              </div>
              <button v-if="hasNewContent" class="new-content-pill" type="button" @click="scrollToBottom(true)">查看新内容 ↓</button>
            </div>
            <div class="composer">
              <AgentContextChips
                v-if="hasPageContext"
                :context="pageContext"
                :task-title="selectedTaskTitle"
                :milestone-name="selectedMilestoneName"
                :document-name="selectedDocumentName"
                :plan-title="selectedPlanTitle"
                @remove="removeContext"
                @clear="clearContext"
                @toggle-strict-document-scope="toggleStrictDocumentScope"
              />
              <div v-if="focusedDocuments.length || selectedSkillCode" class="composer-chips">
                <span v-for="document in focusedDocuments" :key="document.id" class="focus-chip">@ {{ document.filename }}<button type="button" aria-label="移除聚焦文档" @click="removeFocusedDocument(document.id)"><el-icon><Close /></el-icon></button></span>
                <span v-if="selectedSkillCode" class="focus-chip skill">/ {{ skillName }}<button type="button" aria-label="移除技能" @click="selectedSkillCode = null"><el-icon><Close /></el-icon></button></span>
              </div>
              <div class="composer-card">
                <textarea
                  v-model="question"
                  class="composer-textarea"
                  maxlength="4000"
                  :placeholder="activeRun?.status === 'WAITING_FOR_USER_INPUT' ? '输入你的回复…' : (activeRun?.status === 'PAUSED' ? '输入“继续”，接着完成当前任务' : '描述目标，或用 / 选择技能、@ 引用文档…')"
                  @keydown="onComposerKeydown"
                />
                <div class="composer-toolbar">
                  <div ref="composerTools" class="composer-tools">
                    <div class="popover-anchor">
                      <button class="tool-button" type="button" title="选择技能" @click="showSkillMenu = !showSkillMenu; showDocumentMenu = false">/</button>
                      <div v-if="showSkillMenu" class="mini-popover skill-menu">
                        <button type="button" @click="chooseSkill('')">通用对话</button>
                        <button v-for="skill in skills" :key="skill.code" type="button" @click="chooseSkill(skill.code)">
                          <strong>/{{ skill.displayName }}</strong><span>{{ skill.description }}</span>
                        </button>
                      </div>
                    </div>
                    <div class="popover-anchor">
                      <button class="tool-button" type="button" title="引用项目文档" @click="showDocumentMenu = !showDocumentMenu; showSkillMenu = false">@</button>
                      <div v-if="showDocumentMenu" class="mini-popover document-menu">
                        <button v-for="document in documents" :key="document.id" type="button" @click="chooseDocument(document.id, document.displayName)">
                          <strong>{{ document.displayName }}</strong><span>{{ document.chunkCount }} 块 · {{ document.originalFilename }}</span>
                        </button>
                        <p v-if="!documents.length">暂无已就绪文档</p>
                      </div>
                    </div>
                    <span class="composer-hint">Enter 发送 · Shift+Enter 换行</span>
                  </div>
                  <div class="composer-send">
                    <AiModelSelector
                      v-model="modelConfigId"
                      inline
                      :prefer-stored-selection="draftMode"
                      :disabled="modelSelectionLocked"
                      :disabled-reason="modelSelectionDisabledReason"
                      :context-tokens-used="autoCompressHint ? (activeRun?.contextTokensUsed ?? runDetail?.run.contextTokensUsed ?? 0) : 0"
                      aria-label="选择协作 Agent 模型"
                      placeholder="选择模型"
                      data-test="agent-model-selector"
                    />
                    <button
                      class="send-button"
                      :class="{ 'pause-action': primaryActionIsPause }"
                      type="button"
                      :data-test="primaryActionIsPause ? 'agent-pause' : 'agent-send'"
                      :aria-label="primaryActionIsPause ? '暂停 Agent' : '发送'"
                      :disabled="primaryActionIsPause ? (pauseBusy || pausePending) : !canSubmit"
                      :title="primaryActionIsPause ? (pausePending ? '正在暂停' : '暂停 Agent') : '发送'"
                      @click="primaryComposerAction"
                    >
                      <span v-if="sending || pauseBusy" class="spinner" />
                      <span v-else-if="primaryActionIsPause"><el-icon><VideoPause /></el-icon></span>
                      <span v-else><el-icon><ArrowUp /></el-icon></span>
                      <span class="sr-only">{{ primaryActionIsPause ? '暂停 Agent' : '发送' }}</span>
                    </button>
                  </div>
                </div>
              </div>
            </div>
          </main>
      <aside v-if="showInspector" class="agent-inspector" aria-label="运行详情" :data-view="mobileView">
        <div class="inspector-head">
          <strong>运行检查器</strong>
          <button class="icon-button" type="button" aria-label="关闭详情" data-test="agent-inspector-close" @click="showInspector = false"><el-icon><Close /></el-icon></button>
        </div>
        <div v-if="!activeRun" class="inspector-empty-state">
          <h2>暂无运行</h2>
          <p>发送首条消息后，这里会展示上下文水位、干净轨迹与产物。</p>
        </div>
        <template v-else>
          <nav class="inspector-tabs" aria-label="检查器分区">
            <button type="button" :class="{ active: inspectorTab === 'context' }" @click="inspectorTab = 'context'">上下文</button>
            <button type="button" :class="{ active: inspectorTab === 'trace' }" @click="inspectorTab = 'trace'">轨迹</button>
            <button type="button" :class="{ active: inspectorTab === 'artifacts' }" @click="inspectorTab = 'artifacts'">产物</button>
          </nav>
          <section v-if="inspectorTab === 'context'" class="inspector-panel">
            <div class="context-meter">
              <div class="meter-head">
                <span>上下文窗口</span>
              <strong>{{ activeRun.contextTokensUsed ?? 0 }} / {{ activeRun.contextWindowTokens ?? '未知窗口' }}</strong>
              </div>
              <div class="meter-track"><i :style="{ width: `${contextPercent}%` }" /></div>
              <div class="meter-foot">
                <span>软压缩触发线 85%</span>
                <span v-if="activeRun.compactionCount">已压缩 {{ activeRun.compactionCount }} 次</span>
                <span v-else>{{ contextPercent >= 85 ? '已触发压缩' : '未触发压缩' }}</span>
              </div>
            </div>
            <div class="kpi-grid">
              <div><span>输入 Token</span><strong>{{ activeRun.inputTokensUsed ?? 0 }}</strong></div>
              <div><span>输出 Token</span><strong>{{ activeRun.outputTokensUsed ?? 0 }}</strong></div>
              <div><span>缓存命中</span><strong>{{ activeRun.cachedInputTokens ?? 0 }}</strong></div>
              <div><span>模型</span><strong>{{ activeModelName ?? '—' }}</strong></div>
            </div>
            <div class="inspector-section">
              <h3>L1 / L2 记忆</h3>
              <div v-if="injectedMemories.length" class="memory-chip-list">
                <button v-for="memory in injectedMemories" :key="memory.id" type="button" class="memory-chip" @click="showMemoryDrawer = true">
                  <span>{{ memory.title }}</span><small>{{ memory.verificationState }}</small>
                </button>
              </div>
              <p v-else class="muted">本轮未注入项目记忆</p>
            </div>
            <div class="inspector-section">
              <h3>聚焦与技能</h3>
              <p class="muted">{{ activeRun.activeSkillCode ? `Skill：${activeRun.activeSkillCode}` : '通用对话 · 按需加载 Skill' }}</p>
              <p class="muted">{{ focusedDocuments.length ? focusedDocuments.map(document => document.filename).join('、') : '全项目智能检索' }}</p>
            </div>
          </section>
          <section v-else-if="inspectorTab === 'trace'" class="inspector-panel">
            <div class="trace-overview">
              <strong>{{ runStatusLabel(activeRun.status) }}</strong>
              <span>{{ activities.length }} 个节点</span>
            </div>
            <div v-if="activeRunState?.severity === 'error'" class="trace-run-error" role="alert">
              <el-icon><WarningFilled /></el-icon>
              <div><strong>{{ activeRunState.title }}</strong>
                <el-button v-if="activeRunState.canRetry" size="small" text type="primary" @click="retryActiveRun">重试</el-button>
              </div>
            </div>
            <div v-if="sseDiagnostics.category" class="trace-sse-card" role="status" data-test="agent-sse-diagnostic">
              <el-icon><WarningFilled /></el-icon>
              <div>
                <strong>{{ describeAgentSseDisconnect(sseDiagnostics.category) }}</strong>
                <p>连接状态：{{ sseDiagnostics.state }} · 最后事件序号：{{ sseDiagnostics.lastSequence }}</p>
                <p>{{ sseStatusLine }}</p>
              </div>
            </div>
            <ol v-if="activities.length" class="trace-list" data-test="agent-trace-timeline">
              <li v-for="activity in activities" :key="activity.key" :class="`status-${activity.status}`">
                <span class="trace-node"><el-icon><component :is="traceIcon(activity)" /></el-icon></span>
                <details class="trace-step">
                  <summary>
                    <strong>{{ activity.title }}</strong>
                    <span class="trace-status">{{ traceStatusLabel(activity.status) }}</span>
                    <span class="trace-duration">{{ traceDuration(activity.durationMs) }}</span>
                  </summary>
                  <p>{{ traceSummary(activity) }}</p>
                </details>
              </li>
            </ol>
            <p v-else class="muted">尚无运行步骤</p>
          </section>
          <section v-else class="inspector-panel">
            <div class="inspector-section">
              <h3>待审批（{{ pendingApprovals.length }}）</h3>
              <AgentApprovalCard v-for="item in pendingApprovals" :key="item.id" :approval="item" :members="members" :busy-action="approvalBusy?.id === item.id ? approvalBusy.action : null" @approve="approve" @reject="reject" />
              <p v-if="!pendingApprovals.length" class="muted">暂无待审批提案</p>
            </div>
            <div class="inspector-section">
              <h3>已处理提案（{{ resolvedApprovals.length }}）</h3>
              <AgentApprovalCard v-for="item in resolvedApprovals" :key="item.id" :approval="item" :members="members" :busy-action="approvalBusy?.id === item.id ? approvalBusy.action : null" @approve="approve" @reject="reject" />
            </div>
            <AgentPlanningCards :project-id="projectId" :session-id="sessionId" :run-version="runDetail?.lastEventSequence" />
          </section>
        </template>
      </aside>
    </div>
    <AgentMemoryDrawer
      v-model="showMemoryDrawer"
      :project-id="projectId"
      :can-manage="canManageMemory"
    />
    <el-drawer :model-value="Boolean(source)" title="引用原文" @close="source = null">
      <DocumentBodyReader v-if="source" :project-id="projectId" :document-id="source.documentId" :chunk-id="source.chunkId" />
    </el-drawer>
  </section>
</template>

<style scoped>
.agent-page{display:flex;flex-direction:column;gap:12px;min-height:calc(100dvh - 116px);padding-top:0;padding-bottom:16px}
/* 三栏工作区：会话栏可收起，中栏为阅读主区，右栏服务审批与状态。
   固定工作区高度：滚动只发生在消息区/侧栏内部，页面级双滚动消失 */
.agent-workspace{display:grid;grid-template-columns:228px minmax(0,1fr) 316px;align-items:stretch;background:var(--color-surface);border:1px solid var(--color-border);border-radius:var(--radius-card);overflow:hidden;height:calc(100dvh - 240px);min-height:520px}
.agent-workspace.hide-sessions{grid-template-columns:minmax(0,1fr) 316px}
.agent-workspace.hide-sessions.hide-inspector{grid-template-columns:minmax(0,1fr)}
.agent-workspace.hide-inspector{grid-template-columns:228px minmax(0,1fr)}
.agent-inspector{background:var(--color-surface);padding:14px 12px;display:flex;flex-direction:column;gap:6px;min-height:0;border:0;border-radius:0}
.agent-rail{border-right:1px solid var(--color-border)}
.agent-inspector{border-left:1px solid var(--color-border);background:var(--color-surface-raised)}
.agent-sessions{min-height:0;overflow:hidden}
.new-session{width:100%;margin-bottom:4px}
.conversation-empty{display:grid;gap:8px;justify-items:center;text-align:center;padding:48px 20px}
.conversation-empty h3{margin:0;font-size:16px}
.conversation-empty p{margin:0;color:var(--color-text-secondary);font-size:13px}
.suggested-prompts{display:flex;gap:8px;flex-wrap:wrap;justify-content:center}
.composer{display:grid;gap:8px;position:sticky;bottom:0;background:var(--color-surface);padding-top:8px;border-top:1px solid var(--color-border)}
.capability{min-inline-size:0;margin:0;padding:0;border:0;font-size:13px;color:var(--color-text-secondary)}
.capability legend{padding:0;font-weight:600}
.capability-hint{font-size:12px;margin:6px 0 0}
.capability-options{display:flex;gap:6px;flex-wrap:wrap;margin-top:6px}
.capability-options :deep(.el-button){margin-inline-start:0}
.inspector-empty-state{display:grid;gap:6px;padding:24px 8px;text-align:center}
.inspector-empty-state h2{font-size:14px;margin:0}
.inspector-empty-state p{font-size:13px;color:var(--color-text-secondary);margin:0}
.session-row{position:relative;display:grid;grid-template-columns:minmax(0,1fr) auto;gap:2px;align-items:start;padding:4px;border-radius:10px}
.overflow-trigger{display:inline-flex;align-items:center;justify-content:center;width:28px;height:28px;margin-top:6px;border:0;border-radius:8px;background:transparent;color:var(--color-text-secondary);cursor:pointer;flex:none}
.overflow-trigger:hover{background:var(--el-fill-color)}
.danger-item{color:var(--color-danger)}
.session-row:hover{background:var(--el-fill-color)}
.session-row.active{background:var(--el-color-primary-light-9)}
.session-row.active .session{color:var(--el-color-primary)}
.session{width:100%;height:40px;min-height:40px;border:0;border-radius:8px;padding:0 10px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;text-align:left;background:transparent;cursor:pointer}
.session.active{background:var(--el-color-primary-light-8);color:var(--el-color-primary)}
/* 对话主区：稳定的阅读宽度，不随两侧栏开关跳动 */
.conversation{min-height:0;padding:12px 24px 16px;display:grid;grid-template-rows:auto minmax(0,1fr) auto auto;gap:8px;background:var(--color-surface);border:1px solid var(--color-border);border-radius:12px}
.agent-workspace .conversation{border:0;border-radius:0;background:var(--color-surface)}
.agent-main{min-width:0;min-height:0;display:flex;flex-direction:column}
.conversation-head{display:flex;align-items:center;justify-content:flex-end;gap:8px;min-height:24px}
.messages-wrap{position:relative;display:grid;min-height:0;grid-template-rows:minmax(0,1fr)}
.messages{min-height:0;overflow:auto}
.conversation-title{font-size:13px;font-weight:600;color:var(--color-text);overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:32ch}
.sse-pill{display:inline-flex;align-items:center;font-size:12px;color:var(--color-warning);padding:2px 10px;border:1px solid rgba(163, 83, 26,.35);border-radius:999px;background:var(--color-warning-soft)}
.run-state-line{display:flex;align-items:center;gap:8px;font-size:13px;padding:6px 12px;border-radius:8px}
.run-state-line.info{color:var(--color-text-secondary);background:var(--el-fill-color-lighter)}
.run-state-line.warning{color:var(--color-warning);background:var(--color-warning-soft)}
.run-state-line.error{width:fit-content;max-width:100%;padding:5px 10px;border-color:var(--color-danger-border);border-radius:var(--radius-control);color:var(--color-danger);background:var(--color-danger-soft);font-size:12.5px;line-height:1.45}
.run-progress-line{display:flex;min-height:44px;align-items:center;flex-wrap:wrap;gap:8px 14px;padding:8px 18px;border-bottom:1px solid var(--color-border);background:var(--color-surface-raised);color:var(--color-text-secondary);font-size:12.5px;line-height:1.45}
.run-progress-line strong{color:var(--color-text);font-size:13px;font-weight:650}
.run-progress-metric{display:inline-flex;align-items:baseline;gap:4px;padding:3px 9px;border:1px solid var(--color-border);border-radius:999px;background:var(--color-surface);font-variant-numeric:tabular-nums}
.run-progress-metric small{color:var(--color-text-muted);font-size:11.5px}
.state-retry{margin-left:auto}
.new-content-pill{position:absolute;bottom:8px;left:50%;transform:translateX(-50%);border:1px solid var(--color-border);background:var(--color-surface);color:var(--color-text-secondary);font-size:12px;padding:4px 14px;border-radius:999px;cursor:pointer;box-shadow:var(--shadow-card);z-index:5}
.new-content-pill:hover{color:var(--color-primary);border-color:var(--color-primary-soft)}
/* 消息排版：助手回答为通栏阅读正文（稳定行宽），用户消息保持紧凑右对齐区分 */
.msg{margin:16px 0}
.msg.assistant{width:100%;padding:16px 20px;border:1px solid var(--color-border);border-radius:var(--radius-surface);background:var(--color-surface-raised);box-shadow:var(--shadow-card)}
.msg.user{display:flex;justify-content:flex-end}
.msg.user .user-text{max-width:78%;margin:0;padding:10px 14px;border-radius:14px 14px 4px 14px;background:var(--el-color-primary-light-9);white-space:pre-wrap;font-size:14px;line-height:1.65}
.msg.user{scroll-margin-bottom:8px}
/* 阅读正文：取消窄气泡约束，max-width 限行宽，标题分级还原层级 */
.answer-body{max-width:92ch;font-size:15px;line-height:1.8;color:var(--color-text);overflow-wrap:break-word}
.msg.assistant .answer-body{max-width:100%;margin:0}
.message-model{display:flex;align-items:baseline;gap:8px;margin-top:12px;padding-top:8px;border-top:1px solid var(--color-border);color:var(--color-text-muted);font-size:11.5px;overflow-wrap:anywhere}
.message-model::before{content:"模型";flex:none;color:var(--color-text-secondary)}
.answer-body :deep(p){margin:12px 0}
.answer-body :deep(h1){margin:26px 0 12px;font-size:21px;line-height:1.35;font-weight:650}
.answer-body :deep(h2){margin:24px 0 10px;font-size:17.5px;line-height:1.4;font-weight:650;padding-bottom:5px;border-bottom:1px solid var(--color-border)}
.answer-body :deep(h3){margin:18px 0 8px;font-size:15.5px;line-height:1.45;font-weight:650}
.answer-body :deep(h4),.answer-body :deep(h5),.answer-body :deep(h6){margin:14px 0 6px;font-size:14.5px;color:var(--color-text-secondary);font-weight:650}
.answer-body :deep(h1:first-child),.answer-body :deep(h2:first-child),.answer-body :deep(h3:first-child){margin-top:4px}
.answer-body :deep(ul),.answer-body :deep(ol){margin:10px 0;padding-left:28px}
.answer-body :deep(li){margin:6px 0}
.answer-body :deep(li::marker){color:var(--color-text-muted)}
.answer-body :deep(li>p){margin:4px 0}
.answer-body :deep(strong){font-weight:650}
.answer-body :deep(hr){border:0;border-top:1px solid var(--color-border);margin:18px 0}
/* 追问块：与正文分开的独立确认区，选项从 1 开始独立编号 */
.question-block{max-width:76ch;margin:12px 0;padding:12px 16px;border:1px solid var(--color-primary-soft);border-radius:10px;background:var(--el-color-primary-light-9)}
.question-label{margin:0 0 6px;font-size:12.5px;font-weight:650;color:var(--color-primary);letter-spacing:.02em}
.question-options{margin:0;padding-left:24px}
.question-options li{margin:5px 0;font-size:14.5px;line-height:1.7}
.answer-body :deep(table){border-collapse:collapse;margin:12px 0;font-size:13px;max-width:100%;display:block;overflow-x:auto}
.answer-body :deep(th),.answer-body :deep(td){border:1px solid var(--color-border);padding:6px 12px;text-align:left;vertical-align:top}
.answer-body :deep(th){background:var(--el-fill-color-lighter);font-weight:600;white-space:nowrap}
.answer-body :deep(code){background:var(--el-fill-color-light);padding:1px 6px;border-radius:4px;font-size:13px}
.answer-body :deep(pre){background:var(--color-text);color:var(--color-border);padding:14px;border-radius:8px;overflow-x:auto;font-size:13px;line-height:1.6}
.answer-body :deep(pre code){background:transparent;padding:0;color:inherit}
.answer-body :deep(blockquote){margin:12px 0;padding:8px 14px;background:var(--el-fill-color-lighter);color:var(--color-text-secondary);border-radius:8px}
.answer-body :deep(blockquote p){margin:4px 0}
/* 来源与推断：可折叠、次级视觉，不与正文争抢 */
.evidence{margin:8px 0;max-width:76ch}
.evidence>summary{cursor:pointer;list-style:none;font-size:12.5px;color:var(--color-text-secondary);display:inline-flex;align-items:center;gap:4px;padding:3px 10px;border:1px solid var(--color-border);border-radius:999px;background:var(--color-surface-raised)}
.evidence>summary::-webkit-details-marker{display:none}
.evidence>summary:hover{color:var(--color-primary);border-color:var(--color-primary-soft)}
.evidence-list{margin:8px 0 0;padding:0 0 0 4px;list-style:none;display:grid;gap:8px}
.evidence-list li{font-size:13px;padding:8px 12px;border:1px solid var(--color-border);border-radius:8px;background:var(--color-surface)}
.evidence-list li p{margin:4px 0 0;color:var(--color-text-secondary)}
.empty{text-align:center;padding:80px;color:var(--el-text-color-secondary)}
.composer-actions{display:flex;gap:8px;flex-wrap:wrap}
.agent-inspector{min-height:0;overflow-y:auto}
.inspector-block{display:grid;gap:8px;padding-bottom:12px;margin-bottom:4px;border-bottom:1px solid var(--color-border)}
.inspector-block:last-child{border-bottom:0}
.inspector-block h2{font-size:12.5px;color:var(--color-text-secondary);margin:0;font-weight:600;letter-spacing:.02em}
.inspector-primary{background:var(--el-color-warning-light-9);border:1px solid var(--el-color-warning-light-7);border-radius:10px;padding:10px}
.inspector-primary h2{color:var(--el-color-warning-dark-2)}
.inspector-empty{color:var(--color-text-muted);font-size:13px;margin:0}
.inspector-meta{color:var(--color-text-muted);font-size:12px;margin:0}
.inspector-meta-lines{display:grid;gap:2px}
.inspector-actions{display:flex;gap:8px}
.inspector-diag{color:var(--color-text-muted)}
.inspector-diag summary{cursor:pointer;font-size:12.5px;color:var(--color-text-secondary)}
.rail-toggle,.inspector-toggle{display:inline-flex}
/* 关闭按钮只属于中等窗口的详情覆盖层：全尺寸/窄屏不显示 */
.inspector-close{display:none}
.dot{display:inline-block;width:8px;height:8px;border-radius:50%;background:var(--color-border-strong);margin-right:6px;flex:none}
.dot.run{background:var(--color-primary);box-shadow:0 0 0 3px rgba(36, 87, 168,.15)}
.dot.wait{background:var(--color-warning)}
.dot.fail{background:var(--color-danger)}
.dot.done{background:var(--color-success)}
.session-title{display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.session-meta{display:flex;gap:8px;font-size:12px;color:var(--el-text-color-secondary);align-items:center}
/* 过程区：摘要条常显 + 执行详情默认折叠；活动行渲染在 ActivityGroupList 内 */
.activity-group{margin:10px 0;display:grid;gap:6px}
.activity-detail-toggle{border:0}
.activity-detail-toggle>summary{display:flex;gap:8px;align-items:center;padding:4px 10px;cursor:pointer;list-style:none;border-radius:8px;color:var(--color-text-secondary);font-size:12.5px}
.activity-detail-toggle>summary::-webkit-details-marker{display:none}
.activity-detail-toggle>summary:hover{background:var(--el-fill-color-lighter);color:var(--color-text)}
.detail-toggle-label{font-weight:550}
.group-items{display:grid;gap:4px}
/* 流式正文预览：与最终回答同一排版；渲染回退时安全文本插值 + 光标 */
.streaming-preview p{margin:0;white-space:pre-wrap;overflow-wrap:anywhere}
.preview-html :deep(p){margin:0 0 8px}
.preview-html :deep(p:last-child){margin-bottom:0}
.preview-cursor{display:inline-block;margin-left:2px;color:var(--color-primary);animation:pulse 1.2s infinite}
.preview-note{font-size:12px;color:var(--color-text-muted);margin-top:4px}
.agent-waiting-question{max-width:100%;margin:16px 0;padding:14px 20px;border:1px solid var(--color-border);border-radius:var(--radius-surface);background:var(--color-surface-raised);box-shadow:var(--shadow-card)}
.waiting-question-label{margin:0 0 5px;color:var(--color-warning);font-size:12px;font-weight:650;letter-spacing:.02em}
.waiting-question-text{margin:0;color:var(--color-text);font-size:14px;line-height:1.7;white-space:pre-wrap;overflow-wrap:anywhere}
.activity-meta{display:flex;gap:8px;font-size:12px;color:var(--el-text-color-secondary);flex:none}
.tech-details pre{background:var(--el-fill-color-lighter);border:1px solid var(--color-border);color:var(--color-text-secondary);padding:10px;border-radius:8px;overflow-x:auto;font-size:12px;margin:6px 0}
.tech-details summary{cursor:pointer;font-size:12px;color:var(--color-text-muted)}
@keyframes pulse{0%{opacity:1}50%{opacity:.35}100%{opacity:1}}
@keyframes agent-loading{0%{background-position:100% 0}100%{background-position:-100% 0}}
.mobile-switch{display:none}
/* 中等桌面窗口：对话优先。会话栏并入可开合的详情抽屉逻辑——对话始终占满剩余宽度，
   详情作为右侧覆盖层（含可点击的关闭入口），不再出现 300px 窄列 + 400px 固定详情双层遮挡 */
@media(max-width:1280px) and (min-width:761px){
  .agent-workspace{grid-template-columns:220px minmax(0,1fr)}
  .agent-workspace.hide-sessions{grid-template-columns:minmax(0,1fr)}
  .agent-workspace.hide-inspector{grid-template-columns:220px minmax(0,1fr)}
  .agent-workspace.hide-sessions.hide-inspector{grid-template-columns:minmax(0,1fr)}
  .agent-inspector{position:fixed;top:0;right:0;bottom:0;width:min(400px,92vw);z-index:60;background:var(--color-surface);border-left:1px solid var(--color-border);box-shadow:-12px 0 32px rgba(28, 29, 26,.12);padding:16px;overflow-y:auto;max-height:none}
  .inspector-close{position:absolute;top:10px;right:12px;width:32px;height:32px;display:grid;place-items:center;font-size:20px;line-height:1;color:var(--color-text-secondary);cursor:pointer;border-radius:8px;background:var(--color-surface-raised);border:1px solid var(--color-border)}
  .inspector-close:hover{color:var(--color-text);background:var(--el-fill-color)}
  .agent-workspace.hide-inspector .agent-inspector{display:none}
}
@media(max-width:760px){
  .mobile-switch{display:block;margin-bottom:8px}
  .rail-toggle,.inspector-toggle{display:none}
  .agent-workspace,.agent-workspace.hide-inspector,.agent-workspace.hide-sessions,.agent-workspace.hide-sessions.hide-inspector{grid-template-columns:1fr}
  .agent-workspace[data-view="sessions"] .conversation,.agent-workspace[data-view="sessions"] .agent-inspector{display:none}
  .agent-workspace[data-view="chat"] .agent-sessions,.agent-workspace[data-view="chat"] .agent-inspector{display:none}
  .agent-workspace[data-view="inspector"] .agent-sessions,.agent-workspace[data-view="inspector"] .conversation{display:none}
  .conversation{padding:10px 14px 14px}
  .answer-body{max-width:100%;font-size:14px}
  .msg.user .user-text{max-width:88%}
}

/* Next-gen workspace overrides */
.agent-page{width:100%;max-width:none;height:100dvh;min-height:0;margin:0;padding:16px;gap:12px;overflow:hidden;box-sizing:border-box;background:var(--color-page)}
.agent-page{padding-inline:24px}
.agent-page :deep(.tool-workspace-header){min-height:56px;padding-inline:16px;border:1px solid var(--color-border);border-radius:var(--radius-card);background:var(--color-surface)}
.agent-page :deep(.tool-workspace-copy strong){font-size:18px}
.agent-page :deep(.tool-workspace-copy small){font-size:14px}
.icon-button{width:30px;height:30px;display:inline-grid;place-items:center;border:1px solid transparent;border-radius:8px;background:transparent;color:var(--color-text-secondary);cursor:pointer;font-size:16px;flex:none}
.icon-button:hover{background:var(--el-fill-color-light);color:var(--color-text);border-color:var(--color-border)}
.icon-button.subtle{width:26px;height:26px}
.agent-workspace{height:auto;min-height:0;flex:1;grid-template-columns:240px minmax(0,1fr) 320px;border:1px solid var(--color-border);border-radius:var(--radius-card)}
.agent-inspector{padding:12px 10px}
.agent-sessions{overflow:hidden}
.rail-head{display:flex;min-height:64px;align-items:center;justify-content:space-between;padding:10px 4px;font-size:13px}
.new-session{display:flex;align-items:center;justify-content:center;gap:6px;width:100%;height:34px;border:1px solid var(--color-border);border-radius:9px;background:var(--color-surface-raised);color:var(--color-text);cursor:pointer;font-size:13px}
.new-session:hover{border-color:var(--color-primary-soft);color:var(--color-primary)}
.agent-session-skeleton{display:grid;gap:10px;padding:10px 8px}
.agent-session-skeleton span,.conversation-loading-state .loading-line{display:block;height:14px;border-radius:999px;background:linear-gradient(90deg,var(--color-surface-raised),var(--color-border),var(--color-surface-raised));background-size:200% 100%;animation:agent-loading 1.4s ease-in-out infinite}
.agent-session-skeleton span:nth-child(2){width:78%}.agent-session-skeleton span:nth-child(3){width:58%}
.conversation-loading-state{display:grid;align-content:center;justify-items:start;gap:12px;width:min(100%,720px);min-height:100%;margin:0 auto;padding:28px;color:var(--color-text-muted);font-size:13px}
.conversation-loading-state .loading-line{height:18px}.conversation-loading-state .loading-line.wide{width:88%}.conversation-loading-state .loading-line.medium{width:64%}.conversation-loading-state .loading-line.short{width:42%}
.session-groups{flex:1;min-height:0;overflow-y:auto;padding:8px 0}
.session-group-label{margin:8px 8px 4px;font-size:11px;letter-spacing:.04em;color:var(--color-text-muted)}
.session-row{padding:2px}
.session{height:auto;min-height:42px;padding:6px 8px;display:grid;gap:2px;white-space:normal}
.session-title{font-size:13px}
.session-meta{font-size:11px;gap:6px;flex-wrap:wrap}
.memory-entry{display:flex;align-items:center;justify-content:space-between;margin-top:8px;padding:9px 10px;border:1px solid var(--color-border);border-radius:9px;background:var(--color-surface-raised);color:var(--color-text-secondary);font-size:12.5px;cursor:pointer}
.memory-entry:hover{border-color:var(--color-primary-soft);color:var(--color-primary)}
.badge{font-size:11px;color:var(--color-primary);background:var(--color-primary-soft);border-radius:999px;padding:2px 7px}
.text-action{border:0;background:transparent;color:var(--color-primary);cursor:pointer;font-size:13px}
.conversation{padding:0;display:flex;flex-direction:column;gap:0;background:var(--color-surface);height:100%;flex:1}
.conversation-head{height:auto;min-height:48px;padding:8px 18px;border-bottom:1px solid var(--color-border);display:flex;flex-wrap:wrap;align-items:center;justify-content:flex-start;gap:6px 8px}
.head-spacer{flex:1}
.messages-wrap{padding:0}
.messages-wrap{flex:1;min-height:0}
.messages{width:100%;max-width:none;margin:0;padding:18px 20px 24px;overflow:auto}
.messages-content{width:min(100%,1040px);min-height:100%;margin:0 auto}
.conversation-empty{min-height:100%;align-content:center;padding:40px 12px}
.welcome-mark{width:42px;height:42px;border-radius:13px;display:grid;place-items:center;background:var(--color-primary);color:var(--color-surface-raised);font-size:13px;font-weight:700;letter-spacing:.06em}
.conversation-empty h3{font-size:18px}
.conversation-empty p{max-width:48ch;line-height:1.65}
.intent-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;width:min(560px,100%);margin-top:10px}
.intent-grid button{display:grid;gap:3px;text-align:left;padding:11px 13px;border:1px solid var(--color-border);border-radius:11px;background:var(--color-surface);cursor:pointer}
.intent-grid button:hover{border-color:var(--color-primary-soft);box-shadow:var(--shadow-card)}
.intent-grid strong{font-size:13px}
.intent-grid span{font-size:11.5px;color:var(--color-text-secondary)}
.msg.user .user-text{background:var(--color-primary-soft);border:1px solid rgba(36, 87, 168,.12)}
.answer-body{max-width:100%}
.inline-approvals{max-width:100%;margin:18px 0;padding:12px;border:1px solid var(--color-border);border-radius:var(--radius-surface);background:var(--color-surface);display:grid;gap:9px}
.inline-approvals header{display:flex;align-items:baseline;justify-content:space-between;gap:10px}
.inline-approvals header strong{font-size:13px;color:var(--color-text)}
.inline-approvals header span{font-size:11.5px;color:var(--color-text-secondary)}
.composer{position:relative;padding:8px 18px 16px;background:var(--color-surface);border-top:0}
.composer-chips{max-width:780px;margin:0 auto 7px;display:flex;gap:6px;flex-wrap:wrap}
.focus-chip{display:inline-flex;align-items:center;gap:5px;padding:3px 8px;border:1px solid var(--color-primary-soft);border-radius:999px;background:var(--color-primary-soft);color:var(--color-primary);font-size:11.5px}
.focus-chip.skill{color:var(--color-primary);border-color:rgba(36, 87, 168,.2);background:rgba(36, 87, 168,.08)}
.focus-chip button{border:0;background:transparent;color:inherit;cursor:pointer;font-size:13px;line-height:1;padding:0}
.composer-card{max-width:780px;margin:0 auto;border:1px solid var(--color-border);border-radius:16px;background:var(--color-surface-raised);box-shadow:0 8px 28px rgba(28, 29, 26,.06);overflow:visible}
.composer-textarea{display:block;width:100%;height:84px;min-height:84px;max-height:84px;resize:none;border:0;outline:none;background:transparent;padding:13px 15px 4px;font:inherit;font-size:14px;line-height:1.55;color:var(--color-text)}
.composer-textarea::placeholder{color:var(--color-text-muted)}
.composer-toolbar{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:5px 8px 8px 10px}
.composer-tools{display:flex;align-items:center;gap:4px;min-width:0}
.tool-button{width:28px;height:28px;border:1px solid transparent;border-radius:8px;background:transparent;color:var(--color-text-secondary);font-weight:650;cursor:pointer}
.tool-button:hover{background:var(--el-fill-color-light);border-color:var(--color-border);color:var(--color-primary)}
.composer-hint{font-size:11px;color:var(--color-text-muted);margin-left:4px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.popover-anchor{position:relative}
.mini-popover{position:absolute;bottom:36px;left:0;width:320px;max-height:320px;overflow:auto;padding:6px;border:1px solid var(--color-border);border-radius:12px;background:var(--color-surface);box-shadow:0 16px 40px rgba(28, 29, 26,.18);z-index:30}
.mini-popover button{display:grid;gap:2px;width:100%;text-align:left;padding:8px 9px;border:0;border-radius:8px;background:transparent;color:var(--color-text);cursor:pointer}
.mini-popover button:hover{background:var(--el-fill-color-light)}
.mini-popover strong{font-size:12.5px}
.mini-popover span,.mini-popover p{font-size:11.5px;color:var(--color-text-secondary);margin:0}
.document-menu{width:360px}
.composer-send{display:flex;min-width:0;align-items:center;gap:6px}
.composer-send :deep(.ai-model-selector){max-width:220px}
.send-button{width:34px;height:34px;border:0;border-radius:50%;display:grid;place-items:center;background:var(--color-primary);color:var(--color-surface-raised);font-size:17px;cursor:pointer}
.send-button.pause-action{border:1px solid var(--color-primary-soft);background:var(--color-primary-soft);color:var(--color-primary)}
.send-button.pause-action:hover{border-color:var(--color-primary);background:var(--color-primary);color:var(--color-surface-raised)}
.send-button:disabled{opacity:.35;cursor:default}
.spinner{width:13px;height:13px;border:2px solid rgba(255,255,255,.45);border-top-color:var(--color-surface-raised);border-radius:50%;animation:spin .8s linear infinite}
.agent-inspector{padding:0;overflow:hidden}
.inspector-head{height:48px;display:flex;align-items:center;justify-content:space-between;padding:0 12px;border-bottom:1px solid var(--color-border);font-size:13px}
.inspector-tabs{display:grid;grid-template-columns:repeat(3,1fr);gap:3px;padding:8px 10px;border-bottom:1px solid var(--color-border)}
.inspector-tabs button{border:0;border-radius:7px;background:transparent;padding:6px 4px;font-size:12px;color:var(--color-text-secondary);cursor:pointer}
.inspector-tabs button.active{background:var(--color-primary-soft);color:var(--color-primary);font-weight:600}
.inspector-panel{padding:12px;display:grid;align-content:start;gap:14px;overflow-y:auto;height:calc(100% - 96px)}
.trace-overview{display:flex;align-items:center;justify-content:space-between;gap:8px;padding-bottom:8px;border-bottom:1px solid var(--color-border);font-size:12px;color:var(--color-text-secondary)}
.trace-overview strong{color:var(--color-text);font-size:13px}
.trace-list{display:grid;gap:6px;margin:0;padding:0;list-style:none}
.trace-list>li{display:grid;grid-template-columns:22px minmax(0,1fr);gap:7px;align-items:start}
.trace-node{display:inline-grid;width:20px;height:20px;place-items:center;border:1px solid var(--color-border);border-radius:50%;background:var(--color-surface-raised);color:var(--color-success);font-size:11px}
.trace-list li.status-running .trace-node{border-color:var(--color-primary);background:var(--color-primary-soft);color:var(--color-primary)}
.trace-list li.status-failed .trace-node{border-color:var(--color-danger-border);background:var(--color-danger-soft);color:var(--color-danger)}
.trace-list li.status-waiting .trace-node{border-color:var(--color-warning);background:var(--color-warning-soft);color:var(--color-warning)}
.trace-step{min-width:0;overflow:hidden;border:1px solid var(--color-border);border-radius:var(--radius-control);background:var(--color-surface-raised)}
.trace-step>summary{display:flex;align-items:center;gap:8px;padding:7px 9px;cursor:pointer;list-style:none}
.trace-step>summary::-webkit-details-marker{display:none}
.trace-step>summary strong{flex:1;min-width:0;overflow-wrap:anywhere;font-size:12px;font-weight:600;color:var(--color-text)}
.trace-status{flex:none;color:var(--color-text-muted);font-size:11px}
.trace-list li.status-failed .trace-step{border-color:var(--color-danger-border);background:var(--color-danger-soft)}
.trace-list li.status-failed .trace-status{color:var(--color-danger)}
.context-meter{display:grid;gap:7px;padding:10px;border:1px solid var(--color-border);border-radius:10px;background:var(--color-surface-raised)}
.meter-head,.meter-foot{display:flex;justify-content:space-between;gap:8px;font-size:11.5px;color:var(--color-text-secondary)}
.meter-head strong{color:var(--color-text);font-size:12px}
.meter-track{height:7px;border-radius:999px;background:var(--el-fill-color);overflow:hidden}
.meter-track i{display:block;height:100%;border-radius:inherit;background:var(--color-primary);transition:width .3s ease}
.kpi-grid{display:grid;grid-template-columns:repeat(2,1fr);gap:7px}
.kpi-grid>div{display:grid;gap:3px;padding:9px 10px;border:1px solid var(--color-border);border-radius:9px;background:var(--color-surface)}
.kpi-grid span{font-size:11px;color:var(--color-text-secondary)}
.kpi-grid strong{font-size:14px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.inspector-section{display:grid;gap:7px}
.inspector-section h3{margin:0;font-size:12px;color:var(--color-text-secondary);font-weight:600}
.muted{margin:0;font-size:12px;color:var(--color-text-muted);line-height:1.55}
.memory-chip-list{display:flex;gap:5px;flex-wrap:wrap}
.memory-chip{border:1px solid var(--color-primary-soft);background:var(--color-primary-soft);color:var(--color-primary);border-radius:999px;padding:3px 8px;font-size:11px;cursor:pointer}
.sr-only{position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);white-space:nowrap;border:0}
@keyframes spin{to{transform:rotate(360deg)}}
@media(max-width:1100px){
  .agent-workspace{grid-template-columns:220px minmax(0,1fr)}
  .agent-workspace:not(.hide-inspector) .agent-inspector{position:fixed;top:64px;right:0;bottom:0;width:min(340px,92vw);z-index:60;border-left:1px solid var(--color-border);box-shadow:-14px 0 36px rgba(28, 29, 26,.16)}
  .agent-workspace.hide-inspector{grid-template-columns:220px minmax(0,1fr)}
}
@media(max-width:760px){
  .agent-page{height:calc(100dvh - 70px)}
  .agent-workspace,.agent-workspace.hide-inspector,.agent-workspace.hide-sessions,.agent-workspace.hide-sessions.hide-inspector{grid-template-columns:1fr}
  .composer-hint{display:none}
  .messages-wrap{padding:0}
  .messages{padding:14px 10px 18px}
  .messages-content{max-width:none}
  .composer{padding:6px 10px 10px}
  .intent-grid{grid-template-columns:1fr}
}

/* Agent follows the shared warm paper and cobalt palette. */
.agent-page { color: var(--color-text); background: var(--color-page); }
.agent-page .agent-workspace {
  background: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  box-shadow: var(--shadow-card);
}
.agent-page .agent-sessions { background: var(--color-surface-raised); border-right: 1px solid var(--color-border); }
.agent-page .agent-inspector { background: var(--color-surface); border-left: 1px solid var(--color-border); }
.agent-page .conversation-head { background: var(--color-surface); border-bottom: 1px solid var(--color-border); }
.agent-run-status{display:flex;flex:1 0 100%;flex-wrap:wrap;align-items:center;gap:6px 10px;width:100%;min-width:0}
.agent-run-status>.run-state-line.error{width:fit-content;max-width:100%;padding:6px 10px;border:1px solid var(--color-danger-border);border-radius:var(--radius-surface);background:var(--color-danger-soft)}
.agent-page .run-progress-line{width:100%;min-height:30px;padding:2px 0;border:0;background:transparent;gap:6px 10px}
.agent-page .run-progress-metric{padding:2px 8px}
.agent-page .live-phase-chip { border-color: var(--color-primary-soft); border-radius: 999px; background: var(--color-primary-soft); color: var(--color-primary); }
.agent-page .welcome-mark { border-radius: var(--radius-surface); background: var(--color-primary); color: var(--color-surface-raised); box-shadow: none; }
.agent-page .intent-grid button { border-radius: var(--radius-control); background: var(--color-surface); }
.agent-page .intent-grid button:hover { outline: 2px solid var(--color-primary); box-shadow: none; background: var(--color-surface-raised); }
.agent-page .msg.user .user-text { border: 1px solid var(--color-border-strong); border-radius: var(--radius-surface); background: var(--color-primary-soft); color: var(--color-text); }
.agent-page .inline-approvals { border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface); box-shadow: none; }
.agent-page .inline-approvals.resolved { border-color: var(--color-border); background: var(--color-surface-raised); }
.agent-page .inline-approvals header { align-items: center; }
.agent-page .composer { width: 100%; padding: 12px 24px 16px; border-top: 1px solid var(--color-border); background: var(--color-surface); }
.agent-page .composer-chips { width: min(100%, 1040px); max-width: 1040px; }
.agent-page .composer-card { width: min(100%, 1040px); max-width: 1040px; min-height: 144px; border-radius: var(--radius-dialog); border-color: var(--color-border); background: var(--color-surface-raised); box-shadow: var(--shadow-raised); }
.agent-page .composer-textarea { height: 112px; min-height: 112px; max-height: 240px; resize: vertical; padding: 14px 16px 6px; }
.agent-page .composer-textarea:focus-visible { outline: none; box-shadow: none; }
.agent-page .composer-toolbar { border-top: 1px solid var(--color-border); padding: 8px 12px; }
.agent-page .composer-send :deep(.ai-model-selector.is-inline) { max-width: 220px; }
.agent-page .focus-chip.skill { border-color: var(--color-primary-soft); background: var(--color-primary-soft); color: var(--color-primary); }
.agent-page .agent-inspector { border-radius: 0; }
.agent-page .inspector-head { background: var(--color-surface-raised); border-bottom-color: var(--color-border); }
.agent-page .inspector-tabs { gap: 4px; padding: 8px 10px; border-bottom-color: var(--color-border); }
.agent-page .inspector-tabs button { border-radius: var(--radius-control); }
.agent-page .context-meter, .agent-page .kpi-grid>div { border-color: var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface-raised); }
.agent-page .meter-track { border-radius: 999px; background: var(--el-fill-color); }
.agent-page .meter-track i { border-radius: inherit; background: var(--color-primary); }
.agent-page .kpi-grid { gap: 8px; border: 0; background: transparent; }
.agent-page .kpi-grid>div { border: 1px solid var(--color-border); }
.agent-page .memory-chip { border-color: var(--color-primary-soft); border-radius: 999px; background: var(--color-primary-soft); }
.agent-page .memory-chip small { border-left-color: var(--color-border-strong); }
.agent-page .run-state-line { border: 1px solid var(--color-border); border-radius: var(--radius-control); }
.agent-page .icon-button { border-radius: var(--radius-control); }
.agent-page .icon-button:hover { border-color: var(--color-border); background: var(--color-surface-raised); }
.agent-page .trace-run-error { display:flex; align-items:flex-start; gap:10px; margin:10px 0; padding:10px 12px; border:1px solid var(--color-danger-border); border-radius:var(--radius-surface); background:var(--color-danger-soft); color:var(--color-danger); font-size:13px; line-height:1.5; }
.agent-page .trace-run-error>strong,.agent-page .trace-run-error strong { font-size:13px; font-weight:650; }
.agent-page .run-state-line.error { border-color:var(--color-danger-border); border-radius:var(--radius-control); }
.agent-page .trace-sse-card { border-color: var(--color-warning); background: var(--color-warning-soft); color: var(--color-warning); }
.agent-page ::selection { background: var(--color-primary-soft); color: var(--color-text); }
.agent-page :focus-visible { outline: 2px solid var(--color-focus); outline-offset: 2px; }
.agent-page .messages,.agent-page .session-groups,.agent-page .inspector-panel,.agent-page .agent-inspector { scrollbar-width: thin; scrollbar-color: var(--color-border) transparent; }
.agent-page .messages::-webkit-scrollbar,.agent-page .session-groups::-webkit-scrollbar,.agent-page .inspector-panel::-webkit-scrollbar,.agent-page .agent-inspector::-webkit-scrollbar { width: 6px; height: 6px; }
.agent-page .messages::-webkit-scrollbar-thumb,.agent-page .session-groups::-webkit-scrollbar-thumb,.agent-page .inspector-panel::-webkit-scrollbar-thumb,.agent-page .agent-inspector::-webkit-scrollbar-thumb { border: 2px solid transparent; border-radius: 999px; background: var(--color-border-strong); background-clip: padding-box; }
.agent-page .activity-group { margin: 12px 0; display: grid; gap: 0; }
.agent-page .activity-detail-toggle { overflow: hidden; border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface-raised); }
.agent-page .activity-detail-toggle>summary { display: flex; align-items: center; gap: 10px; padding: 9px 12px; cursor: pointer; list-style: none; color: var(--color-text-secondary); }
.agent-page .activity-detail-toggle>summary::-webkit-details-marker { display: none; }
.agent-page .activity-detail-toggle>summary:hover { background: var(--color-surface); }
.agent-page .activity-detail-toggle>summary .detail-toggle-label { flex: none; color: var(--color-text); font-size: 12.5px; font-weight: 600; }
.agent-page .activity-detail-toggle>summary .activity-step-count { flex: none; color: var(--color-text-muted); font-size: 11px; }
.agent-page .activity-detail-toggle>summary .summary-bar { flex: 1; min-width: 0; gap: 7px; padding: 0; border: 0; border-radius: 0; background: transparent; transition: none; }
.agent-page .activity-detail-toggle>summary .summary-inflight { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.agent-page .detail-toggle-caret { width: 8px; height: 8px; margin-left: auto; border: solid var(--color-text-muted); border-width: 0 1.5px 1.5px 0; transform: rotate(45deg); transition: transform 160ms ease; }
.agent-page .activity-detail-toggle[open] .detail-toggle-caret { transform: rotate(225deg); }
.agent-page .execution-details { display: grid; gap: 6px; padding: 6px 12px 12px; border-top: 1px solid var(--color-border); }
.agent-page .streaming-preview { border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface-raised); box-shadow: var(--shadow-card); }
.agent-page .streaming-preview .answer-body { max-width: 100%; margin: 0; }
.agent-page .streaming-preview .message-model { margin-top: 12px; padding-top: 8px; }
@media(max-width:760px) {
  .agent-page { height: calc(100dvh - 70px); padding: 10px 12px; gap: 10px; }
  .agent-page :deep(.tool-workspace-header) { min-height: 54px; padding-inline: 12px; }
  .agent-page .conversation-head { padding-inline: 12px; }
  .agent-page .agent-run-status { flex-basis: 100%; }
  .agent-page .run-progress-line { gap: 6px 8px; }
  .agent-page .agent-workspace { border-radius: var(--radius-control); }
  .agent-page .composer { padding: 8px 10px 12px; }
  .agent-page .composer-card,.agent-page .composer-chips { width: 100%; max-width: none; }
}
</style>
