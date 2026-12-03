// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ProjectActivityView from './ProjectActivityView.vue'

const mocks = vi.hoisted(() => ({
  feed: vi.fn(),
  unreadCount: vi.fn(),
  presence: vi.fn(),
  markRead: vi.fn(),
}))

vi.mock('./project-activity-api', () => ({
  projectActivityApi: mocks,
}))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { projectId: 'project-1' } }),
}))

vi.mock('element-plus', () => ({
  ElMessage: { success: vi.fn() },
}))

const ButtonStub = defineComponent({
  emits: ['click'],
  setup(_, { emit, slots }) {
    return () => h('button', { onClick: () => emit('click') }, slots.default?.())
  },
})

const PageHeaderStub = defineComponent({
  setup(_, { slots }) {
    return () => h('header', [slots.actions?.()])
  },
})

function mountView() {
  return mount(ProjectActivityView, {
    global: {
      directives: {
        loading: () => undefined,
      },
      stubs: {
        RouterLink: { template: '<a><slot /></a>' },
        PageHeader: PageHeaderStub,
        ElButton: ButtonStub,
        ElTag: defineComponent({
          setup(_, { slots }) {
            return () => h('span', slots.default?.())
          },
        }),
        ElCard: defineComponent({
          setup(_, { slots }) {
            return () => h('section', slots.default?.())
          },
        }),
        ElTimeline: defineComponent({
          setup(_, { slots }) {
            return () => h('ol', slots.default?.())
          },
        }),
        ElTimelineItem: defineComponent({
          setup(_, { slots }) {
            return () => h('li', slots.default?.())
          },
        }),
      },
    },
  })
}

describe('ProjectActivityView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.feed.mockResolvedValue({
      data: { items: [], nextCursor: null, hasMore: false },
    })
    mocks.unreadCount.mockResolvedValue({ data: { count: 0 } })
    mocks.presence.mockResolvedValue({
      data: { onlineCount: 0, dailyActive: 1, dailyActiveApproximate: true },
    })
    mocks.markRead.mockResolvedValue(undefined)
  })

  it('refreshes unread count together with the feed', async () => {
    const wrapper = mountView()
    await flushPromises()
    expect(mocks.unreadCount).toHaveBeenCalledTimes(1)

    mocks.unreadCount.mockResolvedValue({ data: { count: 2 } })
    const refresh = wrapper.findAll('button').find((button) => button.text() === '刷新')
    expect(refresh).toBeDefined()
    await refresh!.trigger('click')
    await flushPromises()

    expect(mocks.feed).toHaveBeenCalledTimes(2)
    expect(mocks.unreadCount).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('2 条未读')
  })

  it('clears the unread badge after marking read', async () => {
    mocks.unreadCount.mockResolvedValue({ data: { count: 1 } })
    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.text()).toContain('1 条未读')

    const markRead = wrapper.findAll('button').find((button) => button.text() === '标为已读')
    await markRead!.trigger('click')
    await flushPromises()

    expect(mocks.markRead).toHaveBeenCalledWith('project-1')
    expect(wrapper.text()).not.toContain('条未读')
  })

  it('uses the shared empty state and a neutral presence notice', async () => {
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.get('.empty-state').text()).toContain('暂无项目动态')
    expect(wrapper.get('.activity-presence').classes()).toContain('inline-notice')
    expect(wrapper.find('.el-alert').exists()).toBe(false)
  })
})
