package com.shitulelv.aicollab.infrastructure.ai.user;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** V114 回填连接身份，并保留模型、探针、成本与历史运行关联。 */
@Testcontainers(disabledWithoutDocker = true)
class V114ProviderConnectionMigrationPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @Test
    void groupsModelsWithoutLosingProbePriceSharedOrRunReferences() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .target("113").load().migrate();

        UUID user = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        UUID modelA = UUID.randomUUID();
        UUID modelB = UUID.randomUUID();
        UUID shared = UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,username,password_hash,display_name) VALUES (?,?,?,?)",
                user, "v114-" + user.toString().substring(0, 8), "test-only-hash", "V114");
        jdbc.update("""
                INSERT INTO project(id,name,owner_id,created_by)
                VALUES (?,'V114 project',?,?)
                """, project, user, user);
        jdbc.update("""
                INSERT INTO agent_session(id,project_id,creator_id,title)
                VALUES (?,?,?,?)
                """, session, project, user, "V114 session");

        insertProvider(jdbc, modelA, user, "模型 A", "provider-a");
        insertProvider(jdbc, modelB, user, "模型 B", "provider-b");
        jdbc.update("""
                INSERT INTO user_ai_provider_probe_result(
                    provider_id,probe_mode,status,model_name,tested_config_updated_at)
                VALUES (?,'CONNECTIVITY','PASS','provider-a',CURRENT_TIMESTAMP)
                """, modelA);
        jdbc.update("""
                INSERT INTO shared_ai_provider(
                    id,source_provider_id,publisher_user_id,name,provider_type,base_url,api_path,
                    encrypted_api_key,model_name,enabled,status,temperature,max_output_tokens,capabilities)
                VALUES (?,?,?,'共享 A','OPENAI_COMPATIBLE','https://api.example.com','/v1/chat/completions',
                    'encrypted-key','provider-a',TRUE,'PUBLISHED',0.2,1200,'CHAT,STREAMING')
                """, shared, modelA, user);
        jdbc.update("""
                INSERT INTO agent_run(
                    id,session_id,project_id,requester_id,goal,status,model_configuration_id)
                VALUES (?,?,?,?,'迁移前运行','SUCCEEDED',?)
                """, run, session, project, user, modelA);

        var result = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration").load().migrate();

        assertThat(result.migrationsExecuted).isGreaterThanOrEqualTo(1);
        List<UUID> connections = jdbc.queryForList("""
                SELECT DISTINCT connection_id FROM user_ai_provider
                WHERE id IN (?,?)
                """, UUID.class, modelA, modelB);
        assertThat(connections).hasSize(1);
        UUID connectionId = connections.getFirst();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ai_provider_connection WHERE id=? AND scope='PERSONAL'",
                Integer.class, connectionId)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM user_ai_provider_probe_result WHERE provider_id=?",
                Integer.class, modelA)).isOne();
        assertThat(jdbc.queryForObject(
                "SELECT connection_id FROM shared_ai_provider WHERE id=?",
                UUID.class, shared)).isEqualTo(connectionId);
        assertThat(jdbc.queryForObject(
                "SELECT model_config_id FROM agent_run WHERE id=?",
                UUID.class, run)).isEqualTo(modelA);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema='public' AND table_name='ai_task_plan'
                  AND column_name='model_config_id'
                """, Integer.class)).isOne();
    }

    private static void insertProvider(JdbcTemplate jdbc, UUID id, UUID user,
            String name, String modelName) {
        jdbc.update("""
                INSERT INTO user_ai_provider(
                    id,user_id,name,provider_type,base_url,api_path,encrypted_api_key,
                    model_name,enabled,temperature,max_output_tokens,capabilities,is_default,
                    price_per_1k_input,price_per_1k_output)
                VALUES (? ,?,?,'OPENAI_COMPATIBLE','https://api.example.com',
                    '/v1/chat/completions','encrypted-key',?,TRUE,0.2,1200,'CHAT,STREAMING',FALSE,
                    0.002,0.006)
                """, id, user, name, modelName);
    }
}
