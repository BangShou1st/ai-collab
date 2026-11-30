package com.shitulelv.aicollab.notification.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.shitulelv.aicollab.notification.infrastructure.entity.NotificationEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface NotificationMapper extends BaseMapper<NotificationEntity> {
    String SELECT_VIEW = """
            SELECT n.id,n.project_id,n.user_id,n.type,
              CASE WHEN n.entity_type='PROJECT_DOCUMENT' AND (
                EXISTS (SELECT 1 FROM connector_document_visibility v
                  WHERE v.project_id=n.project_id AND v.id=n.entity_id AND NOT v.readable)
                OR EXISTS (SELECT 1 FROM connector_deletion_journal j
                  WHERE j.project_id=n.project_id AND j.document_id=n.entity_id)
              ) THEN '文档通知' ELSE n.title END AS title,
              CASE WHEN n.entity_type='PROJECT_DOCUMENT' AND (
                EXISTS (SELECT 1 FROM connector_document_visibility v
                  WHERE v.project_id=n.project_id AND v.id=n.entity_id AND NOT v.readable)
                OR EXISTS (SELECT 1 FROM connector_deletion_journal j
                  WHERE j.project_id=n.project_id AND j.document_id=n.entity_id)
              ) THEN '关联文档已不可访问' ELSE n.content END AS content,
              n.entity_type,n.entity_id,n.is_read AS read,n.created_at,p.name AS project_name
            FROM notification n
            JOIN project p ON p.id = n.project_id
            """;

    @Select(SELECT_VIEW + """
            WHERE n.user_id = #{userId}
            ORDER BY n.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<NotificationEntity> listByUser(
            @Param("userId") UUID userId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    /**
     * 批量插入项目事件驱动的通知行（P6）。
     *
     * <p>{@code ON CONFLICT (user_id, source_event_id) DO NOTHING} 让重复投递天然幂等：
     * 唯一约束挡住重复行，插入返回 0 表示这一批全都已存在。</p>
     */
    @Insert("""
            <script>
            INSERT INTO notification(id, project_id, user_id, type, title, content, entity_type, entity_id,
                                     is_read, created_at, source_event_id, dedupe_key)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{row.id}, #{row.projectId}, #{row.userId}, #{row.type}, #{row.title}, #{row.content},
               #{row.entityType}, #{row.entityId}, false, #{row.createdAt}, #{row.sourceEventId},
               #{row.dedupeKey})
            </foreach>
            ON CONFLICT (user_id, source_event_id) WHERE source_event_id IS NOT NULL DO NOTHING
            </script>
            """)
    int insertEventRows(@Param("rows") List<EventNotificationRow> rows);

    /** 按 (项目, 用户) 统计未读通知（未读计数重建与回刷用）。 */
    @Select("""
            SELECT COUNT(*) FROM notification
            WHERE project_id = #{projectId} AND user_id = #{userId} AND is_read = false
            """)
    int countUnreadByProject(@Param("projectId") UUID projectId, @Param("userId") UUID userId);
    @Select("SELECT COUNT(*) FROM notification WHERE user_id = #{userId} AND is_read = false")
    int countUnread(@Param("userId") UUID userId);

    @Select(SELECT_VIEW + """
            WHERE n.user_id = #{userId} AND n.project_id = #{projectId}
            ORDER BY n.created_at DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<NotificationEntity> listByProject(
            @Param("userId") UUID userId,
            @Param("projectId") UUID projectId,
            @Param("limit") int limit,
            @Param("offset") int offset);

    @Update("UPDATE notification SET is_read = true WHERE user_id = #{userId} AND id = #{notificationId}")
    int markAsRead(@Param("userId") UUID userId, @Param("notificationId") UUID notificationId);

    @Update("UPDATE notification SET is_read = true WHERE user_id = #{userId} AND is_read = false")
    int markAllAsRead(@Param("userId") UUID userId);

    @Select(SELECT_VIEW + """
            WHERE n.user_id = #{userId} AND n.entity_type = #{entityType} AND n.entity_id = #{entityId}
            ORDER BY n.created_at DESC LIMIT 1
            """)
    Optional<NotificationEntity> findByEntity(
            @Param("userId") UUID userId,
            @Param("entityType") String entityType,
            @Param("entityId") UUID entityId);
}

