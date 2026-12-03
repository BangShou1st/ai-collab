import { httpClient } from '../../api/http-client'
import { apiResultFromResponse } from '../../api/api-result'
import type { ApiResponse, ApiResult } from '../../api/types'
import type {
  AgentApproval, AgentApprovalInbox, AgentApprovalInboxFetch, AgentMessage, AgentPageContext, AgentRun, AgentRunDetail,
  AgentRunEvent, AgentSession, AgentSessionSummary, AgentSkill,
} from './types'

const root = (projectId: string) => `/projects/${projectId}/agent`
const idempotencyKeys = new Map<string, string>()
const idempotencyKey = (approvalId: string, action: string) => {
  const key = `${approvalId}:${action}`
  if (!idempotencyKeys.has(key)) idempotencyKeys.set(key, crypto.randomUUID())
  return idempotencyKeys.get(key)!
}
export const agentApi = {
  async sessions(projectId: string): Promise<ApiResult<AgentSession[]>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentSession[]>>(`${root(projectId)}/sessions`))
  },
  async createSession(projectId: string, title: string): Promise<ApiResult<AgentSession>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentSession>>(`${root(projectId)}/sessions`, { title }))
  },
  async startSession(
    projectId: string,
    body: {
      content: string
      title?: string | null
      skillCode?: string | null
      pageContext?: AgentPageContext | null
      focusedDocumentIds?: string[]
      modelConfigId: string
    },
  ): Promise<ApiResult<{ session: AgentSession; run: AgentRun }>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<{ session: AgentSession; run: AgentRun }>>(
      `${root(projectId)}/sessions/start`, body,
    ))
  },
  async renameSession(
    projectId: string,
    sessionId: string,
    title: string,
  ): Promise<ApiResult<AgentSession>> {
    return apiResultFromResponse(await httpClient.patch<ApiResponse<AgentSession>>(
      `${root(projectId)}/sessions/${sessionId}`,
      { title },
    ))
  },
  async deleteSession(projectId: string, sessionId: string): Promise<void> {
    await httpClient.delete(`${root(projectId)}/sessions/${sessionId}`)
  },
  async messages(projectId: string, sessionId: string): Promise<ApiResult<AgentMessage[]>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentMessage[]>>(`${root(projectId)}/sessions/${sessionId}/messages`))
  },
  async submit(
    projectId: string,
    sessionId: string,
    body: {
      content: string
      skillCode?: string | null
      pageContext?: AgentPageContext | null
      pausedRunId?: string | null
      focusedDocumentIds?: string[]
      modelConfigId: string
    },
  ): Promise<ApiResult<AgentRun>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentRun>>(
      `${root(projectId)}/sessions/${sessionId}/messages`, body,
    ))
  },
  /** 请求暂停当前运行：返回权威运行状态与暂停意图。 */
  async pause(projectId: string, runId: string): Promise<ApiResult<AgentRunDetail>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentRunDetail>>(
      `${root(projectId)}/runs/${runId}/pause`))
  },
  /** 恢复同一个暂停运行（输入续跑意图由后端在提交入口分流，页面不设继续按钮）。 */
  async resume(projectId: string, runId: string): Promise<ApiResult<AgentRunDetail>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentRunDetail>>(
      `${root(projectId)}/runs/${runId}/resume`))
  },
  async run(projectId: string, runId: string): Promise<ApiResult<AgentRunDetail>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentRunDetail>>(`${root(projectId)}/runs/${runId}`))
  },
  async retry(projectId: string, runId: string): Promise<ApiResult<AgentRun>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentRun>>(`${root(projectId)}/runs/${runId}/retry`))
  },
  async continueRun(
    projectId: string,
    runId: string,
    content: string,
  ): Promise<ApiResult<AgentRun>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentRun>>(
      `${root(projectId)}/runs/${runId}/continue`, { content },
    ))
  },
  async cancel(projectId: string, runId: string): Promise<void> {
    await httpClient.post(`${root(projectId)}/runs/${runId}/cancel`)
  },
  async approvals(projectId: string): Promise<ApiResult<AgentApproval[]>> {
    const result = await apiResultFromResponse(
      await httpClient.get<ApiResponse<AgentApprovalInbox>>(`${root(projectId)}/approvals`),
    )
    return { ...result, data: result.data.items }
  },
  /**
   * 审批收件箱增量查询。304 是正常控制流，不能交给 Axios 默认校验当作错误。
   */
  async approvalInbox(
    projectId: string,
    query: { status?: AgentApproval['status']; updatedSince?: string | null } = {},
    etag: string | null = null,
  ): Promise<AgentApprovalInboxFetch> {
    const response = await httpClient.get<ApiResponse<AgentApprovalInbox>>(`${root(projectId)}/approvals`, {
      params: {
        status: query.status,
        updatedSince: query.updatedSince ?? undefined,
      },
      headers: etag ? { 'If-None-Match': etag } : undefined,
      validateStatus: status => status === 304 || (status >= 200 && status < 300),
    })
    const rawEtag = response.headers.etag
    const responseEtag = typeof rawEtag === 'string' ? rawEtag : null
    if (response.status === 304) {
      return { notModified: true, etag: responseEtag, items: [], serverTime: '', maxUpdatedAt: null }
    }
    return { notModified: false, etag: responseEtag, ...response.data.data }
  },
  async sessionSummaries(projectId: string): Promise<ApiResult<AgentSessionSummary[]>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentSessionSummary[]>>(`${root(projectId)}/session-summaries`))
  },
  async latestRun(projectId: string, sessionId: string): Promise<ApiResult<AgentRunDetail | null>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentRunDetail | null>>(`${root(projectId)}/sessions/${sessionId}/latest-run`))
  },
  async runApprovals(projectId: string, runId: string): Promise<ApiResult<AgentApproval[]>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentApproval[]>>(`${root(projectId)}/runs/${runId}/approvals`))
  },
  /** Read all persisted run histories for one session in a single request. */
  async runEvents(projectId: string, sessionId: string): Promise<ApiResult<Record<string, AgentRunEvent[]>>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<Record<string, AgentRunEvent[]>>>(
      `${root(projectId)}/sessions/${sessionId}/run-events`,
    ))
  },
  async approve(projectId: string, item: AgentApproval): Promise<ApiResult<AgentApproval>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentApproval>>(
      `${root(projectId)}/approvals/${item.id}/approve`, { nonce: item.nonce, expectedRevision: item.revision },
      { headers: { 'Idempotency-Key': idempotencyKey(item.id, `approve:${item.revision}`) } },
    ))
  },
  async reject(projectId: string, item: AgentApproval, reason: string): Promise<ApiResult<AgentApproval>> {
    return apiResultFromResponse(await httpClient.post<ApiResponse<AgentApproval>>(
      `${root(projectId)}/approvals/${item.id}/reject`, { nonce: item.nonce, reason, expectedRevision: item.revision },
      { headers: { 'Idempotency-Key': idempotencyKey(item.id, `reject:${item.revision}:${reason.trim()}`) } },
    ))
  },
  async skills(projectId: string): Promise<ApiResult<AgentSkill[]>> {
    return apiResultFromResponse(await httpClient.get<ApiResponse<AgentSkill[]>>(`${root(projectId)}/skills`))
  },
}
