package com.shitulelv.aicollab.collaboration;

import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventTransaction;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Map;

import java.util.UUID;
import java.util.Optional;

/**
 * 项目事件发布器的测试替身：同步执行本地事务。
 *
 * <p>P6 把「业务写 + 审计」放进 RocketMQ 事务消息的本地事务里。单元测试用这个替身
 * 让本地事务照常执行，从而继续验证业务写与审计行为；本地事务抛出的异常原样透传，
 * 与生产语义一致。</p>
 */
public final class ProjectEventPublisherTestSupport {

    private ProjectEventPublisherTestSupport() {
    }

    /** 返回一个会同步执行本地事务的发布器替身。 */
    public static ProjectEventPublicationService publisher() {
        return recordingPublisher().service();
    }

    /** 返回可检查执行状态与事件 ID 的记录型发布器。 */
    public static RecordingPublisher recordingPublisher() {
        AtomicBoolean executed = new AtomicBoolean(false);
        AtomicReference<UUID> eventId = new AtomicReference<>();
        ProjectEventTransaction transaction = new ProjectEventTransaction(null, null) {
            @Override
            public void apply(ProjectEventMessage event, Map<String, Object> detail,
                              Runnable localWrite) {
                if (localWrite != null) {
                    localWrite.run();
                }
            }
        };
        ProjectEventPublicationService publisher = new ProjectEventPublicationService(
                transaction,
                Optional.of(new com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger() {
                    @Override
                    public boolean tryPublish(ProjectEventMessage message, Runnable localTransaction) {
                        // 记录「已尝试发布」：本地事务即使抛错（如版本冲突），
                        // 也说明消息入口被执行过，只是没有产生任何副作用。
                        executed.set(true);
                        eventId.set(message.eventId());
                        localTransaction.run();
                        return true;
                    }

                    @Override
                    public boolean stage(ProjectEventMessage message) {
                        executed.set(true);
                        eventId.set(message.eventId());
                        return true;
                    }

                    @Override
                    public boolean confirm(java.util.UUID id) {
                        return true;
                    }

                    @Override
                    public boolean supportsStagedTransaction() {
                        // 进程内替身没有半消息；声明不支持，让发布入口走同步路径，
                        // 本地事务失败时不登记任何「提交后确认」回调。
                        return false;
                    }
                }),
                java.time.Clock.systemUTC(),
                false);
        return new RecordingPublisher(publisher, executed, eventId);
    }

    /** 记录型发布器视图。 */
    public record RecordingPublisher(
            ProjectEventPublicationService service,
            AtomicBoolean executed,
            AtomicReference<UUID> eventId) {
        public boolean wasExecuted() {
            return executed.get();
        }

        public UUID publishedEventId() {
            return eventId.get();
        }
    }
}
