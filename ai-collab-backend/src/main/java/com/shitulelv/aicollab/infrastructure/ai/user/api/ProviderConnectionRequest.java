package com.shitulelv.aicollab.infrastructure.ai.user.api;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** 服务商连接表单：一次保存协议、端点与只写密钥。 */
public record ProviderConnectionRequest(
        @NotBlank @Size(max = 80) String name,
        @NotNull ModelProviderType providerType,
        @NotBlank @Size(max = 2048) String baseUrl,
        @NotBlank @Size(max = 512) String apiPath,
        @Size(max = 1000) String apiKey,
        boolean enabled) {
}
