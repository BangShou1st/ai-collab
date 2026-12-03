// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import AgentApprovalCard from './AgentApprovalCard.vue'
import type { AgentApproval } from './types'

const CardStub = defineComponent({
  setup(_, { slots }) {
    return () => h('section', [h('header', slots.header?.()), h('div', slots.default?.())])
  },
})

function approval(overrides: Partial<AgentApproval>): AgentApproval {
  return {
    id: 'approval-1', runId: 'run-1', toolName: 'create_task_after_approval',
    arguments: {}, diff: {}, status: 'PENDING', nonce: 'nonce',
    expiresAt: '2026-12-04T00:00:00Z', createdAt: '2026-12-03T00:00:00Z', result: null,
    rejectionReason: null, sessionId: 'session-1', proposalFamily: 'TASK_CREATE', subjectKey: 'task:new',
    revision: 1, updatedAt: '2026-12-03T00:00:00Z',
    ...overrides,
  }
}

function mountCard(item: AgentApproval) {
  return mount(AgentApprovalCard, {
    props: { approval: item },
    global: { stubs: { 'el-card': CardStub, 'el-tag': true, 'el-button': true } },
  })
}

describe('AgentApprovalCard diff presentation', () => {
  it('shows a single readable CREATE summary and keeps the full diff collapsed', () => {
    const description = '按验收清单完成第一轮联调，并记录回归结果。'
    const wrapper = mountCard(approval({
      diff: { operation: 'CREATE', after: {
        title: '补齐验收记录', status: 'TODO', priority: 'HIGH', assigneeName: '林工',
        dueDate: '2026-12-10', estimateHours: 6, description,
      } },
    }))

    expect(wrapper.find('.semantic-diff').exists()).toBe(false)
    const summary = wrapper.find('dl').text()
    expect(summary).toContain('补齐验收记录')
    expect(summary).toContain('待处理')
    expect(summary).toContain('高')
    expect(summary).toContain('林工')
    expect(summary).toContain('6 小时')
    expect(summary).toContain('2026年12月10日')
    expect(summary).not.toContain(description)
    expect(wrapper.find('.approval__description summary').text()).toBe(description)
    expect(wrapper.findAll('details').every(detail => !detail.attributes('open'))).toBe(true)
    expect(wrapper.find('.approval__technical-details summary').text()).toBe('技术详情')
    expect(wrapper.find('.approval__technical-details pre').text()).toContain('补齐验收记录')
  })

  it('shows UPDATE values as old-to-new and hides nested technical details', () => {
    const wrapper = mountCard(approval({
      toolName: 'update_task_after_approval',
      diff: { operation: 'UPDATE', before: { status: 'TODO' }, after: { status: 'IN_PROGRESS' } },
    }))

    expect(wrapper.find('.semantic-diff').text()).toContain('待处理')
    expect(wrapper.find('.semantic-diff').text()).toContain('进行中')
    expect(wrapper.find('.semantic-diff__raw').exists()).toBe(false)
    expect(wrapper.findAll('details')).toHaveLength(1)
    expect(wrapper.find('.approval__technical-details').attributes('open')).toBeUndefined()
  })
})
