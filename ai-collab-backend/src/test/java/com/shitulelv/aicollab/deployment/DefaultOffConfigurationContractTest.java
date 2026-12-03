package com.shitulelv.aicollab.deployment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 冻结默认关闭/静态回退开关，防止可选开启能力被意外变成生产默认。 */
class DefaultOffConfigurationContractTest {

    private final String applicationYaml = readApplicationYaml();

    @Test
    void zombieAndOverDefensiveSwitchesStayDeleted() {
        assertThat(applicationYaml).contains("${AGENT_MCP_GATEWAY_ENABLED:false}");
        assertThat(applicationYaml)
                .doesNotContain("MEMORY_JOB_ENABLED")
                .doesNotContain("KNOWLEDGE_INDEX_JOBS_ENABLED")
                .doesNotContain("QUERY_PLAN_ENABLED")
                .doesNotContain("PROMPT_REGISTRY_ENABLED")
                .doesNotContain("PLANNING_ENABLED")
                .doesNotContain("AGENT_SCHEDULING_ENABLED")
                .doesNotContain("AGENT_WORKER_CONCURRENCY")
                .doesNotContain("CHAT_ENABLED")
                .doesNotContain("EMBEDDING_ENABLED")
                .doesNotContain("agent.capabilities.");
    }

    @Test
    void documentMqDefaultsOnAndPlanningAgentMqStayDeleted() {
        assertThat(count("${MQ_ENABLED:false}")).isZero();
        // P6 起有两条 RocketMQ 链路（文档处理、项目事件），但仍共用**同一个**总开关
        // MQ_ENABLED；没有按功能拆分的 MQ 开关，两处引用都必须落在同一个变量上。
        assertThat(count("enabled: \"${MQ_ENABLED:true}\"")).isEqualTo(2);
        assertThat(count("${MQ_ENABLED:true}")).isEqualTo(2);
        assertThat(applicationYaml)
                .doesNotContain("PLANNING_MQ_ENABLED")
                .doesNotContain("AGENT_MQ_ENABLED")
                .doesNotContain("AGENT_MQ_FALLBACK_POLL_MS")
                .doesNotContain("ROCKETMQ_PLANNING_")
                .doesNotContain("ROCKETMQ_AGENT_RUN_");
    }

    @Test
    void removedModeSwitchesAndStaticTokenStayDeleted() {
        assertThat(applicationYaml)
                .doesNotContain("RERANK_MODE")
                .doesNotContain("DECIDE_MODE")
                .doesNotContain("PLANNING_DRAFT_MODE")
                .doesNotContain("INTERNAL_AI_TOKEN_MODE")
                .doesNotContain("RERANK_SERVICE_TOKEN")
                .doesNotContain("RERANK_MODEL_USER_ID");
    }

    @Test
    void ed25519PrivateKeyHasNoBuiltInDefault() {
        assertThat(applicationYaml).contains("private-key: \"${INTERNAL_AI_ED25519_PRIVATE_KEY:}\"");
        assertThat(applicationYaml).contains("kid: \"${INTERNAL_AI_ED25519_KID:k1}\"");
    }

    @Test
    void agentRuntimeHardCutoffDefaultsToEnabledOnlyByExplicitDesign() {
        assertThat(applicationYaml).contains("runtime-allowed: ${AGENT_RUNTIME_ALLOWED:true}");
    }

    private long count(String needle) {
        long found = 0;
        int from = 0;
        while ((from = applicationYaml.indexOf(needle, from)) >= 0) {
            found++;
            from += needle.length();
        }
        return found;
    }

    private static String readApplicationYaml() {
        try {
            return Files.readString(Path.of("src/main/resources/application.yml"));
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取 application.yml", failure);
        }
    }
}
