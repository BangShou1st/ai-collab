package com.shitulelv.aicollab.planning.infrastructure.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("planning")
public record PlanningModelProperties(
        @DefaultValue("6000") Integer maxOutputTokens,
        @DefaultValue("12") int maxSources,
        @DefaultValue("16000") int sourceCodepointBudget,
        @DefaultValue("0.55") double retrievalThreshold) {}
