package com.shitulelv.aicollab.planning.job;

import com.shitulelv.aicollab.agent.job.AiTaskStreamPublisher;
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
 * P5 规划任务派发（契约 §3.2）：与 P1/P4 共用 Stream、消费组与补偿语义。
 *
 * <p>消息只做通知，状态以 {@code ai_task_plan / ai_task_plan_attempt} 为准。XADD 失败只记
 * 指标与日志，不抛异常；由 {@link PlanningAttemptCompensationJob} 兜底重派。</p>
 */
@Component
public class PlanningAttemptDispatchPublisher {

    public static final String TASK_TYPE_PLAN_GENERATE = "PLAN_GENERATE";

    private static final Logger log = LoggerFactory.getLogger(PlanningAttemptDispatchPublisher.class);

    private final StringRedisTemplate redis;
    private final InternalTokenIssuer issuer;
    private final MeterRegistry meters;
    private final AtomicBoolean groupReady = new AtomicBoolean();

    public PlanningAttemptDispatchPublisher(StringRedisTemplate redis, InternalTokenIssuer issuer,
            MeterRegistry meters) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.issuer = Objects.requireNonNull(issuer, "issuer");
        this.meters = Objects.requireNonNull(meters, "meters");
    }

    public boolean publish(UUID planId, UUID attemptId, long epoch, UUID userId, UUID projectId) {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(attemptId, "attemptId");
        try {
            ensureGroup();
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("taskType", TASK_TYPE_PLAN_GENERATE);
            fields.put("taskId", attemptId.toString());
            fields.put("epoch", Long.toString(epoch));
            fields.put("token", issuer.issuePlanAttemptToken(
                    planId, attemptId, epoch, userId, projectId));
            MapRecord<String, String, String> record = StreamRecords.newRecord()
                    .in(AiTaskStreamPublisher.STREAM_KEY).ofMap(fields);
            redis.opsForStream().add(record,
                    XAddOptions.maxlen(AiTaskStreamPublisher.MAX_LEN).approximateTrimming(true));
            return true;
        } catch (RuntimeException failure) {
            groupReady.set(false);
            log.warn("planning attempt dispatch failed plan_id={} attempt_id={} epoch={} error={}",
                    planId, attemptId, epoch, failure.getClass().getSimpleName());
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
                    .xGroupCreate(key, AiTaskStreamPublisher.CONSUMER_GROUP,
                            ReadOffset.latest(), true));
        } catch (RuntimeException failure) {
            if (!AiTaskStreamPublisher.isBusyGroup(failure)) {
                throw failure;
            }
        }
        groupReady.set(true);
    }
}
