package com.shitulelv.aicollab.planning.infrastructure.ai;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 规划模型配置的装配入口。
 *
 * <p>P7 起 Java 侧不再持有规划模型客户端（推理在 Python），这里只保留
 * {@link PlanningModelProperties} 的配置绑定：控制面仍需读取模型用途、输出上限等
 * 参数用于上下文组装与用量记账。P4 曾随 Java 推理链一起下线的
 * {@code TaskPlanRuntimeProperties} 不再注册。</p>
 */
@Configuration
@EnableConfigurationProperties({PlanningModelProperties.class})
public class PlanningModelConfiguration {}