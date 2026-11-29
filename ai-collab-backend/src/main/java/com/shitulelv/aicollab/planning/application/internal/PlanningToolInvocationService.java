package com.shitulelv.aicollab.planning.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.planning.application.PlanningToolResultSanitizer;
import com.shitulelv.aicollab.planning.infrastructure.PlanningAttemptRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRecord;
import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.infrastructure.tool.PlanningReadOnlyTool;
import com.shitulelv.aicollab.planning.infrastructure.tool.PlanningToolRegistry;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * P5 规划只读工具端点（契约 §6）。
 *
 * <p>知识检索由 Python 在可见文档范围内本地执行；本端点只执行项目任务/负载/里程碑三个
 * Java 工具，复用既有权限、查询口径与结果清洗器。工具失败是正常结果（HTTP 200），
 * 仅身份/租约不符返回 409。</p>
 */
@Service
public class PlanningToolInvocationService {

    private static final Set<String> JAVA_TOOLS = Set.of(
            "query_project_tasks", "get_member_workload", "get_project_milestones");

    private final PlanningAttemptInternalService internal;
    private final TaskPlanRepository plans;
    private final PlanningToolRegistry registry;
    private final PlanningToolResultSanitizer sanitizer;
    private final ObjectMapper json;

    public PlanningToolInvocationService(PlanningAttemptInternalService internal,
            TaskPlanRepository plans, PlanningToolRegistry registry, ObjectMapper json) {
        this.internal = internal;
        this.plans = plans;
        this.registry = registry;
        this.sanitizer = new PlanningToolResultSanitizer(json);
        this.json = json;
    }

    public Map<String, Object> invoke(UUID projectId, UUID planId, UUID attemptId,
            long epoch, String workerId, String toolName, JsonNode arguments) {
        PlanningAttemptRecord attempt = internal.requireActive(
                projectId, planId, attemptId, epoch, workerId, true);
        TaskPlanRecord plan = plans.require(projectId, planId);
        if (toolName == null || !JAVA_TOOLS.contains(toolName)) {
            return failed("TOOL_NOT_ALLOWED");
        }
        PlanningReadOnlyTool tool = registry.get(toolName);
        if (tool == null) return failed("TOOL_NOT_ALLOWED");
        long started = System.nanoTime();
        try {
            JsonNode raw = tool.execute(arguments == null
                    ? json.createObjectNode() : arguments,
                    projectId, plan.createdBy());
            JsonNode safe = sanitizer.sanitize(raw);
            long latencyMs = (System.nanoTime() - started) / 1_000_000;
            record(planId, attemptId, toolName, true, null, latencyMs);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "OK");
            body.put("result", safe);
            body.put("error", null);
            return body;
        } catch (BusinessException failure) {
            long latencyMs = (System.nanoTime() - started) / 1_000_000;
            String code = failure.getErrorCode().name();
            record(planId, attemptId, toolName, false, code, latencyMs);
            return failed(code);
        } catch (RuntimeException failure) {
            long latencyMs = (System.nanoTime() - started) / 1_000_000;
            record(planId, attemptId, toolName, false, "TOOL_EXECUTION_FAILED", latencyMs);
            return failed("TOOL_EXECUTION_FAILED");
        }
    }

    private void record(UUID planId, UUID attemptId, String toolName, boolean ok,
            String error, long latencyMs) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("kind", "TOOL_CALL");
        entry.put("tool", toolName);
        entry.put("ok", ok);
        entry.put("latencyMs", latencyMs);
        if (error != null) entry.put("error", error);
        plans.appendAttemptDiagnostic(planId, attemptId, entry);
    }

    private static Map<String, Object> failed(String code) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "FAILED");
        body.put("result", null);
        body.put("error", Map.of("code", code));
        return body;
    }
}
