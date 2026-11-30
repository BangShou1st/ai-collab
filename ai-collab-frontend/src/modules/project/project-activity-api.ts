import { httpClient } from '../../api/http-client'
import { apiResultFromResponse } from '../../api/api-result'
import type { ApiResponse, ApiResult } from '../../api/types'
import type { ProjectFeedPage, ProjectPresence } from './project-activity-types'

/** 项目动态（Feed）、未读计数与在线状态的接口封装。 */
export const projectActivityApi = {
  async feed(projectId: string, cursor?: string | null, size = 20): Promise<ApiResult<ProjectFeedPage>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<ProjectFeedPage>>(
        `/projects/${projectId}/activity`,
        { params: { cursor: cursor ?? undefined, size } },
      ),
    )
  },
  async unreadCount(projectId: string): Promise<ApiResult<{ count: number }>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<{ count: number }>>(`/projects/${projectId}/activity/unread-count`),
    )
  },
  async markRead(projectId: string): Promise<void> {
    await httpClient.post(`/projects/${projectId}/activity/read`)
  },
  async presence(projectId: string): Promise<ApiResult<ProjectPresence>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<ProjectPresence>>(`/projects/${projectId}/activity/presence`),
    )
  },
}