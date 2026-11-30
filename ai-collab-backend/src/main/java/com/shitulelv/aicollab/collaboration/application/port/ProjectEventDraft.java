package com.shitulelv.aicollab.collaboration.application.port;

import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;

import java.util.Map;
import java.util.UUID;

/**
 * 项目事件草稿（发布前的业务描述）。
 *
 * @param projectId  项目 ID
 * @param actorId    触发者；系统触发时为 null
 * @param eventType  事件类型
 * @param entityType 关联实体类型；null 时取事件类型的默认值
 * @param entityId   关联实体 ID
 * @param title      动态文案
 * @param detail     审计明细（短字段，不含正文、Prompt、Token、密钥）
 */
public record ProjectEventDraft(
        UUID projectId,
        UUID actorId,
        ProjectEventType eventType,
        String entityType,
        UUID entityId,
        String title,
        Map<String, Object> detail
) {
    public String resolvedEntityType() {
        return entityType != null ? entityType : eventType.defaultEntityType();
    }
}
