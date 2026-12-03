// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AdminOverviewView from './AdminOverviewView.vue'

const { users, providers, unreadCount, getConfig, getRuntimeStatus, push } = vi.hoisted(() => ({
  users: vi.fn(),
  providers: vi.fn(),
  unreadCount: vi.fn(),
  getConfig: vi.fn(),
  getRuntimeStatus: vi.fn(),
  push: vi.fn(),
}))

vi.mock('vue-router', () => ({ useRouter: () => ({ push }) }))
vi.mock('./admin-api', () => ({ adminApi: { users } }))
vi.mock('../../api/admin-ai-provider-api', () => ({ adminAiProviderApi: { list: providers } }))
vi.mock('../../api/admin-notification-api', () => ({ adminNotificationApi: { unreadCount } }))
vi.mock('./system-config-api', () => ({ systemConfigApi: { getConfig, getRuntimeStatus } }))

const stubs = {
  ElButton: {
    inheritAttrs: false,
    emits: ['click'],
    template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
  ElIcon: { template: '<span><slot /></span>' },
  ElCard: { template: '<section><slot name="header" /><slot /></section>' },
  ElTag: { template: '<span><slot /></span>' },
}

async function mountView() {
  const wrapper = mount(AdminOverviewView, { global: { stubs } })
  await flushPromises()
  return wrapper
}

describe('AdminOverviewView load failure', () => {
  beforeEach(() => {
    vi.resetAllMocks()
    users.mockResolvedValue({ data: [{ id: 'u1', status: 'ACTIVE' }] })
    providers.mockResolvedValue({ data: [{ id: 'p1', name: '书生', modelName: 'deepseek-v4.1-flash-1017', providerType: 'OPENAI', isShared: true }] })
    unreadCount.mockResolvedValue({ data: { unreadCount: 0 } })
    getConfig.mockResolvedValue({ data: {
      systemMaintenanceMode: false, agentEnabled: true, chatEnabled: true,
      ragRetrievalThreshold: 0.55, ragMaxSources: 12, publicRegistrationEnabled: false,
    } })
    getRuntimeStatus.mockResolvedValue({ data: {} })
  })

  it('does not show zero counts or disabled services when the overview request fails', async () => {
    users.mockRejectedValueOnce(new Error('offline'))
    const wrapper = await mountView()

    expect(wrapper.get('[role="alert"]').text()).toContain('平台概览暂时无法加载')
    expect(wrapper.find('.stat-grid').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('已停用')

    await wrapper.get('[role="alert"] button').trigger('click')
    await flushPromises()

    expect(users).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('书生')
    expect(wrapper.get('.stat-value').text()).toBe('1')
    expect(wrapper.text()).toContain('正常服务')
  })
})
