package com.shitulelv.aicollab.common.ai.prompt;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * PromptCatalog 装配：固定使用 classpath 内置包，不发起任何外呼。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PromptRegistryProperties.class)
public class PromptCatalogConfiguration {

    @Bean
    public PromptCatalog promptCatalog(PromptRegistryProperties properties,
                                       ObjectProvider<MeterRegistry> meterRegistryProvider) {
        MeterRegistry meterRegistry = meterRegistryProvider.getIfAvailable(() -> Metrics.globalRegistry);
        return new BundledPromptCatalog(BundledPromptCatalog.class.getClassLoader(), meterRegistry);
    }
}
