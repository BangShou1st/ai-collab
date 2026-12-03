package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.runtime.AgentRunEventRedisPublisher;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * P4 最终答案收口（契约 §3.4 SUCCEEDED 分支）：CAS 终态 + FINAL_ANSWER 步骤 + 会话
 * ASSISTANT 消息 + 引用身份复核 + RUN_SUCCEEDED 事件。
 *
 * <p>引用复核对齐 P2 §6 / {@code KnowledgeCitationMapper.insertScoped} 的口径：Python 侧
 * {@code search_project_knowledge} 在本地检索（契约 §2 行 7 唯一例外），其来源身份
 * {@code (documentId, chunkNo, contentHash, bodySnapshotId)} 必须在 Java 侧重验
 * （READY、未封锁、连接器授权有效、身份逐项匹配）后才进入 {@code agent_message.citations_json}；
 * 不匹配的全部丢弃并计数（{@code agent.citation.rejected}），不虚构任何来源
 * （对齐 recordFinal 的"不接受模型编造 ID"红线）。</p>
 */
@Service
public class AgentRunFinishService {

    /** 会话消息正文上限（V22 agent_message 约束）。 */
    static final int MAX_MESSAGE_CHARS = 12_000;
    /** 引用条数上限（对齐 recordFinal 的 50 上限）。 */
    static final int MAX_CITATIONS = 50;

    private static final Logger log = LoggerFactory.getLogger(AgentRunFinishService.class);

    private final JdbcTemplate jdbc;
    private final AgentEventRepository events;
    private final AgentRunEventRedisPublisher redisPublisher;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectEventPublicationService projectEvents;

    public AgentRunFinishService(JdbcTemplate jdbc, AgentEventRepository events,
            AgentRunEventRedisPublisher redisPublisher, ObjectMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.events = events;
        this.redisPublisher = redisPublisher;
        this.json = json;
        this.meters = meters;
    }

    /**
     * SUCCEEDED 收口：终态 CAS（RUNNING + epoch + owner）失败返回 empty（409 语义）。
     * 幂等：重复上报在终态 CAS 处被拒。
     */
    @Transactional
    public Optional<UUID> finishSuccess(UUID projectId, UUID runId, long epoch, String workerId,
            String finalMessage, JsonNode citations, Integer stepsUsed,
            Long inputTokens, Long outputTokens, String modelProvider, String modelName) {
        return finishSuccess(projectId, runId, epoch, workerId, finalMessage, citations,
                stepsUsed, inputTokens, outputTokens, 0L, modelProvider, modelName,
                null, null, null, null);
    }

    @Transactional
    public Optional<UUID> finishSuccess(UUID projectId, UUID runId, long epoch, String workerId,
            String finalMessage, JsonNode citations, Integer stepsUsed,
            Long inputTokens, Long outputTokens, Long cachedTokens,
            String modelProvider, String modelName, Integer contextTokensUsed,
            Integer contextWindowTokens, Integer compactionCount, String compactionSummary) {
        return finishSuccess(projectId, runId, epoch, workerId, finalMessage, citations,
                stepsUsed, 0, inputTokens, outputTokens, cachedTokens, modelProvider,
                modelName, contextTokensUsed, contextWindowTokens, compactionCount,
                compactionSummary);
    }

    /**
     * Worker 上报的 toolCallsUsed 是本 run 的完整已执行工具数（含 Python 进程内检索）。
     * Java 已对回调工具逐次记账，这里取两者较大值，既补齐本地工具又不重复累计远程工具。
     */
    @Transactional
    public Optional<UUID> finishSuccess(UUID projectId, UUID runId, long epoch, String workerId,
            String finalMessage, JsonNode citations, Integer stepsUsed, Integer toolCallsUsed,
            Long inputTokens, Long outputTokens, Long cachedTokens,
            String modelProvider, String modelName, Integer contextTokensUsed,
            Integer contextWindowTokens, Integer compactionCount, String compactionSummary) {
        // 1. 终态 CAS：终态与配额回填一次完成；0 行 = 旧 epoch / 已终态 / 非 RUNNING。
        int updated = jdbc.update("""
                UPDATE agent_run SET status='SUCCEEDED',
                    steps_used=LEAST(max_steps, steps_used + ?),
                    tool_calls_used=LEAST(max_tool_calls, GREATEST(tool_calls_used, COALESCE(?, 0))),
                    input_tokens_used=LEAST(max_input_tokens, input_tokens_used + COALESCE(?, 0)),
                    output_tokens_used=LEAST(max_output_tokens, output_tokens_used + COALESCE(?, 0)),
                    cached_input_tokens=cached_input_tokens + COALESCE(?, 0),
                    context_tokens_used=COALESCE(?, context_tokens_used),
                    context_window_tokens=COALESCE(?, context_window_tokens),
                    compaction_count=GREATEST(compaction_count, COALESCE(?, 0)),
                    model_provider=COALESCE(?, model_provider),
                    model_name=COALESCE(?, model_name),
                    finished_at=now(), lease_owner=NULL, lease_expires_at=NULL,
                    updated_at=now(), version=version+1
                WHERE project_id=? AND id=? AND status='RUNNING' AND claim_version=? AND lease_owner=?
                    AND NOT EXISTS (SELECT 1 FROM agent_tool_invocation
                                    WHERE run_id=? AND status='PENDING')
                """, stepsUsed == null ? 0 : Math.max(0, stepsUsed),
                toolCallsUsed == null ? 0 : Math.max(0, toolCallsUsed),
                inputTokens, outputTokens, cachedTokens == null ? 0L : Math.max(0L, cachedTokens),
                contextTokensUsed, contextWindowTokens,
                compactionCount == null ? 0 : Math.max(0, compactionCount),
                modelProvider, modelName,
                projectId, runId, epoch, workerId, runId);
        if (updated == 0) {
            return Optional.empty();
        }
        Map<String, Object> run = jdbc.queryForMap(
                "SELECT session_id, requester_id, depth FROM agent_run WHERE project_id=? AND id=?",
                projectId, runId);
        UUID sessionId = UUID.fromString(run.get("session_id").toString());
        UUID requesterId = UUID.fromString(run.get("requester_id").toString());
        boolean childRun = ((Number) run.get("depth")).intValue() > 0;
        int recordedCompactions = compactionCount == null ? 0 : Math.max(0, compactionCount);
        boolean compacted = recordedCompactions > 0
                && compactionSummary != null && !compactionSummary.isBlank();

        jdbc.update("""
                UPDATE agent_session SET
                  aggregate_tokens_used=agent_capped_add(aggregate_tokens_used,
                    max_aggregate_tokens, ?),
                  compaction_summary=CASE WHEN ? THEN ? ELSE compaction_summary END,
                  compaction_count=compaction_count + ?,
                  compacted_at=CASE WHEN ? THEN now() ELSE compacted_at END,
                  updated_at=now(), version=version+1
                WHERE id=?
                """, Math.max(0L, (inputTokens == null ? 0 : inputTokens))
                        + Math.max(0L, (outputTokens == null ? 0 : outputTokens)),
                compacted, compactionSummary, recordedCompactions, compacted, sessionId);

        // 2. 引用复核（READY/未封锁/连接器授权/身份逐项匹配），不匹配丢弃并计数。
        List<Map<String, Object>> verified = verifyCitations(projectId, citations);

        // 3. FINAL_ANSWER 步骤（output_json 形状对齐 recordFinal：answer/citations/inferences）。
        String content = truncate(finalMessage == null ? "" : finalMessage.strip(), MAX_MESSAGE_CHARS);
        String outputJson;
        try {
            var outputNode = json.createObjectNode();
            outputNode.put("answer", content);
            outputNode.set("citations", json.valueToTree(verified));
            outputNode.set("inferences", json.createArrayNode());
            outputJson = json.writeValueAsString(outputNode);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Agent 结果无法序列化", e);
        }
        Integer seq = jdbc.queryForObject(
                "SELECT COALESCE(MAX(sequence_no),0)+1 FROM agent_step WHERE run_id=?", Integer.class, runId);
        jdbc.update("""
                INSERT INTO agent_step(run_id, sequence_no, type, output_json)
                VALUES (?, ?, 'FINAL_ANSWER', ?::jsonb)
                """, runId, seq, outputJson);

        // 4. 会话 ASSISTANT 消息（子运行不写共享会话——P4 无子运行行，保留判据兜底）。
        if (!childRun) {
            jdbc.update("""
                    INSERT INTO agent_message(session_id, run_id, role, content, citations_json, inferences_json)
                    VALUES (?, ?, 'ASSISTANT', ?, ?::jsonb, '[]'::jsonb)
                    """, sessionId, runId, content, json.valueToTree(verified).toString());
        }

        // 5. 事件与流收口。
        var payload = json.createObjectNode().put("status", "SUCCEEDED");
        events.append(projectId, runId, AgentEventType.RUN_SUCCEEDED, payload);
        // 续跑载荷一次性：成功收口即消费，崩溃恢复不会重放已执行的审批结果（契约 §5.4.3）。
        jdbc.update("""
                UPDATE agent_run SET pending_resume=NULL
                WHERE project_id=? AND id=? AND pending_resume IS NOT NULL
                """, projectId, runId);
        redisPublisher.expireOnFinish(runId);

        if (!childRun && projectEvents != null) {
            try {
                projectEvents.publish(new ProjectEventDraft(projectId, requesterId,
                                ProjectEventType.AGENT_RUN_COMPLETED,
                                "AGENT_RUN", runId,
                                "Agent 完成了一次项目协作",
                                Map.of("sessionId", sessionId.toString(),
                                        "stepsUsed", stepsUsed == null ? 0 : stepsUsed)),
                        () -> { });
            } catch (BusinessException unavailable) {
                if (unavailable.getErrorCode() != ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE) {
                    throw unavailable;
                }
                log.warn("项目事件 MQ 不可用，Agent 最终答案已落库，完成事件降级: runId={}", runId);
            }
        }
        return Optional.of(sessionId);
    }

    /**
     * 引用身份复核：返回验证通过的投影列表（documentId/filename/heading/pageNumber/quote/
     * similarity/chunkNo/contentHash/bodySnapshotId），字段名与 {@code AgentCitation} 序列化形状
     * 一致（camelCase）。无效身份静默丢弃 + 计数。
     */
    private List<Map<String, Object>> verifyCitations(UUID projectId, JsonNode citations) {
        List<Map<String, Object>> verified = new ArrayList<>();
        if (citations == null || !citations.isArray() || citations.isEmpty()) {
            return verified;
        }
        for (JsonNode item : citations) {
            if (verified.size() >= MAX_CITATIONS) {
                break;
            }
            UUID documentId = parseUuid(item.path("documentId").asText(null));
            Integer chunkNo = item.hasNonNull("chunkNo") && item.path("chunkNo").isInt()
                    ? item.path("chunkNo").asInt() : null;
            String contentHash = item.path("contentHash").asText(null);
            UUID bodySnapshotId = parseUuid(item.path("bodySnapshotId").asText(null));
            if (documentId == null || chunkNo == null || contentHash == null || contentHash.isBlank()
                    || bodySnapshotId == null) {
                countRejected();
                continue;
            }
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT d.id AS document_id, c.id AS chunk_id, d.original_filename AS filename,
                           c.heading, c.metadata->>'pageNumber' AS page_number,
                           c.chunk_no, c.content_hash, b.snapshot_id AS body_snapshot_id
                    FROM document_body_chunk c
                    JOIN document_body b ON b.document_id = c.document_id
                    JOIN project_document d ON d.id = c.document_id
                    WHERE d.project_id=? AND d.id=? AND c.chunk_no=? AND c.content_hash=?
                        AND b.snapshot_id=?
                        AND d.status='READY' AND NOT d.access_blocked
                        AND NOT EXISTS (SELECT 1 FROM external_document e JOIN connector_source cs
                          ON cs.id=e.source_id AND cs.project_id=d.project_id
                          LEFT JOIN connector_oauth_authorization a ON a.id=cs.user_authorization_id
                            AND a.project_id=cs.project_id
                          WHERE e.document_id=d.id AND (e.status<>'ACTIVE' OR cs.status<>'ACTIVE'
                            OR (cs.user_authorization_id IS NOT NULL AND (a.id IS NULL OR a.status<>'ACTIVE'
                                OR a.access_expires_at<=now()))))
                    """, projectId, documentId, chunkNo, contentHash, bodySnapshotId);
            if (rows.isEmpty()) {
                countRejected();
                continue;
            }
            Map<String, Object> row = rows.getFirst();
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("documentId", row.get("document_id").toString());
            view.put("chunkId", row.get("chunk_id").toString());
            Object filename = row.get("filename");
            view.put("filename", filename == null ? null : filename.toString());
            Object heading = row.get("heading");
            view.put("heading", heading == null ? null : heading.toString());
            Object pageNumber = row.get("page_number");
            view.put("pageNumber", parsePageNumber(pageNumber));
            view.put("quote", truncate(item.path("quote").asText(null), 1000));
            view.put("similarity", item.hasNonNull("similarity")
                    && item.path("similarity").isNumber() ? item.path("similarity").asDouble() : 0.0);
            view.put("chunkNo", chunkNo);
            view.put("contentHash", contentHash);
            view.put("bodySnapshotId", bodySnapshotId.toString());
            verified.add(view);
        }
        return verified;
    }

    /** PostgreSQL JSON text extraction returns text even when the stored JSON value is numeric. */
    private static Integer parsePageNumber(Object rawValue) {
        if (rawValue == null) {
            return null;
        }
        try {
            return new BigDecimal(rawValue.toString()).intValueExact();
        } catch (NumberFormatException | ArithmeticException invalidPageNumber) {
            return null;
        }
    }

    private void countRejected() {
        try {
            meters.counter("agent.citation.rejected").increment();
        } catch (RuntimeException ignored) {
            // 指标失败不影响业务。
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

    private static String truncate(String value, int maxChars) {
        if (value == null) {
            return null;
        }
        return value.codePoints().count() <= maxChars
                ? value : value.substring(0, value.offsetByCodePoints(0, maxChars));
    }
}
