package com.shitulelv.aicollab.collaboration.infrastructure.mq;

import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage;
import org.apache.rocketmq.common.message.MessageExt;

import java.util.UUID;

/**
 * 项目事件消息的传输形态。
 *
 * <p>身份信息同时写入 RocketMQ 消息属性与 JSON 正文：消费与回查优先读属性
 * （免反序列化、可直接路由），正文保留完整结构便于排查。</p>
 */
public record ProjectEventMqMessage(
        UUID eventId,
        UUID projectId,
        UUID actorId,
        String eventType,
        String entityType,
        UUID entityId,
        String title,
        long occurredAtMillis) {

    public static final String PROP_EVENT_ID = "eventId";
    public static final String PROP_PROJECT_ID = "projectId";
    public static final String PROP_ACTOR_ID = "actorId";
    public static final String PROP_EVENT_TYPE = "eventType";
    public static final String PROP_ENTITY_TYPE = "entityType";
    public static final String PROP_ENTITY_ID = "entityId";

    public static ProjectEventMqMessage from(ProjectEventMessage message) {
        return new ProjectEventMqMessage(
                message.eventId(),
                message.projectId(),
                message.actorId(),
                message.eventType(),
                message.entityType(),
                message.entityId(),
                message.title(),
                message.occurredAtMillis());
    }

    public ProjectEventMessage toPort() {
        return new ProjectEventMessage(eventId, projectId, actorId, eventType, entityType, entityId,
                title, occurredAtMillis);
    }

    /** 从 RocketMQ 消息属性恢复身份信息；属性缺失或非法视为不可消费。 */
    public static ProjectEventMqMessage fromProperties(MessageExt message) {
        String eventId = message.getUserProperty(PROP_EVENT_ID);
        String projectId = message.getUserProperty(PROP_PROJECT_ID);
        String eventType = message.getUserProperty(PROP_EVENT_TYPE);
        if (eventId == null || projectId == null || eventType == null) {
            throw new IllegalArgumentException(
                    "项目事件消息缺少身份属性，messageId=" + message.getMsgId());
        }
        String actorId = message.getUserProperty(PROP_ACTOR_ID);
        String entityType = message.getUserProperty(PROP_ENTITY_TYPE);
        String entityId = message.getUserProperty(PROP_ENTITY_ID);
        return new ProjectEventMqMessage(
                UUID.fromString(eventId),
                UUID.fromString(projectId),
                actorId == null || actorId.isBlank() ? null : UUID.fromString(actorId),
                eventType,
                entityType,
                entityId == null || entityId.isBlank() ? null : UUID.fromString(entityId),
                message.getUserProperty("title"),
                message.getUserProperty("occurredAtMillis") == null
                        ? message.getBornTimestamp()
                        : Long.parseLong(message.getUserProperty("occurredAtMillis")));
    }
}
