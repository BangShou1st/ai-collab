package com.shitulelv.aicollab.agent.api.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.shitulelv.aicollab.agent.application.internal.AgentRunContextService;
import com.shitulelv.aicollab.agent.application.internal.AgentRunFinishService;
import com.shitulelv.aicollab.agent.application.internal.AgentRunInternalService;
import com.shitulelv.aicollab.agent.application.internal.AgentToolInvocationService;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventIngestService;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P4 Agent 运行内部回调端点（契约 §3.3-§3.7）：Python worker 经
 * {@code /internal/ai/agent/runs/{runId}/**}（scope {@code agent:run:{runId}}）回调。
 *
 * <p>鉴权由 {@code InternalAiTokenFilter} 完成（scope + rid 绑定路径校验），控制器从
 * request attribute 读取验签 claims 校验 {@code rid} 与运行行绑定；epoch/租约门禁由
 * {@link AgentRunInternalService#gateMatches} 快速判定 + 服务层条件更新双层兜底。
 * 响应一律用 Map/record 构造（Controller 层不触碰 ObjectMapper/JdbcTemplate——架构红线）。</p>
 */
@RestController
@RequestMapping("/internal/ai/agent/runs/{runId}")
public class AgentRunInternalController {

    private final AgentRunInternalService internal;
    private final AgentRunFinishService finish;
    private final AgentRunContextService contexts;
    private final AgentToolInvocationService tools;
    private final AgentRunEventIngestService eventIngest;

    public AgentRunInternalController(AgentRunInternalService internal,
            AgentRunFinishService finish, AgentRunContextService contexts,
            AgentToolInvocationService tools, AgentRunEventIngestService eventIngest) {
        this.internal = internal;
        this.finish = finish;
        this.contexts = contexts;
        this.tools = tools;
        this.eventIngest = eventIngest;
    }

    // ---------------------------------------------------------------- claim

    @PostMapping("/claim")
    public ResponseEntity<Map<String, Object>> claim(@PathVariable UUID runId,
            @RequestBody ClaimRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        long tokenEpoch = epochOf(claims);
        var claimed = internal.claim(projectId, runId, request.workerId(), tokenEpoch);
        if (claimed.isEmpty()) {
            return conflict("AGENT_RUN_CLAIM_CONFLICT");
        }
        var value = claimed.get();
        return ResponseEntity.ok(Map.of(
                "epoch", value.epoch(),
                "leaseExpiresAt", value.leaseExpiresAt().toString(),
                "eventSeqBase", value.eventSeqBase(),
                "token", internal.issueToken(runId, value.epoch(), value.requesterId())));
    }

    // ------------------------------------------------------------ heartbeat

    @PostMapping("/heartbeat")
    public ResponseEntity<Map<String, Object>> heartbeat(@PathVariable UUID runId,
            @RequestBody EpochRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        var beat = internal.heartbeat(projectId, runId, request.epoch(), request.workerId());
        if (beat.isEmpty()) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        var value = beat.get();
        return ResponseEntity.ok(Map.of(
                "leaseExpiresAt", value.leaseExpiresAt().toString(),
                "cancelRequested", value.cancelRequested(),
                "pauseRequested", value.pauseRequested(),
                "token", internal.issueToken(runId, request.epoch(),
                        UUID.fromString(String.valueOf(claims.get("uid"))))));
    }

    // -------------------------------------------------------------- context

    @GetMapping("/context")
    public ResponseEntity<?> context(@PathVariable UUID runId,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireRunMatch(claims, runId);
        AgentRunView run = contexts.requireRun(projectId, runId);
        return ResponseEntity.ok(contexts.buildContext(run));
    }

    // ------------------------------------------------------ tool-invocations

    @PostMapping("/tool-invocations")
    public ResponseEntity<Map<String, Object>> toolInvocation(@PathVariable UUID runId,
            @RequestBody ToolInvocationRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireRunMatch(claims, runId);
        // 工具调用必须严格限定在 RUNNING：挂起/终态期间不得再执行任何工具。
        if (!internal.gateMatches(projectId, runId, request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        AgentRunView run = contexts.requireRun(projectId, runId);
        if (request.invocationId() == null || request.invocationId().isBlank()
                || request.toolName() == null || request.toolName().isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "invocationId/toolName 必填");
        }
        AgentToolInvocationService.Outcome outcome = tools.invoke(run, request.epoch(),
                request.invocationId(), request.turnSequenceOrDefault(), request.ordinalOrDefault(),
                request.toolName(), request.arguments());
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("status", outcome.status());
        body.put("executed", outcome.executed());
        if (outcome.proposalId() != null) {
            body.put("proposalId", outcome.proposalId());
            body.put("revision", outcome.revision());
        }
        if (outcome.question() != null) {
            body.put("question", outcome.question());
        }
        if (outcome.result() != null) {
            body.put("result", outcome.result());
        }
        return ResponseEntity.ok(body);
    }

    // --------------------------------------------------------------- events

    @PostMapping("/events")
    public ResponseEntity<Map<String, Object>> events(@PathVariable UUID runId,
            @RequestBody EventsRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireRunMatch(claims, runId);
        // 挂起期仍需上报 interrupt 之前缓存的事件（见 gateMatchesSuspending 注释）。
        if (!internal.gateMatchesSuspending(projectId, runId, request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        List<AgentRunEventIngestService.ReportedEvent> events = new ArrayList<>();
        if (request.events() != null) {
            for (EventWire item : request.events()) {
                events.add(new AgentRunEventIngestService.ReportedEvent(
                        item.seq(), parseType(item.type()), item.payload()));
            }
        }
        List<AgentRunEventIngestService.ReportedDelta> deltas = new ArrayList<>();
        if (request.deltas() != null) {
            for (DeltaWire item : request.deltas()) {
                deltas.add(new AgentRunEventIngestService.ReportedDelta(
                        item.modelCallId(), item.revision(), item.text(), item.isFinal()));
            }
        }
        AgentRunEventIngestService.IngestResult result =
                eventIngest.ingest(projectId, runId, events, deltas);
        return ResponseEntity.ok(Map.of(
                "persisted", result.persistedEvents(),
                "deltas", result.deliveredDeltas()));
    }

    // ------------------------------------------------- complete / fail

    @PostMapping("/complete")
    public ResponseEntity<Map<String, Object>> complete(@PathVariable UUID runId,
            @RequestBody CompleteRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireRunMatch(claims, runId);
        // 挂起收口需要放行挂起态；SUCCEEDED/CANCELED/PAUSED 由服务层条件更新
        // 继续限定 status='RUNNING'，这里放宽不会让终态路径绕过 fencing。
        if (!internal.gateMatchesSuspending(projectId, runId, request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        switch (request.outcome() == null ? "" : request.outcome()) {
            case "WAITING_APPROVAL_SUSPENDED", "WAITING_INPUT_SUSPENDED" -> {
                var outcome = internal.completeSuspend(projectId, runId,
                        request.epoch(), request.workerId(), request.outcome());
                if (outcome.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                if (!outcome.get().acknowledged()) {
                    // worker 与 Java 对挂起原因不一致（提案被拒/已取消/状态已推进）：
                    // 不确认挂起，交回 worker 按真实状态重新判定（409 语义）。
                    return conflict("AGENT_RUN_SUSPEND_STATE_MISMATCH");
                }
                return ResponseEntity.ok(Map.of("status", outcome.get().status().name()));
            }
            case "SUCCEEDED" -> {
                var finished = finish.finishSuccess(projectId, runId, request.epoch(),
                        request.workerId(), request.finalMessage(), request.citations(),
                        request.stepsUsed(), request.toolCallsUsed(),
                        request.inputTokens(), request.outputTokens(),
                        request.cachedTokens(), request.modelProvider(), request.modelName(),
                        request.contextTokensUsed(), request.contextWindowTokens(),
                        request.compactionCount(), request.compactionSummary());
                if (finished.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                return ResponseEntity.ok(Map.of("status", "SUCCEEDED"));
            }
            case "CANCELED", "PAUSED" -> {
                var outcome = internal.completeTerminal(projectId, runId,
                        request.epoch(), request.workerId(), request.outcome());
                if (outcome.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                return ResponseEntity.ok(Map.of("status", outcome.get().status().name()));
            }
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "未知 outcome: " + request.outcome());
        }
    }

    @PostMapping("/fail")
    public ResponseEntity<Map<String, Object>> fail(@PathVariable UUID runId,
            @RequestBody FailRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireRunMatch(claims, runId);
        var outcome = internal.fail(projectId, runId, request.epoch(), request.workerId(),
                request.errorCode() == null ? "AGENT_RUN_FAILED" : request.errorCode(),
                request.isRetryable());
        if (outcome.isEmpty()) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        return ResponseEntity.ok(Map.of("status", outcome.get().status()));
    }

    // -------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> verifiedClaims(jakarta.servlet.http.HttpServletRequest request) {
        Object claims = request.getAttribute(
                com.shitulelv.aicollab.internal.ai.InternalAiTokenFilter.VERIFIED_CLAIMS_ATTRIBUTE);
        if (!(claims instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "内部令牌 claims 缺失");
        }
        return (Map<String, Object>) map;
    }

    private static long epochOf(Map<String, Object> claims) {
        Object ep = claims.get("ep");
        return ep instanceof Number number ? number.longValue()
                : Long.parseLong(String.valueOf(ep));
    }

    /** runId 路径绑定已由过滤器校验 rid；此处做类型一致性兜底。 */
    private static void requireRunMatch(Map<String, Object> claims, UUID runId) {
        Object rid = claims.get("rid");
        if (rid == null || !runId.toString().equals(String.valueOf(rid))) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "令牌与运行不匹配");
        }
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private AgentEventType parseType(String raw) {
        try {
            return AgentEventType.valueOf(raw);
        } catch (RuntimeException invalid) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知事件类型: " + raw);
        }
    }

    private ResponseEntity<Map<String, Object>> conflict(String code) {
        return ResponseEntity.status(409).body(Map.of("code", code, "message", code));
    }

    // ---------------------------------------------------------------- DTOs

    public record ClaimRequest(String workerId) {
    }

    public record EpochRequest(long epoch, String workerId) {
    }

    public record ToolInvocationRequest(long epoch, String workerId, String invocationId,
            Integer turnSequence, Integer ordinal, String toolName, JsonNode arguments) {
        public int turnSequenceOrDefault() {
            return turnSequence == null ? 0 : turnSequence;
        }

        public int ordinalOrDefault() {
            return ordinal == null ? 0 : ordinal;
        }
    }

    /** 事件 wire 形状（Jackson 反序列化；payload 保持原样 JSON）。 */
    public record EventWire(long seq, String type, JsonNode payload) {
    }

    /**
     * 正文帧 wire 形状（自包含累计快照）。
     *
     * <p>契约 §3.7 的线上字段名是 {@code final}；Java record 组件不能叫 {@code final}，
     * 必须显式 {@code @JsonProperty} 映射，否则 worker 上报的 {@code final} 会被
     * Jackson 判为未知字段 → 整批 400（事件与增量全部丢失）。</p>
     */
    public record DeltaWire(String modelCallId, long revision, String text,
            @com.fasterxml.jackson.annotation.JsonProperty("final") boolean finalFrame) {
        public boolean isFinal() {
            return finalFrame;
        }
    }

    public record EventsRequest(long epoch, String workerId,
            List<EventWire> events, List<DeltaWire> deltas) {
    }

    public record CompleteRequest(long epoch, String workerId, String outcome,
            String finalMessage, JsonNode citations, Integer stepsUsed, Integer toolCallsUsed,
            Long inputTokens, Long outputTokens, Long cachedTokens,
            String modelProvider, String modelName,
            Integer contextTokensUsed, Integer contextWindowTokens,
            Integer compactionCount, String compactionSummary,
            String errorCode) {
    }

    public record FailRequest(long epoch, String workerId, String errorCode, Boolean retryable) {
        public boolean isRetryable() {
            return retryable != null && retryable;
        }
    }
}
