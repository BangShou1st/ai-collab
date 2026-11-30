package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 项目事件发布入口（应用层）。
 *
 * <p>写操作的唯一发布路径：先发 RocketMQ 事务半消息，再在事务监听器里执行本地事务
 * （业务写 + 审计 + 事件行）。</p>
 *
 * <h3>发送失败即 503</h3>
 * broker 不可用或 MQ 被运维紧急关闭时，本地事务**不执行**，业务写不落库，
 * 接口返回 503（{@link ErrorCode#PROJECT_EVENT_PUBLISH_UNAVAILABLE}），由前端重试。
 * <b>不在进程内降级执行</b>：进程内执行会绕过「事件与业务写同事务」的保证，
 * 造成 Feed / 未读 / 通知与业务数据不一致。
 */
@Service
public class ProjectEventPublicationService {

    private static final Logger log = LoggerFactory.getLogger(ProjectEventPublicationService.class);

    private final ProjectEventTransaction transaction;
    private final Optional<ProjectEventMessenger> messenger;
    private final Clock clock;
    /**
     * 是否支持「先发半消息、提交后再确认」。只有真实 RocketMQ 门面支持；进程内测试门面
     * 走同步路径，本地事务失败时不会留下已登记的确认回调。
     */
    private final boolean stagedTransaction;

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectEventPublicationService(ProjectEventTransaction transaction,
                                          Optional<ProjectEventMessenger> messenger) {
        this(transaction, messenger, Clock.systemUTC(),
                messenger.map(ProjectEventMessenger::supportsStagedTransaction).orElse(false));
    }

    ProjectEventPublicationService(ProjectEventTransaction transaction,
                                   Optional<ProjectEventMessenger> messenger, Clock clock) {
        this(transaction, messenger, clock,
                messenger.map(ProjectEventMessenger::supportsStagedTransaction).orElse(false));
    }

    public ProjectEventPublicationService(ProjectEventTransaction transaction,
                                          Optional<ProjectEventMessenger> messenger, Clock clock,
                                          boolean stagedTransaction) {
        this.transaction = transaction;
        this.messenger = messenger;
        this.clock = clock;
        this.stagedTransaction = stagedTransaction;
    }

    /**
     * 发布项目事件。
     *
     * @param draft     事件草稿
     * @param localWrite 业务写；与审计、事件行同事务
     * @return 事件 ID（= audit_log.id = project_event.id）
     * @throws BusinessException 消息发送失败时抛 503；本地事务抛出的业务异常按原语义透传
     */
    public UUID publish(ProjectEventDraft draft, Runnable localWrite) {
        ProjectEventMessenger active = messenger.orElse(null);
        if (active == null) {
            log.warn("项目事件 MQ 已关闭，拒绝受理写操作，projectId={}，eventType={}",
                    draft.projectId(), draft.eventType());
            throw new BusinessException(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE);
        }
        UUID eventId = UUID.randomUUID();
        ProjectEventMessage message = new ProjectEventMessage(
                eventId,
                draft.projectId(),
                draft.actorId(),
                draft.eventType().name(),
                draft.resolvedEntityType(),
                draft.entityId(),
                draft.title(),
                clock.millis());
        Map<String, Object> detail = draft.detail() == null ? Map.of() : draft.detail();
        // 只有实现真正支持「提交后确认」时才走调用方事务路径；进程内测试门面不支持时
        // 仍用同步语义执行本地事务（测试环境没有 Broker，半消息语义由真实 MQ 测试覆盖）。
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()
                && stagedTransaction) {
            return publishInCallerTransaction(active, message, detail, localWrite);
        }
        if (!active.tryPublish(message, () -> transaction.apply(message, detail, localWrite))) {
            log.warn("项目事务消息发送失败，拒绝受理写操作，projectId={}，eventType={}",
                    draft.projectId(), draft.eventType());
            throw new BusinessException(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE);
        }
        return eventId;
    }

    /**
     * 调用方已持有事务（例如 Agent 审批入口）时的发布路径。
     *
     * <p>RocketMQ 的 {@code sendMessageInTransaction} 会在发送调用内同步执行本地事务回调；
     * 若此时已有外层事务，Spring 默认传播会让回调加入外层事务，导致 Broker 在 PostgreSQL
     * 提交之前就收到 COMMIT。这里改为：先发半消息，本地写在调用方事务内执行，
     * 事务提交后再确认半消息。于是「审批行 / 账本 / 业务写 / 审计 / 事件行」一起可见，
     * 半消息也只在提交后对消费者可见。</p>
     */
    private UUID publishInCallerTransaction(ProjectEventMessenger active,
                                            ProjectEventMessage message,
                                            Map<String, Object> detail,
                                            Runnable localWrite) {
        if (!active.stage(message)) {
            log.warn("项目事务半消息发送失败，拒绝受理写操作，projectId={}，eventType={}",
                    message.projectId(), message.eventType());
            throw new BusinessException(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE);
        }
        transaction.apply(message, detail, localWrite);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (!active.confirm(message.eventId())) {
                    // 业务已提交，确认失败只能依赖 broker 回查（事件行已可见）
                    log.warn("项目事务消息提交后确认失败，等待 broker 回查，eventId={}",
                            message.eventId());
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    active.abort(message.eventId());
                }
            }
        });
        return message.eventId();
    }

}
