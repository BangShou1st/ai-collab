package com.shitulelv.aicollab.planning.api.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.internal.ai.InternalAiTokenFilter;
import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptContextService;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptInternalService;
import com.shitulelv.aicollab.planning.application.internal.PlanningAttemptResultService;
import com.shitulelv.aicollab.planning.application.internal.PlanningResultRejectedException;
import com.shitulelv.aicollab.planning.application.internal.PlanningToolInvocationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * P5 规划 attempt 内部回调（契约 §3.3–§7）。
 *
 * <p>鉴权、scope 与 plid/aid 路径绑定由 {@link InternalAiTokenFilter} 完成；本控制器只从
 * 验签 claims 读取身份，并把业务门禁委托给应用服务。错误码不携带模型/文档正文。</p>
 */
@RestController
@RequestMapping("/internal/ai/plans/{planId}/attempts/{attemptId}")
public class PlanningAttemptInternalController {

    private final PlanningAttemptInternalService internal;
    private final PlanningAttemptContextService contexts;
    private final PlanningAttemptResultService results;
    private final PlanningToolInvocationService tools;

    public PlanningAttemptInternalController(PlanningAttemptInternalService internal,
            PlanningAttemptContextService contexts, PlanningAttemptResultService results,
            PlanningToolInvocationService tools) {
        this.internal = internal;
        this.contexts = contexts;
        this.results = results;
        this.tools = tools;
    }

    @PostMapping("/claim")
    public ResponseEntity<Map<String, Object>> claim(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody ClaimRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        var claimed = internal.claim(claims.projectId(), planId, attemptId,
                request.workerId(), claims.epoch());
        if (claimed.isEmpty()) return conflict("PLANNING_ATTEMPT_CLAIM_CONFLICT");
        var value = claimed.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("epoch", value.epoch());
        body.put("leaseExpiresAt", value.leaseExpiresAt().toString());
        body.put("token", value.token());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/heartbeat")
    public ResponseEntity<Map<String, Object>> heartbeat(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody HeartbeatRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() != claims.epoch()) return conflict("PLANNING_ATTEMPT_EPOCH_STALE");
        var beat = internal.heartbeat(claims.projectId(), planId, attemptId,
                request.epoch(), request.workerId());
        if (beat.isEmpty()) return conflict("PLANNING_ATTEMPT_EPOCH_STALE");
        var value = beat.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("leaseExpiresAt", value.leaseExpiresAt().toString());
        body.put("cancelRequested", value.cancelRequested());
        body.put("token", value.token());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/context")
    public Map<String, Object> context(@PathVariable UUID planId,
            @PathVariable UUID attemptId, HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        return contexts.context(claims.projectId(), planId, attemptId, claims.epoch());
    }

    @PostMapping("/progress")
    public Map<String, Object> progress(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody ProgressRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() != claims.epoch()) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        internal.progress(claims.projectId(), planId, attemptId, request.epoch(),
                request.workerId(), request.stage(), request.completed(), request.total(),
                request.message());
        return Map.of("status", "OK");
    }

    @PostMapping("/tool-invocations")
    public Map<String, Object> toolInvocation(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody ToolRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() != claims.epoch()) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        return tools.invoke(claims.projectId(), planId, attemptId, request.epoch(),
                request.workerId(), request.toolName(), request.arguments());
    }

    @PostMapping("/result")
    public Map<String, Object> result(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody PlanningAttemptResultRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() == null || request.epoch() != claims.epoch()
                || request.workerId() == null || request.workerId().isBlank()) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        return results.accept(claims.projectId(), planId, attemptId,
                request.epoch(), request.workerId(), request);
    }

    @PostMapping("/skeleton")
    public Map<String, Object> skeleton(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody PlanningSkeletonRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() == null || request.epoch() != claims.epoch()
                || request.workerId() == null || request.workerId().isBlank()) {
            throw new PlanningAttemptInternalService.StalePlanningAttemptException();
        }
        return results.acceptSkeleton(claims.projectId(), planId, attemptId, request);
    }

    @PostMapping("/fail")
    public ResponseEntity<Map<String, Object>> fail(@PathVariable UUID planId,
            @PathVariable UUID attemptId, @RequestBody FailRequest request,
            HttpServletRequest servletRequest) {
        Claims claims = claims(servletRequest, planId, attemptId);
        if (request.epoch() != claims.epoch()) return conflict("PLANNING_ATTEMPT_EPOCH_STALE");
        var status = internal.fail(claims.projectId(), planId, attemptId, request.epoch(),
                request.workerId(), request.errorCode(), request.retryable(), request.stage());
        if (status.isEmpty()) return conflict("PLANNING_ATTEMPT_EPOCH_STALE");
        return ResponseEntity.ok(Map.of("status", status.get()));
    }

    @ExceptionHandler(PlanningAttemptInternalService.StalePlanningAttemptException.class)
    public ResponseEntity<Map<String, Object>> stale() {
        return conflict("PLANNING_ATTEMPT_EPOCH_STALE");
    }

    @ExceptionHandler(PlanningResultRejectedException.class)
    public ResponseEntity<Map<String, Object>> rejected(PlanningResultRejectedException failure) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", failure.code());
        body.put("message", failure.code());
        body.put("issues", failure.issues());
        return ResponseEntity.status(422).body(body);
    }

    @SuppressWarnings("unchecked")
    private static Claims claims(HttpServletRequest request, UUID planId, UUID attemptId) {
        Object raw = request.getAttribute(InternalAiTokenFilter.VERIFIED_CLAIMS_ATTRIBUTE);
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "内部令牌 claims 缺失");
        }
        Map<String, Object> value = (Map<String, Object>) map;
        if (!planId.toString().equals(String.valueOf(value.get(InternalTokenIssuer.CLAIM_PLID)))
                || !attemptId.toString().equals(
                        String.valueOf(value.get(InternalTokenIssuer.CLAIM_AID)))) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "令牌与规划 attempt 不匹配");
        }
        Object pid = value.get(InternalTokenIssuer.CLAIM_PID);
        Object ep = value.get(InternalTokenIssuer.CLAIM_EP);
        if (pid == null || ep == null) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "内部令牌缺少规划 claim");
        }
        try {
            long epoch = ep instanceof Number number
                    ? number.longValue() : Long.parseLong(String.valueOf(ep));
            return new Claims(UUID.fromString(String.valueOf(pid)), epoch);
        } catch (RuntimeException invalid) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED, "内部令牌 claim 非法");
        }
    }

    private static ResponseEntity<Map<String, Object>> conflict(String code) {
        return ResponseEntity.status(409).body(Map.of("code", code, "message", code));
    }

    private record Claims(UUID projectId, long epoch) {
    }

    public record ClaimRequest(String workerId) {
    }

    public record HeartbeatRequest(long epoch, String workerId) {
    }

    public record ProgressRequest(long epoch, String workerId, String stage,
            int completed, int total, String message) {
    }

    public record ToolRequest(long epoch, String workerId, String toolName, JsonNode arguments) {
    }

    public record FailRequest(long epoch, String workerId, String errorCode,
            boolean retryable, String stage) {
    }
}
