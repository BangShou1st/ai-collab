package com.shitulelv.aicollab.planning.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** {@link PlanningAttemptQueuedEvent} 的 AFTER_COMMIT XADD。 */
@Component
public class PlanningAttemptDispatchHook {

    private static final Logger log = LoggerFactory.getLogger(PlanningAttemptDispatchHook.class);

    private final PlanningAttemptDispatchPublisher publisher;

    public PlanningAttemptDispatchHook(PlanningAttemptDispatchPublisher publisher) {
        this.publisher = publisher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onQueued(PlanningAttemptQueuedEvent event) {
        if (!publisher.publish(event.planId(), event.attemptId(), event.epoch(),
                event.userId(), event.projectId())) {
            log.warn("planning attempt dispatch deferred to compensation plan_id={} attempt_id={}",
                    event.planId(), event.attemptId());
        }
    }
}
