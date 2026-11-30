package com.shitulelv.aicollab.planning.infrastructure.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * P5 规划 attempt 调度参数（契约 §4、§5、§8）。
 *
 * <p>租约、队列超时与重试上限都只影响 Java 控制面；Python 不自行决定重试。</p>
 */
@ConfigurationProperties("planning.dispatch")
public record PlanningDispatchProperties(
        @DefaultValue("PT3M") Duration leaseDuration,
        @DefaultValue("PT10M") Duration jobDeadline,
        @DefaultValue("60s") Duration queuedStaleAfter,
        @DefaultValue("15s") Duration compensationInterval,
        @DefaultValue("10s") Duration compensationInitialDelay,
        @DefaultValue("5") int maxRecoveries,
        @DefaultValue("100") int scanLimit,
        @DefaultValue("4") int detailBatchSize) {

    public PlanningDispatchProperties {
        if (leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("planning.dispatch.lease-duration 必须为正");
        }
        if (jobDeadline == null || jobDeadline.isNegative() || jobDeadline.isZero()) {
            throw new IllegalArgumentException("planning.dispatch.job-deadline 必须为正");
        }
        if (queuedStaleAfter == null || queuedStaleAfter.isNegative() || queuedStaleAfter.isZero()) {
            throw new IllegalArgumentException("planning.dispatch.queued-stale-after 必须为正");
        }
        if (maxRecoveries < 1 || maxRecoveries > 20) {
            throw new IllegalArgumentException("planning.dispatch.max-recoveries 必须在 1..20");
        }
        if (scanLimit < 1 || scanLimit > 1000) {
            throw new IllegalArgumentException("planning.dispatch.scan-limit 必须在 1..1000");
        }
        if (detailBatchSize < 1 || detailBatchSize > 20) {
            throw new IllegalArgumentException("planning.dispatch.detail-batch-size 必须在 1..20");
        }
    }

    public long leaseDurationMs() {
        return leaseDuration.toMillis();
    }

    public long jobDeadlineMs() {
        return jobDeadline.toMillis();
    }
}
