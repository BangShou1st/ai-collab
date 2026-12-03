package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.agent.job.AiJobService;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger;
import com.shitulelv.aicollab.collaboration.application.service.ProjectFeedService;
import com.shitulelv.aicollab.collaboration.application.service.ProjectUnreadCounterService;
import com.shitulelv.aicollab.collaboration.infrastructure.redis.ProjectFeedRedisStore;
import com.shitulelv.aicollab.notification.infrastructure.repository.NotificationRepository;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventMapper;
import com.shitulelv.aicollab.project.infrastructure.repository.ProjectMemberRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

/**
 * 项目事件 MQ 装配（P6）。
 *
 * <p>{@code project.event.mq.enabled}（env {@code MQ_ENABLED}，默认 true）开启时装配
 * RocketMQ 事务生产者门面与三个消费组（{@code feed-fanout} / {@code unread-counter} /
 * {@code notification}）。关闭时**不装配任何门面**：项目写接口返回 503，
 * 不在进程内降级执行。</p>
 */
@Configuration
@EnableConfigurationProperties(ProjectEventMqProperties.class)
public class ProjectEventMqConfiguration {

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventMessenger rocketMqProjectEventMessenger(ProjectEventMqProperties properties,
                                                               ObjectMapper objectMapper,
                                                               ProjectEventMapper events) {
        return new RocketMqProjectEventMessenger(properties, objectMapper, events);
    }

    @Bean
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventConsumerRunner feedFanoutConsumerRunner(
            ProjectEventMqProperties properties, ProjectEventDedupStore dedup,
            ProjectFeedRedisStore feedStore, ProjectMemberRepository members,
            ProjectFeedService feedService,
            @Value("${collaboration.feed.max-entries:1000}") int maxEntries) {
        FeedFanoutConsumer consumer = new FeedFanoutConsumer(dedup, dedupTtl(properties), feedStore,
                members, feedService, maxEntries);
        return new ProjectEventConsumerRunner(properties.feedConsumerGroup(), properties.namesrvAddr(),
                properties.topic(), properties.consumeThreads(), properties.maxReconsumeTimes(),
                properties.reconnectInterval(), consumer);
    }

    @Bean
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventConsumerRunner unreadCounterConsumerRunner(
            ProjectEventMqProperties properties, ProjectEventDedupStore dedup,
            ProjectUnreadCounterService counterService, ProjectMemberRepository members) {
        UnreadCounterConsumer consumer = new UnreadCounterConsumer(dedup, dedupTtl(properties),
                counterService, members, true);
        return new ProjectEventConsumerRunner(properties.unreadConsumerGroup(), properties.namesrvAddr(),
                properties.topic(), properties.consumeThreads(), properties.maxReconsumeTimes(),
                properties.reconnectInterval(), consumer);
    }

    @Bean
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventConsumerRunner notificationConsumerRunner(
            ProjectEventMqProperties properties, ProjectEventDedupStore dedup,
            NotificationRepository notifications, ProjectMemberRepository members) {
        NotificationConsumer consumer = new NotificationConsumer(dedup, dedupTtl(properties),
                notifications, members, true);
        return new ProjectEventConsumerRunner(properties.notificationConsumerGroup(),
                properties.namesrvAddr(), properties.topic(), properties.consumeThreads(),
                properties.maxReconsumeTimes(), properties.reconnectInterval(), consumer);
    }

    @Bean
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventConsumerRunner aiMemoryInvalidationConsumerRunner(
            ProjectEventMqProperties properties, ProjectEventDedupStore dedup,
            AgentMemoryService memories, JdbcTemplate jdbc) {
        AiMemoryInvalidationConsumer consumer = new AiMemoryInvalidationConsumer(
                dedup, dedupTtl(properties), memories, jdbc);
        return new ProjectEventConsumerRunner(properties.memoryInvalidationConsumerGroup(),
                properties.namesrvAddr(), properties.topic(), properties.consumeThreads(),
                properties.maxReconsumeTimes(), properties.reconnectInterval(), consumer);
    }

    @Bean
    @ConditionalOnProperty(name = "project.event.mq.enabled", havingValue = "true")
    public ProjectEventConsumerRunner aiMemoryExtractionConsumerRunner(
            ProjectEventMqProperties properties, ProjectEventDedupStore dedup,
            AiJobService jobs, StringRedisTemplate redis, JdbcTemplate jdbc) {
        AiMemoryExtractionConsumer consumer = new AiMemoryExtractionConsumer(
                dedup, dedupTtl(properties), jobs, redis, jdbc);
        return new ProjectEventConsumerRunner(properties.memoryExtractionConsumerGroup(),
                properties.namesrvAddr(), properties.topic(), properties.consumeThreads(),
                properties.maxReconsumeTimes(), properties.reconnectInterval(), consumer);
    }

    private static Duration dedupTtl(ProjectEventMqProperties properties) {
        return Duration.ofSeconds(properties.dedupTtlSeconds());
    }
}
