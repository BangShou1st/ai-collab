package com.shitulelv.aicollab.agent.job;

import com.shitulelv.aicollab.internal.ai.token.InternalTokenIssuer;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent 运行派发（P4 契约 §3.2）：向 {@code aicollab:ai:tasks} 追加 {@code AGENT_RUN} 消息，
 * 与 P1 的 {@link AiTaskStreamPublisher} 共用同一条流与消费组 {@code ai-worker}。
 *
 * <p>消息只做通知，任务状态以 {@code agent_run} 为准：{@code claim} 是
 * {@code status='QUEUED' AND claim_version=:epoch} 的条件更新，重复消息无害。XADD 失败只记
 * 日志与指标 {@code ai_task_dispatch_failures_total}，由 {@link AgentRunCompensationJob} 兜底。</p>
 *
 * <p>消息字段 {@code taskType=AGENT_RUN, taskId=runId, epoch=claim_version, token=agent:run 令牌}
 * （exp ≤ 300s，claims 带 rid/ep/uid/pid/purp）。日志只记 runId/epoch，<b>绝不记令牌</b>。</p>
 */
@Component
public class AgentRunDispatchPublisher {

    /** Agent 运行任务类型（P4 契约 §3.2）。 */
    public static final String TASK_TYPE_AGENT_RUN = "AGENT_RUN";

    private static final Logger log = LoggerFactory.getLogger(AgentRunDispatchPublisher.class);

    private final StringRedisTemplate redis;
    private final InternalTokenIssuer issuer;
    private final MeterRegistry meters;
    private final AtomicBoolean groupReady = new AtomicBoolean();

    public AgentRunDispatchPublisher(StringRedisTemplate redis, InternalTokenIssuer issuer,
            MeterRegistry meters) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.issuer = Objects.requireNonNull(issuer, "issuer");
        this.meters = Objects.requireNonNull(meters, "meters");
    }

    /**
     * 派发一条 {@code AGENT_RUN} 消息；失败返回 false（已记日志与指标），从不抛出。
     * 调用方必须在业务事务提交后调用（AFTER_COMMIT），回滚的运行绝不会被派发。
     */
    public boolean publishAgentRun(UUID runId, long epoch, UUID userId, UUID projectId) {
        Objects.requireNonNull(runId, "runId");
        try {
            ensureGroup();
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("taskType", TASK_TYPE_AGENT_RUN);
            fields.put("taskId", runId.toString());
            fields.put("epoch", Long.toString(epoch));
            fields.put("token", issuer.issueAgentRunToken(runId, epoch, userId, projectId));
            MapRecord<String, String, String> record = StreamRecords.newRecord()
                    .in(AiTaskStreamPublisher.STREAM_KEY).ofMap(fields);
            redis.opsForStream().add(record,
                    XAddOptions.maxlen(AiTaskStreamPublisher.MAX_LEN).approximateTrimming(true));
            return true;
        } catch (RuntimeException failure) {
            groupReady.set(false);
            log.warn("agent run dispatch failed run_id={} epoch={} error={}",
                    runId, epoch, failure.getClass().getSimpleName());
            try {
                meters.counter(AiTaskStreamPublisher.METRIC_DISPATCH_FAILURES).increment();
            } catch (RuntimeException ignored) {
                // 指标失败不影响业务。
            }
            return false;
        }
    }

    private void ensureGroup() {
        if (groupReady.get()) {
            return;
        }
        byte[] key = AiTaskStreamPublisher.STREAM_KEY.getBytes(StandardCharsets.UTF_8);
        try {
            redis.execute((RedisCallback<String>) connection -> connection.streamCommands()
                    .xGroupCreate(key, AiTaskStreamPublisher.CONSUMER_GROUP, ReadOffset.latest(), true));
        } catch (RuntimeException failure) {
            if (!AiTaskStreamPublisher.isBusyGroup(failure)) {
                throw failure;
            }
        }
        groupReady.set(true);
    }
}
