package com.shitulelv.aicollab.agent.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.view.AgentMessageView;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 历史助手消息模型名回归：每条消息的 {@code modelName} 必须来自它自己的
 * {@code run_id} 所关联的运行（真实响应模型），不能回退到用户当前模型配置。
 *
 * <p>取值优先级与 {@code AgentRepository} 查询一致：
 * {@code agent_run.model_name} 优先，其次运行快照 {@code model_configuration_snapshot->>'model'}；
 * 两者都缺失时返回 null，而不是拿会话/当前配置代填。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class AgentMessageModelNamePostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    static JdbcTemplate jdbc;
    static AgentRepository repository;

    @BeforeAll
    static void migrate() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        repository = new AgentRepository(jdbc, new ObjectMapper().findAndRegisterModules(), null);
    }

    @BeforeEach
    void clearFixtures() {
        jdbc.execute("TRUNCATE app_user CASCADE");
    }

    @Test
    void assistantMessagesReportTheModelThatProducedEachRun() {
        UUID user = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,username,password_hash,display_name) VALUES (?,?,?,?)",
                user, "model-" + user.toString().substring(0, 8), "test-only-hash", "Model Name");
        jdbc.update("INSERT INTO project(id,name,owner_id,created_by) VALUES (?,?,?,?)",
                project, "Message model", user, user);
        jdbc.update("INSERT INTO project_member(project_id,user_id,role) VALUES (?,?,'OWNER')",
                project, user);
        jdbc.update("""
                INSERT INTO agent_session(id,project_id,creator_id,title)
                VALUES (?,?,?,'模型名回归')
                """, session, project, user);

        UUID runA = insertRun(project, session, user, "model-a", null);
        UUID runB = insertRun(project, session, user, null, "{\"model\":\"model-b\"}");
        UUID runC = insertRun(project, session, user, "model-c", "{\"model\":\"stale-model\"}");
        UUID runD = insertRun(project, session, user, null, null);
        insertMessage(session, runA, "第一条回答");
        insertMessage(session, runB, "第二条回答");
        insertMessage(session, runC, "第三条回答");
        insertMessage(session, runD, "第四条回答");

        // 当前配置换成别的模型，历史消息不得被代填成它。
        UUID provider = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO user_ai_provider(id,user_id,name,provider_type,base_url,api_path,
                    model_name,is_default)
                VALUES (?,?,?,?,?,?,?,true)
                """, provider, user, "current", "OPENAI_COMPATIBLE", "https://api.example.com",
                "/v1/chat/completions", "current-config-model");

        List<AgentMessageView> messages = repository.listMessages(project, session, 40);

        assertThat(messages).extracting(AgentMessageView::content, AgentMessageView::modelName)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("第一条回答", "model-a"),
                        org.assertj.core.groups.Tuple.tuple("第二条回答", "model-b"),
                        // model_name 是真实响应模型，优先于快照中可能已过期的 model。
                        org.assertj.core.groups.Tuple.tuple("第三条回答", "model-c"),
                        org.assertj.core.groups.Tuple.tuple("第四条回答", (String) null));
        assertThat(messages).extracting(AgentMessageView::modelName)
                .doesNotContain("current-config-model");
    }

    private static UUID insertRun(UUID project, UUID session, UUID user,
            String modelName, String snapshot) {
        UUID run = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO agent_run(id,session_id,project_id,requester_id,goal,status,
                    model_name,model_configuration_snapshot)
                VALUES (?,?,?,?,'模型名回归','SUCCEEDED',?,?::jsonb)
                """, run, session, project, user, modelName, snapshot);
        return run;
    }

    private static void insertMessage(UUID session, UUID run, String content) {
        jdbc.update("""
                INSERT INTO agent_message(session_id,run_id,role,content)
                VALUES (?,?,'ASSISTANT',?)
                """, session, run, content);
    }
}
