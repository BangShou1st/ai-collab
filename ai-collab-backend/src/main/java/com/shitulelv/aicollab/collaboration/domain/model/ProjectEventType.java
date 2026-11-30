package com.shitulelv.aicollab.collaboration.domain.model;

/**
 * 项目事件类型（P6）。
 *
 * <p>取值与 {@code project_event.event_type} 的 CHECK 约束一一对应；新增类型必须同步
 * {@code V110__p6_project_event_and_notification_source.sql} 的约束清单。</p>
 */
public enum ProjectEventType {
    TASK_CREATED("TASK"),
    TASK_UPDATED("TASK"),
    TASK_DELETED("TASK"),
    MILESTONE_CREATED("MILESTONE"),
    MILESTONE_UPDATED("MILESTONE"),
    MILESTONE_DELETED("MILESTONE"),
    MEMBER_JOINED("PROJECT_MEMBER");

    private final String defaultEntityType;

    ProjectEventType(String defaultEntityType) {
        this.defaultEntityType = defaultEntityType;
    }

    /** 事件默认关联的实体类型；调用方可显式覆盖。 */
    public String defaultEntityType() {
        return defaultEntityType;
    }
}
