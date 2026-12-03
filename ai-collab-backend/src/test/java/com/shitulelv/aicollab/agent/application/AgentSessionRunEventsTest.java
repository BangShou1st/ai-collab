package com.shitulelv.aicollab.agent.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.runtime.AgentEventService;
import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.application.view.AgentSessionView;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.domain.model.AgentScenarioRegistry;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentApprovalRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentSessionRunEventsTest {

    @Test
    void groupsAllSessionEventsAfterCheckingMembershipAndOwnership() {
        UUID projectId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID firstRunId = UUID.randomUUID();
        UUID secondRunId = UUID.randomUUID();
        var repository = mock(AgentRepository.class);
        var access = mock(ProjectAccessGuard.class);
        var visibility = mock(AgentHistoryVisibilityService.class);
        var events = List.of(
                event(projectId, firstRunId, 1),
                event(projectId, firstRunId, 2),
                event(projectId, secondRunId, 1));
        when(repository.findSessionOwned(projectId, sessionId, userId))
                .thenReturn(Optional.of(new AgentSessionView(
                        sessionId, projectId, userId, "会话", "ACTIVE", 0, null, null)));
        when(repository.listSessionRunEvents(projectId, sessionId)).thenReturn(events);

        var result = service(access, repository, visibility)
                .sessionRunEvents(projectId, sessionId, userId);

        assertThat(result.keySet()).containsExactly(firstRunId, secondRunId);
        assertThat(result.get(firstRunId)).containsExactly(events.get(0), events.get(1));
        assertThat(result.get(secondRunId)).containsExactly(events.get(2));
        verify(access).requireMember(projectId, userId);
        verify(repository).findSessionOwned(projectId, sessionId, userId);
        verify(visibility).requireSession(projectId, sessionId);
        verify(repository).listSessionRunEvents(projectId, sessionId);
    }

    @Test
    void rejectsSessionEventsWhenSessionIsNotOwned() {
        UUID projectId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        var repository = mock(AgentRepository.class);
        when(repository.findSessionOwned(projectId, sessionId, userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service(mock(ProjectAccessGuard.class), repository,
                mock(AgentHistoryVisibilityService.class)).sessionRunEvents(projectId, sessionId, userId))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AGENT_SESSION_NOT_FOUND));
    }

    private static AgentRunService service(
            ProjectAccessGuard access, AgentRepository repository, AgentHistoryVisibilityService visibility) {
        return new AgentRunService(access, repository, mock(AgentScenarioRegistry.class), new ObjectMapper(),
                mock(AgentEventService.class), mock(AgentEventRepository.class),
                mock(AgentApprovalRepository.class), visibility);
    }

    private static AgentRunEventView event(UUID projectId, UUID runId, long sequence) {
        return new AgentRunEventView(UUID.randomUUID(), projectId, runId, sequence,
                AgentEventType.RUN_CREATED, new ObjectMapper().createObjectNode().put("step", sequence),
                OffsetDateTime.parse("2026-12-02T08:00:00Z").plusSeconds(sequence));
    }
}
