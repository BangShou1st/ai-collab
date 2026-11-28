package com.shitulelv.aicollab.agent.infrastructure.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class AgentEventRepository implements
        com.shitulelv.aicollab.agent.application.runtime.AgentRunEventIngestService.IngestStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public AgentEventRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public AgentRunEventView append(
            UUID projectId, UUID runId, AgentEventType type, JsonNode payload) {
        List<Long> allocated = jdbc.queryForList("""
                UPDATE agent_run
                SET last_event_sequence=last_event_sequence+1,updated_at=now()
                WHERE project_id=? AND id=?
                RETURNING last_event_sequence
                """, Long.class, projectId, runId);
        if (allocated.isEmpty()) {
            throw new IllegalArgumentException("Agent 运行不存在");
        }
        long sequence = allocated.getFirst();
        JsonNode safePayload = payload == null ? json.createObjectNode() : payload.deepCopy();
        return jdbc.queryForObject("""
                INSERT INTO agent_run_event(project_id,run_id,sequence_no,type,payload_json)
                VALUES (?,?,?,?,?::jsonb)
                RETURNING id,project_id,run_id,sequence_no,type,payload_json::text,created_at
                """, (rs, row) -> new AgentRunEventView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("project_id", UUID.class),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("sequence_no"),
                        AgentEventType.valueOf(rs.getString("type")),
                        parse(rs.getString("payload_json")),
                        rs.getObject("created_at", OffsetDateTime.class)),
                projectId, runId, sequence, type.name(), safePayload.toString());
    }

    /**
     * P4（契约 §3.7）：Python 侧事件去重入库。{@code client_seq} 为 Python checkpoint 内
     * 单调序；已存在同 {@code (run_id, client_seq)} 记录时返回 {@code null}（重复上报跳过）。
     * {@code sequence_no} 由 Java 单点原子分配；并发重复由部分唯一索引兜底（DO NOTHING）。
     */
    @Transactional
    public AgentRunEventView appendDeduped(
            UUID projectId, UUID runId, long clientSeq, AgentEventType type, JsonNode payload) {
        List<Long> existing = jdbc.queryForList("""
                SELECT sequence_no FROM agent_run_event
                WHERE run_id=? AND client_seq=?
                """, Long.class, runId, clientSeq);
        if (!existing.isEmpty()) {
            return null;
        }
        List<Long> allocated = jdbc.queryForList("""
                UPDATE agent_run
                SET last_event_sequence=last_event_sequence+1,updated_at=now()
                WHERE project_id=? AND id=?
                RETURNING last_event_sequence
                """, Long.class, projectId, runId);
        if (allocated.isEmpty()) {
            throw new IllegalArgumentException("Agent 运行不存在");
        }
        long sequence = allocated.getFirst();
        JsonNode safePayload = payload == null ? json.createObjectNode() : payload.deepCopy();
        List<AgentRunEventView> inserted = jdbc.query("""
                INSERT INTO agent_run_event(project_id,run_id,sequence_no,type,payload_json,client_seq)
                VALUES (?,?,?,?,?::jsonb,?)
                ON CONFLICT (run_id, client_seq) WHERE client_seq IS NOT NULL DO NOTHING
                RETURNING id,project_id,run_id,sequence_no,type,payload_json::text,created_at
                """, (rs, row) -> new AgentRunEventView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("project_id", UUID.class),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("sequence_no"),
                        AgentEventType.valueOf(rs.getString("type")),
                        parse(rs.getString("payload_json")),
                        rs.getObject("created_at", OffsetDateTime.class)),
                projectId, runId, sequence, type.name(), safePayload.toString(), clientSeq);
        return inserted.isEmpty() ? null : inserted.getFirst();
    }

    public List<AgentRunEventView> list(
            UUID projectId, UUID runId, long afterSequence, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return jdbc.query("""
                SELECT id,project_id,run_id,sequence_no,type,payload_json::text,created_at
                FROM agent_run_event
                WHERE project_id=? AND run_id=? AND sequence_no>?
                ORDER BY sequence_no
                LIMIT ?
                """, (rs, row) -> new AgentRunEventView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("project_id", UUID.class),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("sequence_no"),
                        AgentEventType.valueOf(rs.getString("type")),
                        parse(rs.getString("payload_json")),
                        rs.getObject("created_at", OffsetDateTime.class)),
                projectId, runId, Math.max(0, afterSequence), safeLimit);
    }

    public boolean exists(UUID projectId, UUID runId, AgentEventType type) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*) FROM agent_run_event
                WHERE project_id=? AND run_id=? AND type=?
                """, Integer.class, projectId, runId, type.name());
        return count != null && count > 0;
    }

    public long lastSequence(UUID projectId, UUID runId) {
        Long value = jdbc.queryForObject("""
                SELECT last_event_sequence FROM agent_run WHERE project_id=? AND id=?
                """, Long.class, projectId, runId);
        return value == null ? 0 : value;
    }

    private JsonNode parse(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Agent 事件 JSON 无法读取", exception);
        }
    }
}
