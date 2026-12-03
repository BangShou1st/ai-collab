// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import EmptyState from './EmptyState.vue'

const stubs = {
  RouterLink: {
    props: ['to'],
    template: '<a :data-to="to"><slot /></a>',
  },
  ElButton: {
    template: '<button><slot /></button>',
  },
}

describe('EmptyState', () => {
  it('renders a restrained icon, title, description and optional action', () => {
    const wrapper = mount(EmptyState, {
      props: {
        title: '还没有项目',
        description: '创建第一个项目，开始协作',
        actionLabel: '创建项目',
        actionTo: '/projects',
      },
      global: { stubs },
    })

    expect(wrapper.find('.empty-figure svg').exists()).toBe(true)
    expect(wrapper.get('.empty-title').text()).toBe('还没有项目')
    expect(wrapper.get('.empty-desc').text()).toBe('创建第一个项目，开始协作')
    expect(wrapper.get('.empty-action').attributes('data-to')).toBe('/projects')
    expect(wrapper.text()).toContain('创建项目')
  })

  it('keeps the compact variant and renders caller slots', () => {
    const wrapper = mount(EmptyState, {
      props: { title: '暂无会话', compact: true },
      slots: { default: '<button class="inline-action">开始新会话</button>' },
      global: { stubs },
    })

    expect(wrapper.get('.empty-state').classes()).toContain('compact')
    expect(wrapper.find('.empty-desc').exists()).toBe(false)
    expect(wrapper.find('.inline-action').exists()).toBe(true)
  })
})
