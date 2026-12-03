import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

const source = readFileSync(new URL('./KnowledgeView.vue', import.meta.url), 'utf8')

describe('KnowledgeView desktop layout', () => {
  it('fills the viewport instead of subtracting the project shell offset', () => {
    const desktopRule = source.match(/\.knowledge-page \{[\s\S]*?\}/)?.[0] ?? ''
    expect(desktopRule).toContain('height: 100dvh;')
    expect(desktopRule).not.toContain('calc(100dvh - var(--project-shell-offset))')
  })
})
