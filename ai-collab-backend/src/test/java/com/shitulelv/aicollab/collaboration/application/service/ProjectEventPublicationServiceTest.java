package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * 项目事件发布入口的失败语义。
 *
 * <p>核心契约：消息发送失败时**本地事务不执行**、接口返回 503；
 * 本地事务抛出的业务异常按原语义透传（不能被误报成 503）。</p>
 */
class ProjectEventPublicationServiceTest {

    private final UUID projectId = UUID.randomUUID();
    private final UUID actorId = UUID.randomUUID();

    private ProjectEventTransaction transaction;

    @BeforeEach
    void setUp() {
        transaction = mock(ProjectEventTransaction.class);
        // 事务替身执行传入的本地事务（与生产语义一致：本地事务抛出的异常原样透传）
        doAnswer(invocation -> {
            Runnable localWrite = invocation.getArgument(2);
            if (localWrite != null) {
                localWrite.run();
            }
            return null;
        }).when(transaction).apply(any(ProjectEventMessage.class), any(), any(Runnable.class));
    }

    private ProjectEventDraft draft() {
        return new ProjectEventDraft(projectId, actorId, ProjectEventType.TASK_CREATED,
                "TASK", UUID.randomUUID(), "创建了任务", Map.of("title", "任务"));
    }

    @Test
    void sendFailureReturns503AndSkipsLocalTransaction() {
        ProjectEventMessenger messenger = (message, localTransaction) -> false;
        ProjectEventPublicationService service =
                new ProjectEventPublicationService(transaction, Optional.of(messenger));
        AtomicBoolean executed = new AtomicBoolean(false);

        assertThatThrownBy(() -> service.publish(draft(), () -> executed.set(true)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE));

        assertThat(executed).isFalse();
    }

    @Test
    void missingMessengerReturns503AndSkipsLocalTransaction() {
        ProjectEventPublicationService service =
                new ProjectEventPublicationService(transaction, Optional.empty());
        AtomicBoolean executed = new AtomicBoolean(false);

        assertThatThrownBy(() -> service.publish(draft(), () -> executed.set(true)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE));

        assertThat(executed).isFalse();
    }

    @Test
    void localTransactionExceptionIsPropagatedVerbatim() {
        ProjectEventMessenger messenger = (ProjectEventMessage message, Runnable localTransaction) -> {
            localTransaction.run();
            return true;
        };
        ProjectEventPublicationService service =
                new ProjectEventPublicationService(transaction, Optional.of(messenger));

        assertThatThrownBy(() -> service.publish(draft(),
                () -> { throw new BusinessException(ErrorCode.VERSION_CONFLICT); }))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.VERSION_CONFLICT));
    }

    @Test
    void successfulPublishRunsLocalTransactionAndReturnsEventId() {
        ProjectEventMessenger messenger = (ProjectEventMessage message, Runnable localTransaction) -> {
            localTransaction.run();
            return true;
        };
        ProjectEventPublicationService service =
                new ProjectEventPublicationService(transaction, Optional.of(messenger));
        AtomicBoolean executed = new AtomicBoolean(false);

        UUID eventId = service.publish(draft(), () -> executed.set(true));

        assertThat(eventId).isNotNull();
        assertThat(executed).isTrue();
    }
}