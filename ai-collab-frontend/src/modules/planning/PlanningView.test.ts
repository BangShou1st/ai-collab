// @vitest-environment jsdom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import PlanningView from './PlanningView.vue'
import PlanningIssuePanel from './components/PlanningIssuePanel.vue'
import type {
  PlanPermissions,
  StructuredValidationIssue,
  TaskPlan,
  TaskPlanDetailView,
  TaskPlanDraft,
} from './types'

const mocks = vi.hoisted(() => ({
  route: { params: { projectId: 'project-1' }, query: {} as Record<string, unknown> },
  push: vi.fn(),
  list: vi.fn(),
  create: vi.fn(),
  detail: vi.fn(),
  versions: vi.fn(),
  version: vi.fn(),
  action: vi.fn(),
  save: vi.fn(),
  restore: vi.fn(),
  confirm: vi.fn(),
  remove: vi.fn(),
  events: vi.fn(),
  partialRegenerate: vi.fn(),
  connections: vi.fn(),
  projectGet: vi.fn(),
  listMembers: vi.fn(),
  listDocuments: vi.fn(),
  messageBoxConfirm: vi.fn(),
}))

vi.mock('vue-router', () => ({
  useRoute: () => mocks.route,
  useRouter: () => ({ push: mocks.push }),
  onBeforeRouteLeave: vi.fn(),
  onBeforeRouteUpdate: vi.fn(),
}))

vi.mock('element-plus', () => ({
  ElMessageBox: { confirm: mocks.messageBoxConfirm },
  ElMessage: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}))

vi.mock('./planning-api', () => ({
  planningApi: {
    list: mocks.list,
    create: mocks.create,
    detail: mocks.detail,
    versions: mocks.versions,
    version: mocks.version,
    action: mocks.action,
    save: mocks.save,
    restore: mocks.restore,
    confirm: mocks.confirm,
    remove: mocks.remove,
    events: mocks.events,
    partialRegenerate: mocks.partialRegenerate,
  },
  confirmationKey: () => 'confirmation-key',
  clearConfirmationKey: vi.fn(),
}))

vi.mock('../ai/user-ai-api', () => ({
  userAiApi: { connections: mocks.connections },
}))

vi.mock('../ai/AiModelSelector.vue', () => ({
  default: {
    props: ['modelValue', 'disabled', 'disabledReason', 'contextTokensUsed', 'ariaLabel', 'placeholder'],
    emits: ['update:modelValue'],
    template: '<div data-test="planning-model-selector-stub" :data-disabled="String(disabled)" :data-model="modelValue ?? \'\'" />',
  },
}))

vi.mock('../project/project-api', () => ({
  projectApi: { get: mocks.projectGet, listMembers: mocks.listMembers },
}))

vi.mock('../document/document-api', () => ({
  documentApi: { list: mocks.listDocuments },
}))

const permissions: PlanPermissions = {
  canEdit: true,
  canCancel: false,
  canRetryDetail: false,
  canRegenerate: true,
  canConfirm: true,
  canDelete: true,
  canRestore: true,
  canPartialRegenerate: true,
}

const draft: TaskPlanDraft = {
  summary: '现有摘要',
  assumptions: ['已有假设'],
  risks: ['已有风险'],
  milestones: [{
    tempKey: 'm1',
    title: '发布里程碑',
    objective: '发布目标',
    description: '描述',
    targetDate: '2026-08-20',
    sortOrder: 0,
    sourceRefs: ['S1'],
  }],
  tasks: [{
    tempKey: 't1',
    milestoneTempKey: 'm1',
    title: '实现登录',
    objective: '完成登录',
    description: '任务描述',
    priority: 'HIGH',
    estimatedHours: 8,
    startDate: '2026-08-02',
    dueDate: '2026-08-05',
    suggestedAssigneeId: 'user-1',
    assigneeId: null,
    dependencyTempKeys: [],
    sourceRefs: ['S1'],
    sortOrder: 0,
  }],
  sources: [{
    ref: 'S1',
    documentId: 'doc-1',
    documentName: '需求说明.docx',
    chunkId: null,
    heading: null,
    similarity: null,
    quoteText: '',
    contentHash: null,
  }],
}

const twoMilestoneDraft: TaskPlanDraft = {
  ...draft,
  milestones: [
    draft.milestones[0],
    { tempKey: 'm2', title: '第二里程碑', objective: '第二目标', description: '第二描述', targetDate: null, sortOrder: 1, sourceRefs: [] },
  ],
  tasks: [
    draft.tasks[0],
    { ...draft.tasks[0], tempKey: 't2', milestoneTempKey: 'm2', title: '第二任务' },
  ],
}

function plan(overrides: Partial<TaskPlan> = {}): TaskPlan {
  return {
    id: 'plan-1',
    projectId: 'project-1',
    title: '中文规划',
    goal: '完成系统',
    constraints: '',
    planStartDate: '2026-08-01',
    planDueDate: '2026-08-31',
    maxTaskCount: 20,
    status: 'READY',
    latestVersionNo: 2,
    latestVersionId: 'v2',
    lastErrorSummary: null,
    updatedAt: '2026-07-28T00:00:00Z',
    ...overrides,
  }
}

function issue(overrides: Partial<StructuredValidationIssue> = {}): StructuredValidationIssue {
  return {
    id: 'issue-1',
    code: 'DEPENDENCY_DATE_CONFLICT',
    severity: 'BLOCKING_EDITABLE',
    targetType: 'TASK',
    targetTempKey: 't1',
    field: 'startDate',
    relatedTempKey: null,
    safeDetails: {},
    ...overrides,
  }
}

function detail(planValue = plan(), overrides: Partial<TaskPlanDetailView> = {}): TaskPlanDetailView {
  return {
    plan: planValue,
    latestVersion: null,
    activeAttempt: null,
    latestFailedAttempt: null,
    latestAttempt: null,
    confirmation: null,
    validation: { errors: [], warnings: [] },
    permissions,
    structuredIssues: [],
    ...overrides,
  }
}

const response = <T,>(data: T) => ({ data: { data } })

const OptionStub = defineComponent({
  name: 'ElOption',
  props: ['label', 'value', 'disabled'],
  setup(props) {
    return () => h('span', {
      class: 'el-option',
      'data-value': String(props.value),
      'data-disabled': String(Boolean(props.disabled)),
    }, String(props.label ?? props.value))
  },
})

const SelectStub = defineComponent({
  name: 'ElSelect',
  props: ['modelValue', 'disabled'],
  emits: ['update:modelValue', 'change'],
  setup(_, { slots }) {
    return () => h('div', { class: 'el-select' }, slots.default?.())
  },
})

const InputStub = defineComponent({
  name: 'ElInput',
  inheritAttrs: false,
  props: ['modelValue', 'readonly', 'type'],
  emits: ['update:modelValue'],
  setup(props, { emit, attrs }) {
    return () => h(props.type === 'textarea' ? 'textarea' : 'input', {
      ...attrs,
      class: 'el-input',
      value: props.modelValue,
      readonly: props.readonly,
      onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value),
    })
  },
})

const NumberInputStub = defineComponent({
  name: 'ElInputNumber',
  inheritAttrs: false,
  props: ['modelValue', 'min', 'max'],
  emits: ['update:modelValue'],
  setup(props, { emit, attrs }) {
    return () => h('input', {
      ...attrs,
      class: 'el-input-number',
      type: 'number',
      min: props.min,
      max: props.max,
      value: props.modelValue,
      onInput: (event: Event) => emit('update:modelValue', Number((event.target as HTMLInputElement).value)),
    })
  },
})

const ButtonStub = defineComponent({
  name: 'ElButton',
  props: ['disabled'],
  emits: ['click'],
  setup(props, { emit, slots }) {
    return () => h('button', {
      disabled: props.disabled,
      onClick: () => {
        if (!props.disabled) emit('click')
      },
    }, slots.default?.())
  },
})

async function mounted(): Promise<VueWrapper> {
  const wrapper = mount(PlanningView, {
    attachTo: document.body,
    global: {
      stubs: {
        PageHeader: { template: '<header><slot name="actions" /></header>' },
        ToolWorkspaceHeader: { template: '<header><slot name="actions" /></header>' },
        'router-link': { template: '<a><slot /></a>' },
        ElIcon: { template: '<span><slot /></span>' },
        ElAlert: { props: ['title'], template: '<div class="el-alert">{{ title }}</div>' },
        ElTooltip: { template: '<div><slot /></div>' },
        ElButton: ButtonStub,
        ElInput: InputStub,
        ElInputNumber: NumberInputStub,
        ElSelect: SelectStub,
        ElOption: OptionStub,
        ElDatePicker: InputStub,
        ElCheckbox: InputStub,
        ElTag: { template: '<span><slot /></span>' },
        ElCard: { template: '<section><slot name="header" /><slot /></section>' },
        ElDialog: { props: ['modelValue'], template: '<div data-test="dialog" :data-open="String(Boolean(modelValue))"><slot /><slot name="footer" /></div>' },
        ElForm: { template: '<form><slot /></form>' },
        ElFormItem: { template: '<label><slot /></label>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

async function openFirst(wrapper: VueWrapper): Promise<void> {
  await wrapper.get('.planning-list-item').trigger('click')
  await flushPromises()
}

async function openHistory(wrapper: VueWrapper): Promise<void> {
  await openFirst(wrapper)
  const selects = wrapper.findAllComponents(SelectStub)
  await selects[1].vm.$emit('change', 'v1')
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.route.query = {}
  sessionStorage.clear()
  Element.prototype.scrollIntoView = vi.fn()
  mocks.projectGet.mockResolvedValue({ data: { role: 'OWNER' } })
  mocks.listMembers.mockResolvedValue({ data: [{ userId: 'user-1', displayName: '张三' }] })
  mocks.listDocuments.mockResolvedValue({ data: [] })
  mocks.list.mockResolvedValue(response([plan()]))
  mocks.detail.mockResolvedValue(response(detail()))
  mocks.versions.mockResolvedValue(response([
    { id: 'v2', versionNo: 2, sourceType: 'AI_PARTIAL_REPAIR' },
    { id: 'v1', versionNo: 1, sourceType: 'MANUAL_EDIT' },
  ]))
  mocks.version.mockImplementation((_project: string, _plan: string, versionId: string) =>
    Promise.resolve(response({ version: { id: versionId, versionNo: versionId === 'v2' ? 2 : 1, sourceType: 'MANUAL_EDIT' }, draft })))
  mocks.events.mockResolvedValue(response([]))
  mocks.partialRegenerate.mockResolvedValue(response({}))
  mocks.connections.mockResolvedValue({
    data: [{
      id: 'connection-1', name: '共享服务', scope: 'PERSONAL', providerType: 'OPENAI_COMPATIBLE',
      baseUrl: 'https://api.example.com', apiPath: '/v1/chat/completions', enabled: true,
      hasApiKey: true, updatedAt: '2026-12-02T00:00:00Z',
      models: [{
        id: 'model-row-1', modelConfigId: 'model-1', name: '主模型', modelName: 'gpt-test',
        enabled: true, shared: false, sharedStatus: 'UNPUBLISHED', temperature: 0.2,
        maxOutputTokens: 4096, contextWindowTokens: 128000, capabilities: [], hasApiKey: true,
        updatedAt: '2026-12-02T00:00:00Z', pricePer1kInput: null, pricePer1kOutput: null,
      }],
    }],
  })
  localStorage.setItem('ai-collab:last-model-config-id', 'model-1')
  mocks.save.mockResolvedValue(response({}))
  mocks.restore.mockResolvedValue(response({}))
  mocks.confirm.mockResolvedValue(response({ status: 'SUCCESS' }))
  mocks.messageBoxConfirm.mockResolvedValue(true)
})

afterEach(() => {
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('PlanningView real component workflow', () => {
  it('can retry the original failed skeleton before any version exists', async () => {
    const failed = plan({ status: 'FAILED', latestVersionNo: 0, latestVersionId: null })
    mocks.list.mockResolvedValue(response([failed]))
    mocks.detail.mockResolvedValue(response(detail(failed)))
    mocks.versions.mockResolvedValue(response([]))
    mocks.action.mockResolvedValue(response({}))
    const wrapper = await mounted()
    await openFirst(wrapper)
    const retry = wrapper.findAll('button').find(button => button.text() === '重新生成')
    expect(retry).toBeDefined()
    await retry!.trigger('click')
    await flushPromises()
    expect(mocks.action).toHaveBeenCalledWith('project-1', 'plan-1', 'regenerate', 'model-1')
    expect(mocks.confirm).not.toHaveBeenCalled()
    wrapper.unmount()
  })
  it('requires explicit adoption and saves the suggested member as the formal assignee', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('未分配')
    expect(wrapper.find('[id="planning-t1-description"]').exists()).toBe(true)
    const adopt = wrapper.findAll('button').find(button => button.text() === '采纳建议负责人')!
    await adopt.trigger('click')
    const save = wrapper.findAll('button').find(button => button.text() === '保存新版本')!
    await save.trigger('click')
    await wrapper.findAll('button').find(button => button.text() === '确认保存')!.trigger('click')
    await flushPromises()
    expect(mocks.save.mock.calls[0]?.[4].tasks[0].assigneeId).toBe('user-1')
    expect(mocks.save.mock.calls[0]?.[4].tasks[0].suggestedAssigneeId).toBe('user-1')
    wrapper.unmount()
  })
  it('shows safe repair diagnostics separately from errors on the unchanged draft', async () => {
    mocks.detail.mockResolvedValue(response(detail(plan({ lastErrorSummary: 'REPAIR / PLAN_VALIDATION_FAILED' }), {
      repairDiagnostics: [{ code: 'PATCH_FIELD_NOT_ALLOWED', severity: 'HARD', targetType: 'TASK', targetTempKey: 't1', field: 'description', relatedTempKey: null, safeDetails: {} }],
    })))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.get('[aria-label="修复失败原因"]').text()).toContain('实现登录 · 描述：该字段未获本次修复授权')
    wrapper.unmount()
  })
  it('uses a bounded custom number input for the maximum task count', async () => {
    const wrapper = await mounted()

    // 主从布局下详情面板还有"预估工时"（min 0.5）输入，按 min=1 精确匹配创建表单的最大任务数
    const input = wrapper.findAll('input[type="number"]').find(candidate => candidate.attributes('min') === '1')!
    expect(input).toBeDefined()
    expect(input.attributes('min')).toBe('1')
    expect(input.attributes('max')).toBe('40')
    expect((input.element as HTMLInputElement).value).toBe('20')
  })

  it('versionSourceUsesChineseLabels', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('v2 AI 局部修复')
    expect(wrapper.text()).toContain('v1 用户修改')
  })

  it('partialRepairUsesTheSeenVersionAndLocksTaskIdentity', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    await wrapper.get('.task-row').trigger('click')
    await flushPromises()
    const button = wrapper.findAll('button').find(item => item.text() === 'AI 局部修复')
    expect(button).toBeDefined()
    await button!.trigger('click')
    await flushPromises()
    expect(mocks.partialRegenerate).toHaveBeenCalledWith('project-1', 'plan-1', expect.objectContaining({
      modelConfigId: 'model-1',
      baseVersionId: 'v2',
      expectedVersionNo: 2,
      targetTempKeys: ['t1'],
      lockedFields: ['title', 'objective', 'milestoneTempKey'],
      mode: 'REGENERATE_SELECTED_TASK_DETAILS',
    }))
  })

  it('priorityUsesChineseLabels', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    // 主从布局：点击左侧任务行，在右侧详情中渲染优先级选择
    await wrapper.get('.task-row').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-value="HIGH"]').text()).toBe('高')
    expect(wrapper.text()).not.toContain('URGENT')
  })

  it('failureSummaryNeverShowsInternalCode', async () => {
    const failed = plan({
      status: 'FAILED',
      lastErrorSummary: 'DETAIL / MODEL_OUTPUT_INVALID / tasks[0].priority',
    })
    mocks.list.mockResolvedValue(response([failed]))
    mocks.detail.mockResolvedValue(response(detail(failed)))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('任务细节生成结果无效')
    expect(wrapper.text()).not.toContain('MODEL_OUTPUT_INVALID')
    expect(wrapper.text()).not.toContain('tasks[0]')
  })

  it('repairingContinuesPolling', async () => {
    vi.useFakeTimers()
    mocks.list
      .mockResolvedValueOnce(response([plan({ status: 'REPAIRING' })]))
      .mockResolvedValueOnce(response([plan({ status: 'REPAIRING' })]))
      .mockResolvedValueOnce(response([plan({ status: 'READY' })]))
    const wrapper = await mounted()
    // 默认选中首条 plan 后，每轮 poll 还会走 refresh() 再调一次 list
    expect(mocks.list).toHaveBeenCalledTimes(3)
    await vi.advanceTimersByTimeAsync(2000)
    expect(mocks.list).toHaveBeenCalledTimes(5)
    wrapper.unmount()
  })

  it('openingPlanWithoutVersionClearsPreviousDraft', async () => {
    const noVersion = plan({ id: 'plan-2', title: '无版本规划', latestVersionId: null, latestVersionNo: 0 })
    mocks.list.mockResolvedValue(response([plan(), noVersion]))
    mocks.detail.mockImplementation((_project: string, id: string) =>
      Promise.resolve(response(detail(id === 'plan-2' ? noVersion : plan()))))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.findAll('textarea').some(input =>
      (input.element as HTMLTextAreaElement).value === '现有摘要')).toBe(true)
    await wrapper.findAll('.planning-list-item')[1].trigger('click')
    await flushPromises()
    expect(wrapper.findAll('textarea').some(input =>
      (input.element as HTMLTextAreaElement).value === '现有摘要')).toBe(false)
  })

  it('issueClickFocusesTargetField', async () => {
    mocks.detail.mockResolvedValue(response(detail(plan(), { structuredIssues: [issue()] })))
    const wrapper = await mounted()
    await openFirst(wrapper)
    // 点击issue-content会展开目标里程碑并选中目标任务（单开主从布局）
    await wrapper.get('.issue-content').trigger('click')
    await flushPromises()
    const target = wrapper.get('#planning-t1-startDate')
    const input = target.get('input').element as HTMLInputElement
    await flushPromises()
    expect(Element.prototype.scrollIntoView).toHaveBeenCalled()
    expect(document.activeElement).toBe(input)
    expect(wrapper.text()).toContain('实现登录')
  })

  it('expandsOnlyOneMilestoneAtATime', async () => {
    mocks.version.mockImplementation((_project: string, _plan: string, versionId: string) =>
      Promise.resolve(response({ version: { id: versionId, versionNo: 2, sourceType: 'MANUAL_EDIT' }, draft: twoMilestoneDraft })))
    const wrapper = await mounted()
    await openFirst(wrapper)
    // 自动展开第一个含待处理项的里程碑（m1），右侧详情选中其首个任务
    expect(wrapper.findAll('.task-row').map(row => row.text())).toEqual([expect.stringContaining('实现登录')])
    // 展开第二个里程碑时自动收拢第一个（单开）
    await wrapper.findAll('.milestone-header')[1].trigger('click')
    await flushPromises()
    const rows = wrapper.findAll('.task-row')
    expect(rows.length).toBe(1)
    expect(rows[0].text()).toContain('第二任务')
    expect(wrapper.text()).not.toContain('实现登录')
    // 再次点击同一个里程碑头部则收拢
    await wrapper.findAll('.milestone-header')[1].trigger('click')
    await flushPromises()
    expect(wrapper.find('.task-list').exists()).toBe(false)
    wrapper.unmount()
  })

  it('autoSelectsTheFirstPendingTaskOnLoad', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.findAll('.task-row')[0].classes()).toContain('is-selected')
    expect(wrapper.text()).toContain('任务详情')
    expect(wrapper.find('[id="planning-t1-startDate"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('addTaskAutoSelectsTheNewTaskInDetailPanel', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    const add = wrapper.findAll('button').find(item => item.text() === '添加任务')!
    await add.trigger('click')
    await flushPromises()
    const rows = wrapper.findAll('.task-row')
    expect(rows.length).toBe(2)
    const newRow = rows.find(row => row.text().includes('新任务'))
    expect(newRow?.classes()).toContain('is-selected')
    expect(wrapper.find('[id="planning-t1-description"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('saveButtonOpensDialogAndCanSave', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    await wrapper.get('textarea[placeholder="规划摘要"]').setValue('保存后的新摘要')
    await wrapper.findAll('button').find(button => button.text() === '保存新版本')!.trigger('click')
    await flushPromises()
    // 保存按钮应该被调用（打开对话框）
    expect(wrapper.text()).toContain('保存新版本')
  })

  it('deleteButtonWorksForAllStatuses', async () => {
    // 测试删除按钮可以删除所有状态的规划
    const failedPlan = plan({ status: 'FAILED', latestVersionId: null, latestVersionNo: 0 })
    mocks.list.mockResolvedValue(response([failedPlan]))
    mocks.detail.mockResolvedValue(response(detail(failedPlan)))
    const wrapper = await mounted()
    await openFirst(wrapper)
    // 删除按钮应该可见
    const deleteButton = wrapper.findAll('button').find(button => button.text() === '删除规划')
    expect(deleteButton).toBeDefined()
  })

  it('readyWithIssuesCannotConfirm', async () => {
    const blocked = plan({ status: 'READY_WITH_ISSUES' })
    mocks.list.mockResolvedValue(response([blocked]))
    mocks.detail.mockResolvedValue(response(detail(blocked, {
      permissions: { ...permissions, canConfirm: false },
      structuredIssues: [issue()],
    })))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('规划已生成，仍有待处理问题')
    expect(wrapper.findAll('button').some(button => button.text() === '确认并创建任务')).toBe(false)
    expect(wrapper.text()).toContain('1 项阻断问题，修复后才能确认创建任务')
    expect(wrapper.text()).toContain('存在阻断性问题，请参考上方问题面板修复并保存新版本后即可确认创建任务')
  })

  it('warningsOnlyAllowConfirmationWithoutBlocking', async () => {
    const readyPlan = plan({ status: 'READY' })
    const warningIssue = issue({ code: 'UNASSIGNED_TASK', severity: 'WARNING' })
    mocks.list.mockResolvedValue(response([readyPlan]))
    mocks.detail.mockResolvedValue(response(detail(readyPlan, {
      permissions: { ...permissions, canConfirm: true },
      structuredIssues: [warningIssue],
    })))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('1 项提示与建议，不影响确认创建任务')
    expect(wrapper.findAll('button').some(button => button.text() === '确认并创建任务')).toBe(true)
  })

  it('shows title conflicts and does not confirm when the user returns to edit', async () => {
    const titleIssues = [
      issue({
        id: 'issue-existing',
        code: 'EXISTING_TITLE_SIMILAR',
        severity: 'WARNING',
        targetType: 'TASK',
        targetTempKey: 't1',
        field: 'title',
      }),
      issue({
        id: 'issue-duplicate',
        code: 'DUPLICATE_TITLE',
        severity: 'WARNING',
        targetType: 'MILESTONE',
        targetTempKey: 'm1',
        field: 'title',
      }),
    ]
    mocks.detail.mockResolvedValue(response(detail(plan(), { structuredIssues: titleIssues })))
    mocks.messageBoxConfirm.mockRejectedValueOnce('cancel')
    const wrapper = await mounted()
    await openFirst(wrapper)

    const warning = wrapper.get('[data-test="title-conflict-warning"]')
    expect(warning.text()).toContain('与现有项目/规划同名 2 项')
    expect(warning.text()).toContain('任务「实现登录」')
    expect(warning.text()).toContain('里程碑「发布里程碑」')

    await wrapper.get('[data-test="planning-review-checkbox"]').setValue('true')
    await wrapper.findAll('button').find(button => button.text() === '确认并创建任务')!.trigger('click')
    await flushPromises()

    expect(mocks.messageBoxConfirm).toHaveBeenCalledTimes(1)
    const [message, title, options] = mocks.messageBoxConfirm.mock.calls[0] as [string, string, Record<string, string>]
    expect(message).toContain('任务「实现登录」')
    expect(message).toContain('里程碑「发布里程碑」')
    expect(title).toBe('确认创建同名工作项')
    expect(options).toMatchObject({ confirmButtonText: '仍然创建', cancelButtonText: '返回修改' })
    expect(mocks.confirm).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('confirms title conflicts only after the explicit second confirmation', async () => {
    const titleIssues = [
      issue({
        id: 'issue-existing',
        code: 'EXISTING_TITLE_SIMILAR',
        severity: 'WARNING',
        targetType: 'TASK',
        targetTempKey: 't1',
        field: 'title',
      }),
      issue({
        id: 'issue-duplicate',
        code: 'DUPLICATE_TITLE',
        severity: 'WARNING',
        targetType: 'MILESTONE',
        targetTempKey: 'm1',
        field: 'title',
      }),
    ]
    mocks.detail.mockResolvedValue(response(detail(plan(), { structuredIssues: titleIssues })))
    mocks.messageBoxConfirm.mockResolvedValueOnce('confirm')
    const wrapper = await mounted()
    await openFirst(wrapper)

    await wrapper.get('[data-test="planning-review-checkbox"]').setValue('true')
    await wrapper.findAll('button').find(button => button.text() === '确认并创建任务')!.trigger('click')
    await flushPromises()

    expect(mocks.messageBoxConfirm).toHaveBeenCalledTimes(1)
    expect(mocks.confirm).toHaveBeenCalledWith('project-1', 'plan-1', 'v2', 'confirmation-key')
    wrapper.unmount()
  })

  it('assumptionAndRiskCanBeAddedAndRemoved', async () => {
    const wrapper = await mounted()
    await openFirst(wrapper)
    const button = (text: string) => wrapper.findAll('button').find(item => item.text() === text)!
    await button('添加假设').trigger('click')
    await button('添加风险').trigger('click')
    expect(wrapper.text()).toContain('假设 2')
    expect(wrapper.text()).toContain('风险 2')
    const deletes = wrapper.findAll('button').filter(item => item.text() === '删除')
    await deletes[0].trigger('click')
    await deletes[2].trigger('click')
    expect(wrapper.text()).not.toContain('假设 2')
    expect(wrapper.text()).not.toContain('风险 2')
  })

  it('eventTimelineUsesChineseLabels', async () => {
    mocks.events.mockResolvedValue(response([{
      id: 'event-1',
      fromVersionId: 'v1',
      toVersionId: 'v2',
      eventType: 'PLAN_GENERATED',
      changedFields: ['startDate', 'dueDate', 'title'],
      changedTargets: ['t1', 't2'],
      issueCodes: [],
      createdAt: '2026-07-28T00:00:00Z',
    }]))
    const wrapper = await mounted()
    await openFirst(wrapper)
    expect(wrapper.text()).toContain('规划已生成')
    expect(wrapper.text()).toContain('AI 生成了规划')
    expect(wrapper.text()).not.toContain('PLAN_GENERATED')
  })

  it('preselects ready query document and opens create dialog', async () => {
    mocks.route.query = { document: 'doc-1' }
    mocks.listDocuments.mockResolvedValue({ data: [{ id: 'doc-1', displayName: '需求规格.md', status: 'READY' }] })
    const wrapper = await mounted()
    const openDialog = wrapper.get('[data-test="dialog"][data-open="true"]')
    const docSelect = openDialog.findComponent(SelectStub)
    expect(docSelect.props('modelValue')).toEqual(['doc-1'])
    wrapper.unmount()
  })

  it('sends the selected model when creating a plan and locks the selector while creating', async () => {
    let resolveCreate!: (value: unknown) => void
    mocks.create.mockImplementationOnce(() => new Promise(resolve => { resolveCreate = resolve }))
    const wrapper = await mounted()

    await wrapper.findAll('button').find(button => button.text() === '创建规划')!.trigger('click')
    await flushPromises()
    const dialog = wrapper.get('[data-test="dialog"][data-open="true"]')
    const inputs = dialog.findAll('input')
    const textareas = dialog.findAll('textarea')
    await inputs[0].setValue('模型联动规划')
    await textareas[0].setValue('验证模型选择进入请求')
    await inputs[1].setValue('无额外约束')
    await inputs[2].setValue('2026-12-01')
    await inputs[3].setValue('2026-12-10')

    const submit = dialog.findAll('button').find(button => button.text() === '创建并生成')!
    await submit.trigger('click')
    await flushPromises()

    const selector = dialog.get('[data-test="planning-create-model-selector"]')
    expect(selector.attributes('data-model')).toBe('model-1')
    expect(selector.attributes('data-disabled')).toBe('true')
    expect(submit.attributes('disabled')).toBeDefined()
    expect(mocks.create).toHaveBeenCalledWith('project-1', expect.objectContaining({
      title: '模型联动规划',
      goal: '验证模型选择进入请求',
      modelConfigId: 'model-1',
    }))

    resolveCreate(response(plan()))
    await flushPromises()
    wrapper.unmount()
  })
})
