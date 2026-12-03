import { describe, expect, it } from 'vitest'
import AdminShell from './AdminShell.vue'
import AppShell from './AppShell.vue'

describe('AdminShell compatibility export', () => {
  it('resolves to the unified AppShell instead of a second shell', () => {
    expect(AdminShell).toBe(AppShell)
  })
})
