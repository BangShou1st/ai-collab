package com.shitulelv.aicollab.agent.application.runtime;

import com.shitulelv.aicollab.agent.application.view.AgentRunEventView;
import com.shitulelv.aicollab.agent.application.AgentHistoryVisibilityService;
import com.shitulelv.aicollab.agent.domain.model.AgentEventType;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Agent 运行事件的 SSE 投递（P4 跨实例版，契约 §3.8）。
 *
 * <p><b>所有网络写出都在专用发送线程上执行</b>：持久事件、补发、正文帧与 heartbeat 归到
 * 每订阅唯一的一条串行发送路径。请求线程、Redis 监听线程与 {@code @Scheduled} 调度线程只做
 * 非阻塞投递/唤醒，绝不等待客户端网络写。</p>
 *
 * <p><b>跨实例投递（先订阅再补发，契约 §3.8）</b>：</p>
 * <ol>
 *   <li>登记本地订阅 + Redis Pub/Sub 订阅 {@code aicollab:agent:run:{runId}:live}
 *       （模式订阅 {@code aicollab:agent:run:*:live}，由 {@link #liveRelay} 分发唤醒）；</li>
 *   <li>补发：持久事件从 {@code agent_run_event} 按游标追赶（DB 是持久事实来源，Stream
 *       过期后仍然完整）；正文帧从 per-run Stream 取每个 {@code modelCallId} 的最新一帧；</li>
 *   <li>实时转发：任意实例 {@code XADD + PUBLISH} 后，本实例收到 live 唤醒 → 从上次
 *       Stream entryId 之后增量 XRANGE → 按 entryId 去重（消除订阅与补发交界窗口）→
 *       正文帧照发、持久事件仍以 DB 游标判定（seq ≤ 游标跳过）。</li>
 * </ol>
 *
 * <p>持久事实仍以 {@code agent_run_event} 为准；临时正文帧与 heartbeat 不改动持久游标，
 * 断线重放只补持久事件 + 最新正文快照。生命周期不变量与旧版一致：同一 run 的订阅登记与
 * 摘除在 map key 上原子串行化；投递异常后不再立即自我重排，等下一次外部唤醒再试。</p>
 */
@Service
public class AgentEventStreamService {
    private static final Logger log = LoggerFactory.getLogger(AgentEventStreamService.class);

    private static final Set<AgentEventType> TERMINAL = Set.of(
            AgentEventType.RUN_CANCELED,
            AgentEventType.RUN_SUCCEEDED,
            AgentEventType.RUN_FAILED,
            AgentEventType.RUN_BUDGET_EXCEEDED,
            AgentEventType.APPROVAL_REQUESTED,
            AgentEventType.WAITING_FOR_USER_INPUT);

    /** 订阅发送线程数：进程内共享、有界，慢订阅者只占用这里的 worker。 */
    private static final int SEND_WRITERS = 4;
    /** 发送任务队列上限：有界。饱和时拒绝投递（AbortPolicy）并复位待发标记。 */
    private static final int SEND_QUEUE_CAPACITY = 128;
    /** 单次持久事件读取批量上限（与 {@link AgentEventRepository#list} 一致）。 */
    private static final int BATCH_LIMIT = 500;
    /** 单轮发送最多推进的持久事件数。 */
    private static final int MAX_EVENTS_PER_PASS = 2000;
    /** 实时唤醒通道模式：{@code aicollab:agent:run:*:live}。 */
    private static final String LIVE_PATTERN = AgentRunEventRedisPublisher.STREAM_PREFIX + "*"
            + AgentRunEventRedisPublisher.LIVE_SUFFIX;
    /** 单次增量 XRANGE 读取条数上限。 */
    private static final long DELTA_READ_COUNT = 200L;
    /** 订阅可见性结论缓存窗口（毫秒）；撤权最多延迟这么久生效。 */
    private static final long VISIBILITY_CACHE_MILLIS = 5_000L;

    private final ProjectAccessGuard access;
    private final AgentRepository runs;
    private final AgentEventRepository events;
    private final AgentHistoryVisibilityService visibility;
    private final StringRedisTemplate redis;
    private final com.fasterxml.jackson.databind.ObjectMapper json =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<Subscription>> subscriptions =
            new ConcurrentHashMap<>();
    /** 统一订阅发送线程池。 */
    private final ThreadPoolExecutor senders = new ThreadPoolExecutor(
            SEND_WRITERS, SEND_WRITERS, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "agent-sse-send");
                thread.setDaemon(true);
                return thread;
            });
    /** Redis live 唤醒中继（实例级，一次注册全程复用）。 */
    private final LiveRelay liveRelay = new LiveRelay();

    public AgentEventStreamService(ProjectAccessGuard access, AgentRepository runs,
            AgentEventRepository events, AgentHistoryVisibilityService visibility,
            StringRedisTemplate redis) {
        this.access = access;
        this.runs = runs;
        this.events = events;
        this.visibility = visibility;
        this.redis = redis;
    }

    /** 实例启动时注册模式订阅；Redis 未就绪时降级为仅进程内唤醒（补发路径仍完整）。 */
    @PostConstruct
    public void startLiveRelay() {
        liveRelay.start();
    }

    @PreDestroy
    public void shutdown() {
        senders.shutdownNow();
        liveRelay.stop();
    }

    /** Redis Pub/Sub → 本地订阅唤醒（实例级中继；载荷是 Stream entryId，仅当唤醒用）。 */
    private final class LiveRelay implements org.springframework.data.redis.connection.MessageListener {
        private RedisMessageListenerContainer container;

        void start() {
            try {
                RedisConnectionFactory factory = redis.getConnectionFactory();
                if (factory == null) {
                    return;
                }
                container = new RedisMessageListenerContainer();
                container.setConnectionFactory(factory);
                container.addMessageListener(this, new PatternTopic(LIVE_PATTERN));
                container.afterPropertiesSet();
                container.start();
            } catch (RuntimeException failure) {
                log.warn("agent event live relay unavailable: error={}",
                        failure.getClass().getSimpleName());
                container = null;
            }
        }

        void stop() {
            if (container != null) {
                try {
                    container.destroy();
                } catch (Exception ignored) {
                    // 关闭失败不影响进程退出。
                }
                container = null;
            }
        }

        @Override
        public void onMessage(org.springframework.data.redis.connection.Message message,
                byte[] pattern) {
            if (message == null || message.getChannel() == null) {
                return;
            }
            String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
            if (!channel.startsWith(AgentRunEventRedisPublisher.STREAM_PREFIX)
                    || !channel.endsWith(AgentRunEventRedisPublisher.LIVE_SUFFIX)) {
                return;
            }
            String runId = channel.substring(
                    AgentRunEventRedisPublisher.STREAM_PREFIX.length(),
                    channel.length() - AgentRunEventRedisPublisher.LIVE_SUFFIX.length());
            UUID parsed = parseUuid(runId);
            if (parsed == null) {
                return;
            }
            wakeAll(parsed);
        }
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw.trim());
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /**
     * 建立订阅并启动首次补发（契约 §3.8：先登记订阅与 Pub/Sub，再追赶）。
     */
    public SseEmitter subscribe(UUID projectId, UUID runId, UUID userId, long cursor) {
        access.requireMember(projectId, userId);
        runs.findRunOwned(projectId, runId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_RUN_NOT_FOUND));
        visibility.requireRun(projectId, runId);

        SseEmitter emitter = new SseEmitter(0L);
        Subscription subscription = new Subscription(projectId, runId, userId, emitter, cursor);
        subscriptions.compute(runId, (ignored, existing) -> {
            CopyOnWriteArrayList<Subscription> list =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            list.add(subscription);
            return list;
        });
        emitter.onCompletion(() -> remove(subscription));
        emitter.onTimeout(() -> remove(subscription));
        emitter.onError(ignored -> remove(subscription));
        // 立即写一帧注释，把 HTTP 响应头与首块数据 flush 出去。
        // 为什么必须：SseEmitter 只有在第一次 send 时才提交响应；若 run 还没有事件，
        // 客户端（浏览器 EventSource / httpx）会一直认为"尚未建连"——100 并发实测
        // 100/100 客户端拿不到建连完成信号，且重连风暴把整轮拖到分钟级。
        try {
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException | IllegalStateException failure) {
            remove(subscription);
        }
        wake(subscription);
        return emitter;
    }

    /** 持久事件已提交：唤醒该运行的本地订阅（发送端按 DB 游标追赶）。 */
    public void publish(AgentRunEventView event) {
        wakeAll(event.runId());
    }

    private void wakeAll(UUID runId) {
        for (Subscription subscription : subscriptions.getOrDefault(
                runId, new CopyOnWriteArrayList<>())) {
            if (subscription.closed) continue;
            subscription.durablePending.set(true);
            subscription.deltaPending.set(true);
            wake(subscription);
        }
    }

    /** 调度线程只登记"该发一次 heartbeat"的意图并唤醒发送端。 */
    @Scheduled(fixedDelayString = "${agent.events.heartbeat-ms:20000}")
    public void heartbeat() {
        subscriptions.values().forEach(list -> list.forEach(subscription -> {
            subscription.heartbeatPending.set(true);
            wake(subscription);
        }));
    }

    private void wake(Subscription subscription) {
        subscription.wakeupGeneration.incrementAndGet();
        schedule(subscription);
    }

    private void schedule(Subscription subscription) {
        if (subscription.closed) return;
        if (!subscription.sending.compareAndSet(false, true)) {
            subscription.wakeupGeneration.incrementAndGet();
            return;
        }
        try {
            senders.execute(() -> deliver(subscription));
        } catch (RejectedExecutionException saturated) {
            subscription.sending.set(false);
        }
    }

    /**
     * 发送线程上的单次投递：冲刷正文快照（首次全量 reduce / 之后增量 XRANGE）、按 DB 游标
     * 追赶持久事件、发送 heartbeat，直到没有新工作为止。异常退出不立即自我重排。
     */
    private void deliver(Subscription subscription) {
        long wakeup = subscription.wakeupGeneration.get();
        boolean failed = false;
        try {
            while (!subscription.closed) {
                subscription.durablePending.set(false);
                sendDeltaSnapshots(subscription);
                boolean backlog = catchUpDurable(subscription);
                sendHeartbeat(subscription);
                if (subscription.closed) break;
                if (!backlog
                        && !subscription.durablePending.get()
                        && !subscription.deltaPending.get()
                        && !subscription.heartbeatPending.get()) {
                    break;
                }
            }
        } catch (RuntimeException unexpected) {
            failed = true;
            log.debug("Agent 事件流投递异常，保留订阅等待外部唤醒重试 runId={}",
                    subscription.runId, unexpected);
        } finally {
            subscription.sending.set(false);
            boolean newerWakeup = subscription.wakeupGeneration.get() != wakeup;
            if (!subscription.closed
                    && (!failed || newerWakeup)
                    && (subscription.durablePending.get()
                        || subscription.deltaPending.get()
                        || subscription.heartbeatPending.get())) {
                schedule(subscription);
            }
        }
    }

    /**
     * 正文帧投递：首次对整条 per-run Stream 做一次"每个 modelCallId 取最新一帧"的 reduce
     * （MAXLEN 2000 有界）；之后按上次 entryId 增量 XRANGE（按 entryId 去重，先订阅后补发
     * 的交界窗口由该去重消除）。帧的 SSE id 是 Stream entryId，不参与持久游标。
     */
    private void sendDeltaSnapshots(Subscription subscription) {
        subscription.deltaPending.set(false);
        if (subscription.closed) return;
        List<MapRecord<String, Object, Object>> records;
        try {
            String from = subscription.lastStreamEntryId.get();
            StreamReadOptions options = StreamReadOptions.empty().count(DELTA_READ_COUNT);
            StreamOffset<String> offset = StreamOffset.create(
                    AgentRunEventRedisPublisher.STREAM_PREFIX + subscription.runId,
                    from == null
                            ? org.springframework.data.redis.connection.stream.ReadOffset.from("0")
                            : org.springframework.data.redis.connection.stream.ReadOffset.from(from));
            records = redis.opsForStream().read(options, offset);
        } catch (RuntimeException redisFailure) {
            // Redis 不可用时正文帧降级为无（持久事件走 DB），不拆连接。
            return;
        }
        if (records == null || records.isEmpty()) {
            return;
        }
        boolean firstPass = subscription.lastStreamEntryId.get() == null;
        Map<String, String> latestByCall = firstPass ? new LinkedHashMap<>() : null;
        String lastEntryId = subscription.lastStreamEntryId.get();
        for (MapRecord<String, Object, Object> record : records) {
            lastEntryId = record.getId().toString();
            Object kind = record.getValue().get(AgentRunEventRedisPublisher.FIELD_KIND);
            Object payload = record.getValue().get(AgentRunEventRedisPublisher.FIELD_PAYLOAD);
            if (!AgentRunEventRedisPublisher.KIND_DELTA.equals(String.valueOf(kind))
                    || payload == null) {
                continue;
            }
            String payloadText = String.valueOf(payload);
            if (firstPass) {
                // 首次订阅：同 modelCallId 只保留最新一帧（最新快照语义，中间帧可丢弃）。
                latestByCall.put(callKeyOf(payloadText), payloadText);
            } else {
                sendDelta(subscription, payloadText);
            }
            if (subscription.closed) return;
        }
        if (latestByCall != null) {
            for (String payloadText : latestByCall.values()) {
                sendDelta(subscription, payloadText);
                if (subscription.closed) return;
            }
        }
        subscription.lastStreamEntryId.set(lastEntryId);
    }

    /** 从 payload JSON 提取 modelCallId 作为 reduce 键；解析失败退回独立键（不丢帧）。 */
    private String callKeyOf(String payloadText) {
        try {
            var node = json.readTree(payloadText);
            String callId = node.path("modelCallId").asText(null);
            return callId == null || callId.isBlank()
                    ? "ad-hoc-" + System.nanoTime() : callId;
        } catch (IOException malformed) {
            return "ad-hoc-" + System.nanoTime();
        }
    }

    private void sendDelta(Subscription subscription, Object payload) {
        if (payload == null || subscription.closed) return;
        // 可见性校验按订阅缓存（默认 5s 复核一次），而不是逐帧重开事务：
        // 门禁内部是 5 条 `FOR SHARE` 查询，100 订阅 × N 帧会让 10 连接池彻底排队，
        // 反过来拖慢 worker 的内部回调（E4 实测：无订阅 2.77s vs 100 订阅 113s）。
        // 语义仍是"内容只在可见时投递"，只是把授权复核收敛到有界的时间窗。
        if (!subscription.visibleNow(visibility, runs)) {
            close(subscription);
            return;
        }
        try {
            subscription.emitter.send(SseEmitter.event()
                    .name("MODEL_CONTENT").data(payload));
        } catch (IOException | IllegalStateException failure) {
            close(subscription);
        }
    }

    /**
     * 按持久游标有序追赶 {@code agent_run_event}（DB 是持久事实来源；跨实例事件经 live 唤醒
     * 后同样从这里读到）。游标只随实际写出的持久事件推进；终态事件按序送出后关闭连接。
     */
    private boolean catchUpDurable(Subscription subscription) {
        int budget = MAX_EVENTS_PER_PASS;
        while (!subscription.closed && budget > 0) {
            List<AgentRunEventView> batch = events.list(
                    subscription.projectId, subscription.runId, subscription.lastSequence,
                    Math.min(BATCH_LIMIT, budget));
            if (batch.isEmpty()) {
                closeIfTerminalAndCaughtUp(subscription);
                return false;
            }
            // 可见性门禁按"批"而不是按"事件"：门禁内部是 5 条 `FOR SHARE` 查询，
            // 逐事件调用会让 100 并发订阅 × N 事件退化成串行锁竞争（E4 实测把
            // 端到端延迟放大到分钟级）。同一批在同一事务内校验一次即可，
            // 语义不变：整批要么都写出、要么整批不写。
            sendDurableBatch(subscription, batch);
            if (subscription.closed) return false;
            budget -= batch.size();
        }
        return !subscription.closed;
    }

    /**
     * 补发收口：run 已终态且游标已到最大序时关闭连接（契约 §3.8）。
     *
     * <p>为什么需要：客户端在收到终态事件后再次重连（携带 `Last-Event-ID` = 最大序）时，
     * 已经没有可补发的事件。若此时不主动结束，连接会一直挂到客户端超时——对 100 并发
     * 客户端是真实的连接泄漏（E4 实测复现：83 条连接悬挂在终态之后）。</p>
     */
    private void closeIfTerminalAndCaughtUp(Subscription subscription) {
        if (subscription.closed) return;
        try {
            var run = runs.findRun(subscription.projectId, subscription.runId).orElse(null);
            if (run != null && shouldCloseTerminalStream(run.status(),
                    subscription.lastSequence,
                    events.lastSequence(subscription.projectId, subscription.runId))) {
                close(subscription);
            }
        } catch (RuntimeException ignored) {
            // 收口判定失败不影响订阅本身：下一轮唤醒会重试。
        }
    }

    /**
     * 补发收口判据：run 已终态且游标已追上最大事件序。
     *
     * <p>抽成静态判据便于单测覆盖"终态后再重连"这一边界，避免回归成悬挂连接。</p>
     */
    static boolean shouldCloseTerminalStream(
            com.shitulelv.aicollab.agent.domain.model.AgentRunStatus status,
            long cursor, long maxSequence) {
        return status.terminal() && cursor >= maxSequence;
    }

    /**
     * 批量写出持久事件：一次可见性校验覆盖整批，逐事件推进游标。
     *
     * <p>与 {@link #sendDurable} 的差别只在"门禁粒度"：校验通过后按序写出，
     * 写出失败即关闭连接；命中终态事件时立即收口。</p>
     */
    private void sendDurableBatch(Subscription subscription, List<AgentRunEventView> batch) {
        // 与正文帧共用同一有界可见性缓存：批级门禁也不再每批重开事务。
        if (!subscription.visibleNow(visibility, runs)) {
            close(subscription);
            return;
        }
        writeBatch(subscription, batch);
    }

    private void writeBatch(Subscription subscription, List<AgentRunEventView> batch) {
        for (AgentRunEventView event : batch) {
            if (subscription.closed) return;
            if (event.sequence() <= subscription.lastSequence) continue;
            try {
                subscription.emitter.send(SseEmitter.event()
                        .id(Long.toString(event.sequence()))
                        .name(event.type().name()).data(event));
            } catch (IOException | IllegalStateException failure) {
                close(subscription);
                return;
            }
            subscription.lastSequence = event.sequence();
            if (isTerminal(event)) {
                close(subscription);
                return;
            }
        }
    }

    private static boolean isTerminal(AgentRunEventView event) {
        return TERMINAL.contains(event.type())
                && !(event.type() == AgentEventType.APPROVAL_REQUESTED
                     && "RUNNING".equals(event.payload().path("status").asText()));
    }

    private void sendHeartbeat(Subscription subscription) {
        if (!subscription.heartbeatPending.getAndSet(false) || subscription.closed) return;
        try {
            subscription.emitter.send(SseEmitter.event().comment("heartbeat"));
        } catch (IOException | IllegalStateException failure) {
            close(subscription);
        }
    }

    /** 发送线程上终止订阅：置关闭、摘除 fanout，并正常完成连接。 */
    private void close(Subscription subscription) {
        boolean first = !subscription.closed;
        remove(subscription);
        if (first) {
            try {
                subscription.emitter.complete();
            } catch (RuntimeException ignored) {
                // 连接已完成/已断开：无需再次通知
            }
        }
    }

    private void remove(Subscription subscription) {
        subscription.closed = true;
        subscriptions.computeIfPresent(subscription.runId, (ignored, list) -> {
            list.remove(subscription);
            return list.isEmpty() ? null : list;
        });
    }

    private static final class Subscription {
        private final UUID projectId;
        private final UUID runId;
        private final UUID userId;
        private final SseEmitter emitter;
        private long lastSequence;
        private volatile boolean closed;
        /** 正文帧待发标记（增量 XRANGE 有新数据）。 */
        private final AtomicBoolean deltaPending = new AtomicBoolean();
        /** 已投递到的 Stream entryId（null=尚未做过首次快照）。 */
        private final AtomicReference<String> lastStreamEntryId = new AtomicReference<>();
        /** 最近一次可见性校验通过的时刻（毫秒）；见 {@link #visibleNow}。 */
        private volatile long visibleCheckedAt;
        /** 有新的持久事件待追赶。 */
        private final AtomicBoolean durablePending = new AtomicBoolean();
        /** 是否有一次 heartbeat 待写出。 */
        private final AtomicBoolean heartbeatPending = new AtomicBoolean();
        /** 该订阅的发送任务是否已排队/在执行。 */
        private final AtomicBoolean sending = new AtomicBoolean();
        /** 外部唤醒代次。 */
        private final AtomicLong wakeupGeneration = new AtomicLong();

        private Subscription(UUID projectId, UUID runId, UUID userId, SseEmitter emitter,
                long lastSequence) {
            this.projectId = projectId;
            this.runId = runId;
            this.userId = userId;
            this.emitter = emitter;
            this.lastSequence = lastSequence;
        }

        /**
         * 可见性门禁的有界缓存：{@value #VISIBILITY_CACHE_MILLIS} 毫秒内复用上次结论。
         *
         * <p>为什么：门禁是 5 条 `FOR SHARE` 查询，SSE 正文帧是高频热路径，
         * 逐帧重查会让连接池排队并反压 worker 回调（E4 基线对照差 40 倍）。
         * 为什么安全：订阅建立时已强制校验一次；缓存窗口 ≤5s，撤权最多延迟 5s 生效，
         * 且失败时立即关闭连接。</p>
         */
        boolean visibleNow(AgentHistoryVisibilityService visibility, AgentRepository runs) {
            long now = System.currentTimeMillis();
            if (now - visibleCheckedAt < VISIBILITY_CACHE_MILLIS) {
                return true;
            }
            try {
                if (runs.findRunOwned(projectId, runId, userId).isEmpty()) {
                    return false;
                }
                visibility.requireRun(projectId, runId);
                visibleCheckedAt = now;
                return true;
            } catch (BusinessException hidden) {
                return false;
            }
        }
    }
}
