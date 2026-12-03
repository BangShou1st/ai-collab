package com.shitulelv.aicollab.agent.api.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/** 首条消息原子创建会话 + 用户消息 + 运行。标题缺省时从首句截取。 */
public record StartAgentSessionRequest(
        @NotBlank @Size(max = 4000) String content,
        @Size(max = 160) String title,
        @Size(max = 80) String skillCode,
        @Valid AgentPageContextRequest pageContext,
        @Size(max = 20) List<@NotNull UUID> focusedDocumentIds,
        @NotNull UUID modelConfigId) {

    public StartAgentSessionRequest(String content, String title, String skillCode,
            AgentPageContextRequest pageContext, List<@NotNull UUID> focusedDocumentIds) {
        this(content, title, skillCode, pageContext, focusedDocumentIds, null);
    }
}
