package com.shitulelv.aicollab.agent.domain.model;

public enum AgentEventType {
    RUN_CREATED,
    CONTEXT_CAPTURED,
    SKILL_SELECTED,
    PLAN_CREATED,
    PLAN_UPDATED,
    MODEL_STARTED,
    MODEL_COMPLETED,
    TOOL_CALL_PROPOSED,
    TOOL_CALL_STARTED,
    TOOL_CALL_COMPLETED,
    TOOL_CALL_FAILED,
    APPROVAL_REQUESTED,
    APPROVAL_APPROVED,
    APPROVAL_REJECTED,
    APPROVAL_EXPIRED,
    APPROVAL_UPDATED,
    RESULT_VERIFIED,
    RUN_RETRY_SCHEDULED,
    RUN_PAUSE_REQUESTED,
    RUN_PAUSED,
    RUN_RESUMED,
    RUN_CANCELED,
    RUN_SUCCEEDED,
    RUN_FAILED,
    RUN_BUDGET_EXCEEDED,
    WAITING_FOR_USER_INPUT,
    /** 委派受理（P4：Python 图内 Send 子 Agent 启动时上报；V107 对齐事件表 CHECK）。 */
    DELEGATION_REQUESTED,
    /** 委派子运行成功收口的父事件（V82；载荷与 DELEGATION_COMPLETED step 一致）。 */
    DELEGATION_COMPLETED,
    /** 委派子运行失败/取消/预算超限收口的父事件（V82；P0 单点收口扩展）。 */
    DELEGATION_FAILED,
    /** H/T/L 软压缩完成（V112）：payload 只含 token 水位与摘要长度，不含正文。 */
    CONTEXT_COMPACTED
}
