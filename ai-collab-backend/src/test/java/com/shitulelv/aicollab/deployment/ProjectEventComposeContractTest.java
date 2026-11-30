package com.shitulelv.aicollab.deployment;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P6：项目事件 topic / 消费组在全部部署编排中的一致性契约。
 *
 * <p>背景：staging 曾因新增的 {@code ROCKETMQ_PROJECT_EVENT_*} 多缩进两格，
 * 整个 compose 文件无法解析（{@code did not find expected key}）。这里直接读文件，
 * 锁死「local / staging / prod 都声明 topic + 三个消费组 + 各自 DLQ」，
 * 不需要启动容器。</p>
 */
class ProjectEventComposeContractTest {

    private static final List<String> COMPOSE_FILES = List.of(
            "compose.local.yml", "compose.staging.yml", "compose.prod.yml");

    @Test
    void everyDeploymentDeclaresProjectEventTopicAndConsumerGroups() throws IOException {
        for (String file : COMPOSE_FILES) {
            String yaml = readDeployFile(file);
            assertThat(yaml).as("%s 缺少 project-events topic", file)
                    .contains("ROCKETMQ_PROJECT_EVENT_TOPIC");
            assertThat(yaml).as("%s 缺少动态扇出消费组", file)
                    .contains("ROCKETMQ_PROJECT_EVENT_FEED_GROUP");
            assertThat(yaml).as("%s 缺少未读计数消费组", file)
                    .contains("ROCKETMQ_PROJECT_EVENT_UNREAD_GROUP");
            assertThat(yaml).as("%s 缺少通知消费组", file)
                    .contains("ROCKETMQ_PROJECT_EVENT_NOTIFICATION_GROUP");
            assertThat(yaml).as("%s 必须预建消费组 DLQ", file)
                    .contains("%DLQ%$$group");
            assertThat(yaml).as("%s 的 topic 初始化必须使用 project-events", file)
                    .contains("ROCKETMQ_PROJECT_EVENT_TOPIC:-project-events");
        }
    }

    @Test
    void baseComposeDeclaresProjectEventKeysOnlyOnce() throws IOException {
        String yaml = readDeployFile("docker-compose.yml");
        // 初始化任务里 1 处环境变量声明 + 1 处命令引用；重复声明会让后值静默覆盖前值。
        assertThat(countMappingKeys(yaml, "ROCKETMQ_PROJECT_EVENT_TOPIC")).isEqualTo(1);
        assertThat(countMappingKeys(yaml, "ROCKETMQ_PROJECT_EVENT_FEED_GROUP")).isEqualTo(1);
        assertThat(countMappingKeys(yaml, "ROCKETMQ_PROJECT_EVENT_UNREAD_GROUP")).isEqualTo(1);
        assertThat(countMappingKeys(yaml, "ROCKETMQ_PROJECT_EVENT_NOTIFICATION_GROUP")).isEqualTo(1);
    }

    @Test
    void projectEventKeysAreIndentedAsMappingEntries() throws IOException {
        for (String file : COMPOSE_FILES) {
            for (String line : readDeployFile(file).lines().toList()) {
                if (line.contains("ROCKETMQ_PROJECT_EVENT_") && line.contains("${")) {
                    int indent = line.indexOf("ROCKETMQ_PROJECT_EVENT_");
                    assertThat(indent)
                            .as("%s 中的 %s 缩进异常（YAML 映射项通常为 2/6 空格）",
                                    file, line.trim())
                            .isIn(2, 6);
                }
            }
        }
    }

    /** 只统计 YAML 映射键（行首 key），不把 ${...} 里的同名引用算作重复声明。 */
    private static int countMappingKeys(String yaml, String key) {
        return (int) yaml.lines()
                .map(String::trim)
                .filter(line -> line.startsWith(key + ":"))
                .count();
    }

    private static String readDeployFile(String name) throws IOException {
        Path repoRelative = Path.of("ai-collab-deploy").resolve(name);
        if (Files.isRegularFile(repoRelative)) {
            return Files.readString(repoRelative, StandardCharsets.UTF_8);
        }
        return Files.readString(Path.of("..", "ai-collab-deploy").resolve(name),
                StandardCharsets.UTF_8);
    }
}
