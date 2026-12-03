package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.agent.job.AiJobService;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;

/** {@code ai-memory-extraction}：Agent 成功收口或里程碑完成时按项目 15 分钟防抖派发抽取任务。 */
public class AiMemoryExtractionConsumer extends ProjectEventConsumer {

    public static final String GROUP = "ai-memory-extraction";
    public static final String COOLDOWN_PREFIX = "ai:memory:extract:cooldown:";
    public static final Duration COOLDOWN = Duration.ofMinutes(15);
    private static final Logger log = LoggerFactory.getLogger(AiMemoryExtractionConsumer.class);

    private final AiJobService jobs;
    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService modelProviders;

    public AiMemoryExtractionConsumer(ProjectEventDedupStore dedup, Duration dedupTtl,
            AiJobService jobs, StringRedisTemplate redis, JdbcTemplate jdbc) {
        super(GROUP, dedup, dedupTtl);
        this.jobs = jobs;
        this.redis = redis;
        this.jdbc = jdbc;
    }

    @Override
    protected void applySideEffect(ProjectEventMqMessage payload) {
        ProjectEventType type;
        try {
            type = ProjectEventType.valueOf(payload.eventType());
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (!eligible(type, payload)) {
            return;
        }
        String jobPayload = jobPayload(type, payload);
        if (jobPayload == null) {
            return;
        }
        String key = COOLDOWN_PREFIX + payload.projectId();
        Boolean acquired = redis.opsForValue().setIfAbsent(key, "1", COOLDOWN);
        if (!Boolean.TRUE.equals(acquired)) {
            return;
        }
        try {
            jobs.create(payload.projectId(), jobPayload, payload.actorId());
        } catch (RuntimeException failure) {
            // 冷却锁不是最终去重标记：派发失败必须删除，让 broker 重投后可以重试。
            redis.delete(key);
            throw failure;
        }
        log.info("ai memory extraction queued projectId={} trigger={}",
                payload.projectId(), type);
    }

    /**
     * Agent 完成触发的抽取复用该 Run 锁定的模型；模型在消费时已删除/停用时跳过，
     * 不创建会永久失败或重试风暴的任务。
     */
    private String jobPayload(ProjectEventType type, ProjectEventMqMessage payload) {
        if (type != ProjectEventType.AGENT_RUN_COMPLETED) {
            return "{}";
        }
        var rows = jdbc.queryForList("""
                SELECT requester_id, model_config_id FROM agent_run
                WHERE project_id=? AND id=?
                """, payload.projectId(), payload.entityId());
        if (rows.isEmpty()) return null;
        Object modelId = rows.getFirst().get("model_config_id");
        if (modelId == null) return "{}";
        if (modelProviders != null) {
            Object requester = rows.getFirst().get("requester_id");
            try {
                modelProviders.requireExplicit(UUID.fromString(requester.toString()),
                        UUID.fromString(modelId.toString()));
            } catch (RuntimeException unavailable) {
                log.info("ai memory extraction skipped: run model unavailable runId={}",
                        payload.entityId());
                return null;
            }
        }
        return "{\"modelConfigId\":\"" + modelId + "\"}";
    }

    private boolean eligible(ProjectEventType type, ProjectEventMqMessage payload) {
        if (type == ProjectEventType.AGENT_RUN_COMPLETED) {
            if (payload.entityId() == null) return false;
            var steps = jdbc.queryForList("""
                    SELECT steps_used FROM agent_run WHERE project_id=? AND id=?
                    """, Integer.class, payload.projectId(), payload.entityId());
            return !steps.isEmpty() && steps.getFirst() >= 2;
        }
        if (type == ProjectEventType.MILESTONE_UPDATED) {
            if (payload.entityId() == null) return false;
            var statuses = jdbc.queryForList("""
                    SELECT status FROM milestone WHERE project_id=? AND id=?
                    """, String.class, payload.projectId(), payload.entityId());
            return !statuses.isEmpty() && "COMPLETED".equals(statuses.getFirst());
        }
        return false;
    }
}
