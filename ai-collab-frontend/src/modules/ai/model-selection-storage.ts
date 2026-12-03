/** 仅保存非敏感的模型选择偏好；模型失效时调用方负责清空。 */
export const AI_MODEL_SELECTION_STORAGE_KEY = 'ai-collab:last-model-config-id'

export function readModelSelection(): string | null {
  try {
    return window.localStorage.getItem(AI_MODEL_SELECTION_STORAGE_KEY)
  } catch {
    return null
  }
}

export function writeModelSelection(value: string | null): void {
  try {
    if (value) window.localStorage.setItem(AI_MODEL_SELECTION_STORAGE_KEY, value)
    else window.localStorage.removeItem(AI_MODEL_SELECTION_STORAGE_KEY)
  } catch {
    // 本地偏好不可用时不影响模型选择。
  }
}
