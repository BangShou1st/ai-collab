// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AgentView from './AgentView.vue'

const mocks = vi.hoisted(() => ({
  route: { params: { projectId: 'project-1' }, query: {} as Record<string, unknown> },
  sessions: vi.fn(),
  sessionSummaries: vi.fn(),
  latestRun: vi.fn(),
  runApprovals: vi.fn(),
  runEvents: vi.fn(),
  messages: vi.fn(),
  skills: vi.fn(),
  listMembers: vi.fn(),
}))

vi.mock('../ai/AiModelSelector.vue', () => ({
  default: {
    props: [
      'modelValue',
      'disabled',
      'disabledReason',
      'contextTokensUsed',
      'ariaLabel',
      'placeholder',
    ],
    emits: ['update:modelValue'],
    template:
      '<div data-test="agent-model-selector-stub" :data-disabled="String(disabled)" :data-reason="disabledReason" :data-model="modelValue ?? \'\'" />',
  },
}))

vi.mock('vue-router', () => ({
  useRoute: () => mocks.route,
  useRouter: () => ({ replace: vi.fn(), push: vi.fn() }),
}))

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { prompt: vi.fn(), confirm: vi.fn() },
}))

vi.mock('./agent-api', () => ({
  agentApi: {
    sessions: mocks.sessions,
    sessionSummaries: mocks.sessionSummaries,
    latestRun: mocks.latestRun,
    runApprovals: mocks.runApprovals,
    runEvents: mocks.runEvents,
    messages: mocks.messages,
    skills: mocks.skills,
    approvalInbox: vi.fn().mockResolvedValue({
      notModified: true,
      etag: null,
      items: [],
      serverTime: '',
      maxUpdatedAt: null,
    }),
  },
}))

vi.mock('../ai/user-ai-api', () => ({
  userAiApi: {
    connections: vi.fn().mockResolvedValue({ data: [] }),
    sharedProviders: vi.fn().mockResolvedValue({ data: [] }),
  },
}))

vi.mock('../../stores/auth-store', () => ({
  useAuthStore: () => ({ currentUser: { id: 'user-1' } }),
}))

vi.mock('../project/project-api', () => ({
  projectApi: { listMembers: mocks.listMembers },
}))

vi.mock('../document/document-api', () => ({
  documentApi: { list: vi.fn().mockResolvedValue({ data: [] }), get: vi.fn() },
}))

vi.mock('../planning/planning-api', () => ({
  planningApi: { detail: vi.fn() },
}))

vi.mock('../work/work-api', () => ({
  workApi: { task: vi.fn(), milestones: vi.fn() },
}))

const response = <T>(data: T) => ({ data })
const stamp = '2026-12-01T00:00:00Z'

const stubs = {
  PageHeader: { template: '<header />' },
  ToolWorkspaceHeader: { template: '<header><slot /><slot name="actions" /></header>' },
  ElButton: {
    inheritAttrs: false,
    template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
  ElDropdown: { template: '<div><slot /><slot name="dropdown" /></div>' },
  ElDropdownMenu: { template: '<div><slot /></div>' },
  ElDropdownItem: { template: '<button><slot /></button>' },
  ElSegmented: { template: '<div />' },
}

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.setItem('ai-collab:last-model-config-id', 'model-1')
  mocks.sessions.mockResolvedValue(
    response([
      {
        id: 'session-1',
        projectId: 'project-1',
        creatorId: 'user-1',
        title: '审批中的会话',
        status: 'ACTIVE',
        version: 0,
        createdAt: stamp,
        updatedAt: stamp,
      },
    ]),
  )
  mocks.sessionSummaries.mockResolvedValue(response([]))
  mocks.latestRun.mockResolvedValue(
    response({
      run: {
        id: 'run-1',
        sessionId: 'session-1',
        projectId: 'project-1',
        goal: '检查',
        status: 'PAUSED',
        stepsUsed: 1,
        maxSteps: 12,
        toolCallsUsed: 0,
        maxToolCalls: 8,
        inputTokensUsed: 10,
        maxInputTokens: null,
        outputTokensUsed: 4,
        maxOutputTokens: null,
        errorCode: null,
      },
      plan: null,
      lastEventSequence: 0,
      pendingApprovalId: null,
      modelConfigId: 'model-locked',
    }),
  )
  mocks.runApprovals.mockResolvedValue(response([]))
  mocks.runEvents.mockResolvedValue(response([]))
  mocks.messages.mockResolvedValue(
    response([
      {
        id: 'message-1',
        role: 'ASSISTANT',
        content: '真实模型回答',
        sessionId: 'session-1',
        runId: 'run-1',
        citations: [],
        inferences: [],
        modelName: 'gpt-real',
        createdAt: stamp,
      },
    ]),
  )
  mocks.skills.mockResolvedValue(response([]))
  mocks.listMembers.mockResolvedValue(response([]))
})

describe('AgentView model affordances', () => {
  it('locks the selector for a paused run and labels each assistant reply with its model', async () => {
    const wrapper = mount(AgentView, {
      global: { stubs, directives: { loading: () => undefined } },
    })
    await flushPromises()

    const selector = wrapper.get('[data-test="agent-model-selector"]')
    expect(selector.attributes('data-disabled')).toBe('true')
    expect(selector.attributes('data-reason')).toBe('当前运行进行中，结束后可切换模型')
    expect(selector.attributes('data-model')).toBe('model-locked')
    expect(wrapper.get('[data-test="agent-message-model"]').text()).toBe('gpt-real')
    wrapper.unmount()
  })
})
