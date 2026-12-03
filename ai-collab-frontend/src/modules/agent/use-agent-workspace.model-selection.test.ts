// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { isAgentModelSelectionLocked, useAgentWorkspace } from './use-agent-workspace'
import type { AgentRun } from './types'

const routeState = vi.hoisted(() => ({
  params: { projectId: 'project-1' },
  query: {} as Record<string, unknown>,
  proxy: null as null | { query: Record<string, unknown> },
}))

const mocks = vi.hoisted(() => ({
  sessions: vi.fn(),
  sessionSummaries: vi.fn(),
  latestRun: vi.fn(),
  runEvents: vi.fn(),
  messages: vi.fn(),
  skills: vi.fn(),
  run: vi.fn(),
  startSession: vi.fn(),
  submit: vi.fn(),
  connections: vi.fn(),
  sharedProviders: vi.fn(),
  listMembers: vi.fn(),
  listDocuments: vi.fn(),
}))

vi.mock('vue-router', async () => {
  const { reactive } = await import('vue')
  const route = reactive(routeState)
  routeState.proxy = route as unknown as { query: Record<string, unknown> }
  return { useRoute: () => route, useRouter: () => ({ replace: vi.fn(), push: vi.fn() }) }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { prompt: vi.fn(), confirm: vi.fn() },
}))

vi.mock('./agent-api', () => ({
  agentApi: {
    sessions: mocks.sessions,
    sessionSummaries: mocks.sessionSummaries,
    latestRun: mocks.latestRun,
    runEvents: mocks.runEvents,
    messages: mocks.messages,
    skills: mocks.skills,
    run: mocks.run,
    startSession: mocks.startSession,
    submit: mocks.submit,
    approvalInbox: vi.fn().mockResolvedValue({
      notModified: true,
      etag: null,
      items: [],
      serverTime: '',
      maxUpdatedAt: null,
    }),
    runApprovals: vi.fn().mockResolvedValue({ data: [] }),
    approvals: vi.fn(),
  },
}))

vi.mock('../ai/user-ai-api', () => ({
  userAiApi: { connections: mocks.connections, sharedProviders: mocks.sharedProviders },
}))

vi.mock('../../stores/auth-store', () => ({
  useAuthStore: () => ({ currentUser: { id: 'user-1' } }),
}))

vi.mock('../project/project-api', () => ({
  projectApi: { listMembers: mocks.listMembers },
}))

vi.mock('../document/document-api', () => ({
  documentApi: { list: mocks.listDocuments, get: vi.fn() },
}))

vi.mock('../planning/planning-api', () => ({
  planningApi: { detail: vi.fn() },
}))

vi.mock('../work/work-api', () => ({
  workApi: { task: vi.fn(), milestones: vi.fn() },
}))

vi.mock('../../api/authenticated-fetch', () => ({
  authenticatedFetch: vi.fn().mockResolvedValue({
    ok: true,
    body: new ReadableStream({
      start(controller) {
        controller.close()
      },
    }),
  }),
}))

const Harness = defineComponent({
  setup(_, { expose }) {
    const workspace = useAgentWorkspace()
    expose({ workspace })
    return () => null
  },
})

const response = <T>(data: T) => ({ data })

const session = {
  id: 'session-1',
  projectId: 'project-1',
  creatorId: 'user-1',
  title: '项目检查',
  status: 'ACTIVE',
  version: 0,
  createdAt: '2026-12-01T00:00:00Z',
  updatedAt: '2026-12-01T00:00:00Z',
}

const runOf = (id: string, status: AgentRun['status']): AgentRun => ({
  id,
  sessionId: 'session-1',
  projectId: 'project-1',
  goal: '检查风险',
  status,
  stepsUsed: 0,
  maxSteps: 12,
  toolCallsUsed: 0,
  maxToolCalls: 8,
  inputTokensUsed: 0,
  maxInputTokens: null,
  outputTokensUsed: 0,
  maxOutputTokens: null,
  errorCode: null,
})

function workspaceOf(wrapper: ReturnType<typeof mount>): ReturnType<typeof useAgentWorkspace> {
  const exposed = (
    wrapper.vm.$ as unknown as { exposed: { workspace: ReturnType<typeof useAgentWorkspace> } }
  ).exposed
  return exposed.workspace
}

const connection = {
  id: 'connection-1',
  name: '服务商',
  scope: 'PERSONAL',
  providerType: 'OPENAI_COMPATIBLE',
  baseUrl: 'https://api.example.com',
  apiPath: '/v1/chat/completions',
  enabled: true,
  hasApiKey: true,
  updatedAt: '2026-12-01T00:00:00Z',
  models: [
    {
      id: 'row-large',
      modelConfigId: 'model-large',
      name: '大模型',
      modelName: 'large',
      enabled: true,
      shared: false,
      sharedStatus: 'UNPUBLISHED',
      temperature: 0.2,
      maxOutputTokens: 4096,
      contextWindowTokens: 128000,
      capabilities: [],
      hasApiKey: true,
      updatedAt: '2026-12-01T00:00:00Z',
      pricePer1kInput: null,
      pricePer1kOutput: null,
    },
    {
      id: 'row-small',
      modelConfigId: 'model-small',
      name: '小模型',
      modelName: 'small',
      enabled: true,
      shared: false,
      sharedStatus: 'UNPUBLISHED',
      temperature: 0.2,
      maxOutputTokens: 4096,
      contextWindowTokens: 32000,
      capabilities: [],
      hasApiKey: true,
      updatedAt: '2026-12-01T00:00:00Z',
      pricePer1kInput: null,
      pricePer1kOutput: null,
    },
  ],
} as const

beforeEach(() => {
  vi.clearAllMocks()
  routeState.query = {}
  localStorage.setItem('ai-collab:last-model-config-id', 'model-1')
  mocks.sessions.mockResolvedValue(response([]))
  mocks.sessionSummaries.mockResolvedValue(response([]))
  mocks.latestRun.mockResolvedValue(response(null))
  mocks.runEvents.mockResolvedValue(response([]))
  mocks.messages.mockResolvedValue(response([]))
  mocks.skills.mockResolvedValue(response([]))
  mocks.run.mockResolvedValue(
    response({
      run: runOf('run-1', 'SUCCEEDED'),
      plan: null,
      lastEventSequence: 0,
      pendingApprovalId: null,
    }),
  )
  mocks.connections.mockResolvedValue(response([connection]))
  mocks.sharedProviders.mockResolvedValue(response([]))
  mocks.listMembers.mockResolvedValue(response([]))
  mocks.listDocuments.mockResolvedValue(response([]))
})

describe('Agent model selection', () => {
  it('locks only while the same run is still in flight or paused', () => {
    for (const status of [
      'QUEUED',
      'RUNNING',
      'WAITING_FOR_APPROVAL',
      'WAITING_FOR_USER_INPUT',
      'PAUSED',
    ] as const) {
      expect(isAgentModelSelectionLocked(status)).toBe(true)
    }
    for (const status of ['SUCCEEDED', 'FAILED', 'CANCELED', null] as const) {
      expect(isAgentModelSelectionLocked(status)).toBe(false)
    }
  })

  it('sends the selected model with a new draft session', async () => {
    mocks.startSession.mockResolvedValue(
      response({
        session,
        run: runOf('run-1', 'QUEUED'),
      }),
    )
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    await flushPromises()

    workspace.question.value = '检查本周风险'
    await workspace.send()
    await flushPromises()

    expect(mocks.startSession).toHaveBeenCalledWith(
      'project-1',
      expect.objectContaining({
        content: '检查本周风险',
        modelConfigId: 'model-1',
      }),
    )
    wrapper.unmount()
  })

  it('sends the selected model with a subsequent message in an existing session', async () => {
    mocks.sessions.mockResolvedValue(response([session]))
    mocks.submit.mockResolvedValue(response(runOf('run-2', 'QUEUED')))
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    await flushPromises()

    workspace.modelConfigId.value = 'model-1'
    workspace.question.value = '继续检查'
    await workspace.send()
    await flushPromises()

    expect(mocks.submit).toHaveBeenCalledWith(
      'project-1',
      'session-1',
      expect.objectContaining({
        content: '继续检查',
        modelConfigId: 'model-1',
      }),
    )
    wrapper.unmount()
  })

  it('shows the compression hint only when switching to a tighter window above 80%', async () => {
    mocks.sessions.mockResolvedValue(response([session]))
    mocks.latestRun.mockResolvedValue(
      response({
        run: {
          ...runOf('run-1', 'SUCCEEDED'),
          modelConfigId: 'model-large',
          contextTokensUsed: 30000,
          contextWindowTokens: 128000,
        },
        plan: null,
        lastEventSequence: 0,
        pendingApprovalId: null,
        modelConfigId: 'model-large',
      }),
    )
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    await flushPromises()

    expect(workspace.autoCompressHint.value).toBe(false)
    workspace.modelConfigId.value = 'model-small'
    await flushPromises()
    expect(workspace.autoCompressHint.value).toBe(true)
    wrapper.unmount()
  })

  it('restores drafts, document focus, skill, and model per session without changing the global preference', async () => {
    const secondSession = { ...session, id: 'session-2', title: '第二会话' }
    mocks.sessions.mockResolvedValue(response([session, secondSession]))
    mocks.latestRun.mockImplementation((_projectId: string, sessionId: string) => Promise.resolve(response({
      run: { ...runOf(`run-${sessionId}`, 'SUCCEEDED'), modelConfigId: `model-${sessionId}` },
      plan: null,
      lastEventSequence: 0,
      pendingApprovalId: null,
      modelConfigId: `model-${sessionId}`,
    })))

    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    await flushPromises()

    workspace.question.value = '会话一的草稿'
    workspace.focusedDocuments.value = [{ id: 'doc-1', filename: '方案一.md' }]
    workspace.selectedSkillCode.value = 'risk-review'
    workspace.modelConfigId.value = 'model-session-1'

    workspace.sessionId.value = 'session-2'
    await flushPromises()
    expect(workspace.question.value).toBe('')
    expect(workspace.focusedDocuments.value).toEqual([])
    expect(workspace.selectedSkillCode.value).toBeNull()
    expect(workspace.modelConfigId.value).toBe('model-session-2')

    workspace.question.value = '会话二的草稿'
    workspace.focusedDocuments.value = [{ id: 'doc-2', filename: '计划二.md' }]
    workspace.selectedSkillCode.value = 'weekly-report'
    workspace.modelConfigId.value = 'model-session-2-local'
    workspace.sessionId.value = 'session-1'
    await flushPromises()

    expect(workspace.question.value).toBe('会话一的草稿')
    expect(workspace.focusedDocuments.value).toEqual([{ id: 'doc-1', filename: '方案一.md' }])
    expect(workspace.selectedSkillCode.value).toBe('risk-review')
    expect(workspace.modelConfigId.value).toBe('model-session-1')
    expect(localStorage.getItem('ai-collab:last-model-config-id')).toBe('model-1')

    workspace.newSession()
    expect(workspace.modelConfigId.value).toBe('model-1')
    expect(localStorage.getItem('ai-collab:last-model-config-id')).toBe('model-1')
    wrapper.unmount()
  })

  it('allows sending in another session while the first session request is pending', async () => {
    const secondSession = { ...session, id: 'session-2', title: '第二会话' }
    mocks.sessions.mockResolvedValue(response([session, secondSession]))
    let resolveFirst: ((value: ReturnType<typeof response<AgentRun>>) => void) | undefined
    const firstResponse = new Promise<ReturnType<typeof response<AgentRun>>>((resolve) => { resolveFirst = resolve })
    mocks.submit.mockImplementation((_projectId: string, targetSessionId: string) => targetSessionId === 'session-1'
      ? firstResponse
      : Promise.resolve(response(runOf('run-2', 'QUEUED'))))

    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    await flushPromises()
    workspace.modelConfigId.value = 'model-1'
    workspace.question.value = '会话一的问题'

    const firstSend = workspace.send()
    await flushPromises()
    expect(workspace.sending.value).toBe(true)

    workspace.sessionId.value = 'session-2'
    await flushPromises()
    workspace.modelConfigId.value = 'model-1'
    workspace.question.value = '会话二的问题'
    expect(workspace.sending.value).toBe(false)
    await workspace.send()

    expect(mocks.submit).toHaveBeenCalledTimes(2)
    expect(mocks.submit).toHaveBeenNthCalledWith(2, 'project-1', 'session-2', expect.objectContaining({ content: '会话二的问题' }))
    resolveFirst?.(response(runOf('run-1', 'QUEUED')))
    await firstSend
    expect(workspace.sessionId.value).toBe('session-2')
    wrapper.unmount()
  })
})
