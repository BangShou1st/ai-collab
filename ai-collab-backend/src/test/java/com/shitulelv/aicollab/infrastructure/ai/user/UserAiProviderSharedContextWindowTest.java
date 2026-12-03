package com.shitulelv.aicollab.infrastructure.ai.user;

import com.shitulelv.aicollab.common.security.OutboundEndpointPolicy;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelCapability;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelSecretCipher;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.shared.SharedAiProviderRepository;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UserAiProviderSharedContextWindowTest {

    @Test
    void explicitSharedSelectionInheritsSourceWindowDeclaration() {
        UserAiProviderRepository repository = mock(UserAiProviderRepository.class);
        SharedAiProviderRepository sharedRepository = mock(SharedAiProviderRepository.class);
        ModelSecretCipher secrets = mock(ModelSecretCipher.class);
        OutboundEndpointPolicy endpoints = mock(OutboundEndpointPolicy.class);
        UserAiProviderService service = new UserAiProviderService(
                repository, secrets, endpoints, List.of(), sharedRepository);

        UUID userId = UUID.randomUUID();
        UUID sourceId = UUID.randomUUID();
        UUID sharedId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        UserAiProvider source = new UserAiProvider(sourceId, userId, "魔搭 DeepSeek",
                ModelProviderType.OPENAI_COMPATIBLE, "https://api.example.com",
                "/v1/chat/completions", "encrypted", "deepseek-ai/DeepSeek-V4.1-Flash-1017",
                true, 0.2, 8_192, EnumSet.of(ModelCapability.CHAT),
                false, now, now, false, 1, 500_000);
        SharedAiProvider shared = new SharedAiProvider(sharedId, sourceId, userId,
                "魔搭 DeepSeek", ModelProviderType.OPENAI_COMPATIBLE, "https://api.example.com",
                "/v1/chat/completions", "encrypted", "deepseek-ai/DeepSeek-V4.1-Flash-1017",
                true, SharedAiProvider.STATUS_PUBLISHED, 0.2, 8_192,
                EnumSet.of(ModelCapability.CHAT), 1, now, now, now);

        when(sharedRepository.findChatCapableById(sharedId)).thenReturn(Optional.of(shared));
        when(repository.findById(sourceId)).thenReturn(Optional.of(source));

        UserAiProvider runtime = service.requireExplicit(userId, sharedId);

        assertThat(runtime.id()).isEqualTo(sharedId);
        assertThat(runtime.shared()).isTrue();
        assertThat(runtime.contextWindowTokens()).isEqualTo(500_000);
        assertThat(runtime.encryptedApiKey()).isEqualTo(shared.encryptedApiKey());
        assertThat(runtime.updatedAt()).isEqualTo(shared.updatedAt());
        assertThat(runtime.userId()).isEqualTo(userId);
        org.mockito.Mockito.verify(repository, org.mockito.Mockito.never()).save(any());
    }
}
