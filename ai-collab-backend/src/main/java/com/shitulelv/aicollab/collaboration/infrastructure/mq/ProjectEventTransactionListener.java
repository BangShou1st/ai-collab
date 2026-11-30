package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.collaboration.infrastructure.mapper.ProjectEventMapper;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;

/**
 * 项目事件的本地事务监听器（P6）。
 *
 * <h3>裁决规则（{@code project_event} 是唯一事实源）</h3>
 * <ul>
 *   <li>{@code executeLocalTransaction}：本地事务成功 -&gt; COMMIT；任何异常 -&gt; ROLLBACK
 *       （事务已随异常回滚，半消息直接丢弃，异常由发送侧读取并按原语义透传调用方）；</li>
 *   <li>{@code checkLocalTransaction}：{@code project_event} 中存在该 {@code eventId}
 *       -&gt; COMMIT —— 事件行与业务写、{@code audit_log} 行在同一个事务里提交，
 *       事件行存在即代表整笔本地事务已提交；
 *       不存在 -&gt; ROLLBACK —— 本地事务从未提交，半消息无意义。</li>
 * </ul>
 *
 * <p>回查能覆盖「本地事务已提交、broker 尚未确认」这一窗口（E8 的注入点），
 * 因此该窗口不会产生孤儿记录，也不会让事件永久漏处理。</p>
 */
public class ProjectEventTransactionListener implements TransactionListener {

    private static final Logger log = LoggerFactory.getLogger(ProjectEventTransactionListener.class);

    private final ProjectEventMapper events;

    public ProjectEventTransactionListener(ProjectEventMapper events) {
        this.events = events;
    }

    @Override
    public LocalTransactionState executeLocalTransaction(Message message, Object argument) {
        ProjectEventExecution execution = (ProjectEventExecution) argument;
        try {
            execution.run();
            return LocalTransactionState.COMMIT_MESSAGE;
        } catch (RuntimeException exception) {
            execution.fail(exception);
            log.warn("项目事件本地事务失败，回滚事务消息，projectId={}，eventId={}，type={}",
                    message.getUserProperty(ProjectEventMqMessage.PROP_PROJECT_ID),
                    message.getUserProperty(ProjectEventMqMessage.PROP_EVENT_ID),
                    exception.getClass().getSimpleName());
            return LocalTransactionState.ROLLBACK_MESSAGE;
        }
    }

    @Override
    public LocalTransactionState checkLocalTransaction(MessageExt message) {
        String eventId = message.getUserProperty(ProjectEventMqMessage.PROP_EVENT_ID);
        if (eventId == null || eventId.isBlank()) {
            log.warn("项目事件事务消息回查：缺少 eventId 属性，回滚半消息，messageId={}", message.getMsgId());
            return LocalTransactionState.ROLLBACK_MESSAGE;
        }
        try {
            long exists = events.existsById(UUID.fromString(eventId));
            if (exists > 0) {
                log.info("项目事件事务消息回查：事件行已存在，提交半消息，eventId={}", eventId);
                return LocalTransactionState.COMMIT_MESSAGE;
            }
            log.info("项目事件事务消息回查：事件行不存在，回滚半消息，eventId={}", eventId);
            return LocalTransactionState.ROLLBACK_MESSAGE;
        } catch (RuntimeException lookupFailure) {
            // 回查本身失败时不能凭空裁决：交回未知状态会让 broker 稍后重查，
            // 比错误地提交/回滚更安全（回查是幂等的）。
            log.warn("项目事件事务消息回查失败，等待 broker 再次回查，eventId={}，type={}",
                    eventId, lookupFailure.getClass().getSimpleName());
            return LocalTransactionState.UNKNOW;
        }
    }
}
