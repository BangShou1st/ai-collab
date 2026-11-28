package com.shitulelv.aicollab.agent.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * {@link AgentRunQueuedEvent} 的 AFTER_COMMIT 派发监听器（P4 契约 §3.2）。
 */
@Component
public class AgentRunDispatchHook {

    private static final Logger log = LoggerFactory.getLogger(AgentRunDispatchHook.class);

    private final AgentRunDispatchPublisher publisher;

    public AgentRunDispatchHook(AgentRunDispatchPublisher publisher) {
        this.publisher = publisher;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onQueued(AgentRunQueuedEvent event) {
        boolean ok = publisher.publishAgentRun(event.runId(), event.epoch(),
                event.userId(), event.projectId());
        if (!ok) {
            log.warn("agent run dispatch deferred to compensation run_id={} epoch={}",
                    event.runId(), event.epoch());
        }
    }
}
