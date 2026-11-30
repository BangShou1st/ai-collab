package com.shitulelv.aicollab.collaboration.infrastructure.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.UUID;

/**
 * 项目事件表访问（{@code project_event}）。
 *
 * <p>{@code id} 与 {@code audit_log.id} 同值，是事务回查的事实源之一；
 * {@code occurred_at_millis} 是 Feed 的 score 与未读水位比较用的单调时间轴。</p>
 */
@Mapper
public interface ProjectEventMapper {

    @Insert("""
            INSERT INTO project_event(id, project_id, actor_id, event_type, entity_type, entity_id,
                                     title, payload, occurred_at_millis)
            VALUES (#{id}, #{projectId}, #{actorId}, #{eventType}, #{entityType}, #{entityId},
                    #{title}, #{payload}::jsonb, #{occurredAtMillis})
            """)
    int insert(
            @Param("id") UUID id,
            @Param("projectId") UUID projectId,
            @Param("actorId") UUID actorId,
            @Param("eventType") String eventType,
            @Param("entityType") String entityType,
            @Param("entityId") UUID entityId,
            @Param("title") String title,
            @Param("payload") String payload,
            @Param("occurredAtMillis") long occurredAtMillis);

    /** 按发生时间倒序取最近事件（Feed 重建用）。 */
    @Select("""
            SELECT id, project_id AS "projectId", actor_id AS "actorId", event_type AS "eventType",
                   entity_type AS "entityType", entity_id AS "entityId", title,
                   payload::text AS "payloadJson", occurred_at_millis AS "occurredAtMillis"
            FROM project_event
            WHERE project_id = #{projectId}
            ORDER BY occurred_at_millis DESC, id DESC
            LIMIT #{limit}
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = UUID.class),
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "actorId", javaType = UUID.class),
            @Arg(column = "eventType", javaType = String.class),
            @Arg(column = "entityType", javaType = String.class),
            @Arg(column = "entityId", javaType = UUID.class),
            @Arg(column = "title", javaType = String.class),
            @Arg(column = "payloadJson", javaType = String.class),
            @Arg(column = "occurredAtMillis", javaType = long.class)
    })
    List<ProjectEventRow> listRecent(
            @Param("projectId") UUID projectId,
            @Param("limit") int limit);

    /** 取发生时间严格大于给定水位的事件（对账补投用）。 */
    @Select("""
            SELECT id, project_id AS "projectId", actor_id AS "actorId", event_type AS "eventType",
                   entity_type AS "entityType", entity_id AS "entityId", title,
                   payload::text AS "payloadJson", occurred_at_millis AS "occurredAtMillis"
            FROM project_event
            WHERE project_id = #{projectId} AND occurred_at_millis > #{afterMillis}
            ORDER BY occurred_at_millis ASC, id ASC
            LIMIT #{limit}
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = UUID.class),
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "actorId", javaType = UUID.class),
            @Arg(column = "eventType", javaType = String.class),
            @Arg(column = "entityType", javaType = String.class),
            @Arg(column = "entityId", javaType = UUID.class),
            @Arg(column = "title", javaType = String.class),
            @Arg(column = "payloadJson", javaType = String.class),
            @Arg(column = "occurredAtMillis", javaType = long.class)
    })
    List<ProjectEventRow> listAfter(
            @Param("projectId") UUID projectId,
            @Param("afterMillis") long afterMillis,
            @Param("limit") int limit);

    /**
     * 事务回查的事实源：按事件 ID 判断事件行是否已提交。
     *
     * <p>事件行与业务写、审计行在<b>同一个事务</b>里提交，因此「事件行存在」
     * 即代表整笔本地事务已提交。</p>
     */
    @Select("SELECT count(*) FROM project_event WHERE id = #{id}")
    long existsById(@Param("id") UUID id);

    /** 按事件 ID 批量取事件（Feed 渲染用）。 */
    @Select("""
            <script>
            SELECT id, project_id AS "projectId", actor_id AS "actorId", event_type AS "eventType",
                   entity_type AS "entityType", entity_id AS "entityId", title,
                   payload::text AS "payloadJson", occurred_at_millis AS "occurredAtMillis"
            FROM project_event
            WHERE id IN
            <foreach item="item" collection="ids" open="(" separator="," close=")">#{item}</foreach>
            </script>
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = UUID.class),
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "actorId", javaType = UUID.class),
            @Arg(column = "eventType", javaType = String.class),
            @Arg(column = "entityType", javaType = String.class),
            @Arg(column = "entityId", javaType = UUID.class),
            @Arg(column = "title", javaType = String.class),
            @Arg(column = "payloadJson", javaType = String.class),
            @Arg(column = "occurredAtMillis", javaType = long.class)
    })
    List<ProjectEventRow> listByIds(@Param("ids") List<UUID> ids);

    /**
     * 取严格早于游标 {@code (score, member)} 的事件（Redis 不可用时的数据库降级路径）。
     *
     * <p>用行比较 {@code (occurred_at_millis, id) < (score, member)} 保证与 Redis 端
     * 「(score, member) 严格降序」的语义一致，同毫秒事件不会漏读或重读。</p>
     */
    @Select("""
            SELECT id, project_id AS "projectId", actor_id AS "actorId", event_type AS "eventType",
                   entity_type AS "entityType", entity_id AS "entityId", title,
                   payload::text AS "payloadJson", occurred_at_millis AS "occurredAtMillis"
            FROM project_event
            WHERE project_id = #{projectId}
              AND (occurred_at_millis, id) < (#{score}, #{member}::uuid)
            ORDER BY occurred_at_millis DESC, id DESC
            LIMIT #{limit}
            """)
    @ConstructorArgs({
            @Arg(column = "id", javaType = UUID.class),
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "actorId", javaType = UUID.class),
            @Arg(column = "eventType", javaType = String.class),
            @Arg(column = "entityType", javaType = String.class),
            @Arg(column = "entityId", javaType = UUID.class),
            @Arg(column = "title", javaType = String.class),
            @Arg(column = "payloadJson", javaType = String.class),
            @Arg(column = "occurredAtMillis", javaType = long.class)
    })
    List<ProjectEventRow> listBefore(
            @Param("projectId") UUID projectId,
            @Param("score") long score,
            @Param("member") UUID member,
            @Param("limit") int limit);

    /** 列出有事件的项目（对账任务用）。 */
    @Select("""
            SELECT DISTINCT project_id
            FROM project_event
            ORDER BY project_id
            LIMIT #{limit}
            """)
    List<UUID> listEventProjects(@Param("limit") int limit);
}


