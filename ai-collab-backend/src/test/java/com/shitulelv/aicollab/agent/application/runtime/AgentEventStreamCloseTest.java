package com.shitulelv.aicollab.agent.application.runtime;

import com.shitulelv.aicollab.agent.domain.model.AgentRunStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 契约 §3.8 补发收口回归：终态 run 在游标追上最大序后必须关闭连接。
 *
 * <p>历史缺陷：客户端收到终态事件后按 `Last-Event-ID` 重连（已无新事件可补发）时，
 * 服务端既不发送也不关闭，连接一直挂到客户端超时；100 并发下形成真实连接泄漏
 * （E4 实测复现 83 条悬挂连接）。</p>
 */
class AgentEventStreamCloseTest {

    @Test
    void closesWhenTerminalAndCaughtUp() {
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.SUCCEEDED, 101, 101)).isTrue();
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.FAILED, 50, 50)).isTrue();
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.CANCELED, 7, 7)).isTrue();
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.BUDGET_EXCEEDED, 9, 9)).isTrue();
    }

    @Test
    void keepsConnectionWhileRunIsActive() {
        // 运行中即使游标已到最大序也不能关闭：后续还会有事件。
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.RUNNING, 10, 10)).isFalse();
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.WAITING_FOR_APPROVAL, 10, 10)).isFalse();
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.QUEUED, 0, 0)).isFalse();
    }

    @Test
    void keepsConnectionWhenTerminalButStillBehind() {
        // 终态但客户端还落后：必须继续补发，不能提前关闭。
        assertThat(AgentEventStreamService.shouldCloseTerminalStream(
                AgentRunStatus.SUCCEEDED, 99, 101)).isFalse();
    }
}
