// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ModelFormDialog from './ModelFormDialog.vue'
import { BUILTIN_PROVIDER_PROFILES } from './provider-profiles'
import type { AiProviderConnection, AiProviderModel } from './user-ai-api'

const mocks = vi.hoisted(() => ({
  createConnectionModel: vi.fn(),
  updateConnectionModel: vi.fn(),
  adminCreateConnectionModel: vi.fn(),
  adminUpdateConnectionModel: vi.fn(),
  discoverConnectionModelMetadata: vi.fn(),
  adminDiscoverConnectionModelMetadata: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
}))

vi.mock('./user-ai-api', () => ({
  userAiApi: {
    createConnectionModel: mocks.createConnectionModel,
    updateConnectionModel: mocks.updateConnectionModel,
    discoverConnectionModelMetadata: mocks.discoverConnectionModelMetadata,
  },
}))
vi.mock('../../api/admin-ai-provider-api', () => ({
  adminAiProviderApi: {
    createConnectionModel: mocks.adminCreateConnectionModel,
    updateConnectionModel: mocks.adminUpdateConnectionModel,
    discoverConnectionModelMetadata: mocks.adminDiscoverConnectionModelMetadata,
  },
}))
vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.success, warning: mocks.warning },
}))
vi.mock('../../api/api-result', () => ({
  showApiError: vi.fn(),
}))

const stubs = {
  ElButton: { inheritAttrs: false, template: '<button v-bind="$attrs"><slot /></button>' },
  ElInput: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template:
      '<input class="el-input-stub" v-bind="$attrs" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  ElSelect: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template:
      '<select class="el-select-stub" v-bind="$attrs" :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><slot /></select>',
  },
  ElOption: { props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>' },
  ElInputNumber: {
    inheritAttrs: false,
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template:
      '<input v-bind="$attrs" type="number" :value="modelValue" @input="$emit(\'update:modelValue\', Number($event.target.value))" />',
  },
  ElSlider: {
    props: ['modelValue'],
    template: '<input class="el-slider-stub" type="range" :value="modelValue" />',
  },
  ElSwitch: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template:
      '<input class="el-switch-stub" type="checkbox" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  ElDialog: {
    props: ['modelValue', 'title'],
    emits: ['update:modelValue'],
    template:
      '<div class="el-dialog-stub" v-if="modelValue"><h2>{{ title }}</h2><slot /><slot name="footer" /></div>',
  },
  ElForm: { template: '<form><slot /></form>' },
  ElFormItem: {
    props: ['label'],
    template: '<label class="el-form-item-stub">{{ label }}<slot /></label>',
  },
  ElTag: { props: ['type'], template: '<span><slot /></span>' },
  ElIcon: { template: '<span><slot /></span>' },
}

const connection: AiProviderConnection = {
  id: 'conn-1',
  name: '生产网关',
  scope: 'PERSONAL',
  providerType: 'OPENAI_COMPATIBLE',
  baseUrl: 'https://gateway.example.com',
  apiPath: '/v1/chat/completions',
  enabled: true,
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  models: [],
}

const editing: AiProviderModel = {
  id: 'model-1',
  modelConfigId: 'model-1',
  name: '快速版',
  modelName: 'fast-model',
  enabled: false,
  shared: false,
  sharedStatus: 'UNPUBLISHED',
  temperature: 0.7,
  maxOutputTokens: 4096,
  contextWindowTokens: 128000,
  capabilities: ['CHAT'],
  hasApiKey: true,
  updatedAt: '2026-12-02T00:00:00Z',
  pricePer1kInput: 0.1,
  pricePer1kOutput: 0.2,
}

function mountDialog(
  props: { editing?: AiProviderModel | null; mode?: 'personal' | 'admin' } = {},
) {
  return mount(ModelFormDialog, {
    props: {
      visible: true,
      connection,
      editing: props.editing ?? null,
      mode: props.mode,
      profiles: BUILTIN_PROVIDER_PROFILES,
    },
    global: { stubs },
  })
}

function buttonByText(wrapper: ReturnType<typeof mountDialog>, text: string) {
  return wrapper.findAll('button').find((button) => button.text() === text)
}

const metadata = {
  id: 'discovered-model',
  displayName: 'Discovered',
  ownedBy: 'test',
  contextWindowTokens: 64000,
  maxInputTokens: 64000,
  maxOutputTokens: 16384,
  supportsTools: true,
  supportsReasoning: false,
  supportsStreaming: true,
  supportsStructuredOutput: true,
  metadataAvailable: true,
  reasoningLevels: [],
}

beforeEach(() => {
  vi.resetAllMocks()
  mocks.createConnectionModel.mockResolvedValue({ data: {} })
  mocks.updateConnectionModel.mockResolvedValue({ data: {} })
  mocks.adminCreateConnectionModel.mockResolvedValue({ data: {} })
  mocks.adminUpdateConnectionModel.mockResolvedValue({ data: {} })
  mocks.discoverConnectionModelMetadata.mockResolvedValue({ data: [metadata] })
  mocks.adminDiscoverConnectionModelMetadata.mockResolvedValue({ data: [metadata] })
})

describe('ModelFormDialog layout and defaults', () => {
  it('shows every parameter expanded and selects all capability pills by default', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.text()).toContain('上下文窗口')
    expect(wrapper.text()).toContain('最大输出')
    expect(wrapper.text()).toContain('采样温度')
    expect(wrapper.text()).toContain('启用状态')
    expect(wrapper.text()).toContain('模型能力')
    expect(wrapper.text()).not.toContain('窗口核实来源')
    expect(wrapper.find('.el-collapse').exists()).toBe(false)
    const active = wrapper.findAll('.capability-pill.is-active')
    expect(active).toHaveLength(4)
    expect(wrapper.findAll('.capability-pill')).toHaveLength(4)
    wrapper.unmount()
  })

  it('saves the model CRUD payload with preset window and all selected capabilities', async () => {
    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('[data-test="model-id"]').setValue('my-model')
    await wrapper.find('[data-test="model-name"]').setValue('我的模型')
    await buttonByText(wrapper, '128K')!.trigger('click')
    await buttonByText(wrapper, '添加模型')!.trigger('click')
    await flushPromises()

    expect(mocks.createConnectionModel).toHaveBeenCalledWith('conn-1', {
      name: '我的模型',
      modelName: 'my-model',
      enabled: true,
      temperature: 0.2,
      maxOutputTokens: 8192,
      capabilities: ['CHAT', 'STREAMING', 'STRUCTURED_OUTPUT', 'NATIVE_TOOLS'],
      contextWindowTokens: 128000,
      pricePer1kInput: null,
      pricePer1kOutput: null,
    })
    wrapper.unmount()
  })

  it('preserves an edited model and uses the admin update contract', async () => {
    const wrapper = mountDialog({ editing, mode: 'admin' })
    await flushPromises()
    expect((wrapper.find('[data-test="model-name"]').element as HTMLInputElement).value).toBe(
      '快速版',
    )
    expect(wrapper.findAll('.capability-pill.is-active')).toHaveLength(1)
    await buttonByText(wrapper, '保存模型')!.trigger('click')
    await flushPromises()
    expect(mocks.adminUpdateConnectionModel).toHaveBeenCalledWith(
      'conn-1',
      'model-1',
      expect.objectContaining({
        name: '快速版',
        modelName: 'fast-model',
        enabled: false,
        maxOutputTokens: 4096,
        contextWindowTokens: 128000,
        capabilities: ['CHAT'],
      }),
    )
    wrapper.unmount()
  })

  it('pulls model IDs from the connection and auto-fills metadata when untouched', async () => {
    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('button[title="拉取模型列表"]').trigger('click')
    await flushPromises()
    expect(mocks.discoverConnectionModelMetadata).toHaveBeenCalledWith('conn-1')

    const modelSelect = wrapper.find('[data-test="model-id"]')
    expect(modelSelect.element.tagName).toBe('SELECT')
    await modelSelect.setValue('discovered-model')
    await flushPromises()
    expect((wrapper.find('[data-test="model-max-output"]').element as HTMLInputElement).value).toBe(
      '16384',
    )
    expect(wrapper.findAll('.preset-pill.is-active')).toHaveLength(1)
    wrapper.unmount()
  })
})
