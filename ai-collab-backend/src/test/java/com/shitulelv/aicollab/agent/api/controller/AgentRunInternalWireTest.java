package com.shitulelv.aicollab.agent.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 契约 §3.7 事件上报 wire 回归：Python 发送的字段名必须能被 Java record 反序列化。
 *
 * <p>历史缺陷：{@code DeltaWire} 组件名为 {@code finalFrame}，而线上字段是 {@code final}，
 * Jackson 因未知字段拒绝整批请求（400），导致事件与增量全部静默丢失。</p>
 */
class AgentRunInternalWireTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void deltaWireAcceptsContractFieldNameFinal() throws Exception {
        var request = json.readValue("""
                {"epoch":1,"workerId":"w1","events":[],
                 "deltas":[{"modelCallId":"mc1","revision":2,"text":"abc","final":true}]}
                """, AgentRunInternalController.EventsRequest.class);

        assertThat(request.deltas()).hasSize(1);
        assertThat(request.deltas().getFirst().isFinal()).isTrue();
        assertThat(request.deltas().getFirst().text()).isEqualTo("abc");
    }

    @Test
    void eventWireKeepsPayloadAsRawJson() throws Exception {
        var request = json.readValue("""
                {"epoch":0,"workerId":"w1",
                 "events":[{"seq":3,"type":"MODEL_STARTED","payload":{"modelCallId":"mc1"}}],
                 "deltas":[]}
                """, AgentRunInternalController.EventsRequest.class);

        assertThat(request.events()).hasSize(1);
        assertThat(request.events().getFirst().payload().path("modelCallId").asText())
                .isEqualTo("mc1");
    }
}
