package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.redis.SlidingWindowRateLimiter;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiSlidingWindowRateLimitTest {
    private final SlidingWindowRateLimiter window = mock(SlidingWindowRateLimiter.class);
    private final CollaborationRateLimiter limiter = new CollaborationRateLimiter(window);
    private final UUID userId = UUID.randomUUID();

    @Test
    void knowledgeQaUsesItsOwnSlidingWindowAndReturns429WhenExceeded() {
        when(window.consume(eq("KNOWLEDGE_QA"), eq(userId.toString()), eq(60), eq(3_600_000L)))
                .thenReturn(new SlidingWindowRateLimiter.Decision(false, true, 60, 60, 500));

        assertLimited(limiter::checkKnowledgeQa);

        verify(window).consume("KNOWLEDGE_QA", userId.toString(), 60, 3_600_000L);
    }

    @Test
    void agentRunUsesItsOwnSlidingWindowAndReturns429WhenExceeded() {
        when(window.consume(eq("AGENT_RUN"), eq(userId.toString()), eq(30), eq(600_000L)))
                .thenReturn(new SlidingWindowRateLimiter.Decision(false, true, 30, 30, 500));

        assertLimited(limiter::checkAgentRun);

        verify(window).consume("AGENT_RUN", userId.toString(), 30, 600_000L);
    }

    @Test
    void taskPlanUsesItsOwnSlidingWindowAndReturns429WhenExceeded() {
        when(window.consume(eq("TASK_PLAN"), eq(userId.toString()), eq(10), eq(3_600_000L)))
                .thenReturn(new SlidingWindowRateLimiter.Decision(false, true, 10, 10, 500));

        assertLimited(limiter::checkTaskPlan);

        verify(window).consume("TASK_PLAN", userId.toString(), 10, 3_600_000L);
    }

    private void assertLimited(java.util.function.Consumer<UUID> action) {
        assertThatThrownBy(() -> action.accept(userId))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> org.assertj.core.api.Assertions.assertThat(error.getErrorCode())
                                .isEqualTo(ErrorCode.COLLABORATION_RATE_LIMITED));
    }
}
