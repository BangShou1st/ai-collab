package com.shitulelv.aicollab.infrastructure.ai.user;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelSecretCipher;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProviderRepository;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderModelRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderConnectionAdminSharedPoolTest {

    @Mock private AiProviderConnectionRepository connections;
    @Mock private UserAiProviderRepository providers;
    @Mock private SharedAiProviderRepository shared;
    @Mock private ModelSecretCipher secrets;
    @Mock private UserAiProviderService providerService;
    @Mock private AiCapabilityProbeService probes;
    @Mock private ProviderModelDiscoveryService discovery;

    private ProviderConnectionService service;

    @BeforeEach
    void setUp() {
        service = new ProviderConnectionService(
                connections, providers, shared, secrets, providerService, probes, discovery);
    }

    @Test
    @DisplayName("管理员可编辑其他管理员已共享的模型，且保留源配置 owner")
    void adminCanUpdateSharedModelWithoutTransferringItsOwner() {
        UUID ownerId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        UUID modelId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        AiProviderConnection connection = connection(connectionId, ownerId, "书生");
        UserAiProvider source = model(modelId, ownerId, "书生", "deepseek-v4.1-flash-1017", now);
        SharedAiProvider published = sharedModel(modelId, ownerId, "书生", now);
        ProviderModelRequest request = new ProviderModelRequest(
                "书生主模型", "deepseek-v4.1-flash-1017", true, 0.3, 8192,
                Set.of(ModelCapability.CHAT, ModelCapability.STREAMING), 128000,
                BigDecimal.ZERO, BigDecimal.ZERO);

        when(connections.findById(connectionId)).thenReturn(Optional.of(connection));
        when(connections.findConnectionIdByProviderId(modelId)).thenReturn(Optional.of(connectionId));
        when(providers.findById(modelId)).thenReturn(Optional.of(source));
        when(providers.findByNameAndUserId("书生主模型", ownerId)).thenReturn(Optional.empty());
        when(providers.save(any(UserAiProvider.class), eq(connectionId)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(providers.findPrices(modelId, ownerId)).thenReturn(Optional.empty());
        when(shared.findBySourceProviderId(modelId)).thenReturn(Optional.of(published));
        when(shared.saveOrUpdate(any(SharedAiProvider.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        service.updateModelForAdmin(adminId, connectionId, modelId, request);

        ArgumentCaptor<UserAiProvider> updatedModel = ArgumentCaptor.forClass(UserAiProvider.class);
        verify(providers).save(updatedModel.capture(), eq(connectionId));
        assertThat(updatedModel.getValue().userId()).isEqualTo(ownerId);
        ArgumentCaptor<SharedAiProvider> updatedShared = ArgumentCaptor.forClass(SharedAiProvider.class);
        verify(shared).saveOrUpdate(updatedShared.capture());
        assertThat(updatedShared.getValue().publisherUserId()).isEqualTo(ownerId);
    }

    @Test
    @DisplayName("跨管理员删除混有私有模型的连接会被拒绝")
    void adminCannotDeleteConnectionContainingAnUnsharedSibling() {
        UUID ownerId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider publishedModel = model(UUID.randomUUID(), ownerId,
                "书生共享模型", "deepseek-v4.1-flash-1017", now);
        UserAiProvider privateModel = model(UUID.randomUUID(), ownerId,
                "管理员私有模型", "private-model", now);

        when(connections.findById(connectionId))
                .thenReturn(Optional.of(connection(connectionId, ownerId, "书生")));
        when(providers.findAllByConnectionId(connectionId))
                .thenReturn(List.of(publishedModel, privateModel));
        when(shared.existsByConnectionId(connectionId)).thenReturn(true);
        when(shared.findBySourceProviderId(publishedModel.id()))
                .thenReturn(Optional.of(sharedModel(publishedModel.id(), ownerId, "书生", now)));
        when(shared.findBySourceProviderId(privateModel.id())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteForAdmin(adminId, connectionId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仍包含未共享模型");

        verify(connections, never()).deleteChildren(connectionId);
        verify(connections, never()).delete(connectionId);
    }

    @Test
    @DisplayName("个人连接删除仍只允许 owner，即使连接下模型已共享")
    void personalEndpointStillRequiresConnectionOwner() {
        UUID ownerId = UUID.randomUUID();
        UUID otherAdminId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        UUID modelId = UUID.randomUUID();
        when(connections.findByIdAndOwner(connectionId, otherAdminId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete(otherAdminId, connectionId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("服务商连接不存在或无权操作");

        verify(connections, never()).deleteChildren(connectionId);
        verify(connections, never()).delete(connectionId);
        verify(shared, never()).deleteBySourceProviderId(modelId);
    }

    @Test
    @DisplayName("管理员列表隐藏其他管理员未共享的同连接模型")
    void adminListOnlyExposesSharedModelsFromAnotherOwnersConnection() {
        UUID ownerId = UUID.randomUUID();
        UUID adminId = UUID.randomUUID();
        UUID connectionId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider publishedModel = model(UUID.randomUUID(), ownerId,
                "书生共享模型", "deepseek-v4.1-flash-1017", now);
        UserAiProvider privateModel = model(UUID.randomUUID(), ownerId,
                "管理员私有模型", "private-model", now);
        SharedAiProvider published = sharedModel(publishedModel.id(), ownerId, "书生", now);

        when(connections.findAllForAdmin(adminId))
                .thenReturn(List.of(connection(connectionId, ownerId, "书生")));
        when(providers.findAllByConnectionId(connectionId))
                .thenReturn(List.of(publishedModel, privateModel));
        when(shared.findBySourceProviderId(publishedModel.id())).thenReturn(Optional.of(published));
        when(shared.findBySourceProviderId(privateModel.id())).thenReturn(Optional.empty());
        when(providers.findPrices(publishedModel.id(), ownerId)).thenReturn(Optional.empty());

        var result = service.list(adminId, true).getFirst();

        assertThat(result.canManageConnection()).isFalse();
        assertThat(result.models()).extracting("name").containsExactly("书生共享模型");
        assertThat(result.models().getFirst().canManage()).isTrue();
    }

    private static AiProviderConnection connection(UUID id, UUID ownerId, String name) {
        OffsetDateTime now = OffsetDateTime.now();
        return new AiProviderConnection(id, ownerId, AiProviderConnection.Scope.PERSONAL,
                name, ModelProviderType.OPENAI_COMPATIBLE, "https://api.example.com",
                "/v1/chat/completions", "encrypted", true, now, now);
    }

    private static UserAiProvider model(UUID id, UUID ownerId, String name,
            String modelName, OffsetDateTime now) {
        return new UserAiProvider(id, ownerId, name, ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted", modelName,
                true, 0.2, 8192, EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                false, now, now, false, 1, 128000);
    }

    private static SharedAiProvider sharedModel(UUID sourceId, UUID publisherId,
            String name, OffsetDateTime now) {
        return new SharedAiProvider(UUID.randomUUID(), sourceId, publisherId, name,
                ModelProviderType.OPENAI_COMPATIBLE, "https://api.example.com",
                "/v1/chat/completions", "encrypted", "deepseek-v4.1-flash-1017", true,
                SharedAiProvider.STATUS_PUBLISHED, 0.2, 8192,
                EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                1, now, now, now);
    }
}
