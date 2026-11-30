package com.shitulelv.aicollab.deployment;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P7：V111 删除 P0–P6 之后已无运行时引用的废弃表。
 *
 * <p>契约：docs/design/ai-service-split-and-redis-2026-11-25.md §11「做减法清单」，
 * 以及 §18「废弃表在 P7 统一删除」。本用例同时守住两侧：
 * 废弃表确实被删除，业务真值表（document_body_chunk / ai_job / project_event 等）不受影响。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
class V111DeprecatedTablesMigrationPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    /** P7 明确废弃的表：删除后不得再存在。 */
    private static final List<String> DROPPED_TABLES = List.of(
            "document_chunk",
            "embedding_index_document",
            "embedding_index_generation",
            "project_embedding_config",
            "knowledge_eval_result",
            "knowledge_eval_run",
            "agent_evaluation_result",
            "agent_evaluation_run",
            "agent_evaluation_case",
            "agent_evaluation_template",
            "agent_schedule_fire",
            "agent_schedule",
            "model_purpose_assignment",
            "model_configuration",
            "agent_project_mcp_binding",
            "ai_task_plan_dependency",
            "ai_task_plan_task",
            "ai_task_plan_milestone",
            "idempotency_record");

    /** 必须保留的表：业务真值与 P0–P6 新链路。 */
    private static final List<String> RETAINED_TABLES = List.of(
            "document_body",
            "document_body_chunk",
            "system_embedding_config",
            "user_ai_provider",
            "user_model_purpose_assignment",
            "ai_job",
            "ai_job_attempt",
            "ai_job_result",
            "ai_credential_lease",
            "agent_run",
            "agent_tool_invocation",
            "ai_task_plan",
            "ai_task_plan_attempt",
            "ai_task_plan_version",
            "project_event",
            "project_unread_counter",
            "project_unread_event");

    @Test
    void v111DropsDeprecatedTablesAndKeepsLiveSchema() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var jdbc = new JdbcTemplate(dataSource);

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version='111' AND success", Integer.class))
                .isOne();

        for (String table : DROPPED_TABLES) {
            assertThat(jdbc.queryForObject("SELECT to_regclass(?) IS NULL", Boolean.class, table))
                    .as("废弃表 %s 必须已删除", table)
                    .isTrue();
        }
        for (String table : RETAINED_TABLES) {
            assertThat(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, table))
                    .as("业务表 %s 必须保留", table)
                    .isTrue();
        }

        // system_embedding_config 不再指向 Java 侧索引代次（代次已迁到 ai_index.generation）。
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_name='system_embedding_config' AND column_name='generation_id'
                """, Integer.class)).isZero();
    }
}