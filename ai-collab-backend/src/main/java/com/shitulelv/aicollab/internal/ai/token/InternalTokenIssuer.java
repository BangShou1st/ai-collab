package com.shitulelv.aicollab.internal.ai.token;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 内部服务短令牌签发（冻结契约 §2.1）：手写 JWS Compact，不引入 JWT 库。
 *
 * <p>Header 固定 {@code {"alg":"EdDSA","typ":"JWT","kid":...}}；Payload 至少包含
 * {@code iss/sub/aud/scope/jti/iat/exp}，TTL 默认 300s。{@code extraClaims} 用于 W5 job token
 * （{@code jobId/attempt/leaseEpoch/...}），追加在保留 claim 之后，不允许覆盖保留 claim。</p>
 *
 * <p>Ed25519 签名是确定性的（RFC 8032），因此"同一私钥 + 同一 claims"必然产生<b>逐字节相同</b>
 * 的令牌——跨语言 fixture 正是以这一点为锚点。</p>
 *
 * <p><b>日志红线</b>：本类不打印令牌、私钥或 claims 值；异常消息只描述结构问题。</p>
 */
public final class InternalTokenIssuer {

    /** 签发者（契约固定值）。 */
    public static final String ISSUER = "ai-collab-backend";

    /** 主体（契约固定值）。 */
    public static final String SUBJECT = "backend";

    /** JWS 算法名。 */
    public static final String ALGORITHM = "EdDSA";

    /** JWS 类型。 */
    public static final String TYPE = "JWT";

    /** worker 侧要求的 audience。 */
    public static final String AUDIENCE_AI_WORKER = "ai-worker";

    /** Java 内部端点要求的 audience。 */
    public static final String AUDIENCE_BACKEND = "backend";

    /** 查询规划 scope（W4 query plan）。 */
    public static final String SCOPE_PLAN = "plan";

    /** MCP Gateway 目录读取 scope。 */
    public static final String SCOPE_MCP_LIST = "mcp:list";

    /** MCP Gateway 只读工具调用 scope（同时包含目录读取能力）。 */
    public static final String SCOPE_MCP_CALL = "mcp:call";

    /** P1 契约 §1：凭据租借 scope（{@code POST /internal/ai/credentials/lease}）。 */
    public static final String SCOPE_CREDENTIALS_LEASE = "credentials:lease";

    /** P1 契约 §1：用量回报 scope（{@code POST /internal/ai/usage}）。 */
    public static final String SCOPE_USAGE_REPORT = "usage:report";

    /** P1 契约 §1：任务 scope 前缀，完整形如 {@code task:{taskId}}。 */
    public static final String TASK_SCOPE_PREFIX = "task:";

    /** P2 契约 §4.1：检索入站 scope（Java → Python {@code POST /v1/knowledge/search}）。 */
    public static final String SCOPE_KNOWLEDGE_SEARCH = "knowledge:search";

    /** P2 契约 §4.6：generation 管理 scope（Java → Python {@code /v1/index/generations/**}）。 */
    public static final String SCOPE_INDEX_ADMIN = "index:admin";

    /** P2 契约 §4.1/§4.3：索引任务读正文 scope 前缀，完整形如 {@code index:document:{docId}}。 */
    public static final String INDEX_DOCUMENT_SCOPE_PREFIX = "index:document:";

    /** P1 契约 §1：userId（UUID 字符串）。 */
    public static final String CLAIM_UID = "uid";

    /** P1 契约 §1：projectId（UUID 字符串）。 */
    public static final String CLAIM_PID = "pid";

    /** P1 契约 §1：允许租借的用途列表（JSON 数组）。 */
    public static final String CLAIM_PURP = "purp";

    /** P1 契约 §1：任务令牌的 taskId（UUID 字符串）。 */
    public static final String CLAIM_TID = "tid";

    /** P1 契约 §1：任务令牌的 epoch（整数）。 */
    public static final String CLAIM_EP = "ep";

    /** P1 契约 §2.1 用途：查询改写。 */
    public static final String PURPOSE_QUERY_PLAN = "QUERY_PLAN";

    /** P1 契约：令牌 exp 不超过签发后 300s（与服务令牌配置 TTL 取小）。 */
    public static final long P1_MAX_TTL_SECONDS = 300L;

    /** 同步服务令牌的 audience 集合（worker 验 {@code ai-worker}，回传 Java 验 {@code backend}）。 */
    public static final List<String> SERVICE_AUDIENCES = List.of(AUDIENCE_AI_WORKER, AUDIENCE_BACKEND);

    /** 同步服务令牌的 scope 集合（P1 §7 起不再包含已删除的 {@code model-call}）。 */
    public static final List<String> SERVICE_SCOPES = List.of(SCOPE_PLAN);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final List<String> RESERVED_CLAIMS = List.of(
            "iss", "sub", "aud", "scope", "jti", "iat", "exp");

    private final PrivateKey privateKey;
    private final String kid;
    private final long ttlSeconds;
    private final Clock clock;

    public InternalTokenIssuer(PrivateKey privateKey, String kid, long ttlSeconds) {
        this(privateKey, kid, ttlSeconds, Clock.systemUTC());
    }

    /** 测试可注入固定时钟，用于 59/61 秒偏移与跨语言 fixture。 */
    public InternalTokenIssuer(PrivateKey privateKey, String kid, long ttlSeconds, Clock clock) {
        this.privateKey = Objects.requireNonNull(privateKey, "privateKey");
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("内部令牌 kid 不能为空");
        }
        if (ttlSeconds < InternalTokenProperties.MIN_TTL_SECONDS
                || ttlSeconds > InternalTokenProperties.MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("内部令牌 TTL 必须在 60..900 秒之间");
        }
        this.kid = kid;
        this.ttlSeconds = ttlSeconds;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public String kid() {
        return kid;
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    /** 用当前时钟签发同步服务令牌（aud=ai-worker+backend，scope=plan）。 */
    public String issueServiceToken() {
        return issue(SERVICE_AUDIENCES, SERVICE_SCOPES);
    }

    /** {@code task:{taskId}} scope 值。 */
    public static String taskScope(UUID taskId) {
        return TASK_SCOPE_PREFIX + Objects.requireNonNull(taskId, "taskId");
    }

    /**
     * Java → Python {@code /v1/rag/plan} 入站令牌（契约 §1、R1 §9.6）：
     * {@code scope="plan credentials:lease usage:report"}、{@code purp=["QUERY_PLAN"]}、
     * {@code uid/pid} 为 UUID 字符串；Python 原样转发给 Java 的租借与用量接口。
     */
    public String issueQueryPlanToken(UUID userId, UUID projectId) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_PURP, List.of(PURPOSE_QUERY_PLAN));
        return issue(SERVICE_AUDIENCES,
                List.of(SCOPE_PLAN, SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }

    /**
     * 任务令牌（契约 §1、§4.1、R1 §9.3）：{@code scope="task:{taskId} credentials:lease usage:report"}，
     * 带 {@code uid/pid/tid/ep/purp}；exp ≤ 300s。Stream 消息、claim 与 heartbeat 响应都用它。
     */
    public String issueTaskToken(UUID taskId, long epoch, UUID userId, UUID projectId,
            List<String> purposes) {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        if (purposes == null || purposes.isEmpty()) {
            throw new IllegalArgumentException("任务令牌 purp 不能为空");
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_TID, taskId.toString());
        extra.put(CLAIM_EP, epoch);
        extra.put(CLAIM_PURP, List.copyOf(purposes));
        return issue(SERVICE_AUDIENCES,
                List.of(taskScope(taskId), SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }

    private long p1TtlSeconds() {
        return Math.min(ttlSeconds, P1_MAX_TTL_SECONDS);
    }

    /** {@code index:document:{docId}} scope 值（P2 契约 §4.1、§4.3）。 */
    public static String indexDocumentScope(UUID documentId) {
        return INDEX_DOCUMENT_SCOPE_PREFIX + Objects.requireNonNull(documentId, "documentId");
    }

    /** P3 契约 §3.1（Q14=a）：问答生成端点专用 scope（与 {@code knowledge:search} 解耦）。 */
    public static final String SCOPE_KNOWLEDGE_QA = "knowledge:qa";

    /** P4 契约 §3.1：Agent 运行 scope 前缀，完整形如 {@code agent:run:{runId}}。 */
    public static final String AGENT_RUN_SCOPE_PREFIX = "agent:run:";

    /** P4 契约 §3.1：Agent 运行令牌的 runId claim（UUID 字符串）。 */
    public static final String CLAIM_RID = "rid";

    /** P5 契约 §3.1：规划 attempt scope 前缀，完整形如 {@code plan:attempt:{attemptId}}。 */
    public static final String PLAN_ATTEMPT_SCOPE_PREFIX = "plan:attempt:";

    /** P5 契约 §3.1：规划 attempt 令牌的 planId claim。 */
    public static final String CLAIM_PLID = "plid";

    /** P5 契约 §3.1：规划 attempt 令牌的 attemptId claim。 */
    public static final String CLAIM_AID = "aid";

    /** {@code agent:run:{runId}} scope 值（P4 契约 §3.1）。 */
    public static String agentRunScope(UUID runId) {
        return AGENT_RUN_SCOPE_PREFIX + Objects.requireNonNull(runId, "runId");
    }

    /** {@code plan:attempt:{attemptId}} scope 值（P5 契约 §3.1）。 */
    public static String planAttemptScope(UUID attemptId) {
        return PLAN_ATTEMPT_SCOPE_PREFIX + Objects.requireNonNull(attemptId, "attemptId");
    }

    /**
     * P4 Agent 运行令牌（契约 §3.1）：{@code scope="agent:run:{runId} credentials:lease usage:report"}，
     * 带 {@code uid/pid/rid/ep/purp=["AGENT","EMBEDDING","RERANK"]}——P3-R1/R2 同款决定：
     * search_project_knowledge 在 Python 本地检索时必然触发 EMBEDDING（rerank 绑定时还有 RERANK）
     * 租借，租借 purpose 是资源授权，与端点访问 scope 分离。exp ≤ 300s。
     */
    public String issueAgentRunToken(UUID runId, long epoch, UUID userId, UUID projectId) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_RID, runId.toString());
        extra.put(CLAIM_EP, epoch);
        extra.put(CLAIM_PURP, List.of("AGENT", "EMBEDDING", "RERANK"));
        return issue(SERVICE_AUDIENCES,
                List.of(agentRunScope(runId), SCOPE_KNOWLEDGE_SEARCH,
                        SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }

    /**
     * P5 规划 attempt 令牌（契约 §3.1）：scope
     * {@code plan:attempt:{attemptId} credentials:lease usage:report}，带
     * {@code uid/pid/plid/aid/ep/purp=["PLANNING","EMBEDDING","RERANK"]}。
     *
     * <p>EMBEDDING/RERANK 是 Python 本地知识检索的租借资源授权；PLANNING 是规划模型调用。</p>
     */
    public String issuePlanAttemptToken(UUID planId, UUID attemptId, long epoch,
            UUID userId, UUID projectId) {
        Objects.requireNonNull(planId, "planId");
        Objects.requireNonNull(attemptId, "attemptId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_PLID, planId.toString());
        extra.put(CLAIM_AID, attemptId.toString());
        extra.put(CLAIM_EP, epoch);
        extra.put(CLAIM_PURP, List.of("PLANNING", "EMBEDDING", "RERANK"));
        return issue(SERVICE_AUDIENCES,
                List.of(planAttemptScope(attemptId), SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }


    /**
     * Java → Python {@code POST /v1/knowledge/search} 入站令牌（P2 契约 §4.1）：
     * {@code scope="knowledge:search credentials:lease usage:report"}、{@code purp=["EMBEDDING","RERANK"]}、
     * {@code uid/pid} 必填；Python 校验其与请求体一致，并原样转发给 Java 的租借与用量接口。
     */
    public String issueKnowledgeSearchToken(UUID userId, UUID projectId) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_PURP, List.of("EMBEDDING", "RERANK"));
        return issue(SERVICE_AUDIENCES,
                List.of(SCOPE_KNOWLEDGE_SEARCH, SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }

    /** Java → Python generation 管理令牌（P2 契约 §4.6）：{@code scope="index:admin"}，不带 uid/pid/purp。 */
    public String issueIndexAdminToken() {
        return issue(SERVICE_AUDIENCES, List.of(SCOPE_INDEX_ADMIN), Map.of(), p1TtlSeconds());
    }

    /**
     * Java → Python {@code POST /v1/knowledge/qa:stream} 入站令牌（P3 契约 §3.1，Q14=a+c；
     * P3-R1 修订 purp）：{@code scope="knowledge:qa credentials:lease usage:report"}
     * （不带 {@code knowledge:search}——Q14 的"检索与生成解耦"指 HTTP 端点访问权），
     * {@code purp=["KNOWLEDGE_CHAT","QUERY_PLAN","EMBEDDING","RERANK"]}——Q3=a 进程内检索使
     * QA 管线必然先做查询规划（QUERY_PLAN），再触发 EMBEDDING（rerank 绑定时还有 RERANK）租借；
     * 租借 purpose 是资源授权，与 scope 机制分离。缺少 QUERY_PLAN 会让规划步骤被 403 拒绝，
     * 进而表现为问答 deadline 超时。{@code uid/pid} 必填，Python 校验其与请求体一致后原样
     * 转发给 Java 的租借与用量接口。
     */
    public String issueKnowledgeQaToken(UUID userId, UUID projectId) {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(projectId, "projectId");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(CLAIM_UID, userId.toString());
        extra.put(CLAIM_PID, projectId.toString());
        extra.put(CLAIM_PURP, List.of("KNOWLEDGE_CHAT", "QUERY_PLAN", "EMBEDDING", "RERANK"));
        return issue(SERVICE_AUDIENCES,
                List.of(SCOPE_KNOWLEDGE_QA, SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT),
                extra, p1TtlSeconds());
    }

    /**
     * 索引任务令牌（P2 契约 §4.1、§4.2、§12.3 R1-3）：与 {@link #issueTaskToken} 相同的
     * {@code task:{taskId} credentials:lease usage:report}，{@code purp=["EMBEDDING"]}；
     * {@code INDEX_DOCUMENT} 额外带 {@code index:document:{docId}}。索引任务是系统任务，
     * {@code uid} 可缺省、{@code REINDEX_GENERATION} 的 {@code pid} 也可缺省（Java 按 tid 校验租借）。
     */
    public String issueIndexTaskToken(UUID taskId, long epoch, UUID projectId, UUID documentId) {
        Objects.requireNonNull(taskId, "taskId");
        Map<String, Object> extra = new LinkedHashMap<>();
        if (projectId != null) {
            extra.put(CLAIM_PID, projectId.toString());
        }
        extra.put(CLAIM_TID, taskId.toString());
        extra.put(CLAIM_EP, epoch);
        extra.put(CLAIM_PURP, List.of("EMBEDDING"));
        List<String> scopes = new java.util.ArrayList<>(
                List.of(taskScope(taskId), SCOPE_CREDENTIALS_LEASE, SCOPE_USAGE_REPORT));
        if (documentId != null) {
            scopes.add(indexDocumentScope(documentId));
        }
        return issue(SERVICE_AUDIENCES, List.copyOf(scopes), extra, p1TtlSeconds());
    }

    /** 用当前时钟签发令牌，TTL 取构造参数。 */
    public String issue(List<String> audiences, List<String> scopes) {
        return issue(audiences, scopes, Map.of());
    }

    /** 用当前时钟签发令牌，并附加 W5 job token 等扩展 claims。 */
    public String issue(List<String> audiences, List<String> scopes, Map<String, Object> extraClaims) {
        long issuedAt = clock.instant().getEpochSecond();
        return issueAt(audiences, scopes, issuedAt, issuedAt + ttlSeconds,
                UUID.randomUUID().toString(), extraClaims);
    }

    /**
     * 用显式 TTL 签发（W5 job token 固定 900s，不受服务令牌配置 TTL 影响）。
     *
     * @throws IllegalArgumentException TTL 不在 60..900 秒
     */
    public String issue(List<String> audiences, List<String> scopes,
            Map<String, Object> extraClaims, long requestedTtlSeconds) {
        if (requestedTtlSeconds < InternalTokenProperties.MIN_TTL_SECONDS
                || requestedTtlSeconds > InternalTokenProperties.MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("内部令牌 TTL 必须在 60..900 秒之间");
        }
        long issuedAt = clock.instant().getEpochSecond();
        return issueAt(audiences, scopes, issuedAt, issuedAt + requestedTtlSeconds,
                UUID.randomUUID().toString(), extraClaims);
    }

    /**
     * 固定 {@code iat/exp/jti} 的签发入口：供跨语言 fixture 与时间边界测试使用。
     *
     * @throws IllegalArgumentException aud/scope 为空、jti 为空或 extraClaims 覆盖保留 claim
     */
    public String issueAt(List<String> audiences, List<String> scopes,
            long issuedAt, long expiresAt, String jti, Map<String, Object> extraClaims) {
        if (audiences == null || audiences.isEmpty()) {
            throw new IllegalArgumentException("内部令牌 aud 不能为空");
        }
        if (scopes == null || scopes.isEmpty()) {
            throw new IllegalArgumentException("内部令牌 scope 不能为空");
        }
        if (jti == null || jti.isBlank()) {
            throw new IllegalArgumentException("内部令牌 jti 不能为空");
        }
        if (expiresAt <= issuedAt) {
            throw new IllegalArgumentException("内部令牌 exp 必须晚于 iat");
        }

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", ALGORITHM);
        header.put("typ", TYPE);
        header.put("kid", kid);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", ISSUER);
        payload.put("sub", SUBJECT);
        payload.put("aud", List.copyOf(audiences));
        payload.put("scope", String.join(" ", scopes));
        payload.put("jti", jti);
        payload.put("iat", issuedAt);
        payload.put("exp", expiresAt);
        if (extraClaims != null) {
            for (Map.Entry<String, Object> entry : extraClaims.entrySet()) {
                String name = entry.getKey();
                if (name == null || name.isBlank()) {
                    throw new IllegalArgumentException("extraClaims 的 claim 名不能为空");
                }
                if (RESERVED_CLAIMS.contains(name)) {
                    throw new IllegalArgumentException("extraClaims 不能覆盖保留 claim: " + name);
                }
                if (payload.containsKey(name)) {
                    throw new IllegalArgumentException("extraClaims 含重复 claim: " + name);
                }
                payload.put(name, entry.getValue());
            }
        }

        String headerPart = encode(serialize(header, "内部令牌 header"));
        String payloadPart = encode(serialize(payload, "内部令牌 payload"));
        String signingInput = headerPart + "." + payloadPart;
        String signature = encode(sign(signingInput));
        return signingInput + "." + signature;
    }

    private byte[] sign(String signingInput) {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(privateKey);
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signer.sign();
        } catch (GeneralSecurityException failure) {
            // 不带上异常文本中的任何密钥材料；签名失败属于服务端配置/实现问题。
            throw new IllegalStateException("内部服务令牌签名失败", failure);
        }
    }

    private static byte[] serialize(Map<String, Object> value, String what) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException(what + " 序列化失败", failure);
        }
    }

    private static String encode(byte[] value) {
        return URL_ENCODER.encodeToString(value);
    }
}

