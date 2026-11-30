package com.shitulelv.aicollab.collaboration;

import com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessenger;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 测试专用的项目事件门面：进程内直接执行本地事务。
 *
 * <p><b>只在测试 classpath 生效</b>（注册在 {@code src/test/resources/META-INF/spring/}），
 * 生产构建里不存在这个类：生产路径上事务消息发不出去时必须返回 503，
 * <b>不允许在进程内降级执行</b>（那会绕过「业务写 + 事件行同事务」的保证）。</p>
 *
 * <p>没有 broker 的集成测试仍然需要能创建任务 / 里程碑，因此测试环境用进程内门面
 * 执行本地事务；事务消息本身的语义（半消息、回查、幂等、重投）由
 * {@code ProjectEventMqIntegrationTest} 用真实 RocketMQ 覆盖。</p>
 */
@AutoConfiguration
@ConditionalOnMissingBean(ProjectEventMessenger.class)
public class InProcessProjectEventAutoConfiguration {

    @Bean
    ProjectEventMessenger inProcessProjectEventMessenger() {
        return new ProjectEventMessenger() {
            @Override
            public boolean tryPublish(com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage message,
                                      Runnable localTransaction) {
                localTransaction.run();
                return true;
            }

            @Override
            public boolean stage(com.shitulelv.aicollab.collaboration.application.port.ProjectEventMessage message) {
                return true;
            }

            @Override
            public boolean confirm(java.util.UUID eventId) {
                return true;
            }
        };
    }
}
