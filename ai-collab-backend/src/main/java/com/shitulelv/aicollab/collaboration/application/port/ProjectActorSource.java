package com.shitulelv.aicollab.collaboration.application.port;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * 项目事件 actorSource 的可信进程内标记。
 *
 * <p>仅由 {@code AgentApprovalService.approve} 在真正执行业务写之前设置；任务/里程碑
 * 服务读取后写入事件 detail。ThreadLocal 只承载固定枚举字符串，不会跨请求或线程复用。</p>
 */
public final class ProjectActorSource {

    public static final String AGENT_APPROVED = "AGENT_APPROVED";
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private ProjectActorSource() {
    }

    public static <T> T with(String source, Callable<T> action) {
        String previous = CURRENT.get();
        CURRENT.set(source);
        try {
            return action.call();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static String current() {
        return CURRENT.get();
    }

    public static Map<String, Object> decorate(Map<String, Object> detail) {
        String source = current();
        if (source == null) {
            return detail == null ? Map.of() : detail;
        }
        Map<String, Object> enriched = new LinkedHashMap<>();
        if (detail != null) enriched.putAll(detail);
        enriched.put("actorSource", source);
        return enriched;
    }
}
