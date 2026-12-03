package com.shitulelv.aicollab.system.domain.policy;

import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.system.domain.model.SystemConfig;

/**
 * 系统配置合法性与安全边界校验。
 */
public final class SystemConfigValidator {

    private SystemConfigValidator() {}

    public static void validate(
            String systemMaintenanceMessage,
            String defaultChatModel,
            String defaultAgentModel,
            double ragRetrievalThreshold,
            int ragMaxSources
    ) {
        if (systemMaintenanceMessage != null && systemMaintenanceMessage.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "系统维护通知信息长度不能超过 500 字符");
        }
        if (defaultChatModel != null && defaultChatModel.length() > 120) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "默认 Chat 模型名称长度不能超过 120 字符");
        }
        if (defaultAgentModel != null && defaultAgentModel.length() > 120) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "默认 Agent 模型名称长度不能超过 120 字符");
        }
        if (ragRetrievalThreshold < SystemConfig.MIN_RAG_THRESHOLD || ragRetrievalThreshold > SystemConfig.MAX_RAG_THRESHOLD) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "RAG 检索相似度阈值必须在 " + SystemConfig.MIN_RAG_THRESHOLD + " 到 " + SystemConfig.MAX_RAG_THRESHOLD + " 之间");
        }
        if (ragMaxSources < SystemConfig.MIN_RAG_SOURCES || ragMaxSources > SystemConfig.MAX_RAG_SOURCES) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "RAG 最大召回片段数量必须在 " + SystemConfig.MIN_RAG_SOURCES + " 到 " + SystemConfig.MAX_RAG_SOURCES + " 之间");
        }
    }
}
