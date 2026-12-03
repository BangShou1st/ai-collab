package com.shitulelv.aicollab.agent.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRunEventRecorder;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class AgentSessionRunEventsPostgresTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    private static JdbcTemplate jdbc;
    private static AgentRepository repository;
    private static AgentEventRepository eventRepository;
    private static ObjectMapper json;

    @BeforeAll
    static void migrate() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        json = new ObjectMapper().findAndRegisterModules();
        repository = new AgentRepository(jdbc, json, new AgentRunEventRecorder(jdbc, json));
        eventRepository = new AgentEventRepository(jdbc, json);
    }

    @Test
    void listsPersistedEventsForEveryRunInOneSessionAndExcludesOtherSessions() {
        UUID userId = insertUser();
        UUID projectId = insertProject(userId);
        var session = repository.createSession(projectId, userId, "历史会话");
        var anotherSession = repository.createSession(projectId, userId, "另一个会话");
        var firstRun = repository.createRun(projectId, session.id(), userId,
                "第一轮", false, null, null);
        var secondRun = repository.createRun(projectId, session.id(), userId,
                "第二轮", false, null, null);
        var outsideRun = repository.createRun(projectId, anotherSession.id(), userId,
                "无关会话", false, null, null);
        eventRepository.append(projectId, firstRun.id(), AgentEventType.RUN_CREATED,
                json.createObjectNode().put("round", 1));
        eventRepository.append(projectId, firstRun.id(), AgentEventType.RUN_SUCCEEDED,
                json.createObjectNode().put("round", 1));
        eventRepository.append(projectId, secondRun.id(), AgentEventType.RUN_CREATED,
                json.createObjectNode().put("round", 2));
        eventRepository.append(projectId, outsideRun.id(), AgentEventType.RUN_CREATED,
                json.createObjectNode().put("round", 3));

        var actual = repository.listSessionRunEvents(projectId, session.id());

        assertThat(actual).hasSize(3);
        assertThat(actual).extracting(event -> event.runId())
                .containsExactlyInAnyOrder(firstRun.id(), firstRun.id(), secondRun.id());
        assertThat(actual.stream().filter(event -> event.runId().equals(firstRun.id())).toList())
                .extracting(event -> event.sequence())
                .containsExactly(1L, 2L);
        assertThat(actual.stream().map(event -> event.type()).toList())
                .contains(AgentEventType.RUN_CREATED, AgentEventType.RUN_SUCCEEDED);
    }

    private static UUID insertUser() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,username,password_hash,display_name) VALUES (?,?,?,?)",
                id, "run-events-" + id.toString().substring(0, 8), "test-only-hash", "Run Events Test");
        return id;
    }

    private static UUID insertProject(UUID ownerId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO project(id,name,owner_id,created_by) VALUES (?,?,?,?)",
                id, "Agent run events", ownerId, ownerId);
        jdbc.update("INSERT INTO project_member(project_id,user_id,role) VALUES (?,?,'OWNER')", id, ownerId);
        return id;
    }
}
