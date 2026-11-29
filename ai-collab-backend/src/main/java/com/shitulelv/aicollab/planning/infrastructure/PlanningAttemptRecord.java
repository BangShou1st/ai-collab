package com.shitulelv.aicollab.planning.infrastructure;

import java.time.OffsetDateTime;
import java.util.UUID;

/** P5 规划 attempt 的控制面投影（仅安全字段，不含凭据与文档正文）。 */
public record PlanningAttemptRecord(
        UUID id,
        UUID planId,
        UUID createdBy,
        int attemptNo,
        long generationSeq,
        String stage,
        String status,
        boolean cancelRequested,
        int repairCount,
        String executionMode,
        long claimEpoch,
        String leaseOwner,
        OffsetDateTime leaseExpiresAt,
        int recoveryCount,
        String progressJson,
        String inputJson,
        String resultHash,
        String repairPreviousStatus,
        UUID skeletonVersionId,
        UUID resultVersionId,
        String errorCode,
        String errorSummary,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        OffsetDateTime updatedAt) {

    public boolean python() {
        return "PYTHON".equals(executionMode);
    }

    public boolean terminal() {
        return switch (status) {
            case "SUCCESS", "FAILED", "CANCELED", "DISCARDED" -> true;
            default -> false;
        };
    }
}
