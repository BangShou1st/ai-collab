import { httpClient } from './http-client'
import { apiResultFromResponse } from './api-result'
import type { ApiResponse, ApiResult } from './types'
import type {
  AiProviderConnection,
  AiProviderConnectionPayload,
  AiProviderModel,
  AiProviderModelPayload,
  AiProviderType,
  DiscoveredModelMetadata,
  ProbeResultView,
  UserAiProviderPayload,
} from '../modules/ai/user-ai-api'

export type { DiscoveredModelMetadata }

export interface AdminSharedAiProvider {
  id: string
  name: string
  providerType: 'OPENAI_COMPATIBLE' | 'ANTHROPIC' | 'GEMINI'
  baseUrl: string
  apiPath: string
  modelName: string
  enabled: boolean
  temperature: number
  maxOutputTokens: number
  capabilities: string[]
  hasApiKey: boolean
  isShared: boolean
  sharedStatus: 'UNPUBLISHED' | 'PUBLISHED' | 'REVOKED'
  sharedPublishedAt: string | null
  createdAt: string
  updatedAt: string
  capabilityConfigVersion: number
  modelProfileId?: string | null
  contextWindowTokens?: number | null
  contextWindowSource?: string | null
  contextWindowVerified?: boolean | null
}

/** 管理员列表项：共享项可能没有当前管理员的源配置，操作需按 isShared 区分。 */
export interface AdminProviderRow extends AdminSharedAiProvider {
  providerProfileLabel: string
}

export interface AdminModelDiscoveryPayload {
  providerType: AiProviderType
  baseUrl: string
  apiPath: string
  apiKey: string
}

export type ModelProfileSource =
  'UNVERIFIED' | 'PROVIDER_DOCUMENT' | 'ADMIN_VERIFIED' | 'LOCAL_FILE'

export interface AdminModelProfile {
  id: string
  providerType: 'OPENAI_COMPATIBLE' | 'ANTHROPIC' | 'GEMINI' | 'LOCAL_CUSTOM'
  baseUrl: string
  apiPath: string
  modelName: string
  contextWindowTokens: number
  maxOutputTokens: number | null
  supportsUsage: boolean
  tokenizerKind: string | null
  pricingVersion: string | null
  source: ModelProfileSource
  verified: boolean
  verifiedAt: string | null
  verifiedBy: string | null
  updatedAt: string
  modelKey: string | null
  displayName: string | null
}

export interface AdminModelProfilePayload {
  providerType: 'OPENAI_COMPATIBLE' | 'ANTHROPIC' | 'GEMINI' | 'LOCAL_CUSTOM'
  baseUrl: string
  apiPath: string
  modelName: string
  contextWindowTokens: number
  maxOutputTokens: number | null
  supportsUsage: boolean
  tokenizerKind?: string | null
  pricingVersion?: string | null
  source: ModelProfileSource
}

export const adminAiProviderApi = {
  async listConnections(): Promise<ApiResult<AiProviderConnection[]>> {
    const res = await httpClient.get<ApiResponse<AiProviderConnection[]>>(
      '/admin/ai/providers/connections',
    )
    return apiResultFromResponse(res)
  },

  async createConnection(
    payload: AiProviderConnectionPayload,
  ): Promise<ApiResult<AiProviderConnection>> {
    const res = await httpClient.post<ApiResponse<AiProviderConnection>>(
      '/admin/ai/providers/connections',
      payload,
    )
    return apiResultFromResponse(res)
  },

  async updateConnection(
    id: string,
    payload: AiProviderConnectionPayload,
  ): Promise<ApiResult<AiProviderConnection>> {
    const res = await httpClient.patch<ApiResponse<AiProviderConnection>>(
      `/admin/ai/providers/connections/${id}`,
      payload,
    )
    return apiResultFromResponse(res)
  },

  async deleteConnection(id: string): Promise<ApiResult<void>> {
    const res = await httpClient.delete<ApiResponse<void>>(`/admin/ai/providers/connections/${id}`)
    return apiResultFromResponse(res)
  },

  async createConnectionModel(
    connectionId: string,
    payload: AiProviderModelPayload,
  ): Promise<ApiResult<AiProviderModel>> {
    const res = await httpClient.post<ApiResponse<AiProviderModel>>(
      `/admin/ai/providers/connections/${connectionId}/models`,
      payload,
    )
    return apiResultFromResponse(res)
  },

  async updateConnectionModel(
    connectionId: string,
    modelId: string,
    payload: AiProviderModelPayload,
  ): Promise<ApiResult<AiProviderModel>> {
    const res = await httpClient.patch<ApiResponse<AiProviderModel>>(
      `/admin/ai/providers/connections/${connectionId}/models/${modelId}`,
      payload,
    )
    return apiResultFromResponse(res)
  },

  async deleteConnectionModel(connectionId: string, modelId: string): Promise<ApiResult<void>> {
    const res = await httpClient.delete<ApiResponse<void>>(
      `/admin/ai/providers/connections/${connectionId}/models/${modelId}`,
    )
    return apiResultFromResponse(res)
  },

  async testConnectionModel(
    connectionId: string,
    modelId: string,
  ): Promise<ApiResult<Record<string, unknown>>> {
    const res = await httpClient.post<ApiResponse<Record<string, unknown>>>(
      `/admin/ai/providers/connections/${connectionId}/models/${modelId}/test`,
    )
    return apiResultFromResponse(res)
  },

  async testConnectionModelCapability(
    connectionId: string,
    modelId: string,
    mode: string,
  ): Promise<ApiResult<unknown>> {
    const res = await httpClient.post<ApiResponse<unknown>>(
      `/admin/ai/providers/connections/${connectionId}/models/${modelId}/test-capability`,
      {},
      { params: { mode } },
    )
    return apiResultFromResponse(res)
  },

  async connectionModelProbeResults(
    connectionId: string,
    modelId: string,
  ): Promise<ApiResult<ProbeResultView[]>> {
    const res = await httpClient.get<ApiResponse<ProbeResultView[]>>(
      `/admin/ai/providers/connections/${connectionId}/models/${modelId}/probe-results`,
    )
    return apiResultFromResponse(res)
  },

  async discoverConnectionModels(
    connectionId: string,
    refresh = false,
  ): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    const res = await httpClient.get<ApiResponse<DiscoveredModelMetadata[]>>(
      `/admin/ai/providers/connections/${connectionId}/models`,
      { params: refresh ? { refresh: true } : {} },
    )
    return apiResultFromResponse(res)
  },

  async discoverConnectionModelMetadata(
    connectionId: string,
  ): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    const res = await httpClient.post<ApiResponse<DiscoveredModelMetadata[]>>(
      `/admin/ai/providers/connections/${connectionId}/model-metadata-discovery`,
      {},
    )
    return apiResultFromResponse(res)
  },

  async list(): Promise<ApiResult<AdminSharedAiProvider[]>> {
    const res = await httpClient.get<ApiResponse<AdminSharedAiProvider[]>>('/admin/ai/providers')
    return apiResultFromResponse(res)
  },

  async create(data: UserAiProviderPayload): Promise<ApiResult<AdminSharedAiProvider>> {
    const res = await httpClient.post<ApiResponse<AdminSharedAiProvider>>(
      '/admin/ai/providers',
      data,
    )
    return apiResultFromResponse(res)
  },

  async update(id: string, data: UserAiProviderPayload): Promise<ApiResult<AdminSharedAiProvider>> {
    const res = await httpClient.put<ApiResponse<AdminSharedAiProvider>>(
      `/admin/ai/providers/${id}`,
      data,
    )
    return apiResultFromResponse(res)
  },

  async delete(id: string): Promise<ApiResult<void>> {
    const res = await httpClient.delete<ApiResponse<void>>(`/admin/ai/providers/${id}`)
    return apiResultFromResponse(res)
  },

  async test(id: string): Promise<ApiResult<Record<string, unknown>>> {
    const res = await httpClient.post<ApiResponse<Record<string, unknown>>>(
      `/admin/ai/providers/${id}/test`,
    )
    return apiResultFromResponse(res)
  },

  async models(id: string, refresh = false): Promise<ApiResult<string[]>> {
    const res = await httpClient.get<ApiResponse<string[]>>(`/admin/ai/providers/${id}/models`, {
      params: { refresh },
    })
    return apiResultFromResponse(res)
  },

  async discoverModels(payload: AdminModelDiscoveryPayload): Promise<ApiResult<string[]>> {
    const res = await httpClient.post<ApiResponse<string[]>>(
      '/admin/ai/providers/model-discovery',
      payload,
    )
    return apiResultFromResponse(res)
  },

  async modelMetadata(id: string, refresh = false): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    const res = await httpClient.get<ApiResponse<DiscoveredModelMetadata[]>>(
      `/admin/ai/providers/${id}/model-metadata`,
      {
        params: { refresh },
      },
    )
    return apiResultFromResponse(res)
  },

  async discoverModelMetadata(
    payload: AdminModelDiscoveryPayload,
  ): Promise<ApiResult<DiscoveredModelMetadata[]>> {
    const res = await httpClient.post<ApiResponse<DiscoveredModelMetadata[]>>(
      '/admin/ai/providers/model-metadata-discovery',
      payload,
    )
    return apiResultFromResponse(res)
  },

  async publish(id: string): Promise<ApiResult<AdminSharedAiProvider>> {
    const res = await httpClient.post<ApiResponse<AdminSharedAiProvider>>(
      `/admin/ai/providers/${id}/publish`,
    )
    return apiResultFromResponse(res)
  },

  async revoke(id: string): Promise<ApiResult<AdminSharedAiProvider>> {
    const res = await httpClient.post<ApiResponse<AdminSharedAiProvider>>(
      `/admin/ai/providers/${id}/revoke`,
    )
    return apiResultFromResponse(res)
  },
}

export const adminModelProfileApi = {
  async list(): Promise<ApiResult<AdminModelProfile[]>> {
    const res = await httpClient.get<ApiResponse<AdminModelProfile[]>>('/admin/ai/model-profiles')
    return apiResultFromResponse(res)
  },

  async upsert(payload: AdminModelProfilePayload): Promise<ApiResult<AdminModelProfile>> {
    const res = await httpClient.put<ApiResponse<AdminModelProfile>>(
      '/admin/ai/model-profiles/upsert',
      payload,
    )
    return apiResultFromResponse(res)
  },

  async remove(id: string): Promise<ApiResult<void>> {
    const res = await httpClient.delete<ApiResponse<void>>(`/admin/ai/model-profiles/${id}`)
    return apiResultFromResponse(res)
  },
}
