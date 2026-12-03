<script setup lang="ts">
import { computed, ref } from 'vue'
import { ArrowUp, Close, Expand, Search, VideoPause } from '@element-plus/icons-vue'
import { useRouter } from 'vue-router'
import ToolWorkspaceHeader from '../../shared/ToolWorkspaceHeader.vue'
import SessionRail, { type SessionRailItem } from '../../shared/SessionRail.vue'
import AiModelSelector from '../ai/AiModelSelector.vue'
import { useKnowledgeView } from './use-knowledge-view'
import { formatTime, markdown, similarity } from './knowledge-render'
import { isFeedbackEligible } from './knowledge-feedback'

const {
  projectId, sessions, detail,
  selectedSessionId, selectedDocumentIds, question, selectedModelConfigId, modelSelectorDisabled,
  loading, submitting,
  citationDrawer, selectedCitation,
  messageArea, streamingMessage, streamError,
  feedbackMap, feedbackSubmittingIds,
  readyDocuments, focusedDocuments, optimisticQuestion, hasNewContent, questionLength, canSubmit, canRetryLastQuestion,
  selectSession, createSession,
  renameSession, removeSession, submitQuestion, retryLastQuestion, cancelStream, dismissStreamError, onQuestionKeydown, onMessageAreaScroll,
  openCitation, downloadCitation, handoffToAgent, removeFocusedDocument, toggleFocusedDocument,
  removeFeedback, toggleFeedback, scrollToBottom,
  draftMode,
} = useKnowledgeView()
const router = useRouter()
const showSessions = ref(true)
const showDocumentMenu = ref(false)
const documentPicker = ref<HTMLElement | null>(null)
const sessionRailItems = computed<SessionRailItem[]>(() => sessions.value.map(session => ({
  id: session.id,
  title: session.title,
  updatedAt: session.updatedAt,
  timeLabel: formatSessionTime(session.updatedAt),
  canManage: true,
})))
const optimisticQuestionIsPersisted = computed(() => Boolean(optimisticQuestion.value
  && detail.value?.messages.some(message => message.role === 'USER' && message.content === optimisticQuestion.value)))

function formatSessionTime(value: string): string {
  const date = new Date(value)
  if (!Number.isFinite(date.getTime())) return '时间未知'
  const now = new Date()
  return date.toDateString() === now.toDateString()
    ? date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
    : date.toLocaleDateString('zh-CN', { month: 'numeric', day: 'numeric' })
}

function chooseFocusedDocument(document: (typeof readyDocuments.value)[number]): void {
  toggleFocusedDocument(document)
  showDocumentMenu.value = false
}

function closeDocumentMenu(event: PointerEvent): void {
  if (!showDocumentMenu.value) return
  if (event.target instanceof Node && documentPicker.value?.contains(event.target)) return
  showDocumentMenu.value = false
}

async function renameSessionFromRail(item: SessionRailItem, title: string): Promise<boolean> {
  const session = sessions.value.find(candidate => candidate.id === item.id)
  return session ? renameSession(session, title) : false
}

function removeSessionFromRail(item: SessionRailItem): void {
  const session = sessions.value.find(candidate => candidate.id === item.id)
  if (session) void removeSession(session)
}
</script>

<template>
  <main class="workspace-page knowledge-page" @pointerdown.capture="closeDocumentMenu">
    <ToolWorkspaceHeader title="知识问答" subtitle="基于项目资料检索，回答附带可追溯引用">
      <template #actions>
        <span class="retrieval-pill">
          {{ selectedDocumentIds.length ? `已聚焦 ${selectedDocumentIds.length} 份文档` : `全项目检索 · 已就绪 ${readyDocuments.length} 份文档` }}
        </span>
      </template>
    </ToolWorkspaceHeader>

    <section class="knowledge-layout" :class="{ 'hide-sessions': !showSessions }">
      <SessionRail
        v-if="showSessions"
        class="session-panel"
        title="我的会话"
        :count-label="`${sessions.length} 个会话`"
        :items="sessionRailItems"
        :active-id="selectedSessionId"
        :loading="loading"
        :on-rename="renameSessionFromRail"
        :on-delete="removeSessionFromRail"
        empty-title="还没有问答会话"
        empty-description="直接输入首个问题，会自动创建会话"
        data-test="knowledge-session-rail"
        @select="selectSession"
        @create="createSession"
        @toggle="showSessions = false"
      />

      <section class="conversation-panel">
        <div v-if="loading && !detail && !draftMode" class="knowledge-conversation-skeleton" data-test="knowledge-conversation-loading" role="status">
          <span class="loading-line wide" /><span class="loading-line medium" /><span class="loading-line short" />
          <span>{{ selectedSessionId ? '正在恢复问答…' : '正在加载问答会话…' }}</span>
        </div>
        <template v-if="detail || draftMode">
          <header class="conversation-head">
            <button v-if="!showSessions" class="icon-button subtle" type="button" aria-label="展开会话" title="展开会话" data-test="knowledge-sessions-toggle" @click="showSessions = true">
              <el-icon><Expand /></el-icon>
            </button>
            <strong class="conversation-title">{{ detail?.session.title ?? '新会话' }}</strong>
            <span class="head-spacer" />
            <span class="retrieval-state">{{ selectedDocumentIds.length ? `聚焦 ${selectedDocumentIds.length} 份文档` : (draftMode ? '本地草稿' : '全项目检索') }}</span>
          </header>

          <div class="messages-wrap">
            <div ref="messageArea" class="messages" aria-live="polite" @scroll="onMessageAreaScroll">
              <div class="messages-content" data-test="knowledge-message-content">
            <section
              v-if="!detail?.messages.length && !optimisticQuestion && !streamingMessage && !streamError"
              class="knowledge-start"
            >
              <div class="knowledge-empty-mark" aria-hidden="true"><el-icon><Search /></el-icon></div>
              <h2>从项目资料开始提问</h2>
              <p>{{ selectedDocumentIds.length ? '本次问题会聚焦所选资料。' : '默认检索整个项目的已就绪文档；也可以用 @ 聚焦单篇资料。' }}</p>
              <p v-if="draftMode" class="empty-note">首条问题发送后会自动创建并命名会话。</p>
              <p v-if="!readyDocuments.length" class="empty-note">还没有已就绪文档；先到项目文档上传并处理资料。</p>
              <el-button v-if="!readyDocuments.length" class="knowledge-documents-button" text type="primary" @click="router.push(`/projects/${projectId}/documents`)">
                前往项目文档
              </el-button>
            </section>
            <article v-if="optimisticQuestion && !optimisticQuestionIsPersisted" class="message user" data-test="knowledge-optimistic-question">
              <div class="user-content">{{ optimisticQuestion }}</div>
            </article>
            <article
              v-for="message in detail?.messages ?? []"
              :key="message.id"
              class="message"
              :class="message.role.toLowerCase()"
            >
              <div v-if="message.role === 'USER'" class="user-content">{{ message.content }}</div>
              <template v-else>
                <div class="answer-body markdown-content" v-html="markdown(message.content)" />
                <div v-if="message.insufficientEvidence" class="knowledge-note">
                  以上回答基于有限的项目资料，可能不够完整
                </div>
                <div v-if="message.citations?.length" class="citation-list">
                  <button
                    v-for="citation in message.citations"
                    :key="`${message.id}-${citation.rank}`"
                    class="citation-card"
                    type="button"
                    @click="openCitation(citation)"
                  >
                    <strong>[S{{ citation.rank }}] {{ citation.filename }}</strong>
                    <span>{{ citation.heading || '未标注标题' }}</span>
                    <small v-if="citation.pageNumber">第 {{ citation.pageNumber }} 页 · </small>
                    <small>相似度 {{ similarity(citation.similarity) }}</small>
                    <p>{{ citation.quote }}</p>
                  </button>
                </div>
                <div v-if="isFeedbackEligible(message)" class="feedback-bar">
                  <el-button
                    size="small"
                    :type="feedbackMap[message.id]?.myFeedback === true ? 'success' : 'default'"
                    :loading="feedbackSubmittingIds.includes(message.id)"
                    :disabled="feedbackSubmittingIds.includes(message.id)"
                    aria-label="这个回答有用"
                    @click="toggleFeedback(message.id, true)"
                  >
                    有用 {{ feedbackMap[message.id]?.helpfulCount ? `(${feedbackMap[message.id].helpfulCount})` : '' }}
                  </el-button>
                  <el-button
                    size="small"
                    :type="feedbackMap[message.id]?.myFeedback === false ? 'danger' : 'default'"
                    :disabled="feedbackSubmittingIds.includes(message.id)"
                    aria-label="这个回答无用"
                    @click="toggleFeedback(message.id, false)"
                  >
                    无用 {{ feedbackMap[message.id]?.unhelpfulCount ? `(${feedbackMap[message.id].unhelpfulCount})` : '' }}
                  </el-button>
                  <el-button
                    v-if="feedbackMap[message.id]?.myFeedback !== null"
                    size="small"
                    text
                    @click="removeFeedback(message.id)"
                  >
                    撤销
                  </el-button>
                  <el-button
                    v-if="message.citations?.length || selectedDocumentIds.length"
                    size="small"
                    text
                    type="primary"
                    data-test="knowledge-handoff-agent"
                    @click="handoffToAgent(message)"
                  >
                    交给 Agent 推进
                  </el-button>
                </div>
                <div class="message-model">
                  <span>{{ formatTime(message.createdAt) }}</span>
                  <span v-if="message.model">{{ message.model }}</span>
                </div>
              </template>
            </article>

            <!-- 流式消息 -->
            <article
              v-if="streamingMessage"
              class="message assistant"
            >
              <div class="answer-body">
                <div class="markdown-content" v-html="markdown(streamingMessage.content)" />
                <span v-if="!streamingMessage.done" class="stream-cursor" aria-hidden="true" />
              </div>
              <div v-if="streamingMessage.citations.length" class="citation-list">
                <button
                  v-for="citation in streamingMessage.citations"
                  :key="`streaming-${citation.rank}`"
                  class="citation-card"
                  type="button"
                  @click="openCitation(citation)"
                >
                  <strong>[S{{ citation.rank }}] {{ citation.filename }}</strong>
                  <span>{{ citation.heading || '未标注标题' }}</span>
                  <small v-if="citation.pageNumber">第 {{ citation.pageNumber }} 页 · </small>
                  <small>相似度 {{ similarity(citation.similarity) }}</small>
                  <p>{{ citation.quote }}</p>
                </button>
              </div>
              <div class="streaming-state">{{ streamingMessage.done ? '整理完成...' : '正在回答...' }}</div>
            </article>

            <!-- 流式失败：错误必须留在消息区，不允许提交后只看到空白 -->
            <article v-if="streamError" class="message assistant stream-failure" role="alert">
              <div class="stream-failure__body">
                <strong>回答失败</strong>
                <p>{{ streamError.message }}</p>
              <small v-if="canRetryLastQuestion">已确认问题未保存，可以安全重试。</small>
              <small v-else>请先刷新会话确认状态，避免重复提交问题。</small>
              </div>
              <el-button v-if="canRetryLastQuestion" size="small" type="primary" text data-test="knowledge-retry" @click="retryLastQuestion">重试本题</el-button>
              <el-button size="small" text @click="dismissStreamError">关闭</el-button>
            </article>
              </div>
            </div>
            <button v-if="hasNewContent" class="new-content-pill" type="button" data-test="knowledge-new-content" @click="scrollToBottom">
              查看新内容 ↓
            </button>
          </div>

          <form class="knowledge-composer" @submit.prevent="submitQuestion">
            <div v-if="focusedDocuments.length" class="knowledge-focus-chips">
              <span v-for="document in focusedDocuments" :key="document.id" class="knowledge-focus-chip">
                @ {{ document.displayName }}
                <button type="button" :aria-label="`移除聚焦文档 ${document.displayName}`" @click="removeFocusedDocument(document.id)">
                  <el-icon><Close /></el-icon>
                </button>
              </span>
            </div>
            <div class="knowledge-input-card">
              <textarea
                id="knowledge-question"
                v-model="question"
                class="knowledge-textarea"
                maxlength="2000"
                :placeholder="focusedDocuments.length ? '针对聚焦文档提问…' : '向全项目资料提问…'"
                @keydown="onQuestionKeydown"
              />
              <div class="knowledge-composer-toolbar">
                <div class="knowledge-composer-tools">
                  <div ref="documentPicker" class="popover-anchor">
                    <button
                      class="tool-button"
                      type="button"
                      aria-label="聚焦项目文档"
                      :aria-expanded="showDocumentMenu"
                      title="聚焦项目文档"
                      data-test="knowledge-focus-trigger"
                      @click="showDocumentMenu = !showDocumentMenu"
                    >
                      @
                    </button>
                    <div v-if="showDocumentMenu" class="mini-popover document-menu" role="menu">
                      <p class="popover-heading">选择检索文档</p>
                      <p class="popover-note">不选择时会搜索整个项目</p>
                      <button
                        v-for="document in readyDocuments"
                        :key="document.id"
                        type="button"
                        role="menuitemcheckbox"
                        :aria-checked="selectedDocumentIds.includes(document.id)"
                        :class="{ selected: selectedDocumentIds.includes(document.id) }"
                        @click="chooseFocusedDocument(document)"
                      >
                        <strong>{{ document.displayName }}</strong>
                        <span>{{ selectedDocumentIds.includes(document.id) ? '已聚焦' : '聚焦此文档' }}</span>
                      </button>
                      <p v-if="!readyDocuments.length" class="popover-note">还没有已就绪文档</p>
                    </div>
                  </div>
                  <span class="composer-hint">
                    {{ focusedDocuments.length ? `聚焦 ${focusedDocuments.length} 份文档` : '全项目检索' }} · Enter 发送，Shift+Enter 换行 · {{ questionLength }}/2000
                  </span>
                </div>
                <div class="composer-send">
                  <AiModelSelector
                    v-model="selectedModelConfigId"
                    inline
                    :prefer-stored-selection="!selectedSessionId"
                    :disabled="modelSelectorDisabled"
                    :disabled-reason="modelSelectorDisabled ? '当前回答生成中，结束后可切换模型' : ''"
                    aria-label="选择知识问答模型"
                    placeholder="选择问答模型"
                    data-test="knowledge-model-selector"
                  />
                  <button v-if="streamingMessage" class="send-button stop-action" type="button" aria-label="停止回答" title="停止回答" @click.prevent="cancelStream">
                    <el-icon><VideoPause /></el-icon>
                  </button>
                  <button v-else class="send-button" type="submit" aria-label="提交问题" title="提交问题" :disabled="!canSubmit">
                    <span v-if="submitting" class="knowledge-spinner" />
                    <el-icon v-else><ArrowUp /></el-icon>
                  </button>
                </div>
              </div>
            </div>
          </form>
        </template>
        <section v-else-if="!loading" class="knowledge-empty" data-test="knowledge-empty">
          <div class="knowledge-empty-mark" aria-hidden="true"><el-icon><Search /></el-icon></div>
          <h2>{{ sessions.length ? '选择一段问答继续' : '向项目资料提问' }}</h2>
          <p v-if="readyDocuments.length">
            {{ selectedDocumentIds.length ? `本次问题会聚焦 ${selectedDocumentIds.length} 份所选资料。` : `默认检索 ${readyDocuments.length} 份已就绪文档，也可以从文档页聚焦单篇。` }}
          </p>
          <template v-else>
            <p>默认检索整个项目的已就绪文档，也可以从文档页聚焦单篇。</p>
            <p class="empty-note">还没有已就绪文档；先从“项目文档”上传并处理资料。</p>
          </template>
          <div class="knowledge-empty-actions">
            <el-button
              v-if="!readyDocuments.length"
              class="knowledge-documents-button"
              type="primary"
              @click="router.push(`/projects/${projectId}/documents`)"
            >
              前往项目文档
            </el-button>
          </div>
        </section>
      </section>
    </section>

    <el-drawer v-model="citationDrawer" title="引用来源" size="480px">
      <template v-if="selectedCitation">
        <dl class="citation-detail">
          <dt>来源编号</dt><dd>[S{{ selectedCitation.rank }}]</dd>
          <dt>文件名</dt><dd>{{ selectedCitation.filename }}</dd>
          <dt>标题</dt><dd>{{ selectedCitation.heading || '未标注标题' }}</dd>
          <dt v-if="selectedCitation.pageNumber">页码</dt><dd v-if="selectedCitation.pageNumber">第 {{ selectedCitation.pageNumber }} 页</dd>
          <dt>相似度</dt><dd>{{ similarity(selectedCitation.similarity) }}</dd>
          <dt>引用内容</dt><dd class="quote">{{ selectedCitation.quote }}</dd>
        </dl>
        <el-button type="primary" @click="downloadCitation">下载原文</el-button>
      </template>
    </el-drawer>
  </main>
</template>

<style scoped>
.knowledge-page {
  display: flex;
  width: 100%;
  max-width: none;
  height: 100dvh;
  min-height: 0;
  margin: 0;
  padding: 16px 24px 18px;
  flex-direction: column;
  gap: 12px;
  overflow: hidden;
  box-sizing: border-box;
  color: var(--color-text);
  background: var(--color-page);
}
.knowledge-page :deep(.tool-workspace-header) {
  min-height: 58px;
  flex: none;
  padding: 12px 18px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}
.knowledge-page :deep(.tool-workspace-copy strong) { font-size: 18px; }
.knowledge-page :deep(.tool-workspace-copy small) { font-size: 13.5px; }
.retrieval-pill {
  display: inline-flex;
  align-items: center;
  min-height: 27px;
  padding: 4px 10px;
  border: 1px solid var(--color-primary-soft);
  border-radius: 999px;
  background: var(--color-primary-soft);
  color: var(--color-primary);
  font-size: 11.5px;
  white-space: nowrap;
}
.knowledge-layout {
  display: grid;
  min-height: 0;
  flex: 1;
  grid-template-columns: 240px minmax(0, 1fr);
  overflow: hidden;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
  box-shadow: var(--shadow-card);
}
.knowledge-layout.hide-sessions { grid-template-columns: minmax(0, 1fr); }
.session-panel {
  display: flex;
  min-width: 0;
  min-height: 0;
  padding: 12px 10px;
  flex-direction: column;
  overflow: hidden;
  border-right: 1px solid var(--color-border);
  background: var(--color-surface-raised);
}
.rail-head {
  display: flex;
  min-height: 56px;
  padding: 4px 4px 10px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.rail-head > div { display: grid; min-width: 0; gap: 3px; }
.rail-head strong { color: var(--color-text); font-size: 13px; font-weight: 650; }
.rail-head small { color: var(--color-text-muted); font-size: 11.5px; }
.icon-button {
  display: inline-grid;
  width: 30px;
  height: 30px;
  padding: 0;
  flex: none;
  place-items: center;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  background: transparent;
  color: var(--color-text-secondary);
  cursor: pointer;
  font-size: 16px;
}
.icon-button.subtle { width: 27px; height: 27px; }
.icon-button:hover { border-color: var(--color-border); background: var(--color-surface-raised); color: var(--color-text); }
.new-session {
  display: flex;
  width: 100%;
  min-height: 36px;
  padding: 6px 10px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface);
  color: var(--color-text);
  cursor: pointer;
  font: inherit;
  font-size: 12.5px;
  transition: border-color 160ms ease-out, color 160ms ease-out, background 160ms ease-out;
}
.new-session:hover { border-color: var(--color-primary-soft); background: var(--color-surface-raised); color: var(--color-primary); }
.new-session:disabled { cursor: not-allowed; opacity: .55; }
.session-groups { min-height: 0; flex: 1; padding: 8px 0; overflow-y: auto; }
.session-group + .session-group { margin-top: 6px; }
.session-group-label { margin: 8px 8px 4px; color: var(--color-text-muted); font-size: 11px; letter-spacing: .03em; }
.session-row {
  display: flex;
  min-width: 0;
  padding: 2px;
  align-items: center;
  gap: 2px;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  transition: background 150ms ease-out, border-color 150ms ease-out;
}
.session-row:hover, .session-row:focus-within { border-color: var(--color-border); background: var(--color-surface); }
.session-row.active { border-color: var(--color-primary-soft); background: var(--color-primary-soft); }
.session {
  display: grid;
  min-width: 0;
  min-height: 42px;
  padding: 6px 8px;
  flex: 1;
  align-content: center;
  gap: 3px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--color-text);
  cursor: pointer;
  text-align: left;
}
.session-title { overflow: hidden; color: var(--color-text); font-size: 12.5px; font-weight: 550; text-overflow: ellipsis; white-space: nowrap; }
.session-meta { color: var(--color-text-muted); font-size: 11px; }
.session-edit { display: grid; min-width: 0; padding: 4px; flex: 1; gap: 5px; }
.session-edit-actions { display: flex; justify-content: flex-end; gap: 5px; }
.session-edit-actions button { padding: 3px 7px; border: 1px solid var(--color-border); border-radius: 7px; background: var(--color-surface-raised); color: var(--color-text-secondary); cursor: pointer; font: inherit; font-size: 11px; }
.session-edit-actions button:first-child { border-color: var(--color-primary-soft); background: var(--color-primary-soft); color: var(--color-primary); }
.session-overflow { flex: none; }
.overflow-trigger {
  display: inline-grid;
  width: 28px;
  height: 28px;
  padding: 0;
  place-items: center;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--color-text-muted);
  cursor: pointer;
  opacity: 0;
  transition: opacity 150ms ease-out, background 150ms ease-out, color 150ms ease-out;
}
.session-row:hover .overflow-trigger, .session-row:focus-within .overflow-trigger { opacity: 1; }
.overflow-trigger:hover { background: var(--color-surface-raised); color: var(--color-text); }
.session-empty { display: grid; min-height: 120px; padding: 16px; align-content: center; justify-items: center; gap: 6px; text-align: center; }
.session-empty strong { color: var(--color-text-secondary); font-size: 12.5px; font-weight: 600; }
.session-empty p { margin: 0; color: var(--color-text-muted); font-size: 11.5px; line-height: 1.5; }
.session-skeleton { display: grid; gap: 10px; padding: 12px 8px; }
.session-skeleton span, .knowledge-conversation-skeleton .loading-line {
  display: block;
  height: 14px;
  border-radius: 999px;
  background: linear-gradient(90deg, var(--color-surface-raised), var(--color-border), var(--color-surface-raised));
  background-size: 200% 100%;
  animation: knowledge-loading 1.4s ease-in-out infinite;
}
.session-skeleton span:nth-child(2) { width: 78%; }
.session-skeleton span:nth-child(3) { width: 58%; }
.conversation-panel { display: flex; min-width: 0; min-height: 0; flex-direction: column; overflow: hidden; background: var(--color-surface); }
.conversation-head {
  display: flex;
  min-height: 48px;
  padding: 8px 18px;
  flex: none;
  align-items: center;
  gap: 8px;
  border-bottom: 1px solid var(--color-border);
  background: var(--color-surface);
}
.conversation-title { overflow: hidden; color: var(--color-text); font-size: 13px; font-weight: 650; text-overflow: ellipsis; white-space: nowrap; }
.head-spacer { flex: 1; }
.retrieval-state { flex: none; color: var(--color-text-muted); font-size: 11.5px; }
.knowledge-conversation-skeleton { display: grid; width: min(100%, 720px); padding: 28px; margin: auto; align-content: center; justify-items: start; gap: 12px; color: var(--color-text-muted); font-size: 13px; }
.knowledge-conversation-skeleton .loading-line { width: 100%; height: 18px; }
.knowledge-conversation-skeleton .loading-line.wide { width: 88%; }
.knowledge-conversation-skeleton .loading-line.medium { width: 64%; }
.knowledge-conversation-skeleton .loading-line.short { width: 42%; }
.messages-wrap { position: relative; display: flex; min-height: 0; flex: 1; overflow: hidden; }
.messages {
  width: 100%;
  max-width: none;
  min-height: 0;
  padding: 18px 22px 24px;
  flex: 1;
  overflow-x: hidden;
  overflow-y: auto;
  box-sizing: border-box;
  scrollbar-width: thin;
  scrollbar-color: var(--color-border-strong) transparent;
}
.messages-content { display: flex; width: min(100%, 1040px); min-height: 100%; margin: 0 auto; flex-direction: column; gap: 14px; }
.knowledge-start, .knowledge-empty {
  display: grid;
  width: min(100%, 760px);
  min-height: 100%;
  margin: 0 auto;
  padding: 24px 20px;
  flex: 1;
  align-content: center;
  justify-items: center;
  gap: 8px;
  box-sizing: border-box;
  text-align: center;
}
.knowledge-empty-mark { display: grid; width: 42px; height: 42px; place-items: center; border-radius: var(--radius-surface); background: var(--color-primary-soft); color: var(--color-primary); font-size: 18px; }
.knowledge-start h2, .knowledge-empty h2 { margin: 0; color: var(--color-text); font-size: 18px; line-height: 1.35; }
.knowledge-start p, .knowledge-empty p { max-width: 56ch; margin: 0; color: var(--color-text-secondary); font-size: 13px; line-height: 1.65; }
.knowledge-start .empty-note, .knowledge-empty .empty-note { color: var(--color-text-muted); font-size: 12px; }
.message { width: fit-content; max-width: min(780px, 92%); padding: 11px 14px; border-radius: var(--radius-surface); }
.message.user { align-self: flex-end; border: 1px solid var(--color-border-strong); background: var(--color-primary-soft); color: var(--color-text); }
.message.assistant { width: 100%; padding: 16px 20px; align-self: stretch; border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface-raised); box-shadow: var(--shadow-card); }
.message.assistant.stream-failure { display: flex; align-items: flex-start; gap: 10px; border-color: var(--color-danger-border); background: var(--color-danger-soft); }
.stream-failure__body { min-width: 0; flex: 1; }
.stream-failure__body strong { display: block; margin-bottom: 4px; color: var(--color-danger); font-size: 13px; }
.stream-failure__body p { margin: 0 0 4px; color: var(--color-text); font-size: 13px; line-height: 1.55; }
.stream-failure__body small { color: var(--color-text-secondary); font-size: 11.5px; }
.user-content { margin: 0; white-space: pre-wrap; line-height: 1.65; }
.answer-body { max-width: 100%; color: var(--color-text); font-size: 14px; line-height: 1.78; overflow-wrap: anywhere; }
.markdown-content :deep(pre) { overflow-x: auto; padding: 12px; border-radius: var(--radius-control); background: var(--color-text); color: var(--color-surface-raised); }
.markdown-content :deep(code) { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; }
.stream-cursor { display: inline-block; width: 2px; height: 1em; margin-left: 2px; vertical-align: text-bottom; background: var(--color-primary); animation: stream-pulse 1.1s ease-in-out infinite; }
@keyframes stream-pulse { 0%, 100% { opacity: 1; } 50% { opacity: .35; } }
.citation-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(220px, 100%), 1fr)); gap: 8px; margin-top: 12px; }
.citation-card {
  display: grid;
  min-width: 0;
  padding: 10px;
  align-content: start;
  gap: 5px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface);
  color: var(--color-text);
  cursor: pointer;
  text-align: left;
  overflow-wrap: anywhere;
  transition: border-color 150ms ease-out, background 150ms ease-out;
}
.citation-card:hover { border-color: var(--color-primary); background: var(--color-surface-raised); }
.citation-card span, .citation-card small { color: var(--color-text-secondary); font-size: 11.5px; }
.citation-card p { display: -webkit-box; margin: 2px 0 0; overflow: hidden; -webkit-box-orient: vertical; -webkit-line-clamp: 3; color: var(--color-text-secondary); font-size: 12px; line-height: 1.5; }
.knowledge-note { width: fit-content; max-width: 100%; margin-top: 10px; padding: 7px 11px; border: 1px solid var(--color-border); border-radius: var(--radius-control); background: var(--color-surface); color: var(--color-text-secondary); font-size: 12.5px; line-height: 1.55; }
.feedback-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-top: 10px; }
.message-model { display: flex; margin-top: 12px; padding-top: 8px; align-items: baseline; gap: 10px; border-top: 1px solid var(--color-border); color: var(--color-text-muted); font-size: 11.5px; overflow-wrap: anywhere; }
.streaming-state { margin-top: 10px; color: var(--color-text-muted); font-size: 11.5px; }
.new-content-pill {
  position: absolute;
  bottom: 18px;
  left: 50%;
  z-index: 2;
  padding: 7px 13px;
  transform: translateX(-50%);
  border: 1px solid var(--color-primary-soft);
  border-radius: 999px;
  background: var(--color-surface-raised);
  box-shadow: var(--shadow-raised);
  color: var(--color-primary);
  cursor: pointer;
  font: inherit;
  font-size: 12px;
}
.knowledge-composer { width: 100%; padding: 10px 24px 14px; flex: none; border-top: 1px solid var(--color-border); background: var(--color-surface); }
.knowledge-focus-chips { display: flex; width: min(100%, 1040px); margin: 0 auto 7px; flex-wrap: wrap; gap: 6px; }
.knowledge-focus-chip { display: inline-flex; max-width: 100%; min-height: 24px; padding: 3px 8px; align-items: center; gap: 5px; border: 1px solid var(--color-primary-soft); border-radius: 999px; background: var(--color-primary-soft); color: var(--color-primary); font-size: 11.5px; }
.knowledge-focus-chip button { display: inline-grid; width: 18px; height: 18px; padding: 0; place-items: center; border: 0; border-radius: 50%; background: transparent; color: inherit; cursor: pointer; }
.knowledge-focus-chip button:hover { background: var(--color-surface); }
.knowledge-input-card { width: min(100%, 1040px); margin: 0 auto; overflow: visible; border: 1px solid var(--color-border); border-radius: var(--radius-dialog); background: var(--color-surface); box-shadow: none; }
.knowledge-input-card:focus-within { border-color: var(--color-border); box-shadow: none; }
.knowledge-textarea { display: block; width: 100%; height: 84px; min-height: 84px; max-height: 84px; padding: 13px 15px 4px; resize: none; border: 0; outline: none; background: transparent; color: var(--color-text); font: inherit; font-size: 14px; line-height: 1.55; box-sizing: border-box; }
.knowledge-page .knowledge-textarea:focus-visible { outline: none; }
.knowledge-textarea::placeholder { color: var(--color-text-secondary); opacity: 1; }
.knowledge-composer-toolbar { display: flex; min-height: 46px; padding: 6px 10px; align-items: center; justify-content: space-between; gap: 10px; border-top: 1px solid var(--color-border); }
.knowledge-composer-tools { display: flex; min-width: 0; align-items: center; gap: 5px; }
.popover-anchor { position: relative; flex: none; }
.tool-button { display: inline-grid; width: 30px; height: 30px; padding: 0; place-items: center; border: 1px solid transparent; border-radius: 8px; background: transparent; color: var(--color-text-secondary); cursor: pointer; font: inherit; font-size: 14px; font-weight: 700; }
.tool-button:hover, .tool-button[aria-expanded='true'] { border-color: var(--color-border); background: var(--color-surface); color: var(--color-primary); }
.composer-hint { overflow: hidden; margin-left: 3px; color: var(--color-text-muted); font-size: 11px; text-overflow: ellipsis; white-space: nowrap; }
.mini-popover { position: absolute; bottom: 38px; left: 0; z-index: 30; width: min(360px, calc(100vw - 32px)); max-height: min(320px, 48vh); padding: 7px; overflow: auto; border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface); box-shadow: var(--shadow-raised); }
.popover-heading { margin: 3px 8px 2px; color: var(--color-text); font-size: 12.5px; font-weight: 650; }
.popover-note { margin: 0 8px 5px; color: var(--color-text-secondary); font-size: 11.5px; line-height: 1.5; }
.mini-popover button { display: flex; width: 100%; padding: 8px 9px; align-items: center; justify-content: space-between; gap: 12px; border: 0; border-radius: 8px; background: transparent; color: var(--color-text); cursor: pointer; text-align: left; }
.mini-popover button:hover, .mini-popover button.selected { background: var(--color-primary-soft); }
.mini-popover button strong { min-width: 0; overflow: hidden; font-size: 12px; font-weight: 550; text-overflow: ellipsis; white-space: nowrap; }
.mini-popover button span { flex: none; color: var(--color-text-secondary); font-size: 11px; }
.composer-send { display: flex; flex: none; align-items: center; gap: 6px; min-width: 0; }
.send-button { display: inline-grid; width: 36px; height: 36px; padding: 0; place-items: center; border: 0; border-radius: 50%; background: var(--color-primary); color: var(--color-surface-raised); cursor: pointer; font-size: 16px; }
.send-button.stop-action { background: var(--color-danger-soft); color: var(--color-danger); }
.send-button:disabled { cursor: default; opacity: .38; }
.knowledge-spinner { width: 14px; height: 14px; border: 2px solid rgba(255,255,255,.42); border-top-color: var(--color-surface-raised); border-radius: 50%; animation: knowledge-spin .8s linear infinite; }
@keyframes knowledge-spin { to { transform: rotate(360deg); } }
.knowledge-empty-actions { display: flex; justify-content: center; flex-wrap: wrap; gap: 8px; margin-top: 4px; }
.citation-detail { display: grid; grid-template-columns: 88px minmax(0, 1fr); gap: 12px; }
.citation-detail dt { color: var(--color-text-secondary); }
.citation-detail dd { margin: 0; overflow-wrap: anywhere; }
.citation-detail .quote { white-space: pre-wrap; line-height: 1.7; }
.knowledge-page :focus-visible { outline: 2px solid var(--color-focus); outline-offset: 2px; }
.knowledge-page ::selection { background: var(--color-primary-soft); color: var(--color-text); }
.messages::-webkit-scrollbar, .session-groups::-webkit-scrollbar { width: 6px; height: 6px; }
.messages::-webkit-scrollbar-thumb, .session-groups::-webkit-scrollbar-thumb { border: 2px solid transparent; border-radius: 999px; background: var(--color-border-strong); background-clip: padding-box; }
@keyframes knowledge-loading { 0% { background-position: 100% 0; } 100% { background-position: -100% 0; } }
@media (max-width: 900px) {
  .knowledge-page { height: auto; min-height: calc(100dvh - var(--project-shell-offset)); padding: 12px 16px; overflow: visible; }
  .knowledge-layout { display: flex; flex: none; flex-direction: column; overflow: hidden; }
  .session-panel { max-height: 258px; border-right: 0; border-bottom: 1px solid var(--color-border); }
  .session-groups { max-height: 155px; }
  .conversation-panel { height: min(72dvh, 720px); min-height: 500px; }
  .knowledge-composer { padding: 10px 14px 12px; }
  .messages { padding: 14px 16px 20px; }
  .knowledge-focus-chips, .knowledge-input-card { width: 100%; }
}
@media (max-width: 640px) {
  .knowledge-page { padding: 10px; gap: 9px; }
  .knowledge-page :deep(.tool-workspace-header) { align-items: flex-start; padding: 10px 12px; }
  .knowledge-page :deep(.tool-workspace-actions) { max-width: 46%; }
  .retrieval-pill { max-width: 100%; white-space: normal; line-height: 1.35; }
  .conversation-head { padding: 8px 12px; }
  .messages { padding: 12px 10px 18px; }
  .knowledge-start, .knowledge-empty { padding: 16px 12px 24px; }
  .knowledge-composer { padding: 8px 10px 10px; }
  .message { max-width: 96%; }
  .message.assistant { padding: 12px; }
  .citation-list { grid-template-columns: 1fr; }
  .knowledge-composer-toolbar { gap: 6px; }
  .composer-hint { max-width: 44vw; }
  .mini-popover { width: min(320px, calc(100vw - 24px)); }
  .new-content-pill { bottom: 10px; }
}
</style>
