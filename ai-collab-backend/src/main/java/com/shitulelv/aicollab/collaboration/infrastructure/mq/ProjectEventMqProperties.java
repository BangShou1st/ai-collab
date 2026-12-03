package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 项目事件 MQ 配置（P6）。
 *
 * <p>{@code project.event.mq.enabled=false}（运维紧急关闭 {@code MQ_ENABLED=false}）时
 * 整个装配被跳过，项目写接口返回 503。</p>
 */
@ConfigurationProperties(prefix = "project.event.mq")
public record ProjectEventMqProperties(
        boolean enabled,
        String namesrvAddr,
        String topic,
        String producerGroup,
        String feedConsumerGroup,
        String unreadConsumerGroup,
        String notificationConsumerGroup,
        String memoryInvalidationConsumerGroup,
        String memoryExtractionConsumerGroup,
        int maxReconsumeTimes,
        Duration reconnectInterval,
        int consumeThreads,
        int dedupTtlSeconds) {

    public ProjectEventMqProperties {
        if (namesrvAddr == null || namesrvAddr.isBlank()) namesrvAddr = "rocketmq-namesrv:9876";
        if (topic == null || topic.isBlank()) topic = "project-events";
        if (producerGroup == null || producerGroup.isBlank()) producerGroup = "project-events-producer";
        if (feedConsumerGroup == null || feedConsumerGroup.isBlank()) feedConsumerGroup = "feed-fanout";
        if (unreadConsumerGroup == null || unreadConsumerGroup.isBlank()) {
            unreadConsumerGroup = "unread-counter";
        }
        if (notificationConsumerGroup == null || notificationConsumerGroup.isBlank()) {
            notificationConsumerGroup = "notification";
        }
        if (memoryInvalidationConsumerGroup == null || memoryInvalidationConsumerGroup.isBlank()) {
            memoryInvalidationConsumerGroup = "ai-memory-invalidation";
        }
        if (memoryExtractionConsumerGroup == null || memoryExtractionConsumerGroup.isBlank()) {
            memoryExtractionConsumerGroup = "ai-memory-extraction";
        }
        if (maxReconsumeTimes <= 0) maxReconsumeTimes = 5;
        if (consumeThreads <= 0) consumeThreads = 4;
        if (dedupTtlSeconds <= 0) dedupTtlSeconds = 86400;
        if (reconnectInterval == null || reconnectInterval.isNegative() || reconnectInterval.isZero()) {
            reconnectInterval = Duration.ofSeconds(60);
        }
    }
}
