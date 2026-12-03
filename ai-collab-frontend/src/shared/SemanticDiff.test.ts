// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import SemanticDiff from './SemanticDiff.vue'

const taskUpdate = {
  operation: 'UPDATE',
  before: { id: 't1', projectId: 'p', title: '联调', status: 'IN_PROGRESS', priority: 'HIGH', assigneeId: null, dueDate: '2026-09-12', version: 3 },
  after: { status: 'DONE', dueDate: '2026-09-10' },
}
const taskCreate = {
  operation: 'CREATE',
  after: { title: '新任务', status: 'TODO', priority: 'MEDIUM', description: 'desc', id: 't2', version: 0 },
}
const milestoneUpdate = {
  operation: 'UPDATE',
  before: { id: 'm1', name: '里程碑一', status: 'ACTIVE', targetDate: '2026-10-01' },
  after: { id: 'm1', name: '里程碑一', status: 'COMPLETED', targetDate: '2026-10-01' },
}

function textOf(wrapper: ReturnType<typeof mount>): string {
  const rows = wrapper.findAll('.semantic-diff__row').map((r) => r.text().replace(/\s+/g, ' '))
  return rows.join(' | ')
}

describe('SemanticDiff real shapes', () => {
  it('task UPDATE shows only changed fields in Chinese', () => {
    const w = mount(SemanticDiff, { props: { diff: taskUpdate } })
    const t = textOf(w)
    expect(t).toContain('状态')
    expect(t).toContain('进行中')
    expect(t).toContain('已完成')
    expect(t).toContain('截止日期')
    expect(t).toContain('09/12')
    expect(t).toContain('09/10')
    expect(t).not.toContain('version')
    expect(t).not.toContain('projectId')
    expect(t).not.toContain('标题')
  })
  it('task CREATE shows after fields with unset before', () => {
    const w = mount(SemanticDiff, { props: { diff: taskCreate } })
    const t = textOf(w)
    expect(t).toContain('标题')
    expect(t).toContain('新任务')
    expect(t).toContain('未设置')
    expect(t).not.toContain('[object Object]')
  })
  it('milestone UPDATE hides unchanged name and target', () => {
    const w = mount(SemanticDiff, { props: { diff: milestoneUpdate } })
    const t = textOf(w)
    expect(t).toContain('状态')
    expect(t).not.toContain('里程碑一')
    expect(t).not.toContain('目标日期')
  })
  it('never renders [object Object] for nested values', () => {
    const w = mount(SemanticDiff, { props: { diff: { operation: 'CREATE', after: { title: 'x', meta: { a: 1, b: 2 } } } } })
    expect(textOf(w)).not.toContain('[object Object]')
  })
  it('hides assignee and milestone IDs when nested before/after names are present', () => {
    const w = mount(SemanticDiff, { props: { diff: {
      before: { assigneeId: 'assignee-old-id', assigneeName: '旧负责人', milestoneId: 'milestone-old-id', milestoneName: '旧里程碑' },
      after: { assigneeId: 'assignee-new-id', assigneeName: '新负责人', milestoneId: 'milestone-new-id', milestoneName: '新里程碑' },
    } } })

    const rows = w.findAll('.semantic-diff__row')
    const visible = textOf(w)
    expect(visible).toContain('旧负责人')
    expect(visible).toContain('新负责人')
    expect(visible).toContain('旧里程碑')
    expect(visible).toContain('新里程碑')
    expect(visible).not.toContain('assignee-old-id')
    expect(visible).not.toContain('milestone-new-id')
    expect(rows.map(row => row.attributes('data-field-key'))).toEqual(['assigneeName', 'milestoneName'])
  })
  it('hides IDs in flat changes when readable names are present', () => {
    const w = mount(SemanticDiff, { props: { diff: { fields: {
      assigneeId: { before: 'assignee-old-id', after: 'assignee-new-id' },
      assigneeDisplayName: { before: '旧负责人', after: '新负责人' },
      milestoneId: { before: 'milestone-old-id', after: 'milestone-new-id' },
      milestoneName: { before: '旧里程碑', after: '新里程碑' },
    } } } })
    const visible = textOf(w)
    expect(visible).toContain('旧负责人')
    expect(visible).toContain('新负责人')
    expect(visible).toContain('旧里程碑')
    expect(visible).toContain('新里程碑')
    expect(visible).not.toContain('assignee-old-id')
    expect(visible).not.toContain('milestone-new-id')
  })
  it('uses source-field keys when multiple readable fields share one label', () => {
    const w = mount(SemanticDiff, { props: { diff: { fields: {
      assignee: '项目负责人',
      assigneeName: '显示名称',
    } } } })
    const rows = w.findAll('.semantic-diff__row')
    expect(rows.map(row => row.find('.semantic-diff__field').text())).toEqual(['负责人', '负责人'])
    expect(rows.map(row => row.attributes('data-field-key'))).toEqual(['assignee', 'assigneeName'])
  })
})
