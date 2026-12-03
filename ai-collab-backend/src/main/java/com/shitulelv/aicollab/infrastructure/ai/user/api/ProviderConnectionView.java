package com.shitulelv.aicollab.infrastructure.ai.user.api;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 服务商连接及其模型列表；与个人/管理员共用，管理员多共享状态字段。 */
public record ProviderConnectionView(
        UUID id,
        String name,
        String scope,
        ModelProviderType providerType,
        String baseUrl,
        String apiPath,
        boolean enabled,
        boolean hasApiKey,
        OffsetDateTime updatedAt,
        boolean canManageConnection,
        List<ModelView> models) {

    public record ModelView(
            UUID id,
            /** 运行时可直接传给 Agent/知识问答/规划的值：共享模型为 shared.id。 */
            UUID modelConfigId,
            String name,
            String modelName,
            boolean enabled,
            boolean shared,
            String sharedStatus,
            double temperature,
            int maxOutputTokens,
            Integer contextWindowTokens,
            Set<ModelCapability> capabilities,
            boolean hasApiKey,
            OffsetDateTime updatedAt,
            BigDecimal pricePer1kInput,
            BigDecimal pricePer1kOutput,
            boolean canManage) {
    }
}
