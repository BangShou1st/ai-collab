package com.shitulelv.aicollab.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.job.AiIndexJobService;
import com.shitulelv.aicollab.agent.job.AiJobRecord;
import com.shitulelv.aicollab.agent.job.AiJobStatus;
import com.shitulelv.aicollab.document.application.service.DocumentContentService;
import com.shitulelv.aicollab.document.domain.model.DocumentChunk;
import com.shitulelv.aicollab.document.domain.model.DocumentStatus;
import com.shitulelv.aicollab.document.domain.service.DocumentChunker;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.document.infrastructure.parser.DocumentParser;
import com.shitulelv.aicollab.document.infrastructure.parser.ParsedDocument;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.planning.application.TaskPlanRecoveryJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * dev-collab-rag-v1 冻结语料（136 篇）的<b>真实链路索引 harness</b>。
 *
 * <p>与 {@link E2CorpusIndexHarnessPostgresTest} 同范式：真实 {@code DocumentParser} 解析 →
 * {@code DocumentChunker} 切块（生产默认 {@code enableSentenceIndexing=true}）→
 * {@code DocumentContentService.saveParsed} 入库 → {@code AiIndexJobService.enqueueIndexDocument}
 * 派发真实 {@code INDEX_DOCUMENT} 任务（AFTER_COMMIT XADD 到 {@code aicollab:ai:tasks}），
 * 由外部真实 Python worker 消费建 {@code ai_index}。harness 自己<b>绝不写</b> {@code ai_index}。</p>
 *
 * <p><b>documentId 钉住契约</b>：评测引擎
 * {@code ai_collab_worker.eval.dev_collab_rag} 要求 {@code ai_index} 里的 documentId 等于
 * Python {@code uuid.uuid5(uuid.NAMESPACE_URL, "ai-collab:dev-collab-rag:" + filename)}。</p>
 *
 * <p>整类由 {@code RAG_INDEX_ONLY=true} 门控，平时 verify 不误跑。</p>
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=false",
        "embedding.enabled=false",
        "chat.enabled=false",
        "planning.enabled=false",
        "agent.enabled=false",
        "security.jwt.secret=test-only-secret-with-at-least-thirty-two-characters",
        "model.config.master-key=test-only-master-key-for-integration-tests",
        "storage.minio.endpoint=http://127.0.0.1:1",
        "storage.minio.access-key=test-access",
        "storage.minio.secret-key=test-secret",
        "storage.minio.bucket=test-bucket"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "RAG_INDEX_ONLY", matches = "true")
class DevCollabRagIndexHarnessPostgresTest {
    private static final Logger log = LoggerFactory.getLogger(DevCollabRagIndexHarnessPostgresTest.class);
    private static final int INDEX_DISPATCH_BATCH_SIZE = 4;

    /** 评测引擎默认 project/user，必须与 CLI 一致。 */
    static final UUID RAG_PROJECT_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    static final UUID RAG_USER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");

    /** RFC 4122 §C.2 的 URL namespace（Python uuid.NAMESPACE_URL 同值）。 */
    static final UUID NAMESPACE_URL = UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8");
    private static final String UUID5_SELF_CHECK = "7af94e2b-4dd9-50f0-9c9a-8a48519bdef0";
    /** dev_collab_rag.py 的 name 前缀。 */
    private static final String DOCUMENT_NAME_PREFIX = "ai-collab:dev-collab-rag:";

    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    private static final Path CORPUS_DIR = ROOT.resolve("tests/fixtures/documents/dev-collab-rag-v1");
    private static final String CORPUS_MANIFEST = "corpus-manifest.json";

    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> requireEnv("RAG_INDEX_DB_URL"));
        registry.add("spring.datasource.username", () -> requireEnv("RAG_INDEX_DB_USERNAME"));
        registry.add("spring.datasource.password", () -> requireEnv("RAG_INDEX_DB_PASSWORD"));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.data.redis.host", () -> requireEnv("RAG_INDEX_REDIS_HOST"));
        registry.add("spring.data.redis.port", () -> Integer.parseInt(requireEnv("RAG_INDEX_REDIS_PORT")));
        registry.add("spring.data.redis.password", () -> requireEnv("RAG_INDEX_REDIS_PASSWORD"));
        // 内部 AI 令牌密钥对必须与外部 worker 同源：test profile 自带固定密钥对，
        // 而 worker 持隔离栈公钥；不显式绑定会让 claim 恒 401（bad_signature）或
        // 启动即因「私钥与公钥不一致」失败。
        registry.add("internal.ai.token.private-key", () -> requireEnv("INTERNAL_AI_ED25519_PRIVATE_KEY"));
        registry.add("internal.ai.token.public-keys", () -> requireEnv("INTERNAL_AI_ED25519_PUBLIC_KEYS"));
        registry.add("internal.ai.token.kid", () -> requireEnv("INTERNAL_AI_ED25519_KID"));
    }

    @MockitoBean
    TaskPlanRecoveryJob taskPlanRecoveryJob;

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired DocumentParser parser;
    @Autowired DocumentChunker chunker;
    @Autowired DocumentContentService content;
    @Autowired DocumentRepository documents;
    @Autowired AiIndexJobService indexJobs;

    private record CorpusDoc(String filename, String family, String datasetSplit, String sha256,
                             UUID documentId, byte[] raw) {
    }

    @Test
    void indexFrozenCorpusThroughRealPipeline() throws Exception {
        assertThat(uuid5(NAMESPACE_URL, "python.org").toString())
                .as("uuid5 实现必须与 Python uuid.uuid5 一致").isEqualTo(UUID5_SELF_CHECK);

        seedEvaluationProjectAndUser();

        List<CorpusDoc> corpus = loadAndVerifyCorpus();
        log.info("dev-collab-rag-v1 冻结语料装载完成：{} 篇", corpus.size());
        assertThat(corpus).as("冻结语料必须是 136 篇").hasSize(136);

        long timeoutSeconds = Long.parseLong(
                System.getenv().getOrDefault("RAG_INDEX_WAIT_TIMEOUT_SECONDS", "3600").trim());
        Map<String, UUID> jobIdsByFile = new LinkedHashMap<>();
        Map<UUID, AiJobStatus> finalStatuses = new LinkedHashMap<>();
        List<UUID> currentBatch = new ArrayList<>();
        int skipped = 0;
        for (CorpusDoc doc : corpus) {
            AiJobRecord job = ingestOrRedispatch(doc);
            if (job == null) {
                skipped++;
                continue;
            }
            jobIdsByFile.put(doc.filename(), job.id());
            currentBatch.add(job.id());
            if (currentBatch.size() == INDEX_DISPATCH_BATCH_SIZE) {
                awaitSuccessfulBatch(currentBatch, timeoutSeconds, finalStatuses);
                currentBatch.clear();
            }
        }
        if (!currentBatch.isEmpty()) {
            awaitSuccessfulBatch(currentBatch, timeoutSeconds, finalStatuses);
        }
        log.info("派发完成：{} 篇有任务，{} 篇跳过（已存在正文且仅重派）", jobIdsByFile.size(), skipped);

        long succeeded = finalStatuses.values().stream()
                .filter(s -> s == AiJobStatus.SUCCEEDED).count();
        long failed = finalStatuses.values().stream()
                .filter(s -> s == AiJobStatus.FAILED || s == AiJobStatus.EXPIRED
                        || s == AiJobStatus.CANCELED).count();
        log.info("任务终态统计：total={} succeeded={} failed={}",
                finalStatuses.size(), succeeded, failed);
        printReconciliation(corpus);
        assertThat(failed).as("不允许存在失败终态的 INDEX_DOCUMENT 任务").isZero();
        assertThat(succeeded).as("每个受控批次都必须完成，避免留下未完成索引任务")
                .isEqualTo(jobIdsByFile.size());
    }

    private void awaitSuccessfulBatch(List<UUID> batchIds, long timeoutSeconds,
                                      Map<UUID, AiJobStatus> finalStatuses)
            throws InterruptedException {
        Map<UUID, AiJobStatus> batchStatuses = waitForTerminal(batchIds, timeoutSeconds);
        finalStatuses.putAll(batchStatuses);
        assertThat(batchStatuses.values())
                .as("每批最多 %s 个文档，必须先完成再派发下一批", INDEX_DISPATCH_BATCH_SIZE)
                .allMatch(status -> status == AiJobStatus.SUCCEEDED);
    }

    private void seedEvaluationProjectAndUser() {
        jdbc.update("""
                INSERT INTO app_user(id, username, password_hash, display_name)
                VALUES (?, ?, 'test-only-hash', 'RAG 索引评测') ON CONFLICT (id) DO NOTHING
                """, RAG_USER_ID, "rag-index-" + RAG_USER_ID.toString().substring(0, 8));
        jdbc.update("""
                INSERT INTO project(id, name, owner_id, created_by)
                VALUES (?, 'dev-collab-rag-v1 评测', ?, ?) ON CONFLICT (id) DO NOTHING
                """, RAG_PROJECT_ID, RAG_USER_ID, RAG_USER_ID);
        jdbc.update("INSERT INTO project_member(project_id, user_id, role) VALUES (?, ?, 'OWNER') "
                + "ON CONFLICT DO NOTHING", RAG_PROJECT_ID, RAG_USER_ID);
    }

    private List<CorpusDoc> loadAndVerifyCorpus() throws Exception {
        JsonNode manifest = JSON.readTree(CORPUS_DIR.resolve(CORPUS_MANIFEST).toFile());
        List<CorpusDoc> corpus = new ArrayList<>();
        for (JsonNode entry : manifest.path("documents")) {
            String filename = entry.path("filename").asText();
            Path file = CORPUS_DIR.resolve(filename);
            assertThat(Files.exists(file)).as("冻结语料必须存在: %s", filename).isTrue();
            byte[] raw = Files.readAllBytes(file);
            String actual = sha256Hex(raw);
            assertThat(actual)
                    .as("冻结语料 %s 必须与 manifest 哈希逐字节一致", filename)
                    .isEqualTo(entry.path("sha256").asText());
            UUID documentId = uuid5(NAMESPACE_URL, DOCUMENT_NAME_PREFIX + filename);
            corpus.add(new CorpusDoc(filename, entry.path("family").asText(),
                    entry.path("split").asText(), actual, documentId, raw));
        }
        return corpus;
    }

    private AiJobRecord ingestOrRedispatch(CorpusDoc doc) {
        String status = jdbc.query(
                "SELECT status FROM project_document WHERE id=? AND project_id=?",
                (rs, row) -> rs.getString(1), doc.documentId(), RAG_PROJECT_ID)
                .stream().findFirst().orElse(null);
        boolean hasBody = status != null && !jdbc.queryForList(
                "SELECT document_id FROM document_body WHERE document_id=?", UUID.class, doc.documentId())
                .isEmpty();
        if (status != null && hasBody) {
            return indexJobs.enqueueIndexDocument(RAG_PROJECT_ID, doc.documentId());
        }
        if (status != null) {
            log.warn("[入库受阻] {} 存在骨架行 status={} 但无正文，跳过", doc.filename(), status);
            return null;
        }
        return ingestAndDispatch(doc);
    }

    private AiJobRecord ingestAndDispatch(CorpusDoc doc) {
        AiJobRecord job = tx.execute(ignored -> {
            DocumentEntity entity = new DocumentEntity();
            entity.setId(doc.documentId());
            entity.setProjectId(RAG_PROJECT_ID);
            entity.setDisplayName(doc.filename());
            entity.setOriginalFilename(doc.filename());
            entity.setMimeType("text/markdown");
            entity.setSizeBytes((long) doc.raw().length);
            entity.setObjectKey("rag-dev-eval/" + doc.documentId());
            entity.setStatus(DocumentStatus.UPLOADED);
            entity.setChunkCount(0);
            entity.setUploadedBy(RAG_USER_ID);
            documents.create(entity);

            UUID processingToken = UUID.randomUUID();
            assertThat(documents.claim(RAG_PROJECT_ID, doc.documentId(), processingToken))
                    .as("%s claim 必须 succeed", doc.filename()).isTrue();

            ParsedDocument parsed = parser.parse(doc.raw(), doc.filename(), "text/markdown");
            // Stage 1 按生产默认开启句子级索引。
            boolean sentenceIndexing = !"false".equals(System.getenv("RAG_INDEX_SENTENCE_INDEXING"));
            List<DocumentChunk> chunks = chunker.split(parsed.text(), parsed.pageBoundaries(), sentenceIndexing);
            content.saveParsed(RAG_PROJECT_ID, doc.documentId(), processingToken, doc.raw(), chunks);
            assertThat(documents.markIndexing(RAG_PROJECT_ID, doc.documentId(), processingToken,
                    parsed.parserType())).as("%s markIndexing 必须 succeed", doc.filename()).isTrue();

            AiJobRecord created = indexJobs.enqueueIndexDocument(RAG_PROJECT_ID, doc.documentId());
            long parents = chunks.stream()
                    .filter(c -> DocumentChunk.TYPE_PARENT.equals(c.chunkType())).count();
            log.info("[入库+派发] {} split={} chunks={}（PARENT={}，向量化={}）jobId={}",
                    doc.filename(), doc.datasetSplit(), chunks.size(), parents,
                    chunks.size() - parents, created.id());
            return created;
        });
        assertThat(job).as("%s 必须派发出任务", doc.filename()).isNotNull();
        return job;
    }

    private Map<UUID, AiJobStatus> waitForTerminal(List<UUID> jobIds, long timeoutSeconds)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        Map<UUID, AiJobStatus> statuses = new LinkedHashMap<>();
        while (true) {
            statuses.clear();
            for (UUID jobId : jobIds) {
                String status = jdbc.queryForObject("SELECT status FROM ai_job WHERE id=?", String.class, jobId);
                statuses.put(jobId, AiJobStatus.from(status));
            }
            long done = statuses.values().stream().filter(AiJobStatus::terminal).count();
            if (done == statuses.size()) {
                return statuses;
            }
            if (System.currentTimeMillis() >= deadline) {
                log.warn("等待超时：{}/{} 任务已终态", done, statuses.size());
                return statuses;
            }
            Thread.sleep(5000L);
        }
    }

    private void printReconciliation(List<CorpusDoc> corpus) {
        StringBuilder table = new StringBuilder(
                "\n---- dev-collab-rag-v1 索引对账表 ----\n");
        table.append(String.format(Locale.ROOT, "%-52s %-8s %-8s %-7s %-7s %s%n",
                "filename", "split", "rows", "parent", "embedd", "docStatus"));
        int totalRows = 0;
        int totalParents = 0;
        for (CorpusDoc doc : corpus) {
            Integer total = jdbc.queryForObject(
                    "SELECT count(*) FROM document_body_chunk WHERE document_id=?",
                    Integer.class, doc.documentId());
            Integer parents = jdbc.queryForObject(
                    "SELECT count(*) FROM document_body_chunk WHERE document_id=? "
                            + "AND metadata->>'chunkType'='PARENT'",
                    Integer.class, doc.documentId());
            String documentStatus = jdbc.query(
                    "SELECT status FROM project_document WHERE id=? AND project_id=?",
                    (rs, row) -> rs.getString(1), doc.documentId(), RAG_PROJECT_ID)
                    .stream().findFirst().orElse("MISSING");
            int rows = total == null ? 0 : total;
            int parentRows = parents == null ? 0 : parents;
            totalRows += rows;
            totalParents += parentRows;
            table.append(String.format(Locale.ROOT, "%-52s %-8s %-8d %-7d %-7d %s%n",
                    doc.filename(), doc.datasetSplit(), rows, parentRows,
                    rows - parentRows, documentStatus));
        }
        table.append(String.format(Locale.ROOT,
                "---- 合计：%d 篇 / %d 块（PARENT=%d，非 PARENT=%d）----",
                corpus.size(), totalRows, totalParents, totalRows - totalParents));
        log.info("{}", table);
    }

    static UUID uuid5(UUID namespace, String name) {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(16);
        buffer.putLong(namespace.getMostSignificantBits());
        buffer.putLong(namespace.getLeastSignificantBits());
        byte[] hash = sha1Digest(buffer.array(), name.getBytes(StandardCharsets.UTF_8));
        hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
        hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
        long most = 0L;
        long least = 0L;
        for (int index = 0; index < 8; index++) {
            most = (most << 8) | (hash[index] & 0xffL);
            least = (least << 8) | (hash[index + 8] & 0xffL);
        }
        return new UUID(most, least);
    }

    private static byte[] sha1Digest(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            for (byte[] part : parts) {
                digest.update(part);
            }
            return digest.digest();
        } catch (Exception failure) {
            throw new IllegalStateException("JDK 缺少 SHA-1", failure);
        }
    }

    private static String sha256Hex(byte[] raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (Exception failure) {
            throw new IllegalStateException("无法计算语料哈希", failure);
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少必需环境变量: " + name);
        }
        return value.trim();
    }
}
