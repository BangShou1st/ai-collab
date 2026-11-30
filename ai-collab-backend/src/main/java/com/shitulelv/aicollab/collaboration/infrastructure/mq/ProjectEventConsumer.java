package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;

/**
 * 项目事件消费组基类（P6）。
 *
 * <h3>幂等顺序：副作用先行，去重标记后置</h3>
 * <pre>
 *   1. 读去重标记（纯优化，命中即跳过）
 *   2. 执行副作用（必须自身幂等）
 *   3. 写去重标记 SET aicollab:evt:{group}:{eventId} 1 NX EX 86400
 * </pre>
 *
 * <p>若把标记写在副作用<b>之前</b>，副作用失败后消息被重投时会被标记拦下，
 * 事件将永久漏处理。因此本类强制「标记后置」，正确性完全依赖各消费组的幂等副作用
 * （ZSET 覆盖写 / 唯一约束 / 幂等标记表）。</p>
 *
 * <p>副作用抛异常时返回 {@code RECONSUME_LATER}，消息退回 broker 重投；
 * 达到重试上限后进入死信队列，由对账任务兜底。</p>
 */
public abstract class ProjectEventConsumer implements MessageListenerConcurrently {

    private static final Logger log = LoggerFactory.getLogger(ProjectEventConsumer.class);

    protected final String group;
    protected final ProjectEventDedupStore dedup;
    private final Duration dedupTtl;

    protected ProjectEventConsumer(String group, ProjectEventDedupStore dedup, Duration dedupTtl) {
        this.group = group;
        this.dedup = dedup;
        this.dedupTtl = dedupTtl;
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages,
                                                     ConsumeConcurrentlyContext context) {
        for (MessageExt message : messages) {
            try {
                handle(message);
            } catch (RuntimeException failure) {
                log.warn("项目事件消费失败，等待重投，group={}，messageId={}，type={}",
                        group, message.getMsgId(), failure.getClass().getSimpleName());
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        }
        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    /** 处理单条消息：读标记 -> 副作用 -> 写标记。 */
    protected void handle(MessageExt message) {
        handlePayload(ProjectEventMqMessage.fromProperties(message));
    }

    /** 处理已解析的事件：读标记 -> 副作用 -> 写标记（包可见，便于顺序契约测试）。 */
    void handlePayload(ProjectEventMqMessage payload) {
        if (dedup.alreadyProcessed(group, payload.eventId())) {
            return;
        }
        applySideEffect(payload);
        dedup.markProcessed(group, payload.eventId(), dedupTtl);
    }

    /** 幂等副作用。抛异常即触发重投。 */
    protected abstract void applySideEffect(ProjectEventMqMessage payload);
}
