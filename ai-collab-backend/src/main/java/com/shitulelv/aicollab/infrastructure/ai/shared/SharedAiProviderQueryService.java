package com.shitulelv.aicollab.infrastructure.ai.shared;

import com.shitulelv.aicollab.infrastructure.ai.shared.api.SharedAiProviderView;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class SharedAiProviderQueryService {
    private final SharedAiProviderRepository repository;
    private final com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderRepository sources;

    @org.springframework.beans.factory.annotation.Autowired
    public SharedAiProviderQueryService(SharedAiProviderRepository repository,
            com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderRepository sources) {
        this.repository = repository;
        this.sources = sources;
    }

    public SharedAiProviderQueryService(SharedAiProviderRepository repository) {
        this(repository, null);
    }

    public List<SharedAiProviderView> listPublished() {
        return repository.findAllPublished().stream()
                .map(row -> SharedAiProviderView.from(row, contextWindow(row)))
                .toList();
    }

    private Integer contextWindow(SharedAiProvider row) {
        if (row.sourceProviderId() == null || sources == null) return null;
        return sources.findById(row.sourceProviderId())
                .map(com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider::contextWindowTokens)
                .orElse(null);
    }

    public Optional<SharedAiProvider> findPublishedById(UUID id) {
        return repository.findChatCapableById(id).filter(SharedAiProvider::isPublished);
    }

    public Optional<SharedAiProvider> findById(UUID id) {
        return repository.findChatCapableById(id);
    }
}
