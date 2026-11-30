package com.shitulelv.aicollab.collaboration.infrastructure.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.UUID;

/**
 * 未读计数持久层（{@code project_unread_counter} + {@code project_unread_event}）。
 *
 * <p>未读计数的唯一事实源是 {@code project_unread_counter}；Redis 里的 Hash 只是它的缓存。
 * 计数只增不减地由「幂等标记表 + 条件更新」驱动，保证重复投递不会重复计数。</p>
 */
@Mapper
public interface ProjectUnreadMapper {

    /** 确保计数行存在（并发下靠唯一主键收敛）。 */
    @Insert("""
            INSERT INTO project_unread_counter(project_id, user_id, unread_count, version, watermark_millis, updated_at)
            VALUES (#{projectId}, #{userId}, 0, 0, 0, now())
            ON CONFLICT (project_id, user_id) DO NOTHING
            """)
    int ensureCounter(@Param("projectId") UUID projectId, @Param("userId") UUID userId);

    /** 锁定计数行并读出当前状态（事务内串行化同一 (项目, 用户) 的计数变更）。 */
    @Select("""
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            WHERE project_id = #{projectId} AND user_id = #{userId}
            FOR UPDATE
            """)
    @ConstructorArgs({
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "userId", javaType = UUID.class),
            @Arg(column = "unreadCount", javaType = int.class),
            @Arg(column = "version", javaType = long.class),
            @Arg(column = "watermarkMillis", javaType = long.class)
    })
    UnreadCounterRow lockCounter(
            @Param("projectId") UUID projectId,
            @Param("userId") UUID userId);

    /**
     * 写入「已计未读」幂等标记；返回 1 表示本次是首次计数（重复投递返回 0）。
     */
    @Insert("""
            INSERT INTO project_unread_event(event_id, project_id, user_id, occurred_at_millis)
            VALUES (#{eventId}, #{projectId}, #{userId}, #{occurredAtMillis})
            ON CONFLICT (event_id, user_id) DO NOTHING
            """)
    int markEventCounted(
            @Param("eventId") UUID eventId,
            @Param("projectId") UUID projectId,
            @Param("userId") UUID userId,
            @Param("occurredAtMillis") long occurredAtMillis);

    /**
     * 计数 +1。仅当事件发生时间晚于当前未读水位时才计数（读时清零之后到达的旧事件不再计入）。
     */
    @Update("""
            UPDATE project_unread_counter
               SET unread_count = unread_count + 1, version = version + 1, updated_at = now()
             WHERE project_id = #{projectId} AND user_id = #{userId} AND watermark_millis < #{occurredAtMillis}
            """)
    int bumpCounter(
            @Param("projectId") UUID projectId,
            @Param("userId") UUID userId,
            @Param("occurredAtMillis") long occurredAtMillis);

    /** 读时清零：计数归零、水位前移到当前时刻、版本号 +1（供 Redis 侧 CAS 覆盖）。 */
    @Update("""
            UPDATE project_unread_counter
               SET unread_count = 0, version = version + 1, watermark_millis = #{watermarkMillis}, updated_at = now()
             WHERE project_id = #{projectId} AND user_id = #{userId}
            """)
    int clearCounter(
            @Param("projectId") UUID projectId,
            @Param("userId") UUID userId,
            @Param("watermarkMillis") long watermarkMillis);

    /** 读计数行（不含锁）。 */
    @Select("""
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            WHERE project_id = #{projectId} AND user_id = #{userId}
            """)
    @ConstructorArgs({
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "userId", javaType = UUID.class),
            @Arg(column = "unreadCount", javaType = int.class),
            @Arg(column = "version", javaType = long.class),
            @Arg(column = "watermarkMillis", javaType = long.class)
    })
    UnreadCounterRow findCounter(@Param("projectId") UUID projectId, @Param("userId") UUID userId);

    /** 批量确保计数行存在。 */
    @Insert("""
            <script>
            INSERT INTO project_unread_counter(project_id, user_id, unread_count, version, watermark_millis, updated_at)
            VALUES
            <foreach collection="userIds" item="userId" separator=",">
              (#{projectId}, #{userId}, 0, 0, 0, now())
            </foreach>
            ON CONFLICT (project_id, user_id) DO NOTHING
            </script>
            """)
    int ensureCounters(@Param("projectId") UUID projectId, @Param("userIds") List<UUID> userIds);

    /**
     * 批量锁定计数行（{@code SELECT ... FOR UPDATE}）。
     *
     * <p>按 {@code user_id} 排序加锁，保证多线程/多事件处理时的加锁顺序一致，避免死锁。</p>
     */
    @Select("""
            <script>
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            WHERE project_id = #{projectId} AND user_id IN
            <foreach collection="userIds" item="userId" open="(" separator="," close=")">#{userId}</foreach>
            ORDER BY user_id
            FOR UPDATE
            </script>
            """)
    List<UnreadCounterRow> lockCounters(
            @Param("projectId") UUID projectId,
            @Param("userIds") List<UUID> userIds);

    /**
     * 批量写入「已计未读」幂等标记；返回本次<b>首次</b>计数的成员 ID。
     *
     * <p>唯一约束 {@code (event_id, user_id)} 挡住重复投递导致的重复计数。</p>
     */
    @Select("""
            <script>
            INSERT INTO project_unread_event(event_id, project_id, user_id, occurred_at_millis)
            VALUES
            <foreach collection="userIds" item="userId" separator=",">
              (#{eventId}, #{projectId}, #{userId}, #{occurredAtMillis})
            </foreach>
            ON CONFLICT (event_id, user_id) DO NOTHING
            RETURNING user_id
            </script>
            """)
    List<UUID> markEventsCounted(
            @Param("eventId") UUID eventId,
            @Param("projectId") UUID projectId,
            @Param("userIds") List<UUID> userIds,
            @Param("occurredAtMillis") long occurredAtMillis);

    /** 批量计数 +1（仅对首次计数且晚于未读水位的成员）。 */
    @Update("""
            <script>
            UPDATE project_unread_counter
               SET unread_count = unread_count + 1, version = version + 1, updated_at = now()
             WHERE project_id = #{projectId} AND user_id IN
             <foreach collection="userIds" item="userId" open="(" separator="," close=")">#{userId}</foreach>
            </script>
            """)
    int bumpCounters(
            @Param("projectId") UUID projectId, @Param("userIds") List<UUID> userIds);

    /** 批量读计数行（含版本号）。 */
    @Select("""
            <script>
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            WHERE project_id = #{projectId} AND user_id IN
            <foreach collection="userIds" item="userId" open="(" separator="," close=")">#{userId}</foreach>
            </script>
            """)
    List<UnreadCounterRow> readCounters(
            @Param("projectId") UUID projectId,
            @Param("userIds") List<UUID> userIds);

    /** 列出全部计数行（回刷 / Redis 数据重建用）。 */
    @Select("""
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            ORDER BY project_id, user_id
            LIMIT #{limit}
            """)

    @ConstructorArgs({
            @Arg(column = "projectId", javaType = UUID.class),
            @Arg(column = "userId", javaType = UUID.class),
            @Arg(column = "unreadCount", javaType = int.class),
            @Arg(column = "version", javaType = long.class),
            @Arg(column = "watermarkMillis", javaType = long.class)
    })
    List<UnreadCounterRow> listAllCounters(@Param("limit") int limit);

    /** 列出某用户全部计数行（回刷 / 恢复用）。 */
    @Select("""
            SELECT project_id AS "projectId", user_id AS "userId",
                   unread_count AS "unreadCount", version, watermark_millis AS "watermarkMillis"
            FROM project_unread_counter
            WHERE user_id = #{userId}
            """)
    List<UnreadCounterRow> listByUser(@Param("userId") UUID userId);
}

