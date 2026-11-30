package com.shitulelv.aicollab.collaboration.infrastructure.mq;

/**
 * 项目事件事务消息的本地事务执行器。
 *
 * <p>事务监听器把本地事务的异常记在执行器上，发送侧据此区分两类失败：</p>
 * <ul>
 *   <li><b>本地事务失败</b>：业务写已回滚，半消息已丢弃 —— 异常按原语义透传调用方
 *       （例如版本冲突、参数校验失败），调用方看到的是原始错误码；</li>
 *   <li><b>发送失败</b>：本地事务<b>尚未执行</b>，业务写没有发生 —— 返回 false，
 *       调用方返回 503。</li>
 * </ul>
 *
 * <p>两者的区别是「业务写有没有落库」，必须区分清楚，否则会诱使用户重复提交。</p>
 */
public final class ProjectEventExecution {

    private final Runnable localTransaction;
    private RuntimeException error;

    public ProjectEventExecution(Runnable localTransaction) {
        this.localTransaction = localTransaction;
    }

    /** 执行本地事务。 */
    public void run() {
        localTransaction.run();
    }

    /** 记录本地事务抛出的异常。 */
    public void fail(RuntimeException exception) {
        this.error = exception;
    }

    /** 本地事务抛出的异常；null 表示没有失败。 */
    public RuntimeException error() {
        return error;
    }
}