import { describe, expect, it } from 'vitest'
import { buildConversationBlocks } from './conversation-blocks'
import type { AgentActivity } from './agent-activity'
import type { AgentMessage } from './types'

const msg = (id: string, role: 'USER' | 'ASSISTANT', runId: string | null, content = id): AgentMessage => ({
  id, role, content, sessionId: 'session-1', runId, citations: [], inferences: [], createdAt: '2026-09-10T00:00:00Z',
})
const act = (key: string): AgentActivity => ({
  key, tool: 'list_tasks', kind: 'read', status: 'done', title: `activity ${key}`,
  detail: null, durationMs: null, count: null, raw: [],
})

describe('buildConversationBlocks', () => {
  it('inserts each run trace between its user goal and assistant result', () => {
    const blocks = buildConversationBlocks(
      [
        msg('old-u', 'USER', 'run-old', 'old goal'), msg('old-a', 'ASSISTANT', 'run-old', 'old answer'),
        msg('u', 'USER', 'run-new', 'new goal'), msg('a', 'ASSISTANT', 'run-new', 'new answer'),
      ],
      { 'run-old': [act('old')], 'run-new': [act('current')] },
      'run-new',
      true,
    )
    const kinds = blocks.map((block) => block.kind === 'message'
      ? `msg:${block.message.id}` : `activities:${block.runId}`)
    expect(kinds).toEqual([
      'msg:old-u', 'activities:run-old', 'msg:old-a',
      'msg:u', 'activities:run-new', 'msg:a',
    ])
    expect(blocks.filter((block) => block.kind === 'activities').map(block => block.active))
      .toEqual([false, true])
  })

  it('keeps the active run trace after the user goal when no assistant message exists yet', () => {
    const blocks = buildConversationBlocks([msg('u', 'USER', 'run-new', 'goal')], {
      'run-new': [act('c1')],
    }, 'run-new', true)
    expect(blocks.map((block) => block.kind)).toEqual(['message', 'activities'])
  })

  it('falls back to the latest user message when its run ID is missing', () => {
    const blocks = buildConversationBlocks(
      [msg('u1', 'USER', null), msg('a1', 'ASSISTANT', null), msg('u2', 'USER', null)],
      { 'run-new': [act('c1')] },
      'run-new',
      true,
    )
    const kinds = blocks.map((block) => block.kind === 'message'
      ? `msg:${block.message.id}` : `activities:${block.runId}`)
    expect(kinds).toEqual(['msg:u1', 'msg:a1', 'msg:u2', 'activities:run-new'])
  })

  it('does not label a finished run as active', () => {
    const blocks = buildConversationBlocks(
      [msg('u', 'USER', 'run-new'), msg('a', 'ASSISTANT', 'run-new')],
      { 'run-new': [act('c1')] },
      'run-new',
      false,
    )
    expect(blocks.find(block => block.kind === 'activities')).toMatchObject({ active: false })
  })
})
