package com.shitulelv.aicollab.planning.api;

import java.util.UUID;

/** 规划重试的显式模型选择；缺省时沿用计划上次锁定的模型（兼容旧客户端）。 */
public record PlanningModelSelectionRequest(UUID modelConfigId) {
}
