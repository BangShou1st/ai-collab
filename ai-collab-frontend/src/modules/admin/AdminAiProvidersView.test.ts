// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { adminAiProviderApi } from '../../api/admin-ai-provider-api'
import AdminAiProvidersView from './AdminAiProvidersView.vue'
import type { AiProviderConnection, AiProviderModel } from '../ai/user-ai-api'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {}, path: '/admin/ai-providers' }),
  useRouter: () => ({ replace: vi.fn() }),
}))
vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn(), warning: vi.fn() },
  ElMessageBox: { confirm: vi.fn().mockResolvedValue(true) },
}))
vi.mock('../../api/api-result', () => ({
  showApiError: vi.fn(),
}))
vi.mock('../ai/provider-profiles', () => ({
  loadProviderProfiles: () => Promise.resolve([]),
}))
vi.mock('../../api/admin-ai-provider-api', () => ({
  adminAiProviderApi: {
    listConnections: vi.fn(),
    createConnection: vi.fn(),
    updateConnection: vi.fn(),
    deleteConnection: vi.fn(),
    createConnectionModel: vi.fn(),
    updateConnectionModel: vi.fn(),
    deleteConnectionModel: vi.fn(),
    publish: vi.fn(),
    revoke: vi.fn(),
  },
}))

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
  pricePer1kInput: null,
  pricePer1kOutput: null,
  ...over,
})

const connection = (over: Partial<AiProviderConnection> = {}): AiProviderConnection => ({
  id: 'conn-1',
  name: '共享网关',
  scope: 'PERSONAL',
  providerType: 'OPENAI_COMPATIBLE',
  baseUrl: 'https://api.example.com',
  apiPath: '/v1/chat/completions',
  enabled: true,
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  models: [model()],
  ...over,
})

const stubs = {
  PageHeader: { template: '<header><slot name="actions" /></header>' },
  EmptyState: {
    props: ['title', 'description'],
    template: '<div class="empty-state-stub">{{ title }} {{ description }}<slot /></div>',
  },
  ElButton: {
    inheritAttrs: false,
    props: ['disabled'],
    template: '<button v-bind="$attrs" :disabled="disabled"><slot /></button>',
  },
  ElTag: { props: ['type'], template: '<span><slot /></span>' },
  ElSwitch: {
    props: ['modelValue', 'size', 'loading', 'disabled'],
    emits: ['update:modelValue'],
    template:
      '<input class="el-switch-stub" type="checkbox" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  ElTabs: { template: '<div><slot /></div>' },
  ElTabPane: { template: '<section><slot /></section>' },
  ElIcon: { template: '<span><slot /></span>' },
  ProviderFormDialog: {
    name: 'ProviderFormDialog',
    props: ['visible', 'editing', 'profiles', 'mode'],
    template:
      '<div v-if="visible" class="provider-dialog-stub">{{ mode }} {{ editing?.name }}</div>',
  },
  ModelFormDialog: {
    name: 'ModelFormDialog',
    props: ['visible', 'connection', 'editing', 'profiles', 'mode'],
    template: '<div v-if="visible" class="model-dialog-stub">{{ mode }} {{ editing?.name }}</div>',
  },
  CapabilitySuitePanel: { template: '<div class="probe-stub" />' },
  EmbeddingAdminContent: true,
  RerankerAdminContent: true,
}

async function renderView(connections: AiProviderConnection[] = []) {
  vi.mocked(adminAiProviderApi.listConnections).mockResolvedValue({ data: connections } as never)
  const wrapper = mount(AdminAiProvidersView, {
    global: { directives: { loading: () => undefined }, stubs },
  })
  await flushPromises()
  return wrapper
}

function buttonByText(wrapper: ReturnType<typeof mount>, text: string) {
  return wrapper.findAll('button').find((button) => button.text() === text)
}

beforeEach(() => {
  vi.resetAllMocks()
  vi.mocked(adminAiProviderApi.listConnections).mockResolvedValue({ data: [] } as never)
})

describe('AdminAiProvidersView connection × model structure', () => {
  it('renders each service-provider connection with its model tiles', async () => {
    const wrapper = await renderView([
      connection({
        models: [
          model(),
          model({ id: 'model-2', modelConfigId: 'model-config-2', name: '规划模型' }),
        ],
      }),
    ])
    expect(wrapper.findAll('.connection-group')).toHaveLength(1)
    expect(wrapper.findAll('.model-tile')).toHaveLength(2)
    expect(wrapper.find('.connection-group').text()).toContain('共享网关')
    expect(wrapper.text()).toContain('快速模型')
    expect(wrapper.text()).toContain('规划模型')
    expect(wrapper.text()).not.toContain('模型窗口档案')
    wrapper.unmount()
  })

  it('publishes a single model using ModelView.id and never modelConfigId', async () => {
    const wrapper = await renderView([connection()])
    await buttonByText(wrapper, '发布共享')!.trigger('click')
    await flushPromises()

    expect(adminAiProviderApi.publish).toHaveBeenCalledWith('model-1')
    expect(adminAiProviderApi.publish).not.toHaveBeenCalledWith('model-config-1')
    wrapper.unmount()
  })

  it('shows revoke for an already shared model and calls the same model id contract', async () => {
    const wrapper = await renderView([
      connection({
        models: [model({ shared: true, sharedStatus: 'PUBLISHED' })],
      }),
    ])
    expect(wrapper.text()).toContain('全站共享')
    await buttonByText(wrapper, '撤销共享')!.trigger('click')
    await flushPromises()
    expect(adminAiProviderApi.revoke).toHaveBeenCalledWith('model-1')
    wrapper.unmount()
  })

  it('opens the same connection dialog as personal mode with admin flag', async () => {
    const wrapper = await renderView([connection()])
    await buttonByText(wrapper, '编辑连接')!.trigger('click')
    await flushPromises()
    const dialog = wrapper.findComponent({ name: 'ProviderFormDialog' })
    expect(dialog.props('mode')).toBe('admin')
    expect(dialog.props('editing')).toMatchObject({ id: 'conn-1', name: '共享网关' })
    wrapper.unmount()
  })

  it('opens the model dialog for a connection', async () => {
    const wrapper = await renderView([connection()])
    await buttonByText(wrapper, '添加模型')!.trigger('click')
    await flushPromises()
    const dialog = wrapper.findComponent({ name: 'ModelFormDialog' })
    expect(dialog.props('mode')).toBe('admin')
    expect(dialog.props('connection')).toMatchObject({ id: 'conn-1' })
    wrapper.unmount()
  })

  it('shows an unknown load state when the connection list fails', async () => {
    vi.mocked(adminAiProviderApi.listConnections).mockRejectedValue(new Error('boom'))
    const wrapper = mount(AdminAiProvidersView, {
      global: { directives: { loading: () => undefined }, stubs },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('供应商列表加载失败')
    expect(wrapper.text()).not.toContain('还没有 AI 服务商')
    wrapper.unmount()
  })
})
