package com.shitulelv.aicollab.planning.api.internal;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

/**
 * Python worker 的规划结果上报（P5 契约 §7）。
 *
 * <p>草稿/patch 保留 JSON 节点，由应用服务做严格转换、来源重验与业务校验；来源只携带身份与
 * 展示字段，最终正文与哈希一律以 Java 数据库重验结果为准。</p>
 */
public record PlanningAttemptResultRequest(
        Integer schemaVersion,
        Long epoch,
        String workerId,
        String mode,
        JsonNode skeleton,
        JsonNode draft,
        JsonNode patch,
        List<SourceWire> sources,
        List<IssueWire> issues,
        MetricsWire metrics,
        JsonNode diagnostics) {

    public PlanningAttemptResultRequest {
        sources = sources == null ? List.of() : List.copyOf(sources);
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public record SourceWire(
            String ref,
            UUID documentId,
            Integer chunkNo,
            String contentHash,
            UUID bodySnapshotId,
            String filename,
            String heading,
            Double similarity,
            String excerpt) {
    }

    public record IssueWire(
            String severity,
            String targetType,
            String targetTempKey,
            String field,
            String suggestion) {
    }

    public record MetricsWire(
            String provider,
            String model,
            Long latencyMs,
            Integer promptTokens,
            Integer completionTokens) {
    }
}
