package com.shitulelv.aicollab.agent.application.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Python 侧事件批量入库（P4 契约 §3.7）。
 *
 * <p><b>去重</b>：{@code (run_id, client_seq)} 部分唯一索引；Python 的 {@code seq} 是 checkpoint
 * 内单调计数，崩溃恢复重跑后同批事件 seq 不变，重复上报在此被跳过（幂等）。{@code sequence_no}
 * 仍由 Java 单点原子分配（{@code UPDATE agent_run … last_event_sequence+1 RETURNING}），
 * Java 自产事件（审批/取消/终态）与本服务共用同一序空间（契约 §9.1 R-1）。</p>
 *
 * <p><b>白名单</b>：只接受契约允许的 13 种事件类型，未知 type 拒收整批。持久事件全部先落库
 * （事务），提交后 XADD per-run Stream + PUBLISH（{@link AgentRunEventRedisPublisher}）；
 * deltas 不落库，只入 Stream。</p>
 */
@Service
public class AgentRunEventIngestService {

    /** 允许 Python 上报的事件类型白名单（P4 契约 §3.7）。 */
    public static final Set<AgentEventType> ALLOWED_TYPES = Set.of(
            AgentEventType.MODEL_STARTED,
            AgentEventType.MODEL_COMPLETED,
            AgentEventType.TOOL_CALL_PROPOSED,
            AgentEventType.TOOL_CALL_STARTED,
            AgentEventType.TOOL_CALL_COMPLETED,
            AgentEventType.TOOL_CALL_FAILED,
            AgentEventType.PLAN_CREATED,
            AgentEventType.PLAN_UPDATED,
            AgentEventType.DELEGATION_REQUESTED,
            AgentEventType.DELEGATION_COMPLETED,
            AgentEventType.DELEGATION_FAILED,
            AgentEventType.WAITING_FOR_USER_INPUT,
            AgentEventType.RESULT_VERIFIED,
            AgentEventType.CONTEXT_COMPACTED);

    /** 每批持久事件上限。 */
    public static final int MAX_EVENTS_PER_BATCH = 100;
    /** 每批正文帧上限。 */
    public static final int MAX_DELTAS_PER_BATCH = 50;

    private final TransactionTemplate transactions;
    private final IngestStore store;
    private final AgentRunEventRedisPublisher redisPublisher;
    private final ObjectMapper json;

    public AgentRunEventIngestService(TransactionTemplate transactions, IngestStore store,
            AgentRunEventRedisPublisher redisPublisher, ObjectMapper json) {
        this.transactions = transactions;
        this.store = store;
        this.redisPublisher = redisPublisher;
        this.json = json;
    }

    /**
     * 入库一批事件并投递；返回实际新持久化的事件数。重复上报（client_seq 已存在）静默跳过。
     */
    public IngestResult ingest(UUID projectId, UUID runId,
            List<ReportedEvent> events, List<ReportedDelta> deltas) {
        int eventCount = events == null ? 0 : events.size();
        int deltaCount = deltas == null ? 0 : deltas.size();
        if (eventCount > MAX_EVENTS_PER_BATCH || deltaCount > MAX_DELTAS_PER_BATCH) {
            throw new IllegalArgumentException("事件批量超限");
        }
        for (ReportedEvent event : events == null ? List.<ReportedEvent>of() : events) {
            if (!ALLOWED_TYPES.contains(event.type())) {
                throw new IllegalArgumentException("事件类型不在白名单: " + event.type());
            }
        }
        // deltas 先于持久事件投递会导致订阅端看到"最终帧先于终态事件"以外的乱序；
        // 固定顺序：deltas 在前（模型流期间产生），持久事件在后（节点收口产生）。
        List<String> deltaEntryIds = new ArrayList<>();
        for (ReportedDelta delta : deltas == null ? List.<ReportedDelta>of() : deltas) {
            String entryId = redisPublisher.appendDeltaPayload(runId, deltaPayload(delta));
            if (entryId != null) {
                deltaEntryIds.add(entryId);
            }
        }
        List<AgentRunEventView> persisted = transactions.execute(status -> {
            List<AgentRunEventView> rows = new ArrayList<>();
            for (ReportedEvent event : events == null ? List.<ReportedEvent>of() : events) {
                AgentRunEventView row = store.appendDeduped(projectId, runId,
                        event.clientSeq(), event.type(), event.payload());
                if (row != null) {
                    rows.add(row);
                }
            }
            return rows;
        });
        List<AgentRunEventView> safePersisted = persisted == null ? List.of() : persisted;
        // 提交后投递（SSE 订阅端 XRANGE/DB 两条重放路径都可见）。
        for (AgentRunEventView row : safePersisted) {
            redisPublisher.appendDurable(runId, row.sequence(), row.type().name(), row.payload());
        }
        return new IngestResult(safePersisted.size(), deltaEntryIds.size());
    }

    /** 事件批次上报模型。 */
    public record ReportedEvent(long clientSeq, AgentEventType type, JsonNode payload) {
        public ReportedEvent {
            Objects.requireNonNull(type, "type");
        }
    }

    /** 正文帧批次上报模型（payload 为 MODEL_CONTENT 形状：modelCallId/revision/text/final）。 */
    public record ReportedDelta(String modelCallId, long revision, String text, boolean finalFrame) {
    }

    /** 正文帧 payload 构造（MODEL_CONTENT 形状）。 */
    private JsonNode deltaPayload(ReportedDelta delta) {
        var node = json.createObjectNode();
        node.put("modelCallId", delta.modelCallId() == null ? "" : delta.modelCallId());
        node.put("revision", delta.revision());
        node.put("text", delta.text() == null ? "" : delta.text());
        node.put("final", delta.finalFrame());
        return node;
    }

    /** 入库结果：新持久化事件数与已投递正文帧数。 */
    public record IngestResult(int persistedEvents, int deliveredDeltas) {
    }

    /** 去重入库的存储端口（便于测试桩替换）。 */
    public interface IngestStore {
        /**
         * 追加一条事件；{@code client_seq} 已存在时返回 {@code null}（重复上报跳过），
         * 否则返回落库后的事件视图（含 Java 分配的 sequence_no）。
         */
        AgentRunEventView appendDeduped(UUID projectId, UUID runId, long clientSeq,
                AgentEventType type, JsonNode payload);
    }
}
