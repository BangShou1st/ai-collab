package com.shitulelv.aicollab.infrastructure.ai.embedding;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P7（V111）删除了 {@code system_embedding_config.generation_id}，代次真值迁到
 * {@code ai_index.generation}。仓储不能再 SELECT 该列，否则真实环境读取配置会直接 500。
 */
@Testcontainers(disabledWithoutDocker = true)
class SystemEmbeddingConfigRepositoryPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    static JdbcTemplate jdbc;
    static SystemEmbeddingConfigRepository repository;

    @BeforeAll
    static void migrate() {
        var dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        repository = new SystemEmbeddingConfigRepository(jdbc);
    }

    @BeforeEach
    void clear() {
        jdbc.execute("TRUNCATE system_embedding_config");
    }

    @Test
    void readsActiveConfigAfterGenerationColumnWasDropped() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO system_embedding_config(id, provider, base_url, api_path,
                    encrypted_api_key, model_name, dimensions, batch_size, fingerprint, enabled)
                VALUES (?, 'OLLAMA', 'http://127.0.0.1:11434', '/v1/embeddings', NULL,
                    'qwen3-embedding:0.6b', 1024, 16, 'fp', TRUE)
                """, id);

        var active = repository.findActive();

        assertThat(active).isPresent();
        assertThat(active.orElseThrow().id()).isEqualTo(id);
        assertThat(active.orElseThrow().generationId()).isNull();
    }
}
