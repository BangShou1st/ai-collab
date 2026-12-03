// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import SessionRail, { type SessionRailItem } from './SessionRail.vue'

const stubs = {
  ElIcon: { template: '<span><slot /></span>' },
  ElDropdown: { template: '<div><slot /><slot name="dropdown" /></div>' },
  ElDropdownMenu: { template: '<div><slot /></div>' },
  ElDropdownItem: {
    inheritAttrs: false,
    template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
  },
}

const now = Date.now()
const isoDaysAgo = (days: number) => new Date(now - days * 86_400_000).toISOString()

const items: SessionRailItem[] = [
  {
    id: 'today',
    title: '今天的会话',
    updatedAt: isoDaysAgo(0),
    statusTone: 'run',
    statusLabel: '运行中',
    canManage: true,
  },
  { id: 'week', title: '本周的会话', updatedAt: isoDaysAgo(3), canManage: true },
  { id: 'older', title: '更早的会话', updatedAt: isoDaysAgo(30), canManage: false },
]

describe('SessionRail', () => {
  it('groups sessions, keeps the selected tone and renders Agent status dots', () => {
    const wrapper = mount(SessionRail, {
      props: { items, activeId: 'today' },
      global: { stubs },
    })

    expect(wrapper.text()).toContain('今天')
    expect(wrapper.text()).toContain('7 天内')
    expect(wrapper.text()).toContain('更早')
    expect(wrapper.get('.session-row.active').text()).toContain('今天的会话')
    expect(wrapper.find('.dot.run').exists()).toBe(true)
    expect(wrapper.text()).toContain('运行中')
    expect(wrapper.findAll('.overflow-trigger')).toHaveLength(2)
  })

  it('renames inline with Enter and cancels with Escape', async () => {
    const onRename = vi.fn().mockResolvedValue(true)
    const wrapper = mount(SessionRail, {
      props: { items, activeId: 'today', onRename },
      global: { stubs },
    })

    await wrapper.get('[data-test="session-rename"]').trigger('click')
    const input = wrapper.get('.session-rename-input')
    await input.setValue('新的会话名')
    await input.trigger('keydown.enter')
    await flushPromises()
    expect(onRename).toHaveBeenCalledWith(expect.objectContaining({ id: 'today' }), '新的会话名')
    expect(wrapper.find('.session-rename-input').exists()).toBe(false)

    await wrapper.get('[data-test="session-rename"]').trigger('click')
    await wrapper.get('.session-rename-input').setValue('不应保存')
    await wrapper.get('.session-rename-input').trigger('keydown.esc')
    await flushPromises()
    expect(onRename).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.session-rename-input').exists()).toBe(false)
  })

  it('keeps the more button hidden until hover or keyboard focus', () => {
    const source = readFileSync(resolve(process.cwd(), 'src/shared/SessionRail.vue'), 'utf8')
    expect(source).toContain('.overflow-trigger {')
    expect(source).toContain('opacity: 0;')
    expect(source).toContain('.session-row:hover .overflow-trigger')
    expect(source).toContain('.session-row:focus-within .overflow-trigger')
    expect(source).not.toContain('ElMessageBox')
  })
})
