import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ post: vi.fn() }))

vi.mock('../../api/http-client', () => ({
  httpClient: { post: mocks.post },
}))

import { knowledgeApi } from './knowledge-api'

describe('knowledge session API', () => {
  beforeEach(() => vi.clearAllMocks())

  it('sends the first question title when creating a session', async () => {
    const session = {
      id: 'session-1',
      projectId: 'project-1',
      title: '首条问题标题',
      createdAt: '2026-10-20T00:00:00Z',
      updatedAt: '2026-10-20T00:00:00Z',
    }
    mocks.post.mockResolvedValueOnce({
      status: 201,
      data: { code: 'SUCCESS', message: '操作成功', data: session },
    })

    const result = await knowledgeApi.createSession('project-1', '首条问题标题')

    expect(mocks.post).toHaveBeenCalledWith(
      '/projects/project-1/knowledge/sessions',
      { title: '首条问题标题' },
    )
    expect(result.data).toEqual(session)
  })
})
