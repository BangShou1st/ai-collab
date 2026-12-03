package com.shitulelv.aicollab.infrastructure.ai.user;

import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class AiProviderConnectionRepository {

    private static final RowMapper<AiProviderConnection> MAPPER = (ResultSet rs, int row) ->
            new AiProviderConnection(
                    rs.getObject("id", UUID.class),
                    rs.getObject("owner_user_id", UUID.class),
                    AiProviderConnection.Scope.valueOf(rs.getString("scope")),
                    rs.getString("name"),
                    ModelProviderType.valueOf(rs.getString("provider_type")),
                    rs.getString("base_url"),
                    rs.getString("api_path"),
                    rs.getString("api_key_encrypted"),
                    rs.getBoolean("enabled"),
                    rs.getObject("created_at", OffsetDateTime.class),
                    rs.getObject("updated_at", OffsetDateTime.class));

    private static final String COLUMNS = """
            id, owner_user_id, scope, name, provider_type, base_url, api_path,
            api_key_encrypted, enabled, created_at, updated_at""";

    private final JdbcTemplate jdbc;

    public AiProviderConnectionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<AiProviderConnection> findAllByOwner(UUID ownerUserId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ai_provider_connection"
                        + " WHERE owner_user_id=? AND scope='PERSONAL'"
                        + " ORDER BY updated_at DESC, name",
                MAPPER, ownerUserId);
    }

    /** 管理员视图：自己的连接 + 所有已共享连接。 */
    public List<AiProviderConnection> findAllForAdmin(UUID adminUserId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ai_provider_connection"
                        + " WHERE owner_user_id=? OR scope='SHARED'"
                        + " OR id IN (SELECT connection_id FROM shared_ai_provider"
                        + "            WHERE connection_id IS NOT NULL)"
                        + " ORDER BY scope DESC, updated_at DESC, name",
                MAPPER, adminUserId);
    }

    public Optional<AiProviderConnection> findById(UUID id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ai_provider_connection WHERE id=?",
                MAPPER, id).stream().findFirst();
    }

    public Optional<AiProviderConnection> findByIdAndOwner(UUID id, UUID ownerUserId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM ai_provider_connection"
                        + " WHERE id=? AND owner_user_id=?",
                MAPPER, id, ownerUserId).stream().findFirst();
    }

    public AiProviderConnection save(AiProviderConnection value) {
        jdbc.update("""
                INSERT INTO ai_provider_connection(
                    id, owner_user_id, scope, name, provider_type, base_url, api_path,
                    api_key_encrypted, enabled, created_at, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (id) DO UPDATE SET
                    owner_user_id = EXCLUDED.owner_user_id,
                    scope = EXCLUDED.scope,
                    name = EXCLUDED.name,
                    provider_type = EXCLUDED.provider_type,
                    base_url = EXCLUDED.base_url,
                    api_path = EXCLUDED.api_path,
                    api_key_encrypted = EXCLUDED.api_key_encrypted,
                    enabled = EXCLUDED.enabled,
                    updated_at = EXCLUDED.updated_at
                """, value.id(), value.ownerUserId(), value.scope().name(), value.name(),
                value.providerType().name(), value.baseUrl(), value.apiPath(),
                value.encryptedApiKey(), value.enabled(), value.createdAt(), value.updatedAt());
        return findById(value.id()).orElseThrow();
    }

    /** 连接字段变更同步到其下模型行；请求参数变化推进每个模型的能力配置版本。 */
    public void syncChildren(AiProviderConnection value) {
        jdbc.update("""
                UPDATE user_ai_provider SET
                    provider_type=?,
                    base_url=?,
                    api_path=?,
                    encrypted_api_key=?,
                    capability_config_version=CASE WHEN
                        provider_type IS DISTINCT FROM ? OR base_url IS DISTINCT FROM ?
                        OR api_path IS DISTINCT FROM ? OR encrypted_api_key IS DISTINCT FROM ?
                        THEN capability_config_version + 1
                        ELSE capability_config_version END,
                    updated_at=CASE WHEN
                        provider_type IS DISTINCT FROM ? OR base_url IS DISTINCT FROM ?
                        OR api_path IS DISTINCT FROM ? OR encrypted_api_key IS DISTINCT FROM ?
                        THEN CURRENT_TIMESTAMP ELSE updated_at END
                WHERE connection_id=?
                """, value.providerType().name(), value.baseUrl(), value.apiPath(),
                value.encryptedApiKey(), value.providerType().name(), value.baseUrl(),
                value.apiPath(), value.encryptedApiKey(), value.providerType().name(),
                value.baseUrl(), value.apiPath(), value.encryptedApiKey(), value.id());
    }

    public List<UUID> deleteChildren(UUID connectionId) {
        return jdbc.query("DELETE FROM user_ai_provider WHERE connection_id=? RETURNING id",
                (rs, row) -> rs.getObject("id", UUID.class), connectionId);
    }

    public void delete(UUID id) {
        jdbc.update("DELETE FROM ai_provider_connection WHERE id=?", id);
    }

    /** 连接存在且启用；用于运行时显式模型可用性校验。 */
    public boolean isEnabled(UUID connectionId) {
        if (connectionId == null) return false;
        Boolean enabled = jdbc.queryForObject(
                "SELECT enabled FROM ai_provider_connection WHERE id=?",
                Boolean.class, connectionId);
        return Boolean.TRUE.equals(enabled);
    }

    public Optional<UUID> findConnectionIdByProviderId(UUID providerId) {
        return jdbc.query("SELECT connection_id FROM user_ai_provider WHERE id=?",
                (rs, row) -> rs.getObject(1, UUID.class), providerId).stream().findFirst();
    }

    public Optional<UUID> findConnectionIdBySharedProviderId(UUID sharedProviderId) {
        return jdbc.query("SELECT connection_id FROM shared_ai_provider WHERE id=?",
                (rs, row) -> rs.getObject(1, UUID.class), sharedProviderId).stream().findFirst();
    }

    public Optional<AiProviderConnection> findLegacyForProvider(UUID providerId) {
        return jdbc.query("""
                SELECT c.id, c.owner_user_id, c.scope, c.name, c.provider_type, c.base_url,
                       c.api_path, c.api_key_encrypted, c.enabled, c.created_at, c.updated_at
                FROM user_ai_provider p JOIN ai_provider_connection c ON c.id=p.connection_id
                WHERE p.id=?
                """, MAPPER, providerId).stream().findFirst();
    }
}
