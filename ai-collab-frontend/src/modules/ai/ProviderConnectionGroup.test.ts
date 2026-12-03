// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import ProviderConnectionGroup from './ProviderConnectionGroup.vue'
import type { AiProviderConnection, AiProviderModel } from './user-ai-api'

const sharedModel: AiProviderModel = {
  id: 'shared-model-id',
  modelConfigId: 'shared-runtime-id',
  name: '书生',
  modelName: 'deepseek-v4.1-flash-1017',
  enabled: true,
  shared: true,
  sharedStatus: 'PUBLISHED',
  temperature: 0.2,
  maxOutputTokens: 8192,
  contextWindowTokens: 128000,
  capabilities: ['CHAT', 'STREAMING'],
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  pricePer1kInput: null,
  pricePer1kOutput: null,
  canManage: true,
}

function connection(
  canManageConnection: boolean,
  model = sharedModel,
): AiProviderConnection {
  return {
    id: 'connection-id',
    name: '书生',
    scope: 'PERSONAL',
    providerType: 'OPENAI_COMPATIBLE',
    baseUrl: 'https://api.example.com',
    apiPath: '/v1/chat/completions',
    enabled: true,
    hasApiKey: true,
    updatedAt: '2026-12-02T00:00:00Z',
    canManageConnection,
    models: [model],
  }
}

function mountGroup(value: AiProviderConnection) {
  return mount(ProviderConnectionGroup, {
    props: { mode: 'admin', connection: value },
    global: {
      stubs: {
        'el-button': { template: '<button><slot /></button>' },
        'el-tag': { template: '<span><slot /></span>' },
        'el-switch': { template: '<span class="switch-stub" />' },
        CapabilitySuitePanel: true,
      },
    },
  })
}

describe('ProviderConnectionGroup admin shared pool permissions', () => {
  it('leaves shared model actions visible but hides connection actions with private siblings', () => {
    const wrapper = mountGroup(connection(false))
    const buttons = wrapper.findAll('button').map(button => button.text())

    expect(wrapper.text()).toContain('连接设置由 owner 管理')
    expect(buttons).not.toContain('编辑连接')
    expect(buttons).not.toContain('删除连接')
    expect(buttons).not.toContain('添加模型')
    expect(buttons).toContain('编辑')
    expect(buttons).toContain('删除')

    wrapper.unmount()
  })

  it('keeps an orphaned or otherwise non-manageable shared snapshot read-only', () => {
    const wrapper = mountGroup(connection(false, { ...sharedModel, canManage: false }))
    const buttons = wrapper.findAll('button').map(button => button.text())

    expect(wrapper.text()).toContain('只读')
    expect(buttons).not.toContain('编辑')
    expect(buttons).not.toContain('删除')

    wrapper.unmount()
  })
})
