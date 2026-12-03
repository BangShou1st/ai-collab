import { httpClient } from '../../api/http-client'
import { apiResultFromResponse } from '../../api/api-result'
import type { ApiResponse, ApiResult } from '../../api/types'
import type { ProbeMode } from './ai-purpose-status'

export type AiProviderType = 'OPENAI_COMPATIBLE' | 'ANTHROPIC' | 'GEMINI'
export type AiPurpose = 'KNOWLEDGE_CHAT' | 'PLANNING' | 'AGENT'
export type AiConnectionScope = 'PERSONAL' | 'SHARED'
export type AiSharedStatus = 'UNPUBLISHED' | 'PUBLISHED' | 'REVOKED'

/** 服务商连接下的单个模型；id 用于编辑/探针/发布，modelConfigId 用于运行时选择。 */
export interface AiProviderModel {
  id: string
  modelConfigId: string
  name: string
  modelName: string
  enabled: boolean
  shared: boolean
  sharedStatus: AiSharedStatus
  temperature: number
  maxOutputTokens: number
  contextWindowTokens: number | null
  capabilities: string[]
  hasApiKey: boolean
  updatedAt: string
  pricePer1kInput: number | null
  pricePer1kOutput: number | null
  /** 管理员可否编辑此模型；普通个人连接由 owner 拥有，默认可编辑。 */
  canManage?: boolean
}

export interface AiProviderConnection {
  id: string
  name: string
  scope: AiConnectionScope
  providerType: AiProviderType
  baseUrl: string
  apiPath: string
  enabled: boolean
  hasApiKey: boolean
  updatedAt: string
  /** 管理员可否修改或删除整条连接；共享连接含未共享模型时为 false。 */
  canManageConnection?: boolean
  models: AiProviderModel[]
}

/** 服务商连接写操作：API Key 只写不读，编辑留空表示保留。 */
export interface AiProviderConnectionPayload {
  name: string
  providerType: AiProviderType
  baseUrl: string
  apiPath: string
  apiKey: string | null
  enabled: boolean
}

export interface AiProviderModelPayload {
  name: string
  modelName: string
  enabled: boolean
  temperature: number
  maxOutputTokens: number
  capabilities: string[]
  contextWindowTokens: number | null
  pricePer1kInput: number | null
  pricePer1kOutput: number | null
}

/** 运行时模型选择器使用的统一项：全站共享与个人模型共用 modelConfigId。 */
export interface SelectableAiModel {
  modelConfigId: string
  name: string
  modelName: string
  providerName: string
  providerType: AiProviderType
  contextWindowTokens: number | null
  capabilities: string[]
  shared: boolean
}

export interface UserAiProvider {
  id: string
  name: string
  shared: boolean
  providerType: AiProviderType
  baseUrl: string
  apiPath: string
  hasApiKey: boolean
  modelName: string
  enabled: boolean
  isDefault: boolean
  temperature: number
  maxOutputTokens: number
  contextWindowTokens?: number | null
  contextWindowSource?: string | null
  contextWindowVerified?: boolean | null
  capabilities: string[]
  updatedAt: string
}

/** ProviderFormDialog 的编辑对象：个人配置与管理员全站供应商共用。 */
export type ProviderFormEditing = UserAiProvider & {
  contextWindowSource?: string | null
  contextWindowVerified?: boolean | null
}

export interface UserAiProviderPayload {
  name: string
  providerType: AiProviderType
  baseUrl: string
  apiPath: string
  apiKey: string | null
  modelName: string
  enabled: boolean
  temperature: number
  maxOutputTokens: number
  contextWindowTokens?: number | null
  capabilities: string[]
}

/** 自定义 Provider 接入档案：默认端点与能力候选的后端单一事实源。code 为档案唯一键。 */
export interface ProviderProfile {
  code: string
  providerType: AiProviderType
  label: string
  defaultBaseUrl: string
  defaultApiPath: string
  apiKeyRequired: boolean
  modelDiscovery: boolean
  candidateCapabilities: string[]
  apiPathHint: string
}

/** 落库探针结果（后端动态判定 stale；stale=true 时前端展示为“已过期”）。 */
export interface ProbeResultView {
  mode: ProbeMode
  status: 'PASS' | 'FAIL' | 'NOT_SUPPORTED' | 'INCONCLUSIVE'
  model: string | null
  detail: string | null
  errorCode: string | null
  latencyMs: number | null
  testedAt: string | null
  stale: boolean
}

/** 「检测并配置」单步结论（SKIPPED = 前序确认失败后未发起请求）。 */
export interface DetectStepResult {
  mode: ProbeMode
  status: 'PASS' | 'FAIL' | 'NOT_SUPPORTED' | 'INCONCLUSIVE' | 'SKIPPED'
  detail: string | null
  errorCode: string | null
  latencyMs: number | null
}

/** 「检测并配置」整体结果：探针结论 + 能力写回结果。 */
export interface DetectAndConfigureResult {
  steps: DetectStepResult[]
  writeBack: {
    applied: boolean
    reason: string | null
    capabilitiesAfter: string[]
  }
  generationRequests: number
}

export interface DiscoveredModelMetadata {
  id: string
  displayName: string
  ownedBy: string | null
  contextWindowTokens: number | null
  maxInputTokens: number | null
  maxOutputTokens: number | null
  supportsTools: boolean
  supportsReasoning: boolean
  supportsStreaming: boolean
  supportsStructuredOutput: boolean
  metadataAvailable: boolean
  reasoningLevels: string[]
}

export interface SharedAiProviderItem {
  id: string
  name: string
  providerType: AiProviderType
  modelName: string
  enabled: boolean
  status: string
  capabilities: string[]
  temperature: number
  maxOutputTokens: number
  publishedAt: string
  contextWindowTokens?: number | null
}

export const userAiApi = {
  async sharedProviders(): Promise<ApiResult<SharedAiProviderItem[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<SharedAiProviderItem[]>>('/ai/shared-providers'),
    )
  },
  async connections(): Promise<ApiResult<AiProviderConnection[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<AiProviderConnection[]>>('/user/ai-providers/connections'),
    )
  },
  async createConnection(
    payload: AiProviderConnectionPayload,
  ): Promise<ApiResult<AiProviderConnection>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<AiProviderConnection>>(
        '/user/ai-providers/connections',
        payload,
      ),
    )
  },
  async updateConnection(
    id: string,
    payload: AiProviderConnectionPayload,
  ): Promise<ApiResult<AiProviderConnection>> {
    return apiResultFromResponse(
      await httpClient.patch<ApiResponse<AiProviderConnection>>(
        `/user/ai-providers/connections/${id}`,
        payload,
      ),
    )
  },
  async deleteConnection(id: string): Promise<void> {
    await httpClient.delete(`/user/ai-providers/connections/${id}`)
  },
  async createConnectionModel(
    connectionId: string,
    payload: AiProviderModelPayload,
  ): Promise<ApiResult<AiProviderModel>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<AiProviderModel>>(
        `/user/ai-providers/connections/${connectionId}/models`,
        payload,
      ),
    )
  },
  async updateConnectionModel(
    connectionId: string,
    modelId: string,
    payload: AiProviderModelPayload,
  ): Promise<ApiResult<AiProviderModel>> {
    return apiResultFromResponse(
      await httpClient.patch<ApiResponse<AiProviderModel>>(
        `/user/ai-providers/connections/${connectionId}/models/${modelId}`,
        payload,
      ),
    )
  },
  async deleteConnectionModel(connectionId: string, modelId: string): Promise<void> {
    await httpClient.delete(`/user/ai-providers/connections/${connectionId}/models/${modelId}`)
  },
  async testConnectionModel(
    connectionId: string,
    modelId: string,
  ): Promise<ApiResult<Record<string, unknown>>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<Record<string, unknown>>>(
        `/user/ai-providers/connections/${connectionId}/models/${modelId}/test`,
        {},
      ),
    )
  },
  async testConnectionModelCapability(
    connectionId: string,
    modelId: string,
    mode: ProbeMode,
  ): Promise<ApiResult<unknown>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<unknown>>(
        `/user/ai-providers/connections/${connectionId}/models/${modelId}/test-capability`,
        {},
        { params: { mode } },
      ),
    )
  },
  async connectionModelProbeResults(
    connectionId: string,
    modelId: string,
  ): Promise<ApiResult<ProbeResultView[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<ProbeResultView[]>>(
        `/user/ai-providers/connections/${connectionId}/models/${modelId}/probe-results`,
      ),
    )
  },
  async discoverConnectionModels(
    connectionId: string,
    refresh = false,
  ): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<DiscoveredModelMetadata[]>>(
        `/user/ai-providers/connections/${connectionId}/models`,
        { params: refresh ? { refresh: true } : {} },
      ),
    )
  },
  async discoverConnectionModelMetadata(
    connectionId: string,
  ): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<DiscoveredModelMetadata[]>>(
        `/user/ai-providers/connections/${connectionId}/model-metadata-discovery`,
        {},
      ),
    )
  },
  async profiles(): Promise<ApiResult<ProviderProfile[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<ProviderProfile[]>>('/user/ai-providers/profiles'),
    )
  },
  async testCapability(id: string, mode: ProbeMode): Promise<ApiResult<unknown>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<unknown>>(
        `/user/ai-providers/${id}/test-capability`,
        {},
        { params: { mode } },
      ),
    )
  },
  /** 一键检测并配置：后端串行探针 + PASS 能力 CAS 写回。 */
  async detectAndConfigure(
    id: string,
    options: { planning: boolean; nativeTools: boolean },
  ): Promise<ApiResult<DetectAndConfigureResult>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<DetectAndConfigureResult>>(
        `/user/ai-providers/${id}/detect-and-configure`,
        {
          planning: options.planning,
          nativeTools: options.nativeTools,
        },
      ),
    )
  },
  /** 未保存配置的模型发现：输入 Key 后即可获取模型列表；Key 只用于本次只读请求。 */
  async discoverUnsavedModels(payload: {
    providerType: AiProviderType
    baseUrl: string
    apiPath: string
    apiKey: string
  }): Promise<ApiResult<string[]>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<string[]>>('/user/ai-providers/model-discovery', payload),
    )
  },
  async discoverUnsavedModelMetadata(payload: {
    providerType: AiProviderType
    baseUrl: string
    apiPath: string
    apiKey: string
  }): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<DiscoveredModelMetadata[]>>(
        '/user/ai-providers/model-metadata-discovery',
        payload,
      ),
    )
  },
  async modelMetadata(id: string, refresh = false): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<DiscoveredModelMetadata[]>>(
        `/user/ai-providers/${id}/model-metadata`,
        { params: refresh ? { refresh: true } : {} },
      ),
    )
  },
  async probeResults(id: string): Promise<ApiResult<ProbeResultView[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<ProbeResultView[]>>(
        `/user/ai-providers/${id}/probe-results`,
      ),
    )
  },
  async models(id: string, refresh = false): Promise<ApiResult<string[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<string[]>>(`/user/ai-providers/${id}/models`, {
        params: refresh ? { refresh: true } : {},
      }),
    )
  },
  async list(): Promise<ApiResult<UserAiProvider[]>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<UserAiProvider[]>>('/user/ai-providers'),
    )
  },
  async create(payload: UserAiProviderPayload): Promise<ApiResult<UserAiProvider>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<UserAiProvider>>('/user/ai-providers', payload),
    )
  },
  async update(id: string, payload: UserAiProviderPayload): Promise<ApiResult<UserAiProvider>> {
    return apiResultFromResponse(
      await httpClient.patch<ApiResponse<UserAiProvider>>(`/user/ai-providers/${id}`, payload),
    )
  },
  async remove(id: string): Promise<void> {
    await httpClient.delete(`/user/ai-providers/${id}`)
  },
  async test(id: string): Promise<ApiResult<unknown>> {
    return apiResultFromResponse(
      await httpClient.post<ApiResponse<unknown>>(`/user/ai-providers/${id}/test`, {}),
    )
  },
  async setDefault(providerId: string): Promise<void> {
    await httpClient.put('/user/ai-providers/defaults', { providerId })
  },
  async assignPurpose(purpose: AiPurpose, providerId: string): Promise<void> {
    await httpClient.put(`/user/ai-providers/purposes/${purpose}`, { providerId })
  },
  async unassignPurpose(purpose: AiPurpose): Promise<void> {
    await httpClient.delete(`/user/ai-providers/purposes/${purpose}`)
  },
  /** 仅返回已保存覆盖的用途；缺失的用途表示回退到默认模型。 */
  async listPurposes(): Promise<ApiResult<Partial<Record<AiPurpose, string>>>> {
    return apiResultFromResponse(
      await httpClient.get<ApiResponse<Partial<Record<AiPurpose, string>>>>(
        '/user/ai-providers/purposes',
      ),
    )
  },
}
