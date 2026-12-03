package com.shitulelv.aicollab.agent.api.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

public record SubmitAgentMessageRequest(
        @NotBlank @Size(max = 4000) String content,
        @Size(max = 80) String skillCode,
        @Valid AgentPageContextRequest pageContext,
        @Size(max = 64) String pausedRunId,
        @Size(max = 20) List<@NotNull UUID> focusedDocumentIds,
        @NotNull UUID modelConfigId) {

    public SubmitAgentMessageRequest(String content, String skillCode,
            AgentPageContextRequest pageContext, String pausedRunId) {
        this(content, skillCode, pageContext, pausedRunId, List.of(), null);
    }

    public SubmitAgentMessageRequest(String content, String skillCode,
            AgentPageContextRequest pageContext, String pausedRunId,
            List<@NotNull UUID> focusedDocumentIds) {
        this(content, skillCode, pageContext, pausedRunId, focusedDocumentIds, null);
    }
}
