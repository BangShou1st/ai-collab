// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import KnowledgeView from './KnowledgeView.vue'

const mocks = vi.hoisted(() => ({
  route: { params: { projectId: 'project-1' }, query: {} as Record<string, unknown> },
  push: vi.fn(),
  projectGet: vi.fn(),
  listSessions: vi.fn(),
  getSession: vi.fn(),
  getFeedback: vi.fn(),
  listDocuments: vi.fn(),
  askStream: vi.fn(),
  createSession: vi.fn(),
  renameSession: vi.fn(),
  deleteSession: vi.fn(),
  messageSuccess: vi.fn(),
}))

vi.mock('vue-router', () => ({
  useRoute: () => mocks.route,
  useRouter: () => ({ push: mocks.push, replace: vi.fn() }),
}))

vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.messageSuccess, error: vi.fn(), warning: vi.fn(), info: vi.fn() },
  ElMessageBox: { confirm: vi.fn() },
}))

vi.mock('../project/project-api', () => ({
  projectApi: { get: mocks.projectGet },
}))

vi.mock('../document/document-api', () => ({
  documentApi: { list: mocks.listDocuments },
}))

vi.mock('./knowledge-api', () => ({
  KnowledgeStreamError: class KnowledgeStreamError extends Error {},
  knowledgeApi: {
    listSessions: mocks.listSessions,
    createSession: mocks.createSession,
    renameSession: mocks.renameSession,
    deleteSession: mocks.deleteSession,
    getSession: mocks.getSession,
    getFeedback: mocks.getFeedback,
    askStream: mocks.askStream,
  },
}))

vi.mock('../ai/AiModelSelector.vue', () => ({
  default: {
    name: 'KnowledgeModelSelectorStub',
    props: ['modelValue', 'disabled', 'disabledReason', 'contextTokensUsed', 'ariaLabel', 'placeholder', 'preferStoredSelection'],
    emits: ['update:modelValue'],
    template: '<div data-test="knowledge-model-selector-stub" :data-disabled="String(disabled)" :data-model="modelValue ?? \'\'" :data-prefer-stored="String(preferStoredSelection)" />',
  },
}))

const doc = (id: string, displayName: string, status = 'READY') => ({
  id,
  projectId: 'project-1',
  displayName,
  originalFilename: `${displayName}.md`,
  mimeType: 'text/markdown',
  sizeBytes: 120,
  status,
  parserType: 'tika',
  chunkCount: 3,
  embeddingProvider: 'openai',
  embeddingModel: 'text-embedding-3-small',
  embeddingDimension: 1536,
  errorMessage: null,
  uploadedById: 'u1',
  uploadedByDisplayName: '张三',
  indexedAt: '2026-10-20T00:00:00Z',
  version: 1,
  createdAt: '2026-10-20T00:00:00Z',
  updatedAt: '2026-10-20T00:00:00Z',
})

const stubs = {
  PageHeader: { template: '<header />' },
  ElIcon: { template: '<span class="el-icon"><slot /></span>' },
  ElDropdown: { template: '<div class="el-dropdown"><slot /><slot name="dropdown" /></div>' },
  ElDropdownMenu: { template: '<div class="el-dropdown-menu"><slot /></div>' },
  ElDropdownItem: { template: '<button class="el-dropdown-item"><slot /></button>' },
  ElButton: {
    inheritAttrs: false,
    emits: ['click'],
    template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
  ElSelect: {
    props: ['modelValue'],
    template: '<div data-test="doc-select" :data-selected="JSON.stringify(modelValue)"><slot /></div>',
  },
  ElOption: { props: ['label', 'value'], template: '<span :data-value="value">{{ label }}</span>' },
  ElInput: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  ElTag: { template: '<span><slot /></span>' },
  ElAlert: { props: ['title'], template: '<div>{{ title }}</div>' },
  ElEmpty: { template: '<div><slot /></div>' },
  ElDrawer: { props: ['modelValue'], template: '<aside v-if="modelValue"><slot /></aside>' },
}

describe('KnowledgeView document handoff', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    localStorage.setItem('ai-collab:last-model-config-id', 'model-1')
    mocks.deleteSession.mockResolvedValue(undefined)
    mocks.route.query = {}
    mocks.projectGet.mockResolvedValue({ data: { id: 'project-1', name: '演示项目', role: 'OWNER' } })
    mocks.listSessions.mockResolvedValue({
      data: [{
        id: 'session-1',
        projectId: 'project-1',
        title: '默认问答',
        createdAt: '2026-10-20T00:00:00Z',
        updatedAt: '2026-10-20T00:00:00Z',
      }],
    })
    mocks.getSession.mockResolvedValue({
      data: {
        session: {
          id: 'session-1',
          projectId: 'project-1',
          title: '默认问答',
          createdAt: '2026-10-20T00:00:00Z',
          updatedAt: '2026-10-20T00:00:00Z',
        },
        messages: [{
          id: 'msg-1',
          role: 'ASSISTANT',
          content: '测试回答 [S1]',
          insufficientEvidence: false,
          model: 'gpt-4o',
          citations: [{
            documentId: 'doc-cited',
            filename: '架构说明.md',
            chunkId: 'chunk-1',
            heading: '总览',
            quote: '关键证据摘录',
            similarity: 0.91,
            rank: 1,
            pageNumber: 1,
          }],
          createdAt: '2026-10-20T00:01:00Z',
        }],
      },
    })
    mocks.getFeedback.mockResolvedValue({ data: { myFeedback: null, helpfulCount: 0, unhelpfulCount: 0 } })
    mocks.listDocuments.mockResolvedValue({
      data: [doc('doc-ready', '需求说明'), doc('doc-cited', '架构说明')],
    })
  })

  it('preselects ready query document and hands off citation document to Agent', async () => {
    mocks.route.query = { document: 'doc-ready' }
    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()

    expect(wrapper.text()).toContain('@ 需求说明')
    await wrapper.get('[data-test="knowledge-handoff-agent"]').trigger('click')

    expect(mocks.push).toHaveBeenCalledWith({
      path: '/projects/project-1/agent',
      query: { handoff: 'knowledge', document: 'doc-cited' },
    })
    wrapper.unmount()
  })

  it('offers a direct route to project documents when there are no ready documents', async () => {
    mocks.listSessions.mockResolvedValue({ data: [] })
    mocks.listDocuments.mockResolvedValue({ data: [] })
    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()

    expect(wrapper.text()).toContain('还没有已就绪文档')
    expect(wrapper.get('.knowledge-documents-button').text()).toContain('前往项目文档')
    await wrapper.get('.knowledge-documents-button').trigger('click')
    expect(mocks.push).toHaveBeenCalledWith('/projects/project-1/documents')
    wrapper.unmount()
  })

  it('keeps streaming answer rendered after onDone until detail refresh lands without flicker', async () => {
    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()

    wrapper.findComponent({ name: 'KnowledgeModelSelectorStub' }).vm.$emit('update:modelValue', 'model-1')
    let resolveReload: (() => void) | null = null
    let resolveSessionsReload: (() => void) | null = null
    mocks.getSession.mockImplementationOnce(() => new Promise((resolve) => {
      resolveReload = () => resolve({
        data: {
          session: {
            id: 'session-1',
            projectId: 'project-1',
            title: '默认问答',
            createdAt: '2026-10-20T00:00:00Z',
            updatedAt: '2026-10-20T00:02:00Z',
          },
          messages: [
            {
              id: 'msg-2',
              role: 'ASSISTANT',
              content: '实时流式完整回答',
              insufficientEvidence: false,
              model: 'gpt-4o',
              citations: [],
              createdAt: '2026-10-20T00:02:00Z',
            },
          ],
        },
      })
    }))
    mocks.listSessions.mockImplementationOnce(() => new Promise((resolve) => {
      resolveSessionsReload = () => resolve({
        data: [{
          id: 'session-1',
          projectId: 'project-1',
          title: '默认问答',
          createdAt: '2026-10-20T00:00:00Z',
          updatedAt: '2026-10-20T00:02:00Z',
        }],
      })
    }))

    mocks.askStream.mockImplementationOnce(async (_pid, _sid, _q, _docs, _modelId, callbacks) => {
      callbacks.onToken('实时流式')
      callbacks.onToken('完整回答')
      callbacks.onDone('msg-2')
    })

    await wrapper.find('#knowledge-question').setValue('查看最新进展')
    await wrapper.find('form.knowledge-composer').trigger('submit')
    await flushPromises()

    // onDone 已回调、getSession 尚未返回期间：流式正文不能提前清空消失
    expect(wrapper.text()).toContain('实时流式完整回答')
    expect(wrapper.text()).toContain('整理完成...')

    resolveReload!()
    await flushPromises()

    // getSession 落库详情一回来就立刻交接，即使 listSessions 还在请求中也不允许同时渲染两条助手消息
    expect(wrapper.text()).toContain('实时流式完整回答')
    expect(wrapper.text()).not.toContain('整理完成...')

    resolveSessionsReload!()
    await flushPromises()
    expect(wrapper.text()).toContain('实时流式完整回答')
    wrapper.unmount()
  })

  it('starts as a local draft, renders the first question optimistically, and silently auto-names it', async () => {
    const firstQuestion = '这个首问包含超过二十四个字符用于验证标题截断并保留完整的问题内容😀'
    const expectedTitle = Array.from(firstQuestion).slice(0, 24).join('')
    const session = {
      id: 'session-new',
      projectId: 'project-1',
      title: expectedTitle,
      createdAt: '2026-10-20T00:00:00Z',
      updatedAt: '2026-10-20T00:00:00Z',
    }
    mocks.listSessions
      .mockResolvedValueOnce({ data: [] })
      .mockResolvedValueOnce({ data: [session] })
    let resolveCreate!: (value: { data: typeof session }) => void
    mocks.createSession.mockImplementationOnce(() => new Promise<{ data: typeof session }>((resolve) => {
      resolveCreate = resolve
    }))
    mocks.askStream.mockImplementationOnce(async (_pid, _sid, _question, _documents, _modelId, callbacks) => {
      callbacks.onToken('首问回答')
      callbacks.onDone('msg-new')
    })
    mocks.getSession.mockResolvedValueOnce({
      data: {
        session,
        messages: [
          { id: 'msg-user', role: 'USER', content: firstQuestion, createdAt: session.createdAt },
          {
            id: 'msg-new',
            role: 'ASSISTANT',
            content: '首问回答',
            insufficientEvidence: false,
            model: 'gpt-4o',
            citations: [],
            createdAt: session.updatedAt,
          },
        ],
      },
    })

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    expect(wrapper.find('#knowledge-question').exists()).toBe(true)
    expect(mocks.createSession).not.toHaveBeenCalled()

    await wrapper.get('#knowledge-question').setValue(firstQuestion)
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()
    expect(wrapper.get('[data-test="knowledge-optimistic-question"]').text()).toBe(firstQuestion)
    expect(wrapper.text()).toContain('正在回答...')

    resolveCreate({ data: session })
    await flushPromises()
    expect(wrapper.text()).toContain('首问回答')
    expect(mocks.createSession).toHaveBeenCalledWith('project-1', expectedTitle)
    expect(mocks.renameSession).not.toHaveBeenCalled()
    expect(mocks.askStream).toHaveBeenCalledWith(
      'project-1',
      'session-new',
      firstQuestion,
      [],
      'model-1',
      expect.any(Object),
      expect.anything(),
    )
    expect(mocks.messageSuccess).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('locks the model selector while the answer stream is active', async () => {
    const session = {
      id: 'session-stream',
      projectId: 'project-1',
      title: '新会话',
      createdAt: '2026-10-20T00:00:00Z',
      updatedAt: '2026-10-20T00:00:00Z',
    }
    mocks.listSessions
      .mockResolvedValueOnce({ data: [] })
      .mockResolvedValue({ data: [session] })
    mocks.createSession.mockResolvedValueOnce({ data: session })
    let resolveStream!: () => void
    mocks.askStream.mockImplementationOnce((
      _pid: string,
      _sid: string,
      _question: string,
      _documents: string[],
      _modelId: string,
      callbacks: { onToken: (text: string) => void; onCitations: (citations: unknown[]) => void },
    ) => {
      callbacks.onToken('回答生成中')
      callbacks.onCitations([])
      return new Promise<void>(resolve => { resolveStream = resolve })
    })
    mocks.getSession.mockResolvedValueOnce({
      data: {
        session,
        messages: [{
          id: 'msg-stream', role: 'ASSISTANT', content: '回答生成中', insufficientEvidence: false,
          model: 'gpt-test', citations: [], createdAt: session.updatedAt,
        }],
      },
    })

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    await wrapper.get('#knowledge-question').setValue('流式期间不能切模型')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()

    const selector = wrapper.get('[data-test="knowledge-model-selector"]')
    expect(selector.attributes('data-disabled')).toBe('true')
    expect(wrapper.text()).toContain('回答生成中')

    resolveStream()
    await flushPromises()
    expect(selector.attributes('data-disabled')).toBe('false')
    wrapper.unmount()
  })

  it('retries a failed answer in the same session', async () => {
    const session = {
      id: 'session-retry',
      projectId: 'project-1',
      title: '新会话',
      createdAt: '2026-10-20T00:00:00Z',
      updatedAt: '2026-10-20T00:00:00Z',
    }
    const retrySession = { ...session, id: 'session-retry-next', title: '失败后重试' }
    mocks.listSessions
      .mockResolvedValueOnce({ data: [] })
      .mockResolvedValueOnce({ data: [retrySession] })
    mocks.createSession
      .mockResolvedValueOnce({ data: session })
      .mockResolvedValueOnce({ data: retrySession })
    mocks.askStream
      .mockRejectedValueOnce(new Error('stream interrupted'))
      .mockImplementationOnce(async (_pid, _sid, _question, _documents, _modelId, callbacks) => {
        callbacks.onToken('重试后的回答')
        callbacks.onDone('msg-retry')
      })
    mocks.getSession.mockResolvedValueOnce({ data: { session, messages: [] } })
    mocks.getSession.mockResolvedValueOnce({
      data: {
        session: retrySession,
        messages: [
          { id: 'msg-user-retry', role: 'USER', content: '失败后重试', createdAt: session.createdAt },
          {
            id: 'msg-retry',
            role: 'ASSISTANT',
            content: '重试后的回答',
            insufficientEvidence: false,
            model: 'gpt-4o',
            citations: [],
            createdAt: session.updatedAt,
          },
        ],
      },
    })

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    await wrapper.get('#knowledge-question').setValue('失败后重试')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('回答失败')
    expect(mocks.createSession).toHaveBeenCalledTimes(1)
    expect(mocks.deleteSession).toHaveBeenCalledWith('project-1', 'session-retry')
    expect(wrapper.findAll('.session-title')).toHaveLength(0)
    expect(wrapper.find('#knowledge-question').exists()).toBe(true)
    expect(wrapper.get('[data-test="knowledge-model-selector"]').attributes('data-model')).toBe('model-1')

    await wrapper.get('[data-test="knowledge-retry"]').trigger('click')
    await flushPromises()
    expect(mocks.askStream).toHaveBeenCalledTimes(2)
    expect(mocks.createSession).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('重试后的回答')
    wrapper.unmount()
  })

  it('silently renames an existing empty 新会话 on its first question', async () => {
    const session = {
      id: 'session-legacy', projectId: 'project-1', title: '新会话',
      createdAt: '2026-10-20T00:00:00Z', updatedAt: '2026-10-20T00:00:00Z',
    }
    mocks.listSessions.mockResolvedValue({ data: [session] })
    mocks.getSession.mockResolvedValue({ data: { session, messages: [] } })
    mocks.askStream.mockImplementationOnce(async (
      _projectId: string,
      _sessionId: string,
      _question: string,
      _documents: string[],
      _modelId: string,
      callbacks: { onToken: (text: string) => void; onCitations: (citations: unknown[]) => void; onDone: (id: string) => void },
    ) => callbacks.onDone('legacy-answer'))
    mocks.renameSession.mockResolvedValueOnce({ data: { ...session, title: '遗留新会话首问应该静默更新标题' } })

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    wrapper.findComponent({ name: 'KnowledgeModelSelectorStub' }).vm.$emit('update:modelValue', 'model-legacy')
    await wrapper.get('#knowledge-question').setValue('遗留新会话首问应该静默更新标题')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()

    expect(mocks.renameSession).toHaveBeenCalledWith('project-1', 'session-legacy', '遗留新会话首问应该静默更新标题')
    expect(mocks.messageSuccess).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('isolates drafts, document focus, model choice, and errors by session', async () => {
    const sessionA = {
      id: 'session-a', projectId: 'project-1', title: '会话 A',
      createdAt: '2026-10-20T00:00:00Z', updatedAt: '2026-10-20T00:00:00Z',
    }
    const sessionB = {
      id: 'session-b', projectId: 'project-1', title: '会话 B',
      createdAt: '2026-10-20T00:00:00Z', updatedAt: '2026-10-20T00:00:00Z',
    }
    mocks.listSessions.mockResolvedValueOnce({ data: [sessionA, sessionB] })
    mocks.getSession.mockImplementation(async (_projectId: string, sessionId: string) => ({
      data: { session: sessionId === sessionA.id ? sessionA : sessionB, messages: [] },
    }))

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()

    const modelSelector = () => wrapper.findComponent({ name: 'KnowledgeModelSelectorStub' })
    expect(modelSelector().attributes('data-prefer-stored')).toBe('false')
    expect(modelSelector().attributes('data-model')).toBe('')
    modelSelector().vm.$emit('update:modelValue', 'model-a')
    await wrapper.get('#knowledge-question').setValue('A 的未发送草稿')
    await wrapper.get('[data-test="knowledge-focus-trigger"]').trigger('click')
    await wrapper.get('[role="menuitemcheckbox"]').trigger('click')
    expect(wrapper.text()).toContain('@ 需求说明')

    const selectSession = async (title: string) => {
      const button = wrapper.findAll('button.session').find(item => item.text().includes(title))
      expect(button).toBeDefined()
      await button!.trigger('click')
      await flushPromises()
    }
    await selectSession('会话 B')
    expect((wrapper.get('#knowledge-question').element as HTMLTextAreaElement).value).toBe('')
    expect(wrapper.text()).not.toContain('@ 需求说明')
    expect(modelSelector().attributes('data-model')).toBe('')
    expect(modelSelector().attributes('data-prefer-stored')).toBe('false')

    modelSelector().vm.$emit('update:modelValue', 'model-b')
    await wrapper.get('#knowledge-question').setValue('B 的未发送草稿')
    await selectSession('会话 A')
    expect((wrapper.get('#knowledge-question').element as HTMLTextAreaElement).value).toBe('A 的未发送草稿')
    expect(wrapper.text()).toContain('@ 需求说明')
    expect(modelSelector().attributes('data-model')).toBe('model-a')

    mocks.askStream.mockRejectedValueOnce(new Error('stream interrupted'))
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('回答失败')
    expect(wrapper.find('[data-test="knowledge-retry"]').exists()).toBe(true)

    await selectSession('会话 B')
    expect(wrapper.text()).not.toContain('回答失败')
    expect((wrapper.get('#knowledge-question').element as HTMLTextAreaElement).value).toBe('B 的未发送草稿')
    expect(modelSelector().attributes('data-model')).toBe('model-b')
    expect(modelSelector().attributes('data-prefer-stored')).toBe('false')

    await wrapper.get('.new-session').trigger('click')
    await flushPromises()
    expect(modelSelector().attributes('data-prefer-stored')).toBe('true')
    expect(modelSelector().attributes('data-model')).toBe('model-1')
    expect((wrapper.get('#knowledge-question').element as HTMLTextAreaElement).value).toBe('')

    await selectSession('会话 B')
    expect((wrapper.get('#knowledge-question').element as HTMLTextAreaElement).value).toBe('B 的未发送草稿')
    expect(modelSelector().attributes('data-model')).toBe('model-b')
    wrapper.unmount()
  })

  it('allows switching sessions and starting another answer while the first is streaming', async () => {
    const sessionA = {
      id: 'session-a', projectId: 'project-1', title: '会话 A',
      createdAt: '2026-10-20T00:00:00Z', updatedAt: '2026-10-20T00:00:00Z',
    }
    const sessionB = {
      id: 'session-b', projectId: 'project-1', title: '会话 B',
      createdAt: '2026-10-20T00:00:00Z', updatedAt: '2026-10-20T00:00:00Z',
    }
    const persisted = new Map<string, boolean>()
    mocks.listSessions.mockResolvedValue({ data: [sessionA, sessionB] })
    mocks.getSession.mockImplementation(async (_projectId: string, sessionId: string) => ({
      data: {
        session: sessionId === sessionA.id ? sessionA : sessionB,
        messages: persisted.get(sessionId)
          ? [{
              id: `msg-${sessionId}`,
              role: 'USER',
              content: sessionId === sessionA.id ? 'A 的问题' : 'B 的问题',
              insufficientEvidence: false,
              model: 'test-model',
              citations: [],
              createdAt: sessionA.createdAt,
            }, {
              id: `answer-${sessionId}`,
              role: 'ASSISTANT',
              content: sessionId === sessionA.id ? 'A 的最终回答' : 'B 的最终回答',
              insufficientEvidence: false,
              model: 'test-model',
              citations: [],
              createdAt: sessionA.updatedAt,
            }]
          : [],
      },
    }))
    let finishFirstStream!: () => void
    mocks.askStream.mockImplementation((
      _projectId: string,
      sessionId: string,
      _question: string,
      _documents: string[],
      _modelId: string,
      callbacks: { onToken: (text: string) => void; onCitations: (citations: unknown[]) => void; onDone: (id: string) => void },
    ) => {
      if (sessionId === sessionA.id) {
        callbacks.onToken('A 正在生成')
        callbacks.onCitations([])
        return new Promise<void>(resolve => {
          finishFirstStream = () => {
            persisted.set(sessionA.id, true)
            callbacks.onToken('，A 已完成')
            callbacks.onCitations([])
            callbacks.onDone('answer-session-a')
            resolve()
          }
        })
      }
      persisted.set(sessionB.id, true)
      callbacks.onToken('B 的最终回答')
      callbacks.onDone('answer-session-b')
      return Promise.resolve()
    })

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    const modelSelector = () => wrapper.findComponent({ name: 'KnowledgeModelSelectorStub' })
    modelSelector().vm.$emit('update:modelValue', 'model-a')
    await wrapper.get('#knowledge-question').setValue('A 的问题')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()
    expect(wrapper.text()).toContain('A 正在生成')
    expect(modelSelector().attributes('data-disabled')).toBe('true')

    const sessionBButton = wrapper.findAll('button.session').find(item => item.text().includes('会话 B'))
    expect(sessionBButton).toBeDefined()
    await sessionBButton!.trigger('click')
    await flushPromises()
    expect(modelSelector().attributes('data-disabled')).toBe('false')
    modelSelector().vm.$emit('update:modelValue', 'model-b')
    await wrapper.get('#knowledge-question').setValue('B 的问题')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()
    expect(mocks.askStream).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('B 的最终回答')

    const sessionAButton = wrapper.findAll('button.session').find(item => item.text().includes('会话 A'))
    expect(sessionAButton).toBeDefined()
    await sessionAButton!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('A 正在生成')
    expect(modelSelector().attributes('data-disabled')).toBe('true')

    finishFirstStream()
    await flushPromises()
    expect(wrapper.text()).toContain('A 的最终回答')
    expect(modelSelector().attributes('data-disabled')).toBe('false')
    wrapper.unmount()
  })

  it('does not retry when the exchange was already persisted before the stream failed', async () => {
    const session = {
      id: 'session-persisted',
      projectId: 'project-1',
      title: '已保存会话',
      createdAt: '2026-10-20T00:00:00Z',
      updatedAt: '2026-10-20T00:00:00Z',
    }
    let detailRequest = 0
    mocks.getSession.mockImplementation(async () => {
      detailRequest += 1
      return {
        data: {
          session,
          messages: detailRequest === 1
            ? []
            : [
                { id: 'msg-user-saved', role: 'USER', content: '避免重复发送', createdAt: session.createdAt },
                {
                  id: 'msg-answer-saved',
                  role: 'ASSISTANT',
                  content: '答案已保存',
                  insufficientEvidence: false,
                  model: 'gpt-4o',
                  citations: [],
                  createdAt: session.updatedAt,
                },
              ],
        },
      }
    })
    mocks.askStream.mockRejectedValueOnce(new Error('connection ended after persistence'))

    const wrapper = mount(KnowledgeView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()
    wrapper.findComponent({ name: 'KnowledgeModelSelectorStub' }).vm.$emit('update:modelValue', 'model-1')
    await wrapper.get('#knowledge-question').setValue('避免重复发送')
    await wrapper.get('form.knowledge-composer').trigger('submit')
    await flushPromises()

    expect(wrapper.find('[data-test="knowledge-retry"]').exists()).toBe(false)
    expect(mocks.askStream).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('答案已保存')
    wrapper.unmount()
  })
})
