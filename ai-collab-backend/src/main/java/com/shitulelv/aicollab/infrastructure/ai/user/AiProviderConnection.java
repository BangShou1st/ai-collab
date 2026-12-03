package com.shitulelv.aicollab.infrastructure.ai.user;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 服务商连接：协议、端点与凭据的唯一归属；其下模型共享连接身份，但各自保留
 * 上下文窗口、输出上限、温度、能力与启停状态。
 */
public record AiProviderConnection(
        UUID id,
        UUID ownerUserId,
        Scope scope,
        String name,
        ModelProviderType providerType,
        String baseUrl,
        String apiPath,
        String encryptedApiKey,
        boolean enabled,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public enum Scope {
        PERSONAL,
        SHARED
    }

    public boolean hasApiKey() {
        return encryptedApiKey != null && !encryptedApiKey.isBlank();
    }
}
