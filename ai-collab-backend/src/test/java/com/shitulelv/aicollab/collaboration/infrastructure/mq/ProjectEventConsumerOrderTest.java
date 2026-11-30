package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消费组的幂等顺序契约。
 *
 * <p>红线：<b>禁止「先写去重标记、再执行副作用」</b>。先写标记后副作用失败时，
 * 重投会被标记拦下，事件将永久漏处理。本测试固定该顺序：</p>
 * <ol>
 *   <li>读标记（纯优化，允许重复执行副作用）；</li>
 *   <li>执行副作用（必须幂等）；</li>
 *   <li>写标记（副作用成功之后）。</li>
 * </ol>
 */
class ProjectEventConsumerOrderTest {

    private static final Duration TTL = Duration.ofSeconds(60);

    /** 副作用失败时不得写去重标记：否则重投会被拦下，事件永久漏处理。 */
    @Test
    void sideEffectFailureLeavesNoDedupMarker() {
        List<String> order = new ArrayList<>();
        RecordingDedupStore dedup = new RecordingDedupStore(order);
        ProjectEventMqMessage payload = message();
        FailingConsumer consumer = new FailingConsumer(dedup, order);

        assertThatThrownBy(() -> consumer.handlePayload(payload))
                .isInstanceOf(IllegalStateException.class);

        assertThat(dedup.marked()).isEmpty();
        // 只读到标记、副作用开始后抛错：没有走到写标记这一步
        assertThat(order).containsExactly("read", "sideEffect");
    }

    /** 副作用成功后才写标记，且顺序在副作用之后。 */
    @Test
    void markerIsWrittenAfterSideEffect() {
        List<String> order = new ArrayList<>();
        RecordingDedupStore dedup = new RecordingDedupStore(order);
        ProjectEventMqMessage payload = message();
        RecordingConsumer consumer = new RecordingConsumer(dedup, order);

        consumer.handlePayload(payload);

        assertThat(order).containsExactly("read", "sideEffect", "mark");
        assertThat(dedup.marked()).hasSize(1);
    }

    /** 标记命中时跳过副作用（快速路径）：重复投递不会重复做副作用。 */
    @Test
    void existingMarkerSkipsSideEffect() {
        List<String> order = new ArrayList<>();
        RecordingDedupStore dedup = new RecordingDedupStore(order);
        ProjectEventMqMessage payload = message();
        dedup.presetProcessed("notification", payload.eventId());
        RecordingConsumer consumer = new RecordingConsumer(dedup, order);

        consumer.handlePayload(payload);

        assertThat(order).containsExactly("read");
        assertThat(dedup.marked()).isEmpty();
    }

    private static ProjectEventMqMessage message() {
        return new ProjectEventMqMessage(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "TASK_CREATED", "TASK", UUID.randomUUID(), "创建了任务", 1793265600000L);
    }

    /** 记录副作用与标记的先后顺序。 */
    private static final class RecordingConsumer extends ProjectEventConsumer {
        private final List<String> order;

        RecordingConsumer(RecordingDedupStore dedup, List<String> order) {
            super("notification", dedup, TTL);
            this.order = order;
        }

        @Override
        protected void applySideEffect(ProjectEventMqMessage payload) {
            order.add("sideEffect");
        }
    }

    /** 副作用抛异常的消费者。 */
    private static final class FailingConsumer extends ProjectEventConsumer {
        private final List<String> order;

        FailingConsumer(RecordingDedupStore dedup, List<String> order) {
            super("notification", dedup, TTL);
            this.order = order;
        }

        @Override
        protected void applySideEffect(ProjectEventMqMessage payload) {
            order.add("sideEffect");
            throw new IllegalStateException("副作用失败");
        }
    }
}