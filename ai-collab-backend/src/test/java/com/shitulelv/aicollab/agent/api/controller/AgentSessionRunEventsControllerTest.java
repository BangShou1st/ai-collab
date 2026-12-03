package com.shitulelv.aicollab.agent.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentRunService;
import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentSessionRunEventsControllerTest {

    @Test
    void exposesEventsGroupedByRunId() {
        UUID projectId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        Jwt jwt = mock(Jwt.class);
        when(jwt.getSubject()).thenReturn(userId.toString());
        AgentRunEventView event = new AgentRunEventView(UUID.randomUUID(), projectId, runId, 1,
                AgentEventType.RUN_CREATED, new ObjectMapper().createObjectNode().put("step", "start"),
                OffsetDateTime.parse("2026-12-02T08:00:00Z"));
        AgentRunService runs = mock(AgentRunService.class);
        when(runs.sessionRunEvents(projectId, sessionId, userId)).thenReturn(Map.of(runId, List.of(event)));

        var response = new AgentSessionController(runs).sessionRunEvents(projectId, sessionId, jwt);

        assertThat(response.data()).containsKey(runId);
        assertThat(response.data().get(runId)).singleElement().satisfies(mapped -> {
            assertThat(mapped.runId()).isEqualTo(runId);
            assertThat(mapped.sequence()).isEqualTo(1);
            assertThat(mapped.type()).isEqualTo("RUN_CREATED");
        });
        verify(runs).sessionRunEvents(projectId, sessionId, userId);
    }
}
