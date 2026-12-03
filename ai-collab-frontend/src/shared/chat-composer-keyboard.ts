/** Submit a chat composer on Enter, preserving multiline input and IME confirmation. */
export function submitComposerOnEnter(event: KeyboardEvent, submit: () => void): boolean {
  if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229 || event.repeat) {
    return false
  }
  event.preventDefault()
  submit()
  return true
}
