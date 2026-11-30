package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger;
import com.shitulelv.aicollab.infrastructure.mq.RocketMqProducerLifecycle;
import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventMapper;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RocketMQ 实现的项目事件消息门面（P6）。
 *
 * <p>复用 {@code document-registered} 的事务消息机制：先发半消息，本地事务在事务监听器内
 * 执行，提交后消息才对消费者可见；broker 回查以 {@code audit_log} 是否存在该
 * {@code eventId} 为事实源裁决。</p>
 *
 * <h3>发送失败即拒绝受理</h3>
 * broker 不可用时返回 false，调用方返回 503；<b>不在进程内降级执行</b> ——
 * 进程内执行会绕过「事件与业务写同事务」的保证。
 *
 * <h3>「本地事务已提交但 broker 未确认」</h3>
 * 此时按<b>已受理</b>返回（不能报 503 诱导用户重复提交）：回查会以审计行为事实源
 * 提交半消息，事件最终可见。
 */
public class RocketMqProjectEventMessenger implements ProjectEventMessenger {

    private static final Logger log = LoggerFactory.getLogger(RocketMqProjectEventMessenger.class);

    private final ProjectEventMqProperties properties;
    private final ObjectMapper objectMapper;
    private final RocketMqProducerLifecycle producerLifecycle;
    /**
     * 已发送、等待调用方事务提交后确认的半消息。
     *
     * <p>只在 {@link #stage} / {@link #confirm} 路径使用；{@link #tryPublish} 的同步
     * 回调路径不写入这里。键为 eventId，值为半消息发送结果与消息体。</p>
     */
    private final Map<UUID, StagedTransaction> staged = new ConcurrentHashMap<>();

    public RocketMqProjectEventMessenger(ProjectEventMqProperties properties, ObjectMapper objectMapper,
                                         ProjectEventMapper events) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.producerLifecycle = new RocketMqProducerLifecycle(
                properties.producerGroup(), properties.namesrvAddr(), "项目事件",
                new ProjectEventTransactionListener(events));
    }

    @Override
    public boolean tryPublish(ProjectEventMessage message, Runnable localTransaction) {
        var active = producerLifecycle.acquire();
        if (active == null) {
            // 生产者不可用（broker 未就绪）：本地事务不执行，调用方返回 503
            return false;
        }
        ProjectEventExecution execution = new ProjectEventExecution(localTransaction);
        try {
            TransactionSendResult result = active.sendMessageInTransaction(toMessage(message), execution);
            if (execution.error() != null) {
                // 本地事务失败并已回滚：半消息被丢弃，异常按原语义透传调用方
                throw execution.error();
            }
            LocalTransactionState state = result == null ? null : result.getLocalTransactionState();
            if (state == LocalTransactionState.COMMIT_MESSAGE) {
                return true;
            }
            if (state == LocalTransactionState.ROLLBACK_MESSAGE) {
                // 半消息被回滚且本地事务没有抛出异常：视为未受理，调用方返回 503
                log.warn("项目事务消息已回滚，projectId={}，eventId={}",
                        message.projectId(), message.eventId());
                return false;
            }
            // 状态未知：本地事务可能已提交，交由 broker 回查裁决，按已受理返回
            log.warn("项目事务消息状态未确认，等待 broker 回查，projectId={}，eventId={}，state={}",
                    message.projectId(), message.eventId(), state);
            return true;
        } catch (Exception exception) {
            if (execution.error() != null) {
                // 本地事务异常优先透传：调用方看到的是原始业务错误码，而不是 503
                throw execution.error();
            }
            // 发送侧失败：本地事务尚未执行，业务写没有发生，按未受理处理
            log.warn("项目事务消息发送失败，拒绝受理，projectId={}，eventId={}，type={}",
                    message.projectId(), message.eventId(), exception.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 发送半消息但不执行本地事务（审批等由调用方持有事务的入口使用）。
     *
     * <p>半消息对消费者不可见；调用方提交事务后必须调用 {@link #confirm(UUID)}。
     * 若进程在提交后、确认前崩溃，broker 回查会按 {@code project_event} 事件行裁决提交。</p>
     */
    @Override
    public boolean stage(ProjectEventMessage message) {
        var active = producerLifecycle.acquire();
        if (active == null) {
            return false;
        }
        try {
            Message rocketMessage = toMessage(message);
            // 与 TransactionMQProducer 内部一致：标记为事务半消息，Broker 只落半消息队列，
            // 在收到 COMMIT 之前对消费者不可见。
            MessageAccessor.putProperty(rocketMessage,
                    MessageConst.PROPERTY_TRANSACTION_PREPARED, "true");
            MessageAccessor.putProperty(rocketMessage,
                    MessageConst.PROPERTY_PRODUCER_GROUP, properties.producerGroup());
            SendResult sent = active.send(rocketMessage);
            staged.put(message.eventId(), new StagedTransaction(rocketMessage, sent));
            return true;
        } catch (Exception exception) {
            log.warn("项目事务半消息发送失败，拒绝受理，projectId={}，eventId={}，type={}",
                    message.projectId(), message.eventId(), exception.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean supportsStagedTransaction() {
        return true;
    }

    /**
     * 确认半消息提交（幂等）。半消息已被确认过或从未发送时返回 true。
     */
    @Override
    public boolean confirm(UUID eventId) {
        StagedTransaction transaction = staged.remove(eventId);
        if (transaction == null) {
            return true;
        }
        var active = producerLifecycle.acquire();
        if (active == null) {
            // 生产者不可用：保留半消息由 broker 回查按事件行裁决，不把已提交的业务写成失败。
            staged.putIfAbsent(eventId, transaction);
            log.warn("项目事务消息确认时生产者不可用，等待 broker 回查，eventId={}", eventId);
            return false;
        }
        try {
            active.getDefaultMQProducerImpl().endTransaction(
                    transaction.message(), transaction.sendResult(),
                    LocalTransactionState.COMMIT_MESSAGE, null);
            return true;
        } catch (Exception exception) {
            staged.putIfAbsent(eventId, transaction);
            log.warn("项目事务消息确认失败，等待 broker 回查，eventId={}，type={}",
                    eventId, exception.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 调用方事务回滚时丢弃本地登记；半消息留给 Broker 回查，
     * 回查按 {@code project_event} 不存在裁决为 ROLLBACK。
     */
    @Override
    public void abort(UUID eventId) {
        staged.remove(eventId);
    }

    /** 销毁生产者（Spring 容器关闭时由配置类调用）。 */
    public void shutdown() {
        producerLifecycle.shutdown();
    }

    private Message toMessage(ProjectEventMessage message) throws Exception {
        ProjectEventMqMessage payload = ProjectEventMqMessage.from(message);
        Message rocketMessage = new Message(properties.topic(),
                message.eventId().toString(),
                objectMapper.writeValueAsBytes(payload));
        rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_EVENT_ID,
                message.eventId().toString());
        rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_PROJECT_ID,
                message.projectId().toString());
        if (message.actorId() != null) {
            rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_ACTOR_ID,
                    message.actorId().toString());
        }
        rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_EVENT_TYPE, message.eventType());
        if (message.entityType() != null) {
            rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_ENTITY_TYPE, message.entityType());
        }
        if (message.entityId() != null) {
            rocketMessage.putUserProperty(ProjectEventMqMessage.PROP_ENTITY_ID,
                    message.entityId().toString());
        }
        rocketMessage.putUserProperty("title", message.title());
        rocketMessage.putUserProperty("occurredAtMillis", Long.toString(message.occurredAtMillis()));
        return rocketMessage;
    }

    private record StagedTransaction(Message message, SendResult sendResult) {
    }
}
