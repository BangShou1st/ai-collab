package com.shitulelv.aicollab.infrastructure.ai.model;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelTurnCommand;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelTurnGateway;
import com.shitulelv.aicollab.infrastructure.ai.turn.ModelTurnResult;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Java 管理面能力探针使用的模型轮次网关。生产 Agent Run 在 Java 控制面锁定显式 modelConfigId，
 * Worker 按该 ID 租借凭据；本网关保留已绑定 Provider 快照的探针和历史兼容调用。
 */
@Component
public class RoutingModelTurnGateway implements ModelTurnGateway {
    private final UserAiProviderService userProviders;
    private final ModelSecretCipher secrets;
    private final Map<ModelProviderType, ModelTurnProviderAdapter> adapters;

    public RoutingModelTurnGateway(
            UserAiProviderService userProviders,
            ModelSecretCipher secrets,
            List<ModelTurnProviderAdapter> adapters) {
        this.userProviders = userProviders;
        this.secrets = secrets;
        EnumMap<ModelProviderType, ModelTurnProviderAdapter> indexed = new EnumMap<>(ModelProviderType.class);
        for (ModelTurnProviderAdapter adapter : adapters) {
            if (indexed.putIfAbsent(adapter.providerType(), adapter) != null) throw new IllegalArgumentException("重复 Model Turn Adapter");
        }
        this.adapters = Map.copyOf(indexed);
    }

    @Override
    public ModelTurnResult turn(ModelTurnCommand command) {
        return turn(command, AiRequestMetadata.fresh());
    }

    public ModelTurnResult turn(ModelTurnCommand command, AiRequestMetadata metadata) {
        if (command.callerUserId() != null) {
            UserAiProvider provider = AiConfigurationContext.current();
            if (provider != null) {
                if (!isShared(provider) && !provider.userId().equals(command.callerUserId())) {
                    throw new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE);
                }
                userProviders.requireSnapshotAuthorized(provider);
            } else provider = userProviders.resolve(command.callerUserId(), command.purpose());
            return turnWithConfig(provider.toModelConfiguration(), command);
        }
        throw new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE,
                "未指定调用用户，无法查找模型配置");
    }

    private ModelTurnResult turnWithConfig(ModelConfiguration config, ModelTurnCommand command) {
        if (!config.enabled()) throw new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE);
        // 能力探针上下文中允许测试尚未声明 NATIVE_TOOLS 的模型（真实合成工具请求）；
        // 生产 Agent 路径永不处于该上下文，声明门控保持不变。
        if (!config.capabilities().contains(ModelCapability.NATIVE_TOOLS)
                && !CapabilityProbeContext.activeFor(AiConfigurationContext.current()))
            throw new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE, "Agent 模型必须支持 NATIVE_TOOLS");
        ModelTurnProviderAdapter adapter = adapters.get(config.providerType());
        if (adapter == null) throw new BusinessException(ErrorCode.AI_PROVIDER_UNAVAILABLE);
        return adapter.turn(config, secrets.decrypt(config.encryptedApiKey()), command);
    }

    private static boolean isShared(UserAiProvider provider) {
        return provider != null && provider.shared();
    }
}
