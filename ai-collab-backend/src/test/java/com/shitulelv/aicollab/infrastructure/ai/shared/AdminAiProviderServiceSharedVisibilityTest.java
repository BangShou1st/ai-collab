package com.shitulelv.aicollab.infrastructure.ai.shared;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.shared.api.AdminSharedAiProviderView;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderRepository;
import com.shitulelv.aicollab.notification.application.service.AdminNotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminAiProviderServiceSharedVisibilityTest {

    private UserAiProviderRepository userProviders;
    private SharedAiProviderRepository sharedProviders;
    private AdminNotificationService notifications;
    private AdminAiProviderService service;

    @BeforeEach
    void setUp() {
        userProviders = mock(UserAiProviderRepository.class);
        sharedProviders = mock(SharedAiProviderRepository.class);
        notifications = mock(AdminNotificationService.class);
        service = new AdminAiProviderService(
                userProviders,
                sharedProviders,
                null,
                null,
                List.of(),
                notifications,
                null,
                null,
                null,
                null);
    }

    @Test
    @DisplayName("共享模型对没有源配置的另一管理员可见，并标记为已共享")
    void publishedSharedProviderIsVisibleToAnotherAdmin() {
        UUID publisherId = UUID.randomUUID();
        UUID otherAdminId = UUID.randomUUID();
        UUID sourceId = UUID.randomUUID();
        UUID sharedId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();

        SharedAiProvider shared = new SharedAiProvider(
                sharedId, sourceId, publisherId, "书生", ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted",
                "deepseek-v4.1-flash-1017", true, SharedAiProvider.STATUS_PUBLISHED,
                0.2, 8192, EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                1, now, now, now);
        when(sharedProviders.findAll()).thenReturn(List.of(shared));
        when(userProviders.findAllByUserId(otherAdminId)).thenReturn(List.of());
        when(sharedProviders.findBySourceProviderId(any())).thenReturn(Optional.empty());

        List<AdminSharedAiProviderView> result = service.listAdminProviders(otherAdminId);

        assertThat(result).hasSize(1);
        AdminSharedAiProviderView view = result.getFirst();
        assertThat(view.id()).isEqualTo(sourceId);
        assertThat(view.name()).isEqualTo("书生");
        assertThat(view.modelName()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(view.isShared()).isTrue();
        assertThat(view.sharedStatus()).isEqualTo(SharedAiProvider.STATUS_PUBLISHED);
        assertThat(view.hasApiKey()).isTrue();
    }

    @Test
    @DisplayName("当前管理员的私有配置仍可见，但其他管理员的私有未共享配置不会暴露")
    void keepsOwnPrivateSourcesAndDoesNotExposeOtherPrivateSources() {
        UUID adminId = UUID.randomUUID();
        UUID otherAdminId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider ownPrivate = new UserAiProvider(
                UUID.randomUUID(), adminId, "我的私有", ModelProviderType.OPENAI_COMPATIBLE,
                "https://private.example.com", "/v1/chat/completions", "encrypted",
                "private-model", true, 0.2, 4096, EnumSet.of(ModelCapability.CHAT),
                true, now, now, false, 1, null);

        when(sharedProviders.findAll()).thenReturn(List.of());
        when(userProviders.findAllByUserId(adminId)).thenReturn(List.of(ownPrivate));
        when(sharedProviders.findBySourceProviderId(ownPrivate.id())).thenReturn(Optional.empty());

        List<AdminSharedAiProviderView> result = service.listAdminProviders(adminId);

        assertThat(result).extracting(AdminSharedAiProviderView::name).containsExactly("我的私有");
        assertThat(result.getFirst().isShared()).isFalse();
        assertThat(result.getFirst().sharedStatus()).isEqualTo("UNPUBLISHED");
        // 其他管理员不在查询范围内，自然不会出现其私有配置
        assertThat(result).noneMatch(view -> otherAdminId.equals(view.id()));
    }

    @Test
    @DisplayName("已撤销的共享项仍出现在管理员列表中，并保留撤销状态")
    void revokedSharedProviderRemainsVisible() {
        UUID publisherId = UUID.randomUUID();
        UUID otherAdminId = UUID.randomUUID();
        UUID sourceId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        SharedAiProvider revoked = new SharedAiProvider(
                UUID.randomUUID(), sourceId, publisherId, "已撤销模型", ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted",
                "revoked-model", true, SharedAiProvider.STATUS_REVOKED,
                0.2, 4096, EnumSet.of(ModelCapability.CHAT), 2, now, now, now);

        when(sharedProviders.findAll()).thenReturn(List.of(revoked));
        when(userProviders.findAllByUserId(otherAdminId)).thenReturn(List.of());
        when(sharedProviders.findBySourceProviderId(any())).thenReturn(Optional.empty());

        List<AdminSharedAiProviderView> result = service.listAdminProviders(otherAdminId);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().isShared()).isFalse();
        assertThat(result.getFirst().sharedStatus()).isEqualTo(SharedAiProvider.STATUS_REVOKED);
    }

    @Test
    @DisplayName("管理员自己的源配置若已发布，只保留共享项，不重复返回")
    void doesNotDuplicatePublishedOwnSource() {
        UUID adminId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UUID sourceId = UUID.randomUUID();
        UserAiProvider source = new UserAiProvider(
                sourceId, adminId, "我的共享", ModelProviderType.OPENAI_COMPATIBLE,
                "https://shared.example.com", "/v1/chat/completions", "encrypted",
                "shared-model", true, 0.2, 8192, EnumSet.of(ModelCapability.CHAT),
                false, now, now, false, 2, null);
        SharedAiProvider shared = new SharedAiProvider(
                UUID.randomUUID(), sourceId, adminId, "我的共享", ModelProviderType.OPENAI_COMPATIBLE,
                "https://shared.example.com", "/v1/chat/completions", "encrypted",
                "shared-model", true, SharedAiProvider.STATUS_PUBLISHED,
                0.2, 8192, EnumSet.of(ModelCapability.CHAT), 1, now, now, now);

        when(sharedProviders.findAll()).thenReturn(List.of(shared));
        when(userProviders.findAllByUserId(adminId)).thenReturn(List.of(source));

        List<AdminSharedAiProviderView> result = service.listAdminProviders(adminId);

        assertThat(result).hasSize(1);
        assertThat(result.getFirst().isShared()).isTrue();
    }

    @Test
    @DisplayName("另一系统管理员可撤销共享池中的模型，但源配置 owner 保持不变")
    void anotherAdminCanRevokeSharedSource() {
        UUID ownerId = UUID.randomUUID();
        UUID actingAdminId = UUID.randomUUID();
        UUID sourceId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider source = new UserAiProvider(
                sourceId, ownerId, "书生", ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted",
                "deepseek-v4.1-flash-1017", true, 0.2, 8192,
                EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                false, now, now, false, 1, 128000);
        SharedAiProvider published = new SharedAiProvider(
                UUID.randomUUID(), sourceId, ownerId, "书生", ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted",
                "deepseek-v4.1-flash-1017", true, SharedAiProvider.STATUS_PUBLISHED,
                0.2, 8192, EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                1, now, now, now);
        SharedAiProvider revoked = new SharedAiProvider(
                published.id(), sourceId, ownerId, "书生", ModelProviderType.OPENAI_COMPATIBLE,
                "https://api.example.com", "/v1/chat/completions", "encrypted",
                "deepseek-v4.1-flash-1017", true, SharedAiProvider.STATUS_REVOKED,
                0.2, 8192, EnumSet.of(ModelCapability.CHAT, ModelCapability.STREAMING),
                1, now, now, now);
        when(userProviders.findByIdAndUserId(sourceId, actingAdminId)).thenReturn(Optional.empty());
        when(sharedProviders.findBySourceProviderId(sourceId))
                .thenReturn(Optional.of(published), Optional.of(revoked));
        when(userProviders.findById(sourceId)).thenReturn(Optional.of(source));

        AdminSharedAiProviderView result = service.revokeShared(actingAdminId, sourceId);

        assertThat(result.sharedStatus()).isEqualTo(SharedAiProvider.STATUS_REVOKED);
        verify(sharedProviders).revokeBySourceProviderId(sourceId);
        verify(notifications).publishEvent(
                org.mockito.ArgumentMatchers.eq("AI_PROVIDER"),
                org.mockito.ArgumentMatchers.eq("WARNING"),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("/admin/ai-providers"),
                org.mockito.ArgumentMatchers.anyString());
    }
}
