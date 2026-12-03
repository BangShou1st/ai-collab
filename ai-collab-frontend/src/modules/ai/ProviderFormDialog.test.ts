// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ProviderFormDialog from './ProviderFormDialog.vue'
import { BUILTIN_PROVIDER_PROFILES } from './provider-profiles'
import type { AiProviderConnection } from './user-ai-api'

const mocks = vi.hoisted(() => ({
  createConnection: vi.fn(),
  updateConnection: vi.fn(),
  adminCreateConnection: vi.fn(),
  adminUpdateConnection: vi.fn(),
  success: vi.fn(),
}))

vi.mock('./user-ai-api', () => ({
  userAiApi: {
    createConnection: mocks.createConnection,
    updateConnection: mocks.updateConnection,
  },
}))
vi.mock('../../api/admin-ai-provider-api', () => ({
  adminAiProviderApi: {
    createConnection: mocks.adminCreateConnection,
    updateConnection: mocks.adminUpdateConnection,
  },
}))
vi.mock('element-plus', () => ({
  ElMessage: { success: mocks.success },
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
      '<input class="el-input-stub" :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
  },
  ElSelect: {
    props: ['modelValue'],
    emits: ['update:modelValue', 'change'],
    template:
      '<select class="el-select-stub" :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value); $emit(\'change\', $event.target.value)"><slot /></select>',
  },
  ElOption: { props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>' },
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
}

const editing: AiProviderConnection = {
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

function mountDialog(
  props: {
    visible?: boolean
    editing?: AiProviderConnection | null
    mode?: 'personal' | 'admin'
  } = {},
) {
  return mount(ProviderFormDialog, {
    props: {
      visible: props.visible ?? true,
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

beforeEach(() => {
  vi.resetAllMocks()
  mocks.createConnection.mockResolvedValue({ data: {} })
  mocks.updateConnection.mockResolvedValue({ data: {} })
  mocks.adminCreateConnection.mockResolvedValue({ data: {} })
  mocks.adminUpdateConnection.mockResolvedValue({ data: {} })
})

describe('ProviderFormDialog connection form', () => {
  it('opens fully expanded with warm-paper fields and no model/window controls', async () => {
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.text()).toContain('先接入一个服务商')
    expect(wrapper.text()).toContain('密钥只写不读')
    expect(wrapper.text()).not.toContain('模型容量')
    expect(wrapper.text()).not.toContain('窗口核实来源')
    expect(wrapper.find('.el-collapse').exists()).toBe(false)
    expect(
      (wrapper.find('[data-test="provider-base-url"]').element as HTMLInputElement).value,
    ).toBe('https://api.openai.com')
    wrapper.unmount()
  })

  it('creates a connection with name, protocol, endpoint and write-only key', async () => {
    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('[data-test="provider-name"]').setValue('我的网关')
    await wrapper.find('[data-test="provider-api-key"]').setValue('sk-test')
    await buttonByText(wrapper, '创建连接')!.trigger('click')
    await flushPromises()

    expect(mocks.createConnection).toHaveBeenCalledWith({
      name: '我的网关',
      providerType: 'OPENAI_COMPATIBLE',
      baseUrl: 'https://api.openai.com',
      apiPath: '/v1/chat/completions',
      apiKey: 'sk-test',
      enabled: true,
    })
    wrapper.unmount()
  })

  it('keeps an empty key as null on edit so the saved secret is not replaced', async () => {
    const wrapper = mountDialog({ editing })
    await flushPromises()
    expect((wrapper.find('[data-test="provider-api-key"]').element as HTMLInputElement).value).toBe(
      '',
    )
    await buttonByText(wrapper, '保存连接')!.trigger('click')
    await flushPromises()

    expect(mocks.updateConnection).toHaveBeenCalledWith(
      'conn-1',
      expect.objectContaining({
        apiKey: null,
        baseUrl: 'https://gateway.example.com',
      }),
    )
    wrapper.unmount()
  })

  it('uses the admin connection contract in admin mode', async () => {
    const wrapper = mountDialog({ editing, mode: 'admin' })
    await flushPromises()
    await buttonByText(wrapper, '保存连接')!.trigger('click')
    await flushPromises()
    expect(mocks.adminUpdateConnection).toHaveBeenCalledWith(
      'conn-1',
      expect.objectContaining({ name: '生产网关' }),
    )
    wrapper.unmount()
  })

  it('switches protocol defaults only when endpoint fields were untouched', async () => {
    const wrapper = mountDialog()
    await flushPromises()
    await wrapper.find('select.el-select-stub').setValue('GEMINI')
    await flushPromises()
    expect(
      (wrapper.find('[data-test="provider-base-url"]').element as HTMLInputElement).value,
    ).toBe('https://generativelanguage.googleapis.com')
    expect(
      (wrapper.find('[data-test="provider-api-path"]').element as HTMLInputElement).value,
    ).toBe('/v1beta/models/{model}:generateContent')

    await wrapper.find('[data-test="provider-base-url"]').setValue('https://custom.example.com')
    await wrapper.find('select.el-select-stub').setValue('ANTHROPIC')
    await flushPromises()
    expect(
      (wrapper.find('[data-test="provider-base-url"]').element as HTMLInputElement).value,
    ).toBe('https://custom.example.com')
    wrapper.unmount()
  })
})
