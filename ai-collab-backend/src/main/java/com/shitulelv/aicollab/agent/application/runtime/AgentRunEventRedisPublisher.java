package com.shitulelv.aicollab.agent.application.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Agent 运行事件的 Redis 管道（P4 契约 §3.7/§3.8）：
 *
 * <ul>
 *   <li>per-run Stream {@code aicollab:agent:run:{runId}}（MAXLEN ~2000）：持久事件与临时正文帧
 *       统一入流，条目字段 {@code kind=DURABLE|DELTA, seq, type, payload}；run 结束后
 *       {@code EXPIRE 1h}（{@link #expireOnFinish}），期间无 TTL；</li>
 *   <li>Pub/Sub {@code aicollab:agent:run:{runId}:live}：跨实例唤醒信号（载荷只带 entryId，
 *       SSE 订阅端收到后从 Stream 增量 XRANGE，按 entryId 去重——先订阅再补发，无漏洞窗口）。</li>
 * </ul>
 *
 * <p>与 P1 派发同一红线：日志不记 payload 与令牌，XADD/PUBLISH 失败只记日志，不影响事件落库
 * （落库在 {@link AgentRunEventIngestService} 先行完成，Redis 是投递优化不是事实来源——
 * Stream 过期后 SSE 回退数据库重放）。</p>
 */
@Component
public class AgentRunEventRedisPublisher {

    /** per-run 事件流 key 前缀，完整形如 {@code aicollab:agent:run:{runId}}。 */
    public static final String STREAM_PREFIX = "aicollab:agent:run:";
    /** per-run 实时唤醒频道后缀。 */
    public static final String LIVE_SUFFIX = ":live";
    /** 流条目上限（总方案 §7.4 MAXLEN ~2000）。 */
    public static final long MAX_LEN = 2_000L;
    /** run 结束后流保留时长（秒）。 */
    public static final long FINISHED_TTL_SECONDS = 3_600L;

    static final String FIELD_KIND = "kind";
    static final String FIELD_SEQ = "seq";
    static final String FIELD_TYPE = "type";
    static final String FIELD_PAYLOAD = "payload";
    static final String KIND_DURABLE = "DURABLE";
    static final String KIND_DELTA = "DELTA";

    private static final Logger log = LoggerFactory.getLogger(AgentRunEventRedisPublisher.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public AgentRunEventRedisPublisher(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.json = Objects.requireNonNull(json, "json");
    }

    /** 追加一条持久事件并广播唤醒；返回 Stream entryId（失败返回 null，只记日志）。 */
    public String appendDurable(UUID runId, long sequence, String type, JsonNode payload) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(FIELD_KIND, KIND_DURABLE);
        fields.put(FIELD_SEQ, Long.toString(sequence));
        fields.put(FIELD_TYPE, type);
        fields.put(FIELD_PAYLOAD, payload == null ? "{}" : payload.toString());
        return append(runId, fields);
    }

    /** 追加一条临时正文帧（自包含累计快照）并广播唤醒；返回 Stream entryId（失败返回 null）。 */
    public String appendDelta(UUID runId, String modelCallId, long revision, String text, boolean finalFrame) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("modelCallId", modelCallId);
        payload.put("revision", revision);
        payload.put("text", text);
        payload.put("final", finalFrame);
        return appendDeltaPayload(runId, json.valueToTree(payload));
    }

    public String appendDeltaPayload(UUID runId, JsonNode deltaPayload) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(FIELD_KIND, KIND_DELTA);
        fields.put(FIELD_SEQ, "");
        fields.put(FIELD_TYPE, "MODEL_CONTENT");
        fields.put(FIELD_PAYLOAD, deltaPayload == null ? "{}" : deltaPayload.toString());
        return append(runId, fields);
    }

    /** run 结束（终态）时对流设置 1 小时 TTL。 */
    public void expireOnFinish(UUID runId) {
        try {
            redis.expire(streamKey(runId), java.time.Duration.ofSeconds(FINISHED_TTL_SECONDS));
        } catch (RuntimeException failure) {
            log.warn("agent run stream expire failed run_id={} error={}",
                    runId, failure.getClass().getSimpleName());
        }
    }

    public String streamKey(UUID runId) {
        return STREAM_PREFIX + runId;
    }

    public String liveChannel(UUID runId) {
        return STREAM_PREFIX + runId + LIVE_SUFFIX;
    }

    private String append(UUID runId, Map<String, String> fields) {
        try {
            MapRecord<String, String, String> record = StreamRecords.newRecord()
                    .in(streamKey(runId)).ofMap(fields);
            org.springframework.data.redis.connection.stream.RecordId recordId = redis.opsForStream()
                    .add(record, XAddOptions.maxlen(MAX_LEN).approximateTrimming(true));
            String entryId = recordId == null ? null : recordId.toString();
            publishLive(runId, entryId);
            return entryId;
        } catch (RuntimeException failure) {
            log.warn("agent run event publish failed run_id={} error={}",
                    runId, failure.getClass().getSimpleName());
            return null;
        }
    }

    private void publishLive(UUID runId, String entryId) {
        try {
            redis.convertAndSend(liveChannel(runId),
                    entryId == null ? "" : entryId);
        } catch (RuntimeException failure) {
            log.warn("agent run live publish failed run_id={} error={}",
                    runId, failure.getClass().getSimpleName());
        }
    }
}
