package com.shitulelv.aicollab.collaboration.application.service;

import com.shitulelv.aicollab.collaboration.infrastructure.redis.SlidingWindowRateLimiter;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 协作能力限流（按「用户 + 用途」维度，Lua 滑动窗口）。
 *
 * <h3>两级判定</h3>
 * <ol>
 *   <li>Redis 可用：Lua 滑动窗口精确计数（跨实例共享窗口）。</li>
 *   <li>Redis 不可用：降级为**进程内滑动窗口**，保留同实例内的保护能力。
 *       完全放行会让刷模型费用无上界，所以不用 fail-open 裸放行。</li>
 * </ol>
 *
 * <p>两级窗口的算法一致（时间戳队列 + 滑动裁剪），只是作用域不同：
 * Redis 级跨实例共享，进程级只覆盖单实例。</p>
 */
@Service
public class CollaborationRateLimiter {

    /** 用途常量。 */
    public static final String PURPOSE_FEED = "feed";
    public static final String PURPOSE_QA = "qa";
    public static final String PURPOSE_AGENT = "agent";
    public static final String PURPOSE_PLANNING = "planning";
    public static final String PURPOSE_KNOWLEDGE_QA = "KNOWLEDGE_QA";
    public static final String PURPOSE_AGENT_RUN = "AGENT_RUN";
    public static final String PURPOSE_TASK_PLAN = "TASK_PLAN";

    private static final long HOUR_MILLIS = 60L * 60L * 1_000L;

    private final SlidingWindowRateLimiter window;
    private final Map<String, Deque<Long>> localWindows = new ConcurrentHashMap<>();

    public CollaborationRateLimiter(SlidingWindowRateLimiter window) {
        this.window = window;
    }

    /**
     * 消耗一次配额；超限抛 429。
     *
     * @param purpose      用途
     * @param userId       用户
     * @param limit        窗口内最大次数
     * @param windowMillis 窗口长度
     */
    public void check(String purpose, UUID userId, int limit, long windowMillis) {
        SlidingWindowRateLimiter.Decision decision =
                window.consume(purpose, userId.toString(), limit, windowMillis);
        if (decision.redisAvailable()) {
            if (!decision.allowed()) {
                throw new BusinessException(ErrorCode.COLLABORATION_RATE_LIMITED);
            }
            return;
        }
        if (consumeLocal(purpose, userId, limit, windowMillis) > limit) {
            throw new BusinessException(ErrorCode.COLLABORATION_RATE_LIMITED);
        }
    }

    public void checkKnowledgeQa(UUID userId) {
        check(PURPOSE_KNOWLEDGE_QA, userId, 60, HOUR_MILLIS);
    }

    public void checkAgentRun(UUID userId) {
        check(PURPOSE_AGENT_RUN, userId, 30, 10L * 60L * 1_000L);
    }

    public void checkTaskPlan(UUID userId) {
        check(PURPOSE_TASK_PLAN, userId, 10, HOUR_MILLIS);
    }

    /**
     * 进程内滑动窗口：裁掉窗口外的请求，再计数。
     *
     * @return 当前窗口内的请求数
     */
    int consumeLocal(String purpose, UUID userId, int limit, long windowMillis) {
        String key = purpose + ":" + userId;
        Deque<Long> hits = localWindows.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        long now = System.currentTimeMillis();
        synchronized (hits) {
            while (!hits.isEmpty() && hits.peekFirst() <= now - windowMillis) {
                hits.pollFirst();
            }
            hits.addLast(now);
            while (hits.size() > limit + 1) {
                // 只保留到上限 +1：既能判定超限，又避免队列无限增长
                hits.pollFirst();
            }
            return hits.size();
        }
    }
}

