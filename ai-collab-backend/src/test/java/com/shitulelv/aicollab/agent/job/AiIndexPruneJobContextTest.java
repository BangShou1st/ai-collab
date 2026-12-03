package com.shitulelv.aicollab.agent.job;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** {@link AiIndexPruneJob} 默认常开装配切片（mock Redisson，不连 Redis）。 */
class AiIndexPruneJobContextTest {

    private final AiIndexPruneService pruneService = mock(AiIndexPruneService.class);
    private final RedissonClient redisson = mock(RedissonClient.class);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(AiIndexPruneService.class, () -> pruneService)
            .withBean(RedissonClient.class, () -> redisson)
            .withUserConfiguration(AiJobConfiguration.class, AiIndexPruneJob.class);

    @Test
    void contextCreatesPruneJobByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AiIndexPruneJob.class);
        });
    }

    @Test
    void removedFlagCannotDisablePruneJob() {
        runner.withPropertyValues("memory.job.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AiIndexPruneJob.class);
        });
    }
}
