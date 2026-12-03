package com.shitulelv.aicollab.common.ai.prompt;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Prompt 资产固定内置；历史远端开关已删除且不再产生外呼。 */
class PromptCatalogConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PromptCatalogConfiguration.class);

    @Test
    void alwaysUsesBundledCatalogWithoutOutboundRequest() throws Exception {
        try (PromptWorkerStub stub = new PromptWorkerStub(PromptPackFixtures.realPack())) {
            runner.withPropertyValues(
                            "prompt.registry.base-url=" + stub.baseUrl(),
                            "prompt.registry.refresh-interval=PT0S")
                    .run(context -> {
                        assertThat(context).hasNotFailed().hasSingleBean(PromptCatalog.class);
                        PromptCatalog catalog = context.getBean(PromptCatalog.class);
                        assertThat(catalog).isInstanceOf(BundledPromptCatalog.class);
                        assertThat(catalog.source()).isEqualTo("BUNDLED");
                        assertThat(catalog.require("scenario.delivery_readiness.instruction").version())
                                .isEqualTo("2026-11-11.1");
                    });
            assertThat(stub.manifestRequests()).isZero();
            assertThat(stub.documentRequests()).isZero();
        }
    }

    @Test
    void propertiesBindDocumentedDefaults() {
        runner.run(context -> {
            PromptRegistryProperties properties = context.getBean(PromptRegistryProperties.class);
            assertThat(properties.baseUrl()).isEqualTo("http://ai-worker:9100");
            assertThat(properties.refreshInterval()).isEqualTo(Duration.ofMinutes(5));
            assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(5));
        });
    }

    @Test
    void nonPositiveTimeoutsFallBackToDefaultsInsteadOfBlockingStartup() {
        runner.withPropertyValues(
                        "prompt.registry.connect-timeout=PT0S",
                        "prompt.registry.read-timeout=-PT1S")
                .run(context -> {
                    PromptRegistryProperties properties =
                            context.getBean(PromptRegistryProperties.class);
                    assertThat(properties.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(properties.readTimeout()).isEqualTo(Duration.ofSeconds(5));
                });
    }
}
