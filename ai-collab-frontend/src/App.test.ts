// @vitest-environment jsdom
import { mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import App from './App.vue'

const routeState = vi.hoisted(() => ({
  path: '/admin',
  meta: {} as Record<string, unknown>,
}))

vi.mock('vue-router', () => ({
  useRoute: () => routeState,
}))
vi.mock('./stores/auth-store', () => ({
  useAuthStore: () => ({ currentUser: { systemAdmin: true } }),
}))
vi.mock('./stores/system-status-store', () => ({
  useSafeSystemStatusStore: () => ({
    loaded: true,
    maintenanceMode: false,
    fetchStatus: vi.fn(),
  }),
}))

const RouterViewStub = {
  setup(_: unknown, { slots }: { slots: { default?: (scope: unknown) => unknown } }) {
    return () => slots.default?.({ Component: { template: '<div data-test="route-page" />' } })
  },
}

const stubs = {
  RouterView: RouterViewStub,
  AppShell: { template: '<div data-test="app-shell"><slot /></div>' },
  MaintenanceView: { template: '<div data-test="maintenance" />' },
}

describe('App shell routing', () => {
  it('renders the single AppShell for an admin route', () => {
    routeState.path = '/admin'
    routeState.meta = {}

    const wrapper = mount(App, { global: { stubs } })

    expect(wrapper.find('[data-test="app-shell"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="route-page"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="maintenance"]').exists()).toBe(false)
    expect(wrapper.find('.admin-shell').exists()).toBe(false)
  })

  it('keeps public routes outside the shell', () => {
    routeState.path = '/login'
    routeState.meta = { public: true }

    const wrapper = mount(App, { global: { stubs } })

    expect(wrapper.find('[data-test="route-page"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="app-shell"]').exists()).toBe(false)
  })
})
