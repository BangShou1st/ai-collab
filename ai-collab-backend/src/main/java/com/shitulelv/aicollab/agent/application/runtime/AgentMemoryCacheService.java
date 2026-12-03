package com.shitulelv.aicollab.agent.application.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * L1 项目记忆目录的 Redis Cache Aside。
 *
 * <p>缓存键 {@code ai:memory:l1:{projectId}}，TTL 10 分钟。读取失败一律回源 PostgreSQL；
 * 失效在事务提交后执行，避免读线程在提交前把旧目录重新写回。</p>
 */
@Service
public class AgentMemoryCacheService {

    public static final String KEY_PREFIX = "ai:memory:l1:";
    public static final Duration TTL = Duration.ofMinutes(10);
    private static final Logger log = LoggerFactory.getLogger(AgentMemoryCacheService.class);

    private final ObjectProvider<StringRedisTemplate> redis;
    private final ObjectMapper json;

    public AgentMemoryCacheService(ObjectProvider<StringRedisTemplate> redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public Optional<String> read(UUID projectId) {
        try {
            StringRedisTemplate template = redis.getIfAvailable();
            return template == null
                    ? Optional.empty()
                    : Optional.ofNullable(template.opsForValue().get(key(projectId)));
        } catch (RuntimeException failure) {
            log.debug("L1 memory cache read degraded: projectId={}, error={}",
                    projectId, failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void write(UUID projectId, Object value) {
        try {
            StringRedisTemplate template = redis.getIfAvailable();
            if (template != null) {
                template.opsForValue().set(key(projectId), json.writeValueAsString(value), TTL);
            }
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException failure) {
            log.debug("L1 memory cache write degraded: projectId={}, error={}",
                    projectId, failure.getClass().getSimpleName());
        }
    }

    /** 事务内调用时提交后失效，无事务时立即失效。 */
    public void evictAfterCommit(UUID projectId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            evict(projectId);
                        }
                    });
            return;
        }
        evict(projectId);
    }

    public void evict(UUID projectId) {
        try {
            StringRedisTemplate template = redis.getIfAvailable();
            if (template != null) {
                template.delete(key(projectId));
            }
        } catch (RuntimeException failure) {
            log.debug("L1 memory cache evict degraded: projectId={}, error={}",
                    projectId, failure.getClass().getSimpleName());
        }
    }

    public String key(UUID projectId) {
        return KEY_PREFIX + projectId;
    }
}
