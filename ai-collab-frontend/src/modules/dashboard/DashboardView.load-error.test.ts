// @vitest-environment jsdom
import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import DashboardView from './DashboardView.vue'

const { getDashboard, loadProject } = vi.hoisted(() => ({
  getDashboard: vi.fn(),
  loadProject: vi.fn(),
}))

vi.mock('vue-router', () => ({ useRoute: () => ({ params: { projectId: 'project-1' } }) }))
vi.mock('./dashboard-api', () => ({ dashboardApi: { get: getDashboard } }))
vi.mock('../../stores/project-context-store', () => ({
  useProjectContextStore: () => ({ loadProject }),
}))

describe('DashboardView load failure', () => {
  beforeEach(() => vi.resetAllMocks())

  it('shows a page-level recovery action after the first request fails and retries on click', async () => {
    getDashboard.mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ data: null })

    const wrapper = mount(DashboardView, {
      global: {
        directives: { loading: () => undefined },
        stubs: {
          PageHeader: { template: '<header><slot name="actions" /></header>' },
          ElButton: {
            inheritAttrs: false,
            emits: ['click'],
            template: '<button v-bind="$attrs" @click="$emit(\'click\')"><slot /></button>',
          },
          ElCard: { template: '<section><slot name="header" /><slot /></section>' },
          ElTag: { template: '<span><slot /></span>' },
          ElProgress: true,
          ElTable: true,
          ElTableColumn: true,
          EmptyState: { props: ['title', 'description'], template: '<div class="empty-state">{{ title }}</div>' },
          StatusBadge: true,
        },
      },
    })
    await flushPromises()

    expect(wrapper.get('[role="alert"]').text()).toContain('项目概览暂时无法加载')
    expect(wrapper.get('button').text()).toBe('重试')

    await wrapper.get('button').trigger('click')
    await flushPromises()

    expect(getDashboard).toHaveBeenCalledTimes(2)
    expect(getDashboard).toHaveBeenNthCalledWith(2, 'project-1')
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })

  it('renders the three section empty states through the shared warm-paper component', async () => {
    getDashboard.mockResolvedValueOnce({
      data: {
        project: {
          id: 'project-1',
          name: '测试项目',
          description: '',
          status: 'ACTIVE',
          startDate: null,
          dueDate: null,
          currentUserRole: 'OWNER',
          memberCount: 1,
        },
        tasks: {
          total: 0,
          todo: 0,
          inProgress: 0,
          blocked: 0,
          done: 0,
          canceled: 0,
          overdue: 0,
          completionRate: 0,
        },
        milestones: [],
        recentTasks: [],
        recentDocuments: [],
        recentActivities: [],
      },
    })

    const wrapper = mount(DashboardView, {
      global: {
        directives: { loading: () => undefined },
        stubs: {
          PageHeader: { template: '<header><slot name="actions" /></header>' },
          ElButton: { template: '<button><slot /></button>' },
          ElCard: { template: '<section><slot name="header" /><slot /></section>' },
          ElTag: true,
          ElProgress: true,
          ElTable: true,
          ElTableColumn: true,
          EmptyState: { props: ['title'], template: '<div class="empty-state">{{ title }}</div>' },
          StatusBadge: true,
        },
      },
    })
    await flushPromises()

    const empties = wrapper.findAll('.empty-state').map(node => node.text())
    expect(empties).toEqual(['暂无任务', '暂无文档', '暂无动态'])
  })
})
