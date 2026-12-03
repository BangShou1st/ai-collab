// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AiModelSelector from './AiModelSelector.vue'
import { AI_MODEL_SELECTION_STORAGE_KEY } from './model-selection-storage'

const mocks = vi.hoisted(() => ({
  connections: vi.fn(),
  sharedProviders: vi.fn(),
}))

vi.mock('./user-ai-api', () => ({
  userAiApi: {
    connections: mocks.connections,
    sharedProviders: mocks.sharedProviders,
  },
}))

const stubs = {
  ElTooltip: {
    props: ['content', 'disabled'],
    template:
      '<div class="el-tooltip-stub" :data-content="content" :data-disabled="disabled"><slot /></div>',
  },
  ElSelect: {
    inheritAttrs: false,
    props: ['modelValue', 'disabled', 'loading', 'placeholder'],
    emits: ['update:modelValue'],
    template:
      '<div class="el-select-stub" v-bind="$attrs" :data-disabled="disabled"><button class="choose-shared" aria-label="选择共享模型" @click="$emit(\'update:modelValue\', \'shared-1\')" /><slot /></div>',
  },
  ElOptionGroup: {
    props: ['label'],
    template:
      '<div class="option-group" :data-label="label"><span>{{ label }}</span><slot /></div>',
  },
  ElOption: { props: ['label', 'value'], template: '<div class="option">{{ label }}</div>' },
  RouterLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
}

const response = <T>(data: T): { data: T } => ({ data })

function mountSelector(
  props: Partial<{
    modelValue: string | null
    preferStoredSelection: boolean
    disabled: boolean
    disabledReason: string
    contextTokensUsed: number | null
  }> = {},
) {
  return mount(AiModelSelector, {
    props: {
      modelValue: props.modelValue ?? null,
      preferStoredSelection: props.preferStoredSelection ?? true,
      disabled: props.disabled ?? false,
      disabledReason: props.disabledReason,
      contextTokensUsed: props.contextTokensUsed,
    },
    global: { stubs },
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  window.localStorage.clear()
  mocks.sharedProviders.mockResolvedValue(
    response([
      {
        id: 'shared-1',
        name: '全站快速模型',
        providerType: 'OPENAI_COMPATIBLE',
        modelName: 'shared-fast',
        enabled: true,
        status: 'PUBLISHED',
        capabilities: ['CHAT', 'STREAMING'],
        temperature: 0.2,
        maxOutputTokens: 8192,
        publishedAt: '2026-12-02T00:00:00Z',
        contextWindowTokens: 128000,
      },
    ]),
  )
  mocks.connections.mockResolvedValue(
    response([
      {
        id: 'conn-1',
        name: '我的网关',
        scope: 'PERSONAL',
        providerType: 'OPENAI_COMPATIBLE',
        baseUrl: 'https://gateway.example.com',
        apiPath: '/v1/chat/completions',
        enabled: true,
        hasApiKey: true,
        updatedAt: '2026-12-02T00:00:00Z',
        models: [
          {
            id: 'model-1',
            modelConfigId: 'model-config-1',
            name: '小窗口模型',
            modelName: 'small-model',
            enabled: true,
            shared: false,
            sharedStatus: 'UNPUBLISHED',
            temperature: 0.2,
            maxOutputTokens: 4096,
            contextWindowTokens: 64000,
            capabilities: ['CHAT'],
            hasApiKey: true,
            updatedAt: '2026-12-02T00:00:00Z',
            pricePer1kInput: null,
            pricePer1kOutput: null,
          },
        ],
      },
    ]),
  )
})

describe('AiModelSelector', () => {
  it('groups selectable models by shared and personal with model name and window', async () => {
    const wrapper = mountSelector()
    await flushPromises()

    expect(wrapper.find('.option-group[data-label="全站共享"]').exists()).toBe(true)
    expect(wrapper.find('.option-group[data-label="我的模型"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('全站快速模型 · shared-fast · 128K')
    expect(wrapper.text()).toContain('小窗口模型 · small-model · 64K')
    wrapper.unmount()
  })

  it('restores a valid recent selection without backend involvement', async () => {
    window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, 'model-config-1')
    const wrapper = mountSelector()
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual(['model-config-1'])
    wrapper.unmount()
  })

  it('does not load the global preference for a session-scoped selection', async () => {
    window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, 'model-config-1')
    const wrapper = mountSelector({ preferStoredSelection: false })
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(window.localStorage.getItem(AI_MODEL_SELECTION_STORAGE_KEY)).toBe('model-config-1')
    wrapper.unmount()
  })

  it('does not overwrite the global preference when the parent restores another model', async () => {
    window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, 'model-config-1')
    const wrapper = mountSelector()
    await flushPromises()

    await wrapper.setProps({ modelValue: 'shared-1' })

    expect(window.localStorage.getItem(AI_MODEL_SELECTION_STORAGE_KEY)).toBe('model-config-1')
    wrapper.unmount()
  })

  it('writes the global preference only after an explicit model choice', async () => {
    window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, 'model-config-1')
    const wrapper = mountSelector()
    await flushPromises()

    await wrapper.get('.choose-shared').trigger('click')

    expect(window.localStorage.getItem(AI_MODEL_SELECTION_STORAGE_KEY)).toBe('shared-1')
    wrapper.unmount()
  })

  it('clears a stale selected value without writing the stored preference', async () => {
    window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, 'deleted-model')
    const wrapper = mountSelector({ modelValue: 'deleted-model' })
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([null])
    expect(window.localStorage.getItem(AI_MODEL_SELECTION_STORAGE_KEY)).toBe('deleted-model')
    wrapper.unmount()
  })

  it('shows the auto-compaction hint when the selected window is over 80% used', async () => {
    const wrapper = mountSelector({ modelValue: 'model-config-1', contextTokensUsed: 60_000 })
    await flushPromises()

    expect(wrapper.text()).toContain('发送时将自动压缩早期对话')
    wrapper.unmount()
  })

  it('locks the control with a reason tooltip when disabled', async () => {
    const wrapper = mountSelector({
      modelValue: 'model-config-1',
      disabled: true,
      disabledReason: '当前运行进行中，结束后可切换模型',
    })
    await flushPromises()

    expect(wrapper.find('.el-select-stub').attributes('data-disabled')).toBe('true')
    expect(wrapper.find('.el-tooltip-stub').attributes('data-content')).toContain('当前运行进行中')
    wrapper.unmount()
  })

  it('offers a direct link to AI settings when no model is available', async () => {
    mocks.sharedProviders.mockResolvedValue(response([]))
    mocks.connections.mockResolvedValue(response([]))
    const wrapper = mountSelector()
    await flushPromises()

    expect(wrapper.text()).toContain('还没有可用模型')
    expect(wrapper.find('a[href="/settings/ai"]').text()).toContain('去 AI 设置添加模型')
    wrapper.unmount()
  })
})
