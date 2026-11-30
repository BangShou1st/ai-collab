package com.shitulelv.aicollab.collaboration.infrastructure.redis;

import com.shitulelv.aicollab.collaboration.domain.model.FeedCursor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 项目动态 Feed 的 Redis 读模型（ZSET）。
 *
 * <h3>键位</h3>
 * <ul>
 *   <li>{@code ai-collab:feed:p:{projectId}} —— 项目级动态（读扩散模式的数据源，也是推模式下的公共部分）</li>
 *   <li>{@code ai-collab:feed:u:{projectId}:{userId}} —— 成员级动态（写扩散模式的投递目标）</li>
 * </ul>
 *
 * <h3>排序与游标</h3>
 * ZSET 的 score 是事件发生时刻的毫秒值，member 是事件 ID（UUID）。同一毫秒内的事件 score 相同，
 * 因此翻页必须用 {@code (score, member)} 二元组而不是只用 score —— 见 {@link FeedCursor}。
 * 翻页由 Lua 脚本原子完成：{@code ZRANGEBYSCORE} 无法在同一个 score 桶内按 member 过滤，
 * 只有脚本能一次拿到「严格小于游标」的完整集合。
 *
 * <h3>一致性边界</h3>
 * Redis 是读模型，事实源是 {@code project_event} 表。Redis 数据被清空时，
 * {@code CollaborationRecoveryJob} 会从数据库重建 ZSET。单个 ZSET 只保留最近
 * {@code maxEntries} 条，超出部分按 rank 裁剪（最旧的先裁）。
 */
@Component
public class ProjectFeedRedisStore {

    static final String PROJECT_KEY_PREFIX = "ai-collab:feed:p:";
    static final String MEMBER_KEY_PREFIX = "ai-collab:feed:u:";

    /**
     * 追加一条动态并按上限裁剪（原子）。
     * 同 member 同 score 的重复 ZADD 是覆盖写 —— 天然幂等，重复投递不会产生重复条目。
     */
    private static final DefaultRedisScript<Long> APPEND_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            local size = redis.call('ZCARD', KEYS[1])
            local max = tonumber(ARGV[3])
            if size > max then
              redis.call('ZREMRANGEBYRANK', KEYS[1], 0, size - max - 1)
            end
            return size
            """, Long.class);

    /**
     * 游标翻页（原子）。返回扁平数组 {@code [member, score, member, score, ...]}，按 (score, member) 严格降序。
     *
     * <p>后续页取两部分：同 score 桶内 member 严格小于游标 member 的部分（ZREVRANGEBYSCORE
     * 对同 score 按 member 逆字典序返回），以及 score 严格小于游标 score 的部分
     * （{@code ZREVRANGEBYSCORE key (score -inf}）。</p>
     */
    private static final DefaultRedisScript<List> PAGE_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local cursorScore = ARGV[1]
            local cursorMember = ARGV[2]
            local limit = tonumber(ARGV[3])
            local out = {}
            if cursorScore == '' then
              local rows = redis.call('ZREVRANGE', key, 0, limit - 1, 'WITHSCORES')
              for i = 1, #rows, 2 do
                table.insert(out, rows[i])
                table.insert(out, rows[i+1])
              end
              return out
            end
            local bucket = redis.call('ZREVRANGEBYSCORE', key, cursorScore, cursorScore)
            local n = 0
            for i = 1, #bucket do
              if bucket[i] < cursorMember then
                n = n + 1
                table.insert(out, bucket[i])
                table.insert(out, cursorScore)
                if n >= limit then return out end
              end
            end
            local remaining = limit - n
            if remaining > 0 then
              local rows = redis.call('ZREVRANGEBYSCORE', key, '(' .. cursorScore, '-inf', 'WITHSCORES', 'LIMIT', 0, remaining)
              for i = 1, #rows, 2 do
                table.insert(out, rows[i])
                table.insert(out, rows[i+1])
              end
            end
            return out
            """, List.class);

    private final ObjectProvider<StringRedisTemplate> redis;

    public ProjectFeedRedisStore(ObjectProvider<StringRedisTemplate> redis) {
        this.redis = redis;
    }

    /** 项目级 ZSET 键。 */
    public static String projectKey(UUID projectId) {
        return PROJECT_KEY_PREFIX + projectId;
    }

    /** 成员级 ZSET 键。 */
    public static String memberKey(UUID projectId, UUID userId) {
        return MEMBER_KEY_PREFIX + projectId + ":" + userId;
    }

    /** 向项目级 ZSET 追加一条动态。 */
    public void appendToProject(UUID projectId, String eventId, long score, int maxEntries) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.execute(APPEND_SCRIPT, List.of(projectKey(projectId)), eventId,
                Long.toString(score), Integer.toString(maxEntries));
    }

    /**
     * 向多个成员的 ZSET 追加一条动态（写扩散）。
     *
     * <p>用 pipeline 一次往返完成 N 个 ZSET 的写入；每个 ZSET 独立裁剪，互不影响。</p>
     */
    public void appendToMembers(UUID projectId, List<UUID> memberIds, String eventId, long score,
                                int maxEntries) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null || memberIds.isEmpty()) {
            return;
        }
        List<String> keys = memberIds.stream().map(userId -> memberKey(projectId, userId)).toList();
        template.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations operations) {
                for (String key : keys) {
                    operations.opsForZSet().add(key, eventId, score);
                }
                for (String key : keys) {
                    Long size = operations.opsForZSet().zCard(key);
                    if (size != null && size > maxEntries) {
                        operations.opsForZSet().removeRange(key, 0, size - maxEntries - 1);
                    }
                }
                return null;
            }
        });
    }

    /** 用给定条目整体替换某个 ZSET（Redis 数据重建用）。 */
    public void replace(UUID projectId, UUID userId, List<FeedEntry> entries, int maxEntries) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        String key = userId == null ? projectKey(projectId) : memberKey(projectId, userId);
        template.delete(key);
        for (FeedEntry entry : entries) {
            template.opsForZSet().add(key, entry.member(), entry.score());
        }
        template.opsForZSet().removeRange(key, 0, Math.max(0, entries.size() - maxEntries - 1));
    }

    /** 游标翻页；返回空列表表示无更多数据或 Redis 不可用。 */
    public List<FeedEntry> page(String zsetKey, FeedCursor cursor, int limit) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null || limit <= 0) {
            return List.of();
        }
        List<?> raw = template.execute(PAGE_SCRIPT, List.of(zsetKey),
                cursor.isFirst() ? "" : Long.toString(cursor.score()),
                cursor.isFirst() ? "" : cursor.member(),
                Integer.toString(limit));
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<FeedEntry> entries = new ArrayList<>(raw.size() / 2);
        for (int i = 0; i + 1 < raw.size(); i += 2) {
            entries.add(new FeedEntry(String.valueOf(raw.get(i)),
                    Long.parseLong(String.valueOf(raw.get(i + 1)))));
        }
        return entries;
    }

    /** 删除成员级 ZSET（成员被移除时清理，避免残留动态被越权读取）。 */
    public void removeMemberFeed(UUID projectId, UUID userId) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return;
        }
        template.delete(memberKey(projectId, userId));
    }

    /** ZSET 中最大的 score（对账补投时定位已同步水位用）。 */
    public long maxScore(String zsetKey) {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return 0L;
        }
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> range =
                template.opsForZSet().reverseRangeWithScores(zsetKey, 0, 0);
        if (range == null || range.isEmpty()) {
            return 0L;
        }
        Double score = range.iterator().next().getScore();
        return score == null ? 0L : score.longValue();
    }

    /** Feed 条目（member = 事件 ID，score = 发生时刻毫秒）。 */
    public record FeedEntry(String member, long score) {
    }
}

