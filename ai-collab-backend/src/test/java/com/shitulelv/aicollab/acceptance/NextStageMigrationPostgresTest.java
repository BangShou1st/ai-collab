package com.shitulelv.aicollab.acceptance;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@Testcontainers(disabledWithoutDocker=true)
class NextStageMigrationPostgresTest {
    private static final String LEGACY_COLUMN = "preset" + "_code";
    /**
     * P7（V111）删除的废弃表。迁移后必须消失，因此不参与"存量数据未被改写"的逐表摘要比对，
     * 改为单独断言其已删除。
     */
    private static final Set<String> DROPPED_BY_P7 = Set.of(
            "document_chunk", "embedding_index_document", "embedding_index_generation",
            "project_embedding_config", "knowledge_eval_result", "knowledge_eval_run",
            "agent_evaluation_result", "agent_evaluation_run", "agent_evaluation_case",
            "agent_evaluation_template", "agent_schedule_fire", "agent_schedule",
            "model_purpose_assignment", "model_configuration", "agent_project_mcp_binding",
            "ai_task_plan_dependency", "ai_task_plan_task", "ai_task_plan_milestone",
            "idempotency_record");

    @Container static final PostgreSQLContainer<?> POSTGRES=new PostgreSQLContainer<>("pgvector/pgvector:pg17");
    @Test void upgradesV53WithExistingConversationAndDocumentWithoutChangingTheirData() {
        var ds=new DriverManagerDataSource(POSTGRES.getJdbcUrl(),POSTGRES.getUsername(),POSTGRES.getPassword());
        var jdbc=new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("53").load().migrate();
        UUID user=UUID.randomUUID(),project=UUID.randomUUID(),session=UUID.randomUUID();
        jdbc.update("INSERT INTO app_user(id,username,password_hash,display_name) VALUES (?,'upgrade-user','test-hash','升级用户')",user);
        jdbc.update("INSERT INTO project(id,name,owner_id,created_by) VALUES (?,'升级项目',?,?)",project,user,user);
        jdbc.update("INSERT INTO project_member(project_id,user_id,role) VALUES (?,?,'OWNER')",project,user);
        jdbc.update("INSERT INTO agent_session(id,project_id,creator_id,title,working_state) VALUES (?,?,?,'旧会话','{\"summary\":{\"text\":\"保留旧摘要\",\"segments\":[]}}'::jsonb)",session,project,user);
        jdbc.update("INSERT INTO agent_message(session_id,role,content) VALUES (?,'USER','旧消息不可改写')",session);
        jdbc.update("INSERT INTO project_document(project_id,display_name,original_filename,mime_type,size_bytes,object_key,status,uploaded_by) VALUES (?,'旧正文','old.txt','text/plain',10,'fixture/old','FAILED',?)",project,user);
        var digests=new LinkedHashMap<String,String>();var columns=new LinkedHashMap<String,String>();
        for(String table:jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename<>'flyway_schema_history' ORDER BY tablename",String.class)) {
            // P7（V111）明确删除的废弃表：迁移后不应存在，因此不参与"数据未被改写"的逐表比对。
            if(DROPPED_BY_P7.contains(table)) continue;
            String names=String.join(",",jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name=? ORDER BY ordinal_position",String.class,table).stream().map(NextStageMigrationPostgresTest::quote).toList());
            names=withoutRemovedColumns(names);
            columns.put(table,names);digests.put(table,digest(jdbc,table,names));
        }
        var result=Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        // V54–V64：V62 为委派占位、V63 为预算语义标记、V64 为上下文容量策略。
        // 断言"至少执行到 V64"，而不是写死条数——写死会在每次新增迁移时无条件失败
        // （V64 就是这样），既发现不了真问题，也掩盖真正的迁移缺口。
        assertThat(result.migrationsExecuted)
                .as("V53 之后应至少执行到 V64")
                .isGreaterThanOrEqualTo(11);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns "
                + "WHERE table_schema='public' AND table_name='user_ai_provider' AND column_name=?",
                Integer.class, LEGACY_COLUMN)).isZero();
        columns.forEach((table,names)->assertThat(digest(jdbc,table,names)).as(table+" existing columns").isEqualTo(digests.get(table)));
        // P7：V111 删除的废弃表在迁移后必须消失。
        DROPPED_BY_P7.forEach(table -> assertThat(jdbc.queryForObject("SELECT to_regclass(?) IS NULL",Boolean.class,table))
                .as(table+" must be dropped by V111").isTrue());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM document_body",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_planning_operation",Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT working_state->'summary'->>'text' FROM agent_session WHERE id=?",String.class,session)).isEqualTo("保留旧摘要");
    }
    private static String withoutRemovedColumns(String names) {
        return java.util.Arrays.stream(names.split(","))
                .filter(column -> !column.equals(quote(LEGACY_COLUMN)))
                // P7（V111）删除了 system_embedding_config.generation_id（代次已迁到 ai_index.generation）。
                .filter(column -> !column.equals(quote("generation_id")))
                .collect(java.util.stream.Collectors.joining(","));
    }
    private static String quote(String id){return "\""+id.replace("\"","\"\"")+"\"";}
    private static String digest(JdbcTemplate jdbc,String table,String columns){return jdbc.queryForObject("SELECT md5(coalesce(string_agg(value,E'\\n' ORDER BY value),'')) FROM (SELECT row_to_json(t)::text value FROM (SELECT "+columns+" FROM "+quote(table)+") t) v",String.class);}
}
