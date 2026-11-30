package com.shitulelv.aicollab.agent.application;

import com.shitulelv.aicollab.planning.infrastructure.TaskPlanRepository;
import com.shitulelv.aicollab.planning.job.PlanningAttemptDispatchPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Agent 规划操作的近实时派发兜底。
 *
 * <p>P5 起规划推理已在 Python；本类不再操作模型或 repair job，只对 agent 操作可见的
 * QUEUED attempt 补发同 epoch 通知，并同步操作投影。正式 60 秒补偿由
 * {@code PlanningAttemptCompensationJob} 负责。</p>
 */
@Component
public class AgentPlanningRecoveryJob {
    private final JdbcTemplate jdbc;
    private final TaskPlanRepository plans;
    private final PlanningAttemptDispatchPublisher dispatcher;
    private final AgentPlanningOperationService operations;

    public AgentPlanningRecoveryJob(JdbcTemplate jdbc, TaskPlanRepository plans,
            PlanningAttemptDispatchPublisher dispatcher,
            AgentPlanningOperationService operations) {
        this.jdbc = jdbc;
        this.plans = plans;
        this.dispatcher = dispatcher;
        this.operations = operations;
    }
    @org.springframework.beans.factory.annotation.Value("${agent.enabled:false}") private boolean enabled;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.shitulelv.aicollab.system.application.service.SystemConfigService systemConfigService;
    public void tick(){
        boolean isAgentActive = systemConfigService != null ? systemConfigService.isAgentEnabled() : enabled;
        if(isAgentActive) recover();
    }
    public void recover() {
        var rows=jdbc.queryForList("""
            SELECT DISTINCT p.id,p.project_id,a.id AS attempt_id,a.created_by,a.stage
            FROM agent_planning_operation o JOIN ai_task_plan p ON p.id=o.plan_id JOIN ai_task_plan_attempt a ON a.id=p.active_attempt_id
            WHERE a.status='QUEUED' AND a.updated_at<now()-interval '5 seconds'
              AND p.generation_seq=o.generation_seq AND p.status IN ('SKELETON_GENERATING','DETAIL_GENERATING','REPAIRING') LIMIT 20
            """);
        for(var row:rows) {
            try {
                UUID attemptId=(UUID)row.get("attempt_id");
                UUID planId=(UUID)row.get("id");
                UUID projectId=(UUID)row.get("project_id");
                UUID actor=(UUID)row.get("created_by");
                long epoch=jdbc.queryForObject(
                        "SELECT claim_epoch FROM ai_task_plan_attempt WHERE id=?",
                        Long.class, attemptId);
                jdbc.update("UPDATE ai_task_plan_attempt SET updated_at=now() WHERE id=? AND status='QUEUED'",
                        attemptId);
                dispatcher.publish(planId, attemptId, epoch, actor, projectId);
            } catch(RuntimeException failure) { /* existing attempts and bounded stale recovery retain the failure */ }
        }
        operations.synchronizeOperations();
    }
}
