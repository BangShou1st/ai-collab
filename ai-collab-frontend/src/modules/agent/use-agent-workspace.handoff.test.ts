// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { useAgentWorkspace } from './use-agent-workspace'

const routeState = vi.hoisted(() => ({
  params: { projectId: 'project-1' },
  query: {
    document: '22222222-2222-4222-8222-222222222222',
    handoff: 'knowledge',
  } as Record<string, unknown>,
  proxy: null as null | { query: Record<string, unknown> },
}))

const mocks = vi.hoisted(() => ({
  sessions: vi.fn(),
  sessionSummaries: vi.fn(),
  latestRun: vi.fn(),
  runEvents: vi.fn(),
  messages: vi.fn(),
  skills: vi.fn(),
  listMembers: vi.fn(),
  listDocuments: vi.fn(),
  getDocument: vi.fn(),
  reject: vi.fn(),
}))
const elementMocks = vi.hoisted(() => ({ prompt: vi.fn() }))

vi.mock('vue-router', async () => {
  const { reactive } = await import('vue')
  const route = reactive(routeState)
  routeState.proxy = route as unknown as { query: Record<string, unknown> }
  return {
    useRoute: () => route,
    useRouter: () => ({ replace: vi.fn(), push: vi.fn() }),
  }
})

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  ElMessageBox: { prompt: elementMocks.prompt, confirm: vi.fn() },
}))

vi.mock('./agent-api', () => ({
  agentApi: {
    sessions: mocks.sessions,
    sessionSummaries: mocks.sessionSummaries,
    latestRun: mocks.latestRun,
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
    runApprovals: vi.fn(),
    approvals: vi.fn(),
    reject: mocks.reject,
  },
}))

vi.mock('../../stores/auth-store', () => ({
  useAuthStore: () => ({ currentUser: { id: 'user-1' } }),
}))

vi.mock('../project/project-api', () => ({
  projectApi: { listMembers: mocks.listMembers },
}))

vi.mock('../document/document-api', () => ({
  documentApi: { list: mocks.listDocuments, get: mocks.getDocument },
}))

vi.mock('../planning/planning-api', () => ({
  planningApi: { detail: vi.fn() },
}))

vi.mock('../work/work-api', () => ({
  workApi: { task: vi.fn(), milestones: vi.fn() },
}))

const Harness = defineComponent({
  setup(_, { expose }) {
    const workspace = useAgentWorkspace()
    expose({ workspace })
    return () => null
  },
})

const response = <T>(data: T) => ({ data })

function workspaceOf(wrapper: ReturnType<typeof mount>): ReturnType<typeof useAgentWorkspace> {
  const exposed = (
    wrapper.vm.$ as unknown as { exposed: { workspace: ReturnType<typeof useAgentWorkspace> } }
  ).exposed
  return exposed.workspace
}

beforeEach(() => {
  vi.clearAllMocks()
  routeState.query = {
    document: '22222222-2222-4222-8222-222222222222',
    handoff: 'knowledge',
  }
  mocks.sessions.mockResolvedValue(
    response([
      {
        id: 'session-old',
        projectId: 'project-1',
        creatorId: 'user-1',
        title: '旧会话',
        status: 'ACTIVE',
        version: 0,
        createdAt: '2026-12-01T00:00:00Z',
        updatedAt: '2026-12-01T00:00:00Z',
      },
    ]),
  )
  mocks.sessionSummaries.mockResolvedValue(response([]))
  mocks.latestRun.mockResolvedValue(response(null))
  mocks.runEvents.mockResolvedValue(response([]))
  mocks.messages.mockResolvedValue(response([]))
  mocks.skills.mockResolvedValue(response([]))
  mocks.listMembers.mockResolvedValue(response([]))
  mocks.listDocuments.mockResolvedValue(response([]))
  mocks.getDocument.mockResolvedValue(
    response({
      id: '22222222-2222-4222-8222-222222222222',
      displayName: '交接文档',
    }),
  )
})

describe('Agent handoff drafts', () => {
  it('opens a local draft for context handoff without restoring the previous session', async () => {
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)

    expect(workspace.draftMode.value).toBe(true)
    expect(workspace.sessionId.value).toBe('')
    expect(workspace.messages.value).toEqual([])
    expect(mocks.latestRun).not.toHaveBeenCalled()
    expect(workspace.pageContext.value.selectedDocumentId).toBe(
      '22222222-2222-4222-8222-222222222222',
    )
    wrapper.unmount()
  })

  it('keeps the local draft without restoring a session when the route context changes', async () => {
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    const routeProxy = routeState.proxy
    expect(routeProxy).not.toBeNull()
    routeProxy!.query = {
      document: '22222222-2222-4222-8222-222222222222',
      handoff: 'knowledge',
      task: '11111111-1111-4111-8111-111111111111',
    }
    await flushPromises()

    expect(workspace.draftMode.value).toBe(true)
    expect(workspace.sessionId.value).toBe('')
    expect(mocks.latestRun).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

describe('Agent approval rejection refresh', () => {
  it('restores the active session after a rejection succeeds', async () => {
    routeState.query = {}
    const wrapper = mount(Harness)
    await flushPromises()
    const workspace = workspaceOf(wrapper)
    expect(workspace.sessionId.value).toBe('session-old')

    mocks.messages.mockClear()
    mocks.latestRun.mockClear()
    elementMocks.prompt.mockResolvedValue({ value: '不符合本轮范围' })
    mocks.reject.mockResolvedValue(response({ id: 'approval-1', status: 'REJECTED' }))
    const item = {
      id: 'approval-1', runId: 'run-1', toolName: 'create_task_after_approval',
      arguments: {}, diff: {}, status: 'PENDING', nonce: 'nonce',
      expiresAt: '2026-12-04T00:00:00Z', createdAt: '2026-12-03T00:00:00Z', result: null,
      rejectionReason: null, sessionId: 'session-old', proposalFamily: 'TASK_CREATE', subjectKey: 'task:new',
      revision: 1, updatedAt: '2026-12-03T00:00:00Z',
    } as const

    await workspace.reject(item)

    expect(mocks.reject).toHaveBeenCalledWith('project-1', item, '不符合本轮范围')
    expect(mocks.messages).toHaveBeenCalledWith('project-1', 'session-old')
    expect(mocks.latestRun).toHaveBeenCalledWith('project-1', 'session-old')
    wrapper.unmount()
  })
})
