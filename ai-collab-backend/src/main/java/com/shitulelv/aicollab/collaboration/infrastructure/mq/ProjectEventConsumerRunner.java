package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.infrastructure.mq.RocketMqConsumerLifecycle;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;

import java.time.Duration;

/**
 * 项目事件消费组的生命周期包装（挂载 Spring 生命周期 + 组名标识）。
 *
 * <p>懒启动与周期重连委托给公共层 {@link RocketMqConsumerLifecycle}：broker 尚未就绪时
 * 应用仍可正常启动，由内部定时器反复尝试接入。</p>
 */
public class ProjectEventConsumerRunner {

    private final RocketMqConsumerLifecycle lifecycle;

    public ProjectEventConsumerRunner(String group, String namesrvAddr, String topic, int consumeThreads,
                                      int maxReconsumeTimes, Duration reconnectInterval,
                                      MessageListenerConcurrently listener) {
        this.lifecycle = new RocketMqConsumerLifecycle(group, namesrvAddr, topic, consumeThreads,
                maxReconsumeTimes, reconnectInterval, listener, "项目事件-" + group);
    }

    @PostConstruct
    void start() {
        lifecycle.start();
    }

    @PreDestroy
    void stop() {
        lifecycle.stop();
    }
}
