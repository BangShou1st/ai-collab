// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import CapabilitySuitePanel from './CapabilitySuitePanel.vue'
import type { AiProviderModel } from './user-ai-api'

const mocks = vi.hoisted(() => ({
  testConnectionModelCapability: vi.fn(),
  connectionModelProbeResults: vi.fn(),
  adminTestConnectionModelCapability: vi.fn(),
  adminConnectionModelProbeResults: vi.fn(),
}))

vi.mock('./user-ai-api', () => ({
  userAiApi: {
    testConnectionModelCapability: mocks.testConnectionModelCapability,
    connectionModelProbeResults: mocks.connectionModelProbeResults,
  },
}))
vi.mock('../../api/admin-ai-provider-api', () => ({
  adminAiProviderApi: {
    testConnectionModelCapability: mocks.adminTestConnectionModelCapability,
    connectionModelProbeResults: mocks.adminConnectionModelProbeResults,
  },
}))
vi.mock('../../api/api-result', () => ({
  showApiError: vi.fn(() => '探针失败'),
}))

const stubs = {
  ElButton: { inheritAttrs: false, template: '<button v-bind="$attrs"><slot /></button>' },
  ElDrawer: {
    props: ['modelValue', 'title'],
    template: '<aside v-if="modelValue" data-test="drawer"><slot /></aside>',
  },
  ElIcon: { template: '<span><slot /></span>' },
  ElTag: { props: ['type'], template: '<span><slot /></span>' },
}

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

function mountPanel(props: Partial<{ mode: 'personal' | 'admin'; model: AiProviderModel }> = {}) {
  return mount(CapabilitySuitePanel, {
    props: {
      mode: props.mode,
      connectionId: 'conn-1',
      model: props.model ?? model(),
      providerName: '生产网关',
    },
    global: { stubs },
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  mocks.testConnectionModelCapability.mockResolvedValue({ data: {} })
  mocks.connectionModelProbeResults.mockResolvedValue({
    data: [
      {
        mode: 'CONNECTIVITY',
        status: 'PASS',
        model: 'fast-model',
        detail: '真实生成通过',
        errorCode: null,
        latencyMs: 120,
        testedAt: '2026-12-02T00:00:00Z',
        stale: false,
      },
    ],
  })
  mocks.adminConnectionModelProbeResults.mockResolvedValue({ data: [] })
  mocks.adminTestConnectionModelCapability.mockResolvedValue({ data: {} })
})

describe('CapabilitySuitePanel single-model probe', () => {
  it('loads model-level evidence without issuing any automatic probes', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    expect(mocks.connectionModelProbeResults).toHaveBeenCalledWith('conn-1', 'model-1')
    expect(mocks.testConnectionModelCapability).not.toHaveBeenCalled()
    expect(wrapper.findAll('.capability-dot-item')).toHaveLength(4)
    expect(wrapper.text()).toContain('单模型探针')
    wrapper.unmount()
  })

  it('opens the drawer and runs only the selected model connectivity probe', async () => {
    mocks.connectionModelProbeResults.mockResolvedValue({ data: [] })
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="model-probe"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="drawer"]').exists()).toBe(true)
    expect(mocks.testConnectionModelCapability).toHaveBeenCalledWith(
      'conn-1',
      'model-1',
      'CONNECTIVITY',
    )
    expect(mocks.testConnectionModelCapability).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('switches the probe mode when another capability is chosen', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('[data-test="model-probe"]').trigger('click')
    await flushPromises()
    const streaming = wrapper.findAll('.probe-mode').find((item) => item.text() === '流式')
    await streaming!.trigger('click')
    await wrapper.find('[data-test="run-model-probe"]').trigger('click')
    await flushPromises()
    expect(mocks.testConnectionModelCapability).toHaveBeenLastCalledWith(
      'conn-1',
      'model-1',
      'STREAMING',
    )
    wrapper.unmount()
  })

  it('uses the admin probe endpoints in admin mode', async () => {
    const wrapper = mountPanel({ mode: 'admin' })
    await flushPromises()
    await wrapper.find('[data-test="model-probe"]').trigger('click')
    await flushPromises()
    expect(mocks.adminConnectionModelProbeResults).toHaveBeenCalledWith('conn-1', 'model-1')
    expect(mocks.adminTestConnectionModelCapability).toHaveBeenCalledWith(
      'conn-1',
      'model-1',
      'CONNECTIVITY',
    )
    wrapper.unmount()
  })
})
