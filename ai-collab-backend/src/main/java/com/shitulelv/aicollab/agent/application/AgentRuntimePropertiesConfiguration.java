package com.shitulelv.aicollab.agent.application;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Agent 运行时配置属性注册（P4：原 {@code AgentRuntimeConfiguration} 中推理装配部分
 * 随 Java 推理循环删除，属性类本身仍被控制面消费——上下文窗口解析、预算分级）。
 */
@Configuration
@EnableConfigurationProperties({
        com.shitulelv.aicollab.agent.application.runtime.AgentContextProperties.class,
        com.shitulelv.aicollab.agent.application.runtime.AgentBudgetProperties.class})
public class AgentRuntimePropertiesConfiguration {
}
