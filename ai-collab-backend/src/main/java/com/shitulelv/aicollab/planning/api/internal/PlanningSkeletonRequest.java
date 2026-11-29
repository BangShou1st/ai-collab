package com.shitulelv.aicollab.planning.api.internal;

import com.fasterxml.jackson.databind.JsonNode;

/** 骨架阶段回调：让细节失败时仍保留可重试的 AI_SKELETON 版本（P5 契约 §7.1）。 */
public record PlanningSkeletonRequest(
        Integer schemaVersion,
        Long epoch,
        String workerId,
        JsonNode skeleton) {
}
