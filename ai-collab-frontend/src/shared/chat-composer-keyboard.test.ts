// @vitest-environment jsdom
import { describe, expect, it, vi } from 'vitest'
import { submitComposerOnEnter } from './chat-composer-keyboard'

function keyEvent(options: KeyboardEventInit = {}): KeyboardEvent {
  return new KeyboardEvent('keydown', { key: 'Enter', cancelable: true, ...options })
}

describe('submitComposerOnEnter', () => {
  it('submits on Enter and keeps Shift+Enter as a newline', () => {
    const submit = vi.fn()
    const enter = keyEvent()
    expect(submitComposerOnEnter(enter, submit)).toBe(true)
    expect(enter.defaultPrevented).toBe(true)
    expect(submit).toHaveBeenCalledOnce()

    const shiftEnter = keyEvent({ shiftKey: true })
    expect(submitComposerOnEnter(shiftEnter, submit)).toBe(false)
    expect(shiftEnter.defaultPrevented).toBe(false)
    expect(submit).toHaveBeenCalledOnce()
  })

  it('does not submit while the IME is composing or when another key repeats', () => {
    const submit = vi.fn()
    expect(submitComposerOnEnter(keyEvent({ isComposing: true }), submit)).toBe(false)
    expect(submitComposerOnEnter(keyEvent({ repeat: true }), submit)).toBe(false)
    expect(submit).not.toHaveBeenCalled()
  })
})
