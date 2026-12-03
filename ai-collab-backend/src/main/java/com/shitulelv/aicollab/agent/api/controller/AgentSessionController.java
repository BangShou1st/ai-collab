package com.shitulelv.aicollab.agent.api.controller;

import com.shitulelv.aicollab.agent.api.dto.CreateAgentSessionRequest;
import com.shitulelv.aicollab.agent.api.dto.RenameAgentSessionRequest;
import com.shitulelv.aicollab.agent.api.dto.SubmitAgentMessageRequest;
import com.shitulelv.aicollab.agent.api.dto.StartAgentSessionRequest;
import com.shitulelv.aicollab.agent.api.dto.ContinueAgentRunRequest;
import com.shitulelv.aicollab.agent.api.dto.AgentApprovalResponse;
import com.shitulelv.aicollab.agent.api.dto.AgentMessageResponse;
import com.shitulelv.aicollab.agent.api.dto.AgentRunDetailResponse;
import com.shitulelv.aicollab.agent.api.dto.AgentRunEventResponse;
import com.shitulelv.aicollab.agent.application.AgentRunService;
import com.shitulelv.aicollab.agent.application.view.*;
import com.shitulelv.aicollab.common.api.ApiResponse;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/agent")
public class AgentSessionController {
    private final AgentRunService runs;

    public AgentSessionController(AgentRunService runs) {
        this.runs = runs;
    }

    @GetMapping("/sessions")
    public ApiResponse<List<AgentSessionView>> listSessions(
            @PathVariable UUID projectId, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.listSessions(projectId, userId(jwt)));
    }

    @PostMapping("/sessions")
    public ResponseEntity<ApiResponse<AgentSessionView>> createSession(
            @PathVariable UUID projectId,
            @Valid @RequestBody CreateAgentSessionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        AgentSessionView created = runs.createSession(projectId, userId(jwt), request);
        return ResponseEntity.created(URI.create(
                "/api/v1/projects/" + projectId + "/agent/sessions/" + created.id()))
                .body(ApiResponse.success(created));
    }

    /** 首条消息原子创建会话、USER 消息与运行（空白草稿首次发送入口）。 */
    @PostMapping("/sessions/start")
    public ResponseEntity<ApiResponse<AgentSessionStartView>> startSession(
            @PathVariable UUID projectId,
            @Valid @RequestBody StartAgentSessionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        AgentSessionStartView started = runs.startSession(projectId, userId(jwt), request);
        return ResponseEntity.created(URI.create(
                "/api/v1/projects/" + projectId + "/agent/sessions/" + started.session().id()))
                .body(ApiResponse.success(started));
    }

    @GetMapping("/sessions/{sessionId}")
    public ApiResponse<AgentSessionView> getSession(
            @PathVariable UUID projectId, @PathVariable UUID sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.getSession(projectId, sessionId, userId(jwt)));
    }

    @PatchMapping("/sessions/{sessionId}")
    public ApiResponse<AgentSessionView> renameSession(
            @PathVariable UUID projectId,
            @PathVariable UUID sessionId,
            @Valid @RequestBody RenameAgentSessionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.renameSession(
                projectId, sessionId, userId(jwt), request));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<Void> deleteSession(
            @PathVariable UUID projectId,
            @PathVariable UUID sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        runs.deleteSession(projectId, sessionId, userId(jwt));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public ApiResponse<List<AgentMessageResponse>> listMessages(
            @PathVariable UUID projectId, @PathVariable UUID sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.listMessages(projectId, sessionId, userId(jwt))
                .stream().map(AgentMessageResponse::from).toList());
    }

    @GetMapping("/sessions/{sessionId}/run-events")
    public ApiResponse<Map<UUID, List<AgentRunEventResponse>>> sessionRunEvents(
            @PathVariable UUID projectId, @PathVariable UUID sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        Map<UUID, List<AgentRunEventResponse>> response = new LinkedHashMap<>();
        runs.sessionRunEvents(projectId, sessionId, userId(jwt)).forEach((runId, events) ->
                response.put(runId, events.stream().map(AgentRunEventResponse::from).toList()));
        return ApiResponse.success(response);
    }

    @PostMapping("/sessions/{sessionId}/messages")
    public ResponseEntity<ApiResponse<AgentRunView>> submit(
            @PathVariable UUID projectId, @PathVariable UUID sessionId,
            @Valid @RequestBody SubmitAgentMessageRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.accepted()
                .body(ApiResponse.success(runs.submit(
                        projectId, sessionId, userId(jwt), request)));
    }

    @GetMapping("/sessions/{sessionId}/latest-run")
    public ApiResponse<AgentRunDetailResponse> latestRun(
            @PathVariable UUID projectId, @PathVariable UUID sessionId,
            @AuthenticationPrincipal Jwt jwt) {
        var detail = runs.latestRun(projectId, sessionId, userId(jwt));
        return detail == null ? ApiResponse.success(null) : ApiResponse.success(AgentRunDetailResponse.from(detail));
    }

    @GetMapping("/session-summaries")
    public ApiResponse<List<com.shitulelv.aicollab.agent.application.view.AgentSessionSummaryView>> summaries(
            @PathVariable UUID projectId, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.listSessionSummaries(projectId, userId(jwt)));
    }

    @GetMapping("/runs/{runId}")
    public ApiResponse<AgentRunDetailResponse> getRun(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(AgentRunDetailResponse.from(
                runs.getRun(projectId, runId, userId(jwt))));
    }

    @GetMapping("/runs/{runId}/events-history")
    public ApiResponse<List<AgentRunEventResponse>> runEvents(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @RequestParam(defaultValue = "0") long afterSequence,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.runEvents(projectId, runId, afterSequence, userId(jwt))
                .stream().map(AgentRunEventResponse::from).toList());
    }

    @GetMapping("/runs/{runId}/approvals")
    public ApiResponse<List<AgentApprovalResponse>> runApprovals(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.runApprovals(projectId, runId, userId(jwt))
                .stream().map(AgentApprovalResponse::from).toList());
    }

    @PostMapping("/runs/{runId}/cancel")
    public ResponseEntity<Void> cancel(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        runs.cancel(projectId, runId, userId(jwt));
        return ResponseEntity.noContent().build();
    }

    /** 请求暂停：返回权威运行状态与暂停意图（RUNNING 时为"正在暂停"，由 worker 边界确认）。 */
    @PostMapping("/runs/{runId}/pause")
    public ApiResponse<AgentRunDetailResponse> pause(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(AgentRunDetailResponse.from(
                runs.pause(projectId, runId, userId(jwt))));
    }

    /** 恢复同一个暂停运行（内部控制能力；页面通过原输入框的续跑表达分流到这里）。 */
    @PostMapping("/runs/{runId}/resume")
    public ApiResponse<AgentRunDetailResponse> resume(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(AgentRunDetailResponse.from(
                runs.resume(projectId, runId, userId(jwt))));
    }

    @PostMapping("/runs/{runId}/retry")
    public ApiResponse<AgentRunView> retry(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.retry(projectId, runId, userId(jwt)));
    }

    @PostMapping("/runs/{runId}/continue")
    public ApiResponse<AgentRunView> continueRun(
            @PathVariable UUID projectId, @PathVariable UUID runId,
            @Valid @RequestBody ContinueAgentRunRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(runs.continueRun(
                projectId, runId, userId(jwt), request.content()));
    }

    private static UUID userId(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getSubject());
        } catch (RuntimeException exception) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED);
        }
    }
}
