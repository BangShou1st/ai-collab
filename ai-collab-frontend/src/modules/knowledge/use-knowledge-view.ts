import { computed, nextTick, onUnmounted, reactive, ref, watch, type Ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiContractError, showApiError } from '../../api/api-result'
import { documentApi } from '../document/document-api'
import type { ProjectDocument } from '../document/types'
import { projectApi } from '../project/project-api'
import { submitComposerOnEnter } from '../../shared/chat-composer-keyboard'
import { readModelSelection } from '../ai/model-selection-storage'
import type { Project } from '../project/types'
import { knowledgeApi, KnowledgeStreamError } from './knowledge-api'
import type {
  KnowledgeCitation,
  KnowledgeMessage,
  KnowledgeSession,
  KnowledgeSessionDetail,
} from './types'

export interface StreamingMessage {
  content: string
  citations: KnowledgeCitation[]
  done?: boolean
}

interface KnowledgeSessionUiState {
  detail: KnowledgeSessionDetail | null
  question: string
  selectedDocumentIds: string[]
  selectedModelConfigId: string | null
  streamError: { code: string; message: string } | null
  lastQuestion: string
  retryableLastQuestion: boolean
  optimisticQuestion: string
  streamingMessage: StreamingMessage | null
  submitting: boolean
  abortController: AbortController | null
  streamPinnedToBottom: boolean
  hasNewContent: boolean
  tokenBuffer: string
  tokenFrameId: number | null
}

const DRAFT_SESSION_KEY = '__draft__'

function createKnowledgeSessionUiState(useModelPreference = false): KnowledgeSessionUiState {
  return {
    detail: null,
    question: '',
    selectedDocumentIds: [],
    selectedModelConfigId: useModelPreference ? readModelSelection() : null,
    streamError: null,
    lastQuestion: '',
    retryableLastQuestion: false,
    optimisticQuestion: '',
    streamingMessage: null,
    submitting: false,
    abortController: null,
    streamPinnedToBottom: true,
    hasNewContent: false,
    tokenBuffer: '',
    tokenFrameId: null,
  }
}

export type KnowledgeFeedbackMap = Record<
  string,
  { myFeedback: boolean | null; helpfulCount: number; unhelpfulCount: number }
>
/**
 * 知识问答视图的状态与业务逻辑。
 * 从 KnowledgeView.vue 下沉：会话生命周期、流式问答、引用与反馈都在这里，
 * 视图层只负责渲染与编排。
 */
export function useKnowledgeView() {
  const route = useRoute()
  const router = useRouter()
  const projectId = computed(() =>
    typeof route.params.projectId === 'string' ? route.params.projectId : '',
  )
  const project = ref<Project | null>(null)
  const sessions = ref<KnowledgeSession[]>([])
  const selectedSessionId = ref('')
  const sessionUiStates = reactive(new Map<string, KnowledgeSessionUiState>())
  const activeSessionKey = computed(() => selectedSessionId.value || DRAFT_SESSION_KEY)
  function getSessionUiState(key = activeSessionKey.value): KnowledgeSessionUiState {
    let state = sessionUiStates.get(key)
    if (!state) {
      state = createKnowledgeSessionUiState(key === DRAFT_SESSION_KEY)
      sessionUiStates.set(key, state)
    }
    return state
  }
  function sessionStateRef<Key extends keyof KnowledgeSessionUiState>(key: Key) {
    return computed<KnowledgeSessionUiState[Key]>({
      get: () => getSessionUiState()[key],
      set: value => { getSessionUiState()[key] = value },
    })
  }
  const detail = sessionStateRef('detail')
  const documents = ref<ProjectDocument[]>([])
  const draftMode = ref(false)
  const selectedDocumentIds = sessionStateRef('selectedDocumentIds')
  const optimisticQuestion = sessionStateRef('optimisticQuestion')
  const lastQuestion = sessionStateRef('lastQuestion')
  const question = sessionStateRef('question')
  const selectedModelConfigId = sessionStateRef('selectedModelConfigId')
  const loading = ref(true)
  const creating = ref(false)
  const submitting = sessionStateRef('submitting')
  const deletingId = ref('')
  const citationDrawer = ref(false)
  const selectedCitation = ref<KnowledgeCitation | null>(null)
  const messageArea = ref<HTMLElement | null>(null)
  const editingSessionId = ref('')
  const editingSessionTitle = ref('')
  const streamingMessage = sessionStateRef('streamingMessage')
  /** 最近一次流式问答失败的可见错误（渲染在消息区，直到下一次提问或用户关闭）。 */
  const streamError = sessionStateRef('streamError')
  const retryableLastQuestion = sessionStateRef('retryableLastQuestion')
  const canRetryLastQuestion = computed(() => Boolean(
    streamError.value && retryableLastQuestion.value && lastQuestion.value && !submitting.value,
  ))
  const feedbackMap = ref<KnowledgeFeedbackMap>({})
  const feedbackSubmittingIds = ref<string[]>([])
  const hasNewContent = sessionStateRef('hasNewContent')
  let active = true
  let projectGeneration = 0
  let sessionSelectionVersion = 0
  const modelSelectorDisabled = computed(() => submitting.value)

  function cancelPendingTokenFrame(key: string): void {
    const state = sessionUiStates.get(key)
    if (!state) return
    if (state.tokenFrameId !== null && typeof window !== 'undefined' && typeof window.cancelAnimationFrame === 'function') {
      window.cancelAnimationFrame(state.tokenFrameId)
    }
    state.tokenFrameId = null
  }

  function cancelAllPendingTokenFrames(): void {
    for (const key of sessionUiStates.keys()) cancelPendingTokenFrame(key)
  }

  function scrollMessagesToBottom(key = activeSessionKey.value): void {
    const state = getSessionUiState(key)
    if (key !== activeSessionKey.value) {
      state.hasNewContent = true
      return
    }
    void nextTick(() => {
      if (key !== activeSessionKey.value) {
        state.hasNewContent = true
        return
      }
      const el = messageArea.value
      if (!el) return
      if (!state.streamPinnedToBottom) {
        state.hasNewContent = true
        return
      }
      el.scrollTop = el.scrollHeight
      state.streamPinnedToBottom = true
      state.hasNewContent = false
    })
  }

  function scrollToBottom(): void {
    void nextTick(() => {
      const el = messageArea.value
      if (!el) return
      el.scrollTo?.({ top: el.scrollHeight, behavior: 'smooth' })
      const state = getSessionUiState()
      state.streamPinnedToBottom = true
      state.hasNewContent = false
    })
  }

  function onMessageAreaScroll(): void {
    const el = messageArea.value
    if (!el) return
    const state = getSessionUiState()
    state.streamPinnedToBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80
    if (state.streamPinnedToBottom) state.hasNewContent = false
  }

  function flushTokenBuffer(key: string): void {
    cancelPendingTokenFrame(key)
    const state = sessionUiStates.get(key)
    if (!state) return
    if (!state.tokenBuffer || !state.streamingMessage) return
    state.streamingMessage.content += state.tokenBuffer
    state.tokenBuffer = ''
    scrollMessagesToBottom(key)
  }

  const readyDocuments = computed(() => documents.value.filter(item => item.status === 'READY'))
  const focusedDocuments = computed(() => selectedDocumentIds.value
    .map(id => readyDocuments.value.find(document => document.id === id))
    .filter((document): document is ProjectDocument => Boolean(document)))
  const focusedDocument = computed(() => {
    const id = selectedDocumentIds.value.length === 1 ? selectedDocumentIds.value[0] : ''
    return readyDocuments.value.find(document => document.id === id) ?? null
  })
  const questionLength = computed(() => Array.from(question.value).length)
  const canSubmit = computed(() =>
    Boolean(question.value.trim())
    && Boolean(selectedModelConfigId.value)
    && !submitting.value
    && !streamingMessage.value
    && questionLength.value <= 2000,
  )

  watch(question, (value) => {
    const codePoints = Array.from(value)
    if (codePoints.length > 2000) question.value = codePoints.slice(0, 2000).join('')
  })

  function isCurrentProject(targetProjectId: string, generation: number): boolean {
    return active
      && targetProjectId.length > 0
      && projectId.value === targetProjectId
      && projectGeneration === generation
  }

  function sessionTitleFromQuestion(value: string): string {
    return Array.from(value).slice(0, 24).join('')
  }

  function resetProjectState(): void {
    cancelAllPendingTokenFrames()
    for (const state of sessionUiStates.values()) state.abortController?.abort()
    sessionUiStates.clear()
    project.value = null
    sessions.value = []
    documents.value = []
    selectedSessionId.value = ''
    draftMode.value = false
    creating.value = false
    deletingId.value = ''
    citationDrawer.value = false
    selectedCitation.value = null
    feedbackMap.value = {}
  }

  async function load(targetProjectId: string, generation: number): Promise<void> {
    loading.value = true
    try {
      const [projectResult, sessionResult, documentResult] = await Promise.allSettled([
        projectApi.get(targetProjectId),
        knowledgeApi.listSessions(targetProjectId),
        documentApi.list(targetProjectId),
      ])
      if (!isCurrentProject(targetProjectId, generation)) return
      if (projectResult.status === 'fulfilled') {
        project.value = projectResult.value.data
      } else {
        showApiError(projectResult.reason, '项目信息加载')
      }
      if (sessionResult.status === 'fulfilled') {
        sessions.value = sessionResult.value.data
      } else {
        sessions.value = []
        showApiError(sessionResult.reason, '问答会话列表加载')
      }
      if (documentResult.status === 'fulfilled') {
        documents.value = documentResult.value.data
      } else {
        documents.value = []
        showApiError(documentResult.reason, '参考文档加载')
      }
      if (!selectedSessionId.value && sessions.value.length) {
        draftMode.value = false
        selectedSessionId.value = sessions.value[0].id
      } else if (selectedSessionId.value) {
        const exists = sessions.value.some(session => session.id === selectedSessionId.value)
        if (!exists) {
          selectedSessionId.value = ''
        }
      }
      draftMode.value = !selectedSessionId.value
      const activeState = getSessionUiState()
      activeState.selectedDocumentIds = activeState.selectedDocumentIds
        .filter(id => readyDocuments.value.some(document => document.id === id))
      const linkedDocument = typeof route.query?.document === 'string' ? route.query.document.trim() : ''
      if (linkedDocument
        && activeState.selectedDocumentIds.length === 0
        && readyDocuments.value.some(document => document.id === linkedDocument)) {
        activeState.selectedDocumentIds = [linkedDocument]
      }
      if (selectedSessionId.value) await loadDetail(selectedSessionId.value, targetProjectId, generation)
    } finally {
      if (isCurrentProject(targetProjectId, generation)) loading.value = false
    }
  }

  async function loadSessions(
    targetProjectId = projectId.value,
    generation = projectGeneration,
  ): Promise<KnowledgeSession[] | null> {
    const result = await knowledgeApi.listSessions(targetProjectId)
    if (!isCurrentProject(targetProjectId, generation)) return null
    sessions.value = result.data
    return result.data
  }

  async function loadDetail(
    sessionId: string,
    targetProjectId = projectId.value,
    generation = projectGeneration,
  ): Promise<KnowledgeSessionDetail | null> {
    const result = await knowledgeApi.getSession(targetProjectId, sessionId)
    if (!isCurrentProject(targetProjectId, generation)) return null
    const state = getSessionUiState(sessionId)
    state.detail = result.data
    if (selectedSessionId.value !== sessionId) return result.data
    // 加载反馈状态
    await loadFeedbackForMessages(result.data.messages.filter(m => m.role === 'ASSISTANT'))
    await nextTick()
    if (isCurrentProject(targetProjectId, generation)
        && selectedSessionId.value === sessionId) {
      scrollMessagesToBottom(sessionId)
    }
    return result.data
  }

  async function selectSession(sessionId: string): Promise<void> {
    if (sessionId === selectedSessionId.value && detail.value) return
    sessionSelectionVersion++
    const targetProjectId = projectId.value
    const generation = projectGeneration
    draftMode.value = false
    selectedSessionId.value = sessionId
    if (detail.value) {
      scrollMessagesToBottom(sessionId)
      return
    }
    try {
      await loadDetail(sessionId, targetProjectId, generation)
    } catch (error) {
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '问答会话详情加载')
      }
    }
  }

  function createSession(): void {
    if (!projectId.value) return
    if (!sessionUiStates.has(DRAFT_SESSION_KEY)) {
      sessionUiStates.set(DRAFT_SESSION_KEY, createKnowledgeSessionUiState(true))
    }
    sessionSelectionVersion++
    draftMode.value = true
    selectedSessionId.value = ''
  }

  async function renameSession(session: KnowledgeSession, newTitle: string, notify = true): Promise<boolean> {
    if (!projectId.value || !newTitle.trim()) return false
    const targetProjectId = projectId.value
    const generation = projectGeneration
    try {
      const result = await knowledgeApi.renameSession(targetProjectId, session.id, newTitle.trim())
      if (!isCurrentProject(targetProjectId, generation)) return false
      // 更新本地会话列表
      const index = sessions.value.findIndex(s => s.id === session.id)
      if (index !== -1) {
        sessions.value[index] = { ...sessions.value[index], ...result.data, title: newTitle.trim() }
      }
      // 如果是当前选中的会话，也更新详情
      if (detail.value && detail.value.session.id === session.id) {
        detail.value = { ...detail.value, session: { ...detail.value.session, ...result.data, title: newTitle.trim() } }
      }
      if (notify) ElMessage.success('会话已重命名')
      return true
    } catch (error) {
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '问答会话重命名')
      }
      return false
    }
  }

  function startEditSession(session: KnowledgeSession): void {
    editingSessionId.value = session.id
    editingSessionTitle.value = session.title
  }

  function cancelEditSession(): void {
    editingSessionId.value = ''
    editingSessionTitle.value = ''
  }

  async function saveSessionTitle(session: KnowledgeSession): Promise<void> {
    if (editingSessionTitle.value.trim()) {
      await renameSession(session, editingSessionTitle.value)
    }
    cancelEditSession()
  }

  async function removeSession(session: KnowledgeSession): Promise<void> {
    if (deletingId.value || sessionUiStates.get(session.id)?.submitting || !projectId.value) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    const deletingCurrent = session.id === selectedSessionId.value
    const previousSelectedId = selectedSessionId.value
    try {
      await ElMessageBox.confirm(
        `删除会话“${session.title}”及其全部消息？此操作无法恢复。`,
        '删除问答会话',
        { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
      )
      if (!isCurrentProject(targetProjectId, generation)) return
      deletingId.value = session.id
      await knowledgeApi.deleteSession(targetProjectId, session.id)
      if (!isCurrentProject(targetProjectId, generation)) return
      sessionUiStates.get(session.id)?.abortController?.abort()
      sessionUiStates.delete(session.id)
      const refreshed = await loadSessions(targetProjectId, generation)
      if (!refreshed || !isCurrentProject(targetProjectId, generation)) return

      if (deletingCurrent) {
        const nextSession = refreshed[0]
        sessionSelectionVersion++
        selectedSessionId.value = nextSession?.id ?? ''
        draftMode.value = !nextSession
        if (nextSession) await loadDetail(nextSession.id, targetProjectId, generation)
      } else if (refreshed.some(item => item.id === previousSelectedId)) {
        selectedSessionId.value = previousSelectedId
      } else {
        const nextSession = refreshed[0]
        sessionSelectionVersion++
        selectedSessionId.value = nextSession?.id ?? ''
        draftMode.value = !nextSession
        if (nextSession) await loadDetail(nextSession.id, targetProjectId, generation)
      }
      if (isCurrentProject(targetProjectId, generation)) ElMessage.success('会话已删除')
    } catch (error) {
      if (error === 'cancel' || error === 'close') return
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '问答会话删除')
      }
    } finally {
      if (isCurrentProject(targetProjectId, generation)) deletingId.value = ''
    }
  }

  async function submitQuestion(): Promise<void> {
    const normalized = question.value.trim()
    if (!canSubmit.value || !normalized || !projectId.value || !selectedModelConfigId.value) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    const submissionState = getSessionUiState()
    const submissionKey = activeSessionKey.value
    const selectionVersionAtSubmit = sessionSelectionVersion
    const targetModelConfigId = selectedModelConfigId.value
    let targetSessionId = selectedSessionId.value
    let targetStateKey = submissionKey
    const createdFromDraft = !targetSessionId || draftMode.value
    const existingSession = sessions.value.find(session => session.id === targetSessionId)
    const shouldRenameExistingSession = !createdFromDraft
      && existingSession?.title === '新会话'
      && submissionState.detail?.messages.length === 0
    const knownMessageIds = new Set(submissionState.detail?.messages.map(message => message.id) ?? [])
    submissionState.lastQuestion = normalized
    submissionState.retryableLastQuestion = false
    submissionState.optimisticQuestion = normalized
    submissionState.question = ''
    submissionState.submitting = true
    submissionState.streamError = null

    // 初始化流式消息
    cancelPendingTokenFrame(targetStateKey)
    submissionState.tokenBuffer = ''
    submissionState.streamPinnedToBottom = true
    submissionState.hasNewContent = false
    submissionState.streamingMessage = {
      content: '',
      citations: [],
      done: false,
    }
    scrollMessagesToBottom(targetStateKey)

    const abortController = new AbortController()
    submissionState.abortController = abortController

    try {
      if (createdFromDraft) {
        const created = await knowledgeApi.createSession(targetProjectId, sessionTitleFromQuestion(normalized))
        if (!isCurrentProject(targetProjectId, generation)) return
        targetSessionId = created.data.id
        targetStateKey = targetSessionId
        sessionUiStates.set(targetStateKey, submissionState)
        if (sessionUiStates.get(DRAFT_SESSION_KEY) === submissionState) {
          sessionUiStates.delete(DRAFT_SESSION_KEY)
        }
        submissionState.detail = { session: created.data, messages: [] }
        sessions.value = [created.data, ...sessions.value.filter(item => item.id !== created.data.id)]
        if (sessionSelectionVersion === selectionVersionAtSubmit
          && !selectedSessionId.value
          && draftMode.value) {
          draftMode.value = false
          selectedSessionId.value = targetSessionId
        }
      }
      await knowledgeApi.askStream(
        targetProjectId, targetSessionId, normalized, submissionState.selectedDocumentIds, targetModelConfigId,
        {
          onToken: (text) => {
            if (!isCurrentProject(targetProjectId, generation) || !submissionState.streamingMessage) return
            submissionState.tokenBuffer += text
            if (typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
              if (submissionState.tokenFrameId === null) {
                submissionState.tokenFrameId = window.requestAnimationFrame(() => {
                  if (!isCurrentProject(targetProjectId, generation)) {
                    return
                  }
                  flushTokenBuffer(targetStateKey)
                })
              }
            } else {
              flushTokenBuffer(targetStateKey)
            }
          },
          onCitations: (citations) => {
            if (!isCurrentProject(targetProjectId, generation)) return
            flushTokenBuffer(targetStateKey)
            if (submissionState.streamingMessage) {
              submissionState.streamingMessage.citations = citations
              scrollMessagesToBottom(targetStateKey)
            }
          },
          onDone: (_messageId) => {
            // 仅刷新缓冲与标记流完成，暂不清空 streamingMessage：等持久化详情拉回后再无缝替换，避免“消失再弹出”闪烁
            flushTokenBuffer(targetStateKey)
            if (submissionState.streamingMessage) {
              submissionState.streamingMessage.done = true
            }
          },
        },
        abortController.signal,
      )

      if (!isCurrentProject(targetProjectId, generation)) return
      const loaded = await loadDetail(targetSessionId, targetProjectId, generation)
      if (loaded) {
        if (loaded.messages.some(message => message.role === 'USER' && message.content === normalized)) {
          submissionState.optimisticQuestion = ''
        }
        submissionState.streamingMessage = null
        scrollMessagesToBottom(targetStateKey)
      }
      await Promise.all([
        loadSessions(targetProjectId, generation),
      ])
      if (isCurrentProject(targetProjectId, generation)) {
        submissionState.streamingMessage = null
        submissionState.retryableLastQuestion = false
        scrollMessagesToBottom(targetStateKey)
      }

      if (shouldRenameExistingSession) {
        const currentSession = sessions.value.find(session => session.id === targetSessionId)
        if (currentSession) await renameSession(currentSession, sessionTitleFromQuestion(normalized), false)
      }
    } catch (error) {
      cancelPendingTokenFrame(targetStateKey)
      submissionState.tokenBuffer = ''
      submissionState.streamingMessage = null
      const wasAborted = error instanceof DOMException && error.name === 'AbortError'
      if (isCurrentProject(targetProjectId, generation)) {
        let detailRefreshSucceeded = !targetSessionId
        let persistedQuestion = false
        let persistedAnswer = false
        let refreshedDetail: KnowledgeSessionDetail | null = null
        if (targetSessionId) {
          try {
            refreshedDetail = await loadDetail(targetSessionId, targetProjectId, generation)
            detailRefreshSucceeded = Boolean(refreshedDetail)
            if (refreshedDetail) {
              const userMessage = refreshedDetail.messages.find(message =>
                message.role === 'USER'
                && message.content === normalized
                && !knownMessageIds.has(message.id))
              if (userMessage) {
                persistedQuestion = true
                submissionState.optimisticQuestion = ''
                const userIndex = refreshedDetail.messages.findIndex(message => message.id === userMessage.id)
                persistedAnswer = refreshedDetail.messages.slice(userIndex + 1).some(message => message.role === 'ASSISTANT')
              }
            }
          } catch {
            detailRefreshSucceeded = false
          }
        }

        if (createdFromDraft && targetSessionId && detailRefreshSucceeded && refreshedDetail?.messages.length === 0) {
          try {
            await knowledgeApi.deleteSession(targetProjectId, targetSessionId)
            if (isCurrentProject(targetProjectId, generation)) {
              sessions.value = sessions.value.filter(session => session.id !== targetSessionId)
              sessionUiStates.delete(targetSessionId)
              const existingDraftState = sessionUiStates.get(DRAFT_SESSION_KEY)
              if (!existingDraftState || existingDraftState === submissionState) {
                sessionUiStates.set(DRAFT_SESSION_KEY, submissionState)
              }
              submissionState.detail = null
              if (selectedSessionId.value === targetSessionId) {
                sessionSelectionVersion++
                selectedSessionId.value = ''
                draftMode.value = true
              }
            }
          } catch (cleanupError) {
            showApiError(cleanupError, '空问答会话清理')
          }
        }

        if (wasAborted) {
          submissionState.retryableLastQuestion = false
          submissionState.streamError = null
        } else if (persistedAnswer) {
          submissionState.streamError = null
          submissionState.optimisticQuestion = ''
          submissionState.lastQuestion = ''
          submissionState.retryableLastQuestion = false
          try {
            await loadSessions(targetProjectId, generation)
          } catch {
            // The persisted exchange remains visible even if the session rail cannot refresh.
          }
        } else if (persistedQuestion) {
          submissionState.streamError = {
            code: 'QUESTION_ALREADY_SAVED',
            message: '问题已保存，但回答状态未能确认。请刷新会话后再继续，避免重复提交。',
          }
          submissionState.retryableLastQuestion = false
        } else {
          // Retry is available only after a successful detail read confirms the question was not saved.
          submissionState.retryableLastQuestion = detailRefreshSucceeded
          submissionState.streamError = error instanceof KnowledgeStreamError
            ? { code: error.code, message: error.message }
            : { code: 'UNKNOWN', message: '知识问答暂时失败，请稍后重试' }
          if (submissionState.retryableLastQuestion) {
            showApiError(error instanceof KnowledgeStreamError ? new ApiContractError(error.message) : error, '知识问答')
          } else {
            submissionState.streamError = {
              code: 'QUESTION_SAVE_STATE_UNKNOWN',
              message: '暂时无法确认问题是否已保存，请刷新会话后再重试，避免重复提交。',
            }
          }
        }
      }
    } finally {
      cancelPendingTokenFrame(targetStateKey)
      submissionState.abortController = null
      if (isCurrentProject(targetProjectId, generation)) {
        submissionState.submitting = false
        if (submissionState.streamingMessage?.done) {
          submissionState.streamingMessage = null
        }
      }
    }
  }

  /** 关闭消息区的流式错误提示。 */
  function dismissStreamError(): void {
    streamError.value = null
    retryableLastQuestion.value = false
  }

  function cancelStream(): void {
    getSessionUiState().abortController?.abort()
  }

  function retryLastQuestion(): void {
    if (!canRetryLastQuestion.value) return
    question.value = lastQuestion.value
    streamError.value = null
    void submitQuestion()
  }

  function onQuestionKeydown(event: KeyboardEvent): void {
    submitComposerOnEnter(event, () => { void submitQuestion() })
  }

  function openCitation(citation: KnowledgeCitation): void {
    selectedCitation.value = citation
    citationDrawer.value = true
  }

  async function downloadCitation(): Promise<void> {
    if (!selectedCitation.value || !projectId.value) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    const citation = selectedCitation.value
    try {
      const result = await documentApi.downloadUrl(targetProjectId, citation.documentId)
      if (isCurrentProject(targetProjectId, generation)) window.location.assign(result.data.url)
    } catch (error) {
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '引用文档下载')
      }
    }
  }

  async function submitFeedback(messageId: string, helpful: boolean): Promise<void> {
    if (!projectId.value || feedbackSubmittingIds.value.includes(messageId)) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    feedbackSubmittingIds.value = [...feedbackSubmittingIds.value, messageId]
    try {
      const result = await knowledgeApi.submitFeedback(targetProjectId, messageId, helpful)
      if (!isCurrentProject(targetProjectId, generation)) return
      feedbackMap.value[messageId] = result.data
    } catch (error) {
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '问答反馈提交')
      }
    } finally {
      feedbackSubmittingIds.value = feedbackSubmittingIds.value.filter(id => id !== messageId)
    }
  }

  async function removeFeedback(messageId: string): Promise<void> {
    if (!projectId.value || feedbackSubmittingIds.value.includes(messageId)) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    feedbackSubmittingIds.value = [...feedbackSubmittingIds.value, messageId]
    try {
      const result = await knowledgeApi.removeFeedback(targetProjectId, messageId)
      if (!isCurrentProject(targetProjectId, generation)) return
      feedbackMap.value[messageId] = result.data
    } catch (error) {
      if (isCurrentProject(targetProjectId, generation)) {
        showApiError(error, '问答反馈撤销')
      }
    } finally {
      feedbackSubmittingIds.value = feedbackSubmittingIds.value.filter(id => id !== messageId)
    }
  }

  async function toggleFeedback(messageId: string, helpful: boolean): Promise<void> {
    if (feedbackMap.value[messageId]?.myFeedback === helpful) {
      await removeFeedback(messageId)
      return
    }
    await submitFeedback(messageId, helpful)
  }

  async function loadFeedbackForMessages(messages: Array<{ id: string }>): Promise<void> {
    if (!projectId.value || !messages.length) return
    const targetProjectId = projectId.value
    const generation = projectGeneration
    let firstError: unknown
    for (const msg of messages) {
      if (feedbackMap.value[msg.id]) continue
      try {
        const result = await knowledgeApi.getFeedback(targetProjectId, msg.id)
        if (!isCurrentProject(targetProjectId, generation)) return
        feedbackMap.value[msg.id] = result.data
      } catch (error) {
        firstError ??= error
      }
    }
    if (firstError && isCurrentProject(targetProjectId, generation)) {
      showApiError(firstError, '问答反馈加载')
    }
  }

  watch(projectId, (nextProjectId) => {
    const generation = ++projectGeneration
    resetProjectState()
    if (!nextProjectId) {
      loading.value = false
      return
    }
    void load(nextProjectId, generation)
  }, { immediate: true })

  onUnmounted(() => {
    active = false
    projectGeneration++
    cancelAllPendingTokenFrames()
    for (const state of sessionUiStates.values()) state.abortController?.abort()
  })

  function handoffToAgent(message?: KnowledgeMessage): void {
    if (!projectId.value) return
    const primaryDocId = message?.citations?.[0]?.documentId ?? selectedDocumentIds.value[0]
    const query: Record<string, string> = { handoff: 'knowledge' }
    if (primaryDocId) query.document = primaryDocId
    void router.push({ path: `/projects/${projectId.value}/agent`, query })
  }

  function clearFocusedDocument(): void {
    selectedDocumentIds.value = []
    clearDocumentQuery()
  }

  function toggleFocusedDocument(document: ProjectDocument): void {
    if (selectedDocumentIds.value.includes(document.id)) {
      selectedDocumentIds.value = selectedDocumentIds.value.filter(id => id !== document.id)
      if (route.query.document === document.id) clearDocumentQuery()
      return
    }
    if (selectedDocumentIds.value.length < 20) {
      selectedDocumentIds.value = [...selectedDocumentIds.value, document.id]
    }
  }

  function removeFocusedDocument(id: string): void {
    selectedDocumentIds.value = selectedDocumentIds.value.filter(documentId => documentId !== id)
    if (route.query.document === id) clearDocumentQuery()
  }

  function clearDocumentQuery(): void {
    const next = { ...route.query }
    delete next.document
    void router.replace({ query: next })
  }

  return {
    projectId, project, sessions, detail, documents, draftMode,
    selectedSessionId, selectedDocumentIds, question, optimisticQuestion,
    selectedModelConfigId, modelSelectorDisabled,
    loading, creating, submitting, deletingId,
    citationDrawer, selectedCitation,
    messageArea: messageArea as Ref<HTMLElement | null>,
    editingSessionId, editingSessionTitle, streamingMessage, streamError,
    feedbackMap, feedbackSubmittingIds,
    readyDocuments, focusedDocument, focusedDocuments, questionLength, canSubmit, hasNewContent, canRetryLastQuestion,
    selectSession, createSession, startEditSession, cancelEditSession, saveSessionTitle,
    renameSession, removeSession, submitQuestion, retryLastQuestion, cancelStream, dismissStreamError, onQuestionKeydown, onMessageAreaScroll, scrollToBottom,
    openCitation, downloadCitation, handoffToAgent, clearFocusedDocument,
    toggleFocusedDocument, removeFocusedDocument,
    removeFeedback, toggleFeedback,
  }
}
