package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 记录调用顺序的去重标记替身（不依赖 Redis）。
 *
 * <p>{@code order} 由测试与被测消费者共享，因此能直接断言「副作用」与「写标记」
 * 的先后顺序。</p>
 */
public class RecordingDedupStore extends ProjectEventDedupStore {

    private final Set<String> processed = new HashSet<>();
    private final List<String> order;
    private final List<UUID> marked = new ArrayList<>();

    public RecordingDedupStore(List<String> order) {
        super(null);
        this.order = order;
    }

    @Override
    public boolean alreadyProcessed(String group, UUID eventId) {
        order.add("read");
        return processed.contains(group + ":" + eventId);
    }

    @Override
    public void markProcessed(String group, UUID eventId, Duration ttl) {
        order.add("mark");
        processed.add(group + ":" + eventId);
        marked.add(eventId);
    }

    /** 预先标记为已处理（模拟重投命中快速路径）。 */
    public void presetProcessed(String group, UUID eventId) {
        processed.add(group + ":" + eventId);
    }

    public List<UUID> marked() {
        return marked;
    }
}