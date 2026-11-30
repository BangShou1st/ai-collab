package com.shitulelv.aicollab.collaboration.application.port;

import java.util.UUID;

/**
 * 项目事件消息门面（应用层端口；实现位于 {@code collaboration/infrastructure/mq}）。
 *
 * <p>只在 {@code project.event.mq.enabled=true}（env {@code MQ_ENABLED}，默认开启）时装配。
 * 运维紧急关闭 MQ 时不存在实现：写接口返回 503，**不在进程内降级执行**。</p>
 */
public interface ProjectEventMessenger {

    /**
     * 发送事务消息：先发半消息，{@code localTransaction}（本地事务）在 MQ 事务监听器内执行，
     * 本地事务提交后消息才对消费者可见；应用崩溃时由 broker 回查（以 {@code audit_log}
     * 中是否存在该 {@code eventId} 为事实源）决定提交还是回滚。
     *
     * @return true  = 本地事务已提交；消息可能已确认投递，也可能因 broker 确认未知
     *                 交由回查裁决，调用方按已受理处理；
     *         false = 半消息发送失败（如 broker 不可用），本地事务尚未执行，
     *                 调用方返回 503，不得在进程内补写。
     * @throws RuntimeException 本地事务抛出的业务/未预期异常（半消息已回滚，
     *                          调用方按原异常语义处理）
     */
    boolean tryPublish(ProjectEventMessage message, Runnable localTransaction);

    /**
     * 在<b>调用方已开启的事务</b>里发布项目事件。
     *
     * <p>适用场景：审批入口自身必须持有业务事务（审批行、账本、派发与业务写同事务），
     * 不能把业务写交给 MQ 回调线程。此方法只发送半消息并登记回查事实，
     * <b>不</b>执行本地事务；调用方在事务提交后必须调用 {@link #confirm(UUID)} 确认，
     * 让半消息对消费者可见。</p>
     *
     * <p>发送失败返回 false，调用方应回滚当前事务并返回 503；此时业务写没有落库。</p>
     *
     * @param message 事件消息（eventId 已确定）
     * @return true = 半消息已发送、等待调用方事务提交后确认
     */
    default boolean stage(ProjectEventMessage message) {
        throw new UnsupportedOperationException("该消息门面不支持显式事务提交");
    }

    /**
     * 提交后确认半消息。仅 {@link #stage(ProjectEventMessage)} 发送的半消息需要调用；
     * 实现必须幂等（重复确认返回 true）。
     *
     * @return true = 已确认提交（或此前已确认）；false = 确认失败，需依赖 broker 回查
     */
    default boolean confirm(UUID eventId) {
        throw new UnsupportedOperationException("该消息门面不支持显式事务提交");
    }

    /**
     * 调用方事务回滚时清理本地登记。半消息由 Broker 回查裁决为回滚；
     * 实现必须是幂等的。
     */
    default void abort(UUID eventId) {
        // 默认无事可做
    }

    /**
     * 是否支持「先发半消息、调用方事务提交后再确认」。
     *
     * <p>真实 RocketMQ 门面返回 true；进程内测试门面返回 false，
     * 发布入口据此回退到同步执行本地事务。</p>
     */
    default boolean supportsStagedTransaction() {
        return false;
    }
}
