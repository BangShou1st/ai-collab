package com.shitulelv.aicollab.infrastructure.ai.user;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.ChatCompletionResult;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelSecretCipher;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProviderRepository;
import com.shitulelv.aicollab.infrastructure.ai.user.api.DiscoveredModelView;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionRequest;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderModelRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 服务商连接 × 多模型的管理面。个人操作限定连接 owner；管理员可管理共享模型，
 * 但跨管理员修改整条连接时必须保证连接下没有未共享模型。
 */
@Service
public class ProviderConnectionService {

    private final AiProviderConnectionRepository connections;
    private final UserAiProviderRepository providers;
    private final SharedAiProviderRepository shared;
    private final ModelSecretCipher secrets;
    private final UserAiProviderService providerService;
    private final AiCapabilityProbeService probes;
    private final ProviderModelDiscoveryService discovery;

    public ProviderConnectionService(AiProviderConnectionRepository connections,
            UserAiProviderRepository providers, SharedAiProviderRepository shared,
            ModelSecretCipher secrets, UserAiProviderService providerService,
            AiCapabilityProbeService probes, ProviderModelDiscoveryService discovery) {
        this.connections = connections;
        this.providers = providers;
        this.shared = shared;
        this.secrets = secrets;
        this.providerService = providerService;
        this.probes = probes;
        this.discovery = discovery;
    }

    public List<ProviderConnectionView> list(UUID userId, boolean admin) {
        List<AiProviderConnection> rows = admin
                ? connections.findAllForAdmin(userId)
                : connections.findAllByOwner(userId);
        List<ProviderConnectionView> views = new ArrayList<>();
        Set<UUID> representedSharedIds = new HashSet<>();
        for (AiProviderConnection connection : rows) {
            boolean connectionOwner = connection.ownerUserId().equals(userId);
            List<UserAiProvider> allModels = providers.findAllByConnectionId(connection.id());
            Map<UUID, Optional<SharedAiProvider>> sharedByModelId = new HashMap<>();
            for (UserAiProvider model : allModels) {
                sharedByModelId.put(model.id(), shared.findBySourceProviderId(model.id()));
            }
            boolean hasSharedModel = sharedByModelId.values().stream().anyMatch(Optional::isPresent);
            boolean allModelsShared = sharedByModelId.values().stream().allMatch(Optional::isPresent);
            boolean sharedPoolConnection = connection.scope() == AiProviderConnection.Scope.SHARED
                    || hasSharedModel || shared.existsByConnectionId(connection.id());
            boolean canManageConnection = !admin || connectionOwner
                    || (sharedPoolConnection && allModelsShared);
            List<UserAiProvider> models = admin && !connectionOwner
                    ? allModels.stream().filter(model -> sharedByModelId
                            .getOrDefault(model.id(), Optional.empty()).isPresent()
                            || model.userId().equals(userId)).toList()
                    : allModels;
            Map<UUID, UserAiProviderRepository.ProviderPrices> prices =
                    new HashMap<>();
            for (UserAiProvider model : models) {
                providers.findPrices(model.id(), model.userId())
                        .ifPresent(value -> prices.put(model.id(), value));
            }
            List<ProviderConnectionView.ModelView> modelViews = new ArrayList<>();
            for (UserAiProvider model : models) {
                Optional<SharedAiProvider> sharedRow = sharedByModelId
                        .getOrDefault(model.id(), Optional.empty());
                sharedRow.ifPresent(value -> representedSharedIds.add(value.id()));
                modelViews.add(modelView(model, sharedRow.orElse(null),
                        prices.get(model.id()), connectionOwner || model.userId().equals(userId)
                                || sharedRow.isPresent()));
            }
            views.add(connectionView(connection, modelViews, canManageConnection));
        }
        if (admin) {
            appendOrphanSharedModels(views, representedSharedIds);
        }
        return views;
    }

    @Transactional
    public ProviderConnectionView create(UUID userId, ProviderConnectionRequest request) {
        requireChatCompatible(request.providerType());
        providerService.validateEndpoint(request.baseUrl(), request.apiPath());
        if (request.apiKey() == null || request.apiKey().isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "API Key 不能为空");
        }
        OffsetDateTime now = OffsetDateTime.now();
        AiProviderConnection saved = connections.save(new AiProviderConnection(
                UUID.randomUUID(), userId, AiProviderConnection.Scope.PERSONAL,
                request.name().strip(), request.providerType(), request.baseUrl().strip(),
                request.apiPath().strip(), secrets.encrypt(request.apiKey().strip()),
                request.enabled(), now, now));
        return connectionView(saved, List.of(), true);
    }

    @Transactional
    public ProviderConnectionView update(UUID userId, UUID connectionId,
            ProviderConnectionRequest request) {
        return update(userId, connectionId, request, false);
    }

    @Transactional
    public ProviderConnectionView updateForAdmin(UUID adminUserId, UUID connectionId,
            ProviderConnectionRequest request) {
        return update(adminUserId, connectionId, request, true);
    }

    private ProviderConnectionView update(UUID userId, UUID connectionId,
            ProviderConnectionRequest request, boolean admin) {
        requireChatCompatible(request.providerType());
        AiProviderConnection existing = admin
                ? requireAdminManageConnection(userId, connectionId)
                : requireOwned(userId, connectionId);
        providerService.validateEndpoint(request.baseUrl(), request.apiPath());
        String encrypted = resolveEncryptedKey(existing.encryptedApiKey(), request.apiKey());
        boolean requestConfigChanged =
                existing.providerType() != request.providerType()
                || !existing.baseUrl().equals(request.baseUrl().strip())
                || !existing.apiPath().equals(request.apiPath().strip())
                || !java.util.Objects.equals(existing.encryptedApiKey(), encrypted);
        AiProviderConnection saved = connections.save(new AiProviderConnection(
                existing.id(), existing.ownerUserId(), existing.scope(), request.name().strip(),
                request.providerType(), request.baseUrl().strip(), request.apiPath().strip(),
                encrypted, request.enabled(), existing.createdAt(), OffsetDateTime.now()));
        connections.syncChildren(saved);
        if (requestConfigChanged) {
            for (UserAiProvider child : providers.findAllByConnectionId(saved.id())) {
                shared.revokeBySourceProviderId(child.id());
            }
        }
        List<ProviderConnectionView.ModelView> models = providers.findAllByConnectionId(saved.id())
                .stream().map(model -> modelView(model,
                        shared.findBySourceProviderId(model.id()).orElse(null),
                        providers.findPrices(model.id(), model.userId()).orElse(null), true))
                .toList();
        return connectionView(saved, models, true);
    }

    @Transactional
    public void delete(UUID userId, UUID connectionId) {
        delete(userId, connectionId, false);
    }

    @Transactional
    public void deleteForAdmin(UUID adminUserId, UUID connectionId) {
        delete(adminUserId, connectionId, true);
    }

    private void delete(UUID userId, UUID connectionId, boolean admin) {
        if (admin) requireAdminManageConnection(userId, connectionId);
        else requireOwned(userId, connectionId);
        for (UUID providerId : connections.deleteChildren(connectionId)) {
            shared.deleteBySourceProviderId(providerId);
        }
        connections.delete(connectionId);
    }

    @Transactional
    public ProviderConnectionView.ModelView createModel(UUID userId, UUID connectionId,
            ProviderModelRequest request) {
        AiProviderConnection connection = requireOwned(userId, connectionId);
        return createModel(userId, connection, request);
    }

    @Transactional
    public ProviderConnectionView.ModelView createModelForAdmin(UUID adminUserId, UUID connectionId,
            ProviderModelRequest request) {
        AiProviderConnection connection = requireAdminManageConnection(adminUserId, connectionId);
        return createModel(connection.ownerUserId(), connection, request);
    }

    private ProviderConnectionView.ModelView createModel(UUID modelOwnerId,
            AiProviderConnection connection, ProviderModelRequest request) {
        ensureUniqueName(modelOwnerId, request.name().strip(), null);
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider saved = providers.save(new UserAiProvider(
                UUID.randomUUID(), modelOwnerId, request.name().strip(), connection.providerType(),
                connection.baseUrl(), connection.apiPath(), connection.encryptedApiKey(),
                request.modelName().strip(), request.enabled(), request.temperature(),
                request.maxOutputTokens(), EnumSet.copyOf(request.capabilities()),
                false, now, now, false, 0, request.contextWindowTokens()), connection.id());
        providers.updatePrices(saved.id(), modelOwnerId,
                request.pricePer1kInput(), request.pricePer1kOutput());
        return modelView(saved, null,
                providers.findPrices(saved.id(), modelOwnerId).orElse(null), true);
    }

    @Transactional
    public ProviderConnectionView.ModelView updateModel(UUID userId, UUID connectionId,
            UUID modelId, ProviderModelRequest request) {
        return updateModel(userId, connectionId, modelId, request, false);
    }

    @Transactional
    public ProviderConnectionView.ModelView updateModelForAdmin(UUID adminUserId,
            UUID connectionId, UUID modelId, ProviderModelRequest request) {
        return updateModel(adminUserId, connectionId, modelId, request, true);
    }

    private ProviderConnectionView.ModelView updateModel(UUID userId, UUID connectionId,
            UUID modelId, ProviderModelRequest request, boolean admin) {
        AiProviderConnection connection = admin
                ? requireConnectionExists(connectionId) : requireOwned(userId, connectionId);
        UserAiProvider existing = admin
                ? requireAdminEditableModel(userId, connection, modelId)
                : requireModel(userId, connectionId, modelId);
        UUID modelOwnerId = existing.userId();
        ensureUniqueName(modelOwnerId, request.name().strip(), modelId);
        UserAiProvider saved = providers.save(new UserAiProvider(
                existing.id(), modelOwnerId, request.name().strip(), connection.providerType(),
                connection.baseUrl(), connection.apiPath(), connection.encryptedApiKey(),
                request.modelName().strip(), request.enabled(), request.temperature(),
                request.maxOutputTokens(), EnumSet.copyOf(request.capabilities()),
                existing.isDefault(), existing.createdAt(), OffsetDateTime.now(),
                false, existing.capabilityConfigVersion(), request.contextWindowTokens()),
                connection.id());
        providers.updatePrices(modelId, modelOwnerId,
                request.pricePer1kInput(), request.pricePer1kOutput());

        Optional<SharedAiProvider> currentShared = shared.findBySourceProviderId(modelId);
        if (currentShared.isPresent()) {
            SharedAiProvider previous = currentShared.get();
            boolean requestChanged = saved.capabilityConfigVersion()
                    != existing.capabilityConfigVersion();
            String status = requestChanged
                    && SharedAiProvider.STATUS_PUBLISHED.equals(previous.status())
                    ? SharedAiProvider.STATUS_REVOKED : previous.status();
            shared.saveOrUpdate(new SharedAiProvider(
                    previous.id(), saved.id(), previous.publisherUserId(), saved.name(), saved.providerType(),
                    saved.baseUrl(), saved.apiPath(), saved.encryptedApiKey(), saved.modelName(),
                    saved.enabled(), status, saved.temperature(), saved.maxOutputTokens(),
                    saved.capabilities(), previous.capabilityConfigVersion() + 1,
                    previous.createdAt(), OffsetDateTime.now(), previous.publishedAt()));
            shared.bindConnection(saved.id(), connectionId);
        }
        return modelView(saved, currentShared.orElse(null),
                providers.findPrices(modelId, modelOwnerId).orElse(null), true);
    }

    @Transactional
    public void deleteModel(UUID userId, UUID connectionId, UUID modelId) {
        deleteModel(userId, connectionId, modelId, false);
    }

    @Transactional
    public void deleteModelForAdmin(UUID adminUserId, UUID connectionId, UUID modelId) {
        deleteModel(adminUserId, connectionId, modelId, true);
    }

    private void deleteModel(UUID userId, UUID connectionId, UUID modelId, boolean admin) {
        UserAiProvider model;
        if (admin) {
            AiProviderConnection connection = requireConnectionExists(connectionId);
            model = requireAdminEditableModel(userId, connection, modelId);
        } else {
            requireOwned(userId, connectionId);
            model = requireModel(userId, connectionId, modelId);
        }
        shared.deleteBySourceProviderId(modelId);
        providers.deleteByIdAndUserId(modelId, model.userId());
    }

    public ChatCompletionResult testModel(UUID userId, UUID connectionId, UUID modelId) {
        requireOwned(userId, connectionId);
        requireModel(userId, connectionId, modelId);
        return providerService.test(userId, modelId);
    }

    public AiCapabilityProbeService.Evidence testProbe(UUID userId, UUID connectionId,
            UUID modelId, AiCapabilityProbeService.Mode mode) {
        requireOwned(userId, connectionId);
        requireModel(userId, connectionId, modelId);
        return probes.test(userId, modelId, mode);
    }

    public AiCapabilityProbeService.Evidence testProbeForAdmin(UUID adminUserId,
            UUID connectionId, UUID modelId, AiCapabilityProbeService.Mode mode) {
        AiProviderConnection connection = requireConnectionExists(connectionId);
        UserAiProvider model = requireAdminEditableModel(adminUserId, connection, modelId);
        return probes.test(model.userId(), modelId, mode);
    }

    public List<AiCapabilityProbeService.ProbeResultView> probeResults(UUID userId,
            UUID connectionId, UUID modelId) {
        requireOwned(userId, connectionId);
        requireModel(userId, connectionId, modelId);
        return probes.results(userId, modelId);
    }

    public List<AiCapabilityProbeService.ProbeResultView> probeResultsForAdmin(UUID adminUserId,
            UUID connectionId, UUID modelId) {
        AiProviderConnection connection = requireConnectionExists(connectionId);
        UserAiProvider model = requireAdminEditableModel(adminUserId, connection, modelId);
        return probes.results(model.userId(), modelId);
    }

    /** 已保存连接模型发现：任取一个模型行作为连接端点身份。 */
    public List<DiscoveredModelView> discoverModels(UUID userId, UUID connectionId,
            boolean refresh) {
        requireOwned(userId, connectionId);
        UserAiProvider identity = providers.findByConnectionIdAndUserId(connectionId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "该服务商连接下还没有模型，请先保存一个模型或使用未保存发现"));
        return discovery.modelDetails(userId, identity.id(), refresh);
    }

    public List<DiscoveredModelView> discoverModelsForAdmin(UUID adminUserId,
            UUID connectionId, boolean refresh) {
        AiProviderConnection connection = requireAdminManageConnection(adminUserId, connectionId);
        UserAiProvider identity = providers.findAllByConnectionId(connectionId).stream()
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "该服务商连接下还没有模型，请先保存一个模型或使用未保存发现"));
        return discovery.modelDetails(identity.userId(), identity.id(), refresh);
    }

    /** 尚未保存的模型发现：使用连接已加密保存的凭据。 */
    public List<DiscoveredModelView> discoverUnsavedModels(UUID userId, UUID connectionId) {
        AiProviderConnection connection = requireOwned(userId, connectionId);
        String apiKey = secrets.decrypt(connection.encryptedApiKey());
        return discovery.discoverUnsavedModelDetails(userId, connection.providerType(),
                connection.baseUrl(), connection.apiPath(), apiKey);
    }

    public List<DiscoveredModelView> discoverUnsavedModelsForAdmin(UUID adminUserId,
            UUID connectionId) {
        AiProviderConnection connection = requireAdminManageConnection(adminUserId, connectionId);
        String apiKey = secrets.decrypt(connection.encryptedApiKey());
        return discovery.discoverUnsavedModelDetails(connection.ownerUserId(),
                connection.providerType(), connection.baseUrl(), connection.apiPath(), apiKey);
    }

    public ProviderConnectionView.ModelView publish(UUID adminUserId, UUID connectionId,
            UUID modelId, java.util.function.Function<UUID, ProviderConnectionView.ModelView> publisher) {
        requireOwned(adminUserId, connectionId);
        requireModel(adminUserId, connectionId, modelId);
        return publisher.apply(modelId);
    }

    private void appendOrphanSharedModels(List<ProviderConnectionView> views,
            Set<UUID> representedSharedIds) {
        Map<UUID, ProviderConnectionView.ModelView> bySharedId = new HashMap<>();
        for (ProviderConnectionView view : views) {
            for (ProviderConnectionView.ModelView model : view.models()) {
                bySharedId.put(model.modelConfigId(), model);
            }
        }
        for (SharedAiProvider row : shared.findAll()) {
            if (!row.isPublished() || representedSharedIds.contains(row.id())
                    || bySharedId.containsKey(row.id())) {
                continue;
            }
            UUID connectionId = connections.findConnectionIdBySharedProviderId(row.id()).orElse(null);
            if (connectionId == null) continue;
            for (int i = 0; i < views.size(); i++) {
                if (views.get(i).id().equals(connectionId)) {
                    List<ProviderConnectionView.ModelView> merged =
                            new ArrayList<>(views.get(i).models());
                    Integer contextWindow = row.sourceProviderId() == null ? null
                            : providers.findById(row.sourceProviderId())
                                    .map(UserAiProvider::contextWindowTokens).orElse(null);
                    merged.add(sharedOnlyView(row, contextWindow));
                    views.set(i, connectionViewFromView(views.get(i), merged));
                    break;
                }
            }
        }
    }

    private static ProviderConnectionView connectionViewFromView(ProviderConnectionView base,
            List<ProviderConnectionView.ModelView> models) {
        return new ProviderConnectionView(base.id(), base.name(), base.scope(),
                base.providerType(), base.baseUrl(), base.apiPath(), base.enabled(),
                base.hasApiKey(), base.updatedAt(), base.canManageConnection(), List.copyOf(models));
    }

    private static ProviderConnectionView connectionView(AiProviderConnection value,
            List<ProviderConnectionView.ModelView> models, boolean canManageConnection) {
        return new ProviderConnectionView(value.id(), value.name(), value.scope().name(),
                value.providerType(), value.baseUrl(), value.apiPath(), value.enabled(),
                value.hasApiKey(), value.updatedAt(), canManageConnection, List.copyOf(models));
    }

    private static ProviderConnectionView.ModelView modelView(UserAiProvider value,
            SharedAiProvider sharedRow, UserAiProviderRepository.ProviderPrices prices,
            boolean canManage) {
        boolean sharedActive = sharedRow != null && sharedRow.isPublished();
        return new ProviderConnectionView.ModelView(
                value.id(), sharedActive ? sharedRow.id() : value.id(), value.name(),
                value.modelName(), value.enabled(), sharedActive,
                sharedRow == null ? "UNPUBLISHED" : sharedRow.status(),
                value.temperature(), value.maxOutputTokens(), value.contextWindowTokens(),
                Set.copyOf(value.capabilities()), value.encryptedApiKey() != null
                        && !value.encryptedApiKey().isBlank(), value.updatedAt(),
                prices == null ? null : prices.pricePer1kInput(),
                prices == null ? null : prices.pricePer1kOutput(), canManage);
    }

    private static ProviderConnectionView.ModelView sharedOnlyView(
            SharedAiProvider value, Integer contextWindowTokens) {
        return new ProviderConnectionView.ModelView(
                value.sourceProviderId(), value.id(), value.name(), value.modelName(),
                value.enabled(), true, value.status(), value.temperature(),
                value.maxOutputTokens(), contextWindowTokens, Set.copyOf(value.capabilities()),
                value.encryptedApiKey() != null && !value.encryptedApiKey().isBlank(),
                value.updatedAt(), null, null, false);
    }

    private AiProviderConnection requireConnectionExists(UUID connectionId) {
        return connections.findById(connectionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "服务商连接不存在或无权操作"));
    }

    /** 仅由管理员 API 在 checkAdmin 已通过后调用。 */
    private AiProviderConnection requireAdminManageConnection(UUID adminUserId, UUID connectionId) {
        AiProviderConnection connection = requireConnectionExists(connectionId);
        if (connection.ownerUserId().equals(adminUserId)) return connection;

        List<UserAiProvider> models = providers.findAllByConnectionId(connectionId);
        boolean anyShared = connection.scope() == AiProviderConnection.Scope.SHARED
                || shared.existsByConnectionId(connectionId);
        boolean allModelsShared = true;
        for (UserAiProvider model : models) {
            boolean modelShared = shared.findBySourceProviderId(model.id()).isPresent();
            anyShared |= modelShared;
            allModelsShared &= modelShared;
        }
        if (anyShared && allModelsShared) return connection;
        throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                "该连接仍包含未共享模型，跨管理员只能管理共享模型，不能修改或删除整条连接");
    }

    /** 个人 API 只允许 owner；管理员 API 还允许管理其他管理员的共享模型。 */
    private UserAiProvider requireAdminEditableModel(UUID adminUserId,
            AiProviderConnection connection, UUID modelId) {
        UserAiProvider model = providers.findById(modelId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "模型不存在或无权操作"));
        Optional<UUID> actual = connections.findConnectionIdByProviderId(modelId);
        if (actual.isEmpty() || !actual.get().equals(connection.id())) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "模型不属于该服务商连接");
        }
        if (connection.ownerUserId().equals(adminUserId)
                || model.userId().equals(adminUserId)
                || shared.findBySourceProviderId(modelId).isPresent()) {
            return model;
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "模型不存在或无权操作");
    }

    private AiProviderConnection requireOwned(UUID userId, UUID connectionId) {
        return connections.findByIdAndOwner(connectionId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "服务商连接不存在或无权操作"));
    }

    private UserAiProvider requireModel(UUID userId, UUID connectionId, UUID modelId) {
        UserAiProvider model = providers.findByIdAndUserId(modelId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.VALIDATION_ERROR,
                        "模型不存在或无权操作"));
        Optional<UUID> actual = connections.findConnectionIdByProviderId(modelId);
        if (actual.isEmpty() || !actual.get().equals(connectionId)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "模型不属于该服务商连接");
        }
        return model;
    }

    private void ensureUniqueName(UUID userId, String name, UUID exceptId) {
        providers.findByNameAndUserId(name, userId)
                .filter(existing -> exceptId == null || !existing.id().equals(exceptId))
                .ifPresent(existing -> {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                            "模型显示名称已存在，请换一个名称");
                });
    }

    private String resolveEncryptedKey(String existingEncrypted, String newApiKey) {
        if (newApiKey == null || newApiKey.isBlank()) {
            return existingEncrypted;
        }
        String normalized = newApiKey.strip();
        String storedPlain;
        try {
            storedPlain = secrets.decryptOptional(existingEncrypted);
        } catch (RuntimeException unreadable) {
            storedPlain = null;
        }
        if (normalized.equals(storedPlain)) return existingEncrypted;
        return secrets.encrypt(normalized);
    }

    private static void requireChatCompatible(ModelProviderType providerType) {
        if (providerType == null || !providerType.chatCompatible()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "LOCAL_CUSTOM 仅用于管理员能力 Provider，个人对话连接不可使用");
        }
    }
}
