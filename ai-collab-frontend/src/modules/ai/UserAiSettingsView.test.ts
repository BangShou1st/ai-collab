// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import UserAiSettingsView from './UserAiSettingsView.vue'
import { BUILTIN_PROVIDER_PROFILES } from './provider-profiles'
import type { AiProviderConnection, AiProviderModel, SharedAiProviderItem } from './user-ai-api'

const authState = vi.hoisted(() => ({
  currentUser: { id: 'u-1', systemAdmin: false } as { id: string; systemAdmin: boolean } | null,
  listeners: [] as Array<() => void>,
}))

function switchUser(user: { id: string; systemAdmin: boolean } | null): void {
  authState.currentUser = user
  authState.listeners.forEach((listener) => listener())
}

const mocks = vi.hoisted(() => ({
  connections: vi.fn(),
  sharedProviders: vi.fn(),
  profiles: vi.fn(),
  updateConnectionModel: vi.fn(),
  deleteConnectionModel: vi.fn(),
  deleteConnection: vi.fn(),
  success: vi.fn(),
  confirm: vi.fn(),
}))

vi.mock('../../stores/auth-store', () => ({
  useAuthStore: () => ({
    get currentUser() {
      return authState.currentUser
    },
    $subscribe: (listener: () => void) => {
      authState.listeners.push(listener)
    },
  }),
}))

vi.mock('./user-ai-api', () => ({
  userAiApi: {
    connections: mocks.connections,
    sharedProviders: mocks.sharedProviders,
    profiles: mocks.profiles,
    updateConnectionModel: mocks.updateConnectionModel,
    deleteConnectionModel: mocks.deleteConnectionModel,
    deleteConnection: mocks.deleteConnection,
  },
}))
vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.success },
  ElMessageBox: { confirm: mocks.confirm },
}))
vi.mock('../../api/api-result', () => ({
  showApiError: vi.fn(),
}))

const response = <T>(data: T): { data: T } => ({ data })

const model = (over: Partial<AiProviderModel> = {}): AiProviderModel => ({
  id: 'model-1',
  modelConfigId: 'model-config-1',
  name: '快速模型',
  modelName: 'fast-model',
  enabled: true,
  shared: false,
  sharedStatus: 'UNPUBLISHED',
  temperature: 0.2,
  maxOutputTokens: 8192,
  contextWindowTokens: 128000,
  capabilities: ['CHAT', 'STREAMING'],
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  pricePer1kInput: 0.1,
  pricePer1kOutput: 0.2,
  ...over,
})

const connection = (over: Partial<AiProviderConnection> = {}): AiProviderConnection => ({
  id: 'conn-1',
  name: '生产网关',
  scope: 'PERSONAL',
  providerType: 'OPENAI_COMPATIBLE',
  baseUrl: 'https://gateway.example.com',
  apiPath: '/v1/chat/completions',
  enabled: true,
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  models: [model()],
  ...over,
})

const stubs = {
  PageHeader: {
    props: ['title', 'description'],
    template: '<header>{{ title }} {{ description }}<slot name="actions" /></header>',
  },
  EmptyState: {
    props: ['title', 'description'],
    template: '<div class="empty-state-stub">{{ title }} {{ description }}<slot /></div>',
  },
  ElButton: {
    inheritAttrs: false,
    props: ['disabled'],
    template: '<button v-bind="$attrs" :disabled="disabled"><slot /></button>',
  },
  ElTag: { props: ['type'], template: '<span class="el-tag-stub"><slot /></span>' },
  ElSwitch: {
    props: ['modelValue', 'size', 'loading', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<input class="el-switch-stub" type="checkbox" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  RouterLink: {
    props: ['to'],
    template: '<a :href="typeof to === \'string\' ? to : to?.path"><slot /></a>',
  },
  ProviderFormDialog: { template: '<div />' },
  ModelFormDialog: { template: '<div />' },
  CapabilitySuitePanel: { template: '<div class="probe-stub" />' },
}

function mountView() {
  return mount(UserAiSettingsView, {
    global: { directives: { loading: () => undefined }, stubs },
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  authState.currentUser = { id: 'u-1', systemAdmin: false }
  authState.listeners = []
  mocks.connections.mockResolvedValue(response([]))
  mocks.sharedProviders.mockResolvedValue(response([]))
  mocks.profiles.mockResolvedValue(response(BUILTIN_PROVIDER_PROFILES))
  mocks.updateConnectionModel.mockResolvedValue({ data: {} })
  mocks.confirm.mockResolvedValue(true)
})

describe('UserAiSettingsView connection-first structure', () => {
  it('removes purpose assignment and default-model UI and calls', async () => {
    mocks.connections.mockResolvedValue(response([connection()]))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).not.toContain('用途分配')
    expect(wrapper.text()).not.toContain('设为默认')
    expect(wrapper.text()).not.toContain('应用到全部用途')
    expect(wrapper.text()).toContain('管理自己的服务商连接与模型')
    wrapper.unmount()
  })

  it('groups models under their service-provider connection card', async () => {
    mocks.connections.mockResolvedValue(
      response([
        connection({
          models: [
            model(),
            model({
              id: 'model-2',
              modelConfigId: 'model-config-2',
              name: '规划模型',
              modelName: 'planner',
            }),
          ],
        }),
        connection({ id: 'conn-2', name: '备用网关', models: [] }),
      ]),
    )
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.findAll('.connection-group')).toHaveLength(2)
    expect(wrapper.findAll('.model-tile')).toHaveLength(2)
    expect(wrapper.find('.connection-group').text()).toContain('生产网关')
    expect(wrapper.find('.connection-group').text()).toContain('2 个模型')
    expect(wrapper.text()).toContain('快速模型')
    expect(wrapper.text()).toContain('规划模型')
    expect(wrapper.text()).toContain('备用网关')
    wrapper.unmount()
  })

  it('keeps shared models visible and translates vector/rerank capability labels', async () => {
    const shared: SharedAiProviderItem = {
      id: 'shared-rerank',
      name: '共享模型组',
      providerType: 'OPENAI_COMPATIBLE',
      modelName: 'bge-reranker',
      enabled: true,
      status: 'PUBLISHED',
      capabilities: ['EMBEDDING', 'RERANK'],
      temperature: 0.1,
      maxOutputTokens: 512,
      publishedAt: '2026-12-02T00:00:00Z',
      contextWindowTokens: 32000,
    }
    mocks.sharedProviders.mockResolvedValue(response([shared]))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('.shared-group').text()).toContain('bge-reranker')
    expect(wrapper.find('.shared-group').text()).toContain('向量化')
    expect(wrapper.find('.shared-group').text()).toContain('结果重排')
    expect(wrapper.find('.shared-group').text()).toContain('32K')
    wrapper.unmount()
  })

  it('shows a real unknown state when loading fails instead of empty defaults', async () => {
    mocks.connections.mockRejectedValue(new Error('boom'))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).toContain('AI 配置加载失败，当前状态未知')
    expect(wrapper.text()).not.toContain('还没有服务商连接')
    wrapper.unmount()
  })

  it('toggles a model with the complete CRUD payload', async () => {
    mocks.connections.mockResolvedValue(response([connection()]))
    const wrapper = mountView()
    await flushPromises()
    await wrapper.find('.el-switch-stub').setValue(false)
    await flushPromises()

    expect(mocks.updateConnectionModel).toHaveBeenCalledWith('conn-1', 'model-1', {
      name: '快速模型',
      modelName: 'fast-model',
      enabled: false,
      temperature: 0.2,
      maxOutputTokens: 8192,
      capabilities: ['CHAT', 'STREAMING'],
      contextWindowTokens: 128000,
      pricePer1kInput: 0.1,
      pricePer1kOutput: 0.2,
    })
    wrapper.unmount()
  })

  it('drops the previous user connections on account switch', async () => {
    mocks.connections.mockResolvedValue(response([connection()]))
    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.text()).toContain('生产网关')

    mocks.connections.mockResolvedValue(response([]))
    switchUser({ id: 'u-2', systemAdmin: false })
    await flushPromises()
    expect(wrapper.text()).not.toContain('生产网关')
    expect(wrapper.text()).toContain('还没有服务商连接')
    wrapper.unmount()
  })
})
