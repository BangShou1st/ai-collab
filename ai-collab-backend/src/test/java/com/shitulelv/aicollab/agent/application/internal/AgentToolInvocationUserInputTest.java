package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentToolInvocationUserInputTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void structuredQuestionsAreJoinedForWaitingState() throws Exception {
        var arguments = json.readTree("""
                {"questions":["下周上线包含哪些模块？","截止日期是什么时候？"],"targetReference":"上线"}
                """);

        assertThat(AgentToolInvocationService.extractUserQuestions(arguments))
                .isEqualTo("下周上线包含哪些模块？\n截止日期是什么时候？");
    }

    @Test
    void legacySingularQuestionRemainsAccepted() throws Exception {
        var arguments = json.readTree("{\"question\":\"负责人是谁？\"}");

        assertThat(AgentToolInvocationService.extractUserQuestions(arguments))
                .isEqualTo("负责人是谁？");
    }
}
