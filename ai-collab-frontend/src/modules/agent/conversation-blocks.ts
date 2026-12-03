import type { AgentActivity } from './agent-activity'
import type { AgentMessage } from './types'

export interface ConversationBlockMessage { kind: 'message'; message: AgentMessage }
export interface ConversationBlockActivities {
  kind: 'activities'
  runId: string
  items: AgentActivity[]
  /** 当前仍在执行的轮次默认展开；已结束轮次默认折叠。 */
  active: boolean
}
export type ConversationBlock = ConversationBlockMessage | ConversationBlockActivities

/**
 * Build run-chronological conversation blocks. Persisted activities are indexed
 * by runId so every historical USER → ASSISTANT turn gets its own trace.
 */
export function buildConversationBlocks(
  messages: AgentMessage[],
  activitiesByRunId: Record<string, AgentActivity[]>,
  activeRunId: string | null,
  activeRun: boolean,
): ConversationBlock[] {
  const blocks: ConversationBlock[] = []
  const insertedRuns = new Set<string>()
  for (const message of messages) {
    blocks.push({ kind: 'message', message })
    const runId = message.role === 'USER' ? message.runId : null
    if (!runId || insertedRuns.has(runId)) continue
    const items = activitiesByRunId[runId]
    if (!items?.length) continue
    blocks.push({ kind: 'activities', runId, items, active: runId === activeRunId && activeRun })
    insertedRuns.add(runId)
  }

  // Defensive fallback for older messages without run IDs: retain the live trace
  // after the latest user prompt rather than losing it during an in-flight turn.
  const fallbackRunId = activeRunId && !insertedRuns.has(activeRunId) ? activeRunId : null
  const fallbackItems = fallbackRunId ? activitiesByRunId[fallbackRunId] : null
  if (fallbackRunId && fallbackItems?.length) {
    let lastUserIndex = -1
    blocks.forEach((block, index) => {
      if (block.kind === 'message' && block.message.role === 'USER') lastUserIndex = index
    })
    if (lastUserIndex >= 0) {
      blocks.splice(lastUserIndex + 1, 0, {
        kind: 'activities', runId: fallbackRunId, items: fallbackItems, active: activeRun,
      })
    } else {
      blocks.push({ kind: 'activities', runId: fallbackRunId, items: fallbackItems, active: activeRun })
    }
  }
  return blocks
}
