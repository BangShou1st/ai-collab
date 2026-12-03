package com.shitulelv.aicollab.infrastructure.ai.user.api;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.Set;

/** 服务商下单个模型的独立参数；连接字段由所属连接唯一决定。 */
public record ProviderModelRequest(
        @NotBlank @Size(max = 80) String name,
        @NotBlank @Size(max = 160) String modelName,
        boolean enabled,
        @DecimalMin("0.0") @DecimalMax("2.0") double temperature,
        @Min(1) @Max(131072) int maxOutputTokens,
        @NotEmpty Set<ModelCapability> capabilities,
        @Min(1) @Max(10_485_760) Integer contextWindowTokens,
        @jakarta.validation.constraints.Digits(integer = 4, fraction = 6)
        @DecimalMin("0.0") BigDecimal pricePer1kInput,
        @jakarta.validation.constraints.Digits(integer = 4, fraction = 6)
        @DecimalMin("0.0") BigDecimal pricePer1kOutput) {
}
