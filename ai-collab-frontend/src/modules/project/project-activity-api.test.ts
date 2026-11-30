import type { AxiosAdapter, AxiosResponse } from 'axios'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { httpClient } from '../../api/http-client'
import { projectActivityApi } from './project-activity-api'

const originalAdapter = httpClient.defaults.adapter

beforeEach(() => {
  // http-client 的请求拦截器读取 auth store，API 单测必须先激活 Pinia。
  setActivePinia(createPinia())
})

afterEach(() => {
  httpClient.defaults.adapter = originalAdapter
})

describe('projectActivityApi', () => {
  it('reads a project feed page with the stable cursor', async () => {
    let requestedUrl = ''
    httpClient.defaults.adapter = (async (config) => {
      requestedUrl = config.url ?? ''
      return {
        data: {
          code: 'SUCCESS',
          message: '操作成功',
          data: {
            items: [
              {
                eventId: 'event-1',
                projectId: 'project-1',
                actorId: 'user-1',
                actorName: '成员一',
                eventType: 'TASK_CREATED',
                entityType: 'TASK',
                entityId: 'task-1',
                title: '创建了任务「验收任务」',
                occurredAtMillis: 1793265600000,
              },
            ],
            nextCursor: 'Y3Vyc29y',
            hasMore: true,
          },
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      } as AxiosResponse
    }) as AxiosAdapter

    const result = await projectActivityApi.feed('project-1', 'cursor-1', 20)

    expect(requestedUrl).toBe('/projects/project-1/activity')
    expect(result.data.items).toHaveLength(1)
    expect(result.data.hasMore).toBe(true)
    expect(result.data.nextCursor).toBe('Y3Vyc29y')
  })

  it('reads the unread count and clears it', async () => {
    const calls: Array<{ method: string; url: string }> = []
    httpClient.defaults.adapter = (async (config) => {
      calls.push({ method: config.method ?? '', url: config.url ?? '' })
      return {
        data: { code: 'SUCCESS', message: '操作成功', data: { count: 3 } },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      } as AxiosResponse
    }) as AxiosAdapter

    const count = await projectActivityApi.unreadCount('project-1')
    await projectActivityApi.markRead('project-1')

    expect(count.data.count).toBe(3)
    expect(calls[0]).toEqual({ method: 'get', url: '/projects/project-1/activity/unread-count' })
    expect(calls[1]).toEqual({ method: 'post', url: '/projects/project-1/activity/read' })
  })

  it('reads the online members and the daily active estimate', async () => {
    let requestedUrl = ''
    httpClient.defaults.adapter = (async (config) => {
      requestedUrl = config.url ?? ''
      return {
        data: {
          code: 'SUCCESS',
          message: '操作成功',
          data: {
            onlineMembers: ['user-1', 'user-2'],
            onlineCount: 2,
            dailyActive: 7,
            dailyActiveApproximate: true,
          },
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      } as AxiosResponse
    }) as AxiosAdapter

    const result = await projectActivityApi.presence('project-1')

    expect(requestedUrl).toBe('/projects/project-1/activity/presence')
    expect(result.data.onlineCount).toBe(2)
    expect(result.data.dailyActiveApproximate).toBe(true)
  })
})
