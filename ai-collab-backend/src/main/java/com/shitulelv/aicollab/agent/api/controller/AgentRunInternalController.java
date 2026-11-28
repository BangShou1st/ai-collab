package com.shitulelv.aicollab.agent.api.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.internal.AgentRunContextService;
import com.shitulelv.aicollab.agent.application.internal.AgentRunFinishService;
import com.shitulelv.aicollab.agent.application.internal.AgentRunInternalService;
import com.shitulelv.aicollab.agent.application.internal.AgentToolInvocationService;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventIngestService;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventRedisPublisher;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P4 Agent 运行内部回调端点（契约 §3.3-§3.7）：Python worker 经
 * {@code /internal/ai/agent/runs/{runId}/**}（scope {@code agent:run:{runId}}）回调。
 *
 * <p>鉴权由 {@code InternalAiTokenFilter} 完成（scope + rid 绑定路径校验），控制器从
 * request attribute 读取验签 claims 校验 {@code uid/pid/ep} 与运行行绑定。</p>
 */
@RestController
@RequestMapping("/internal/ai/agent/runs/{runId}")
public class AgentRunInternalController {

    private static final Logger log = LoggerFactory.getLogger(AgentRunInternalController.class);

    private final AgentRunInternalService internal;
    private final AgentRunFinishService finish;
    private final AgentRunContextService contexts;
    private final AgentToolInvocationService tools;
    private final AgentRunEventIngestService eventIngest;
    private final AgentRunEventRedisPublisher redisPublisher;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public AgentRunInternalController(AgentRunInternalService internal,
            AgentRunFinishService finish, AgentRunContextService contexts,
            AgentToolInvocationService tools, AgentRunEventIngestService eventIngest,
            AgentRunEventRedisPublisher redisPublisher, TransactionTemplate transactions,
            ObjectMapper json, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.internal = internal;
        this.finish = finish;
        this.contexts = contexts;
        this.tools = tools;
        this.eventIngest = eventIngest;
        this.redisPublisher = redisPublisher;
        this.transactions = transactions;
        this.json = json;
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- claim

    @PostMapping("/claim")
    public ResponseEntity<JsonNode> claim(@PathVariable UUID runId,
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
        var body = json.createObjectNode()
                .put("epoch", value.epoch())
                .put("leaseExpiresAt", value.leaseExpiresAt().toString())
                .put("eventSeqBase", value.eventSeqBase())
                .put("token", internal.issueToken(runId, value.epoch(), value.requesterId()));
        return ResponseEntity.ok(body);
    }

    // ------------------------------------------------------------ heartbeat

    @PostMapping("/heartbeat")
    public ResponseEntity<JsonNode> heartbeat(@PathVariable UUID runId,
            @RequestBody EpochRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        var beat = internal.heartbeat(projectId, runId, request.epoch(), request.workerId());
        if (beat.isEmpty()) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        var value = beat.get();
        var body = json.createObjectNode()
                .put("leaseExpiresAt", value.leaseExpiresAt().toString())
                .put("cancelRequested", value.cancelRequested())
                .put("pauseRequested", value.pauseRequested())
                .put("token", internal.issueToken(runId, request.epoch(),
                        UUID.fromString(String.valueOf(claims.get("uid")))));
        return ResponseEntity.ok(body);
    }

    // -------------------------------------------------------------- context

    @GetMapping("/context")
    public ResponseEntity<JsonNode> context(@PathVariable UUID runId,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireEpochMatch(claims, runId);
        AgentRunView run = contexts.requireRun(projectId, runId);
        return ResponseEntity.ok(contexts.buildContext(run));
    }

    // ------------------------------------------------------ tool-invocations

    @PostMapping("/tool-invocations")
    public ResponseEntity<JsonNode> toolInvocation(@PathVariable UUID runId,
            @RequestBody ToolInvocationRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireEpochMatch(claims, runId);
        RunGate gate = runGate(projectId, runId);
        if (!gate.matches(request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        AgentRunView run = contexts.requireRun(projectId, runId);
        UUID invocationId = parseUuid(request.invocationId());
        if (invocationId == null || request.toolName() == null || request.toolName().isBlank()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "invocationId/toolName 必填");
        }
        AgentToolInvocationService.Outcome outcome = tools.invoke(run, request.epoch(),
                invocationId, request.turnSequenceOrDefault(), request.ordinalOrDefault(),
                request.toolName(), request.arguments());
        var body = json.createObjectNode();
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
            body.set("result", outcome.result());
        }
        return ResponseEntity.ok(body);
    }

    // --------------------------------------------------------------- events

    @PostMapping("/events")
    public ResponseEntity<JsonNode> events(@PathVariable UUID runId,
            @RequestBody EventsRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireEpochMatch(claims, runId);
        if (!runGate(projectId, runId).matches(request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        List<AgentRunEventIngestService.ReportedEvent> events = new ArrayList<>();
        if (request.events() != null) {
            for (JsonNode item : request.events()) {
                events.add(new AgentRunEventIngestService.ReportedEvent(
                        item.path("seq").asLong(),
                        parseType(item.path("type").asText(null)),
                        item.path("payload")));
            }
        }
        List<AgentRunEventIngestService.ReportedDelta> deltas = new ArrayList<>();
        if (request.deltas() != null) {
            for (JsonNode item : request.deltas()) {
                deltas.add(new AgentRunEventIngestService.ReportedDelta(
                        item.path("modelCallId").asText(""),
                        item.path("revision").asLong(0),
                        item.path("text").asText(""),
                        item.path("final").asBoolean(false)));
            }
        }
        AgentRunEventIngestService.IngestResult result =
                eventIngest.ingest(projectId, runId, events, deltas);
        var body = json.createObjectNode();
        body.put("persisted", result.persistedEvents());
        body.put("deltas", result.deliveredDeltas());
        return ResponseEntity.ok(body);
    }

    // ------------------------------------------------- complete / fail

    @PostMapping("/complete")
    public ResponseEntity<JsonNode> complete(@PathVariable UUID runId,
            @RequestBody CompleteRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireEpochMatch(claims, runId);
        if (!runGate(projectId, runId).matches(request.epoch(), request.workerId())) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        var body = json.createObjectNode();
        switch (request.outcome() == null ? "" : request.outcome()) {
            case "WAITING_APPROVAL_SUSPENDED", "WAITING_INPUT_SUSPENDED" -> {
                var outcome = internal.completeSuspend(projectId, runId,
                        request.epoch(), request.workerId());
                if (outcome.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                body.put("status", outcome.get().status().name());
            }
            case "SUCCEEDED" -> {
                var finished = finish.finishSuccess(projectId, runId, request.epoch(),
                        request.workerId(), request.finalMessage(), request.citations(),
                        request.stepsUsed(), request.inputTokens(), request.outputTokens(),
                        request.modelProvider(), request.modelName());
                if (finished.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                body.put("status", "SUCCEEDED");
            }
            case "CANCELED", "PAUSED" -> {
                var outcome = internal.completeTerminal(projectId, runId,
                        request.epoch(), request.workerId(), request.outcome());
                if (outcome.isEmpty()) {
                    return conflict("AGENT_RUN_EPOCH_STALE");
                }
                body.put("status", outcome.get().status().name());
            }
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "未知 outcome: " + request.outcome());
        }
        return ResponseEntity.ok(body);
    }

    @PostMapping("/fail")
    public ResponseEntity<JsonNode> fail(@PathVariable UUID runId,
            @RequestBody FailRequest request,
            jakarta.servlet.http.HttpServletRequest servletRequest) {
        Map<String, Object> claims = verifiedClaims(servletRequest);
        UUID projectId = UUID.fromString(String.valueOf(claims.get("pid")));
        requireEpochMatch(claims, runId);
        var outcome = internal.fail(projectId, runId, request.epoch(), request.workerId(),
                request.errorCode() == null ? "AGENT_RUN_FAILED" : request.errorCode(),
                request.isRetryable());
        if (outcome.isEmpty()) {
            return conflict("AGENT_RUN_EPOCH_STALE");
        }
        return ResponseEntity.ok(json.createObjectNode().put("status", outcome.get().status()));
    }

    // -------------------------------------------------------------- helpers

    private static JsonNode body(JsonNode node) {
        return node;
    }

    /**
     * 运行门禁快照：epoch（claim_version）/租约所有者/状态的条件核对在控制器层完成，
     * 服务层写路径仍有同等条件更新兜底（双层 fencing）。
     */
    private RunGate runGate(UUID projectId, UUID runId) {
        var row = jdbc.queryForMap(
                "SELECT claim_version, lease_owner, status FROM agent_run WHERE project_id=? AND id=?",
                projectId, runId);
        Object claimVersion = row.get("claim_version");
        return new RunGate(
                claimVersion == null ? Long.MIN_VALUE : ((Number) claimVersion).longValue(),
                (String) row.get("lease_owner"),
                (String) row.get("status"));
    }

    private record RunGate(long claimVersion, String leaseOwner, String status) {
        boolean matches(long epoch, String workerId) {
            return "RUNNING".equals(status)
                    && claimVersion == epoch
                    && workerId != null && workerId.equals(leaseOwner);
        }
    }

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

    /** runId 路径绑定已由过滤器校验 rid；此处只做类型一致性兜底。 */
    private static void requireEpochMatch(Map<String, Object> claims, UUID runId) {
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

    private com.shitulelv.aicollab.agent.domain.model.AgentEventType parseType(String raw) {
        try {
            return com.shitulelv.aicollab.agent.domain.model.AgentEventType.valueOf(raw);
        } catch (RuntimeException invalid) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "未知事件类型: " + raw);
        }
    }

    private ResponseEntity<JsonNode> conflict(String code) {
        var body = json.createObjectNode();
        body.put("code", code);
        body.put("message", code);
        return ResponseEntity.status(409).body(body);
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

    public record EventsRequest(long epoch, String workerId,
            JsonNode events, JsonNode deltas) {
    }

    public record CompleteRequest(long epoch, String workerId, String outcome,
            String finalMessage, JsonNode citations, Integer stepsUsed,
            Long inputTokens, Long outputTokens, String modelProvider,
            String modelName, String errorCode) {
    }

    public record FailRequest(long epoch, String workerId, String errorCode, Boolean retryable) {
        public boolean isRetryable() {
            return retryable != null && retryable;
        }
    }
}
