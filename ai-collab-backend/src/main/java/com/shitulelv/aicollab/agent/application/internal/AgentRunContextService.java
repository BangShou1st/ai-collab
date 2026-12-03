package com.shitulelv.aicollab.agent.application.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shitulelv.aicollab.agent.application.AgentMemoryService;
import com.shitulelv.aicollab.agent.application.runtime.AgentContextBudget;
import com.shitulelv.aicollab.agent.application.runtime.AgentContextProperties;
import com.shitulelv.aicollab.agent.application.runtime.AgentMemoryCacheService;
import com.shitulelv.aicollab.agent.application.runtime.ModelWindowResolver;
import com.shitulelv.aicollab.agent.application.view.AgentMemoryView;
import com.shitulelv.aicollab.agent.application.view.AgentMessageView;
import com.shitulelv.aicollab.agent.application.view.AgentRunView;
import com.shitulelv.aicollab.agent.domain.model.AgentExecutionContext;
import com.shitulelv.aicollab.agent.domain.model.AgentPageContext;
import com.shitulelv.aicollab.agent.domain.model.AgentRuntimeLimits;
import com.shitulelv.aicollab.agent.domain.model.AgentScenario;
import com.shitulelv.aicollab.agent.domain.policy.AgentSessionBudgetPolicy;
import com.shitulelv.aicollab.agent.domain.tool.AgentToolDefinition;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentEventRepository;
import com.shitulelv.aicollab.agent.infrastructure.repository.AgentRepository;
import com.shitulelv.aicollab.agent.infrastructure.tool.AgentToolRegistry;
import com.shitulelv.aicollab.common.ai.TimeContext;
import com.shitulelv.aicollab.common.ai.token.TokenEstimator;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelPurpose;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProvider;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 运行上下文装配（契约 §3.5）：GET /internal/ai/agent/runs/{runId}/context 的载荷。
 *
 * <p>V112 起同时下发 H/T/L 预算、L1 记忆目录、继承的压缩摘要、聚焦文档、显式 Skill
 * 和 {@link AgentToolRegistry#resolveEffectiveTools} 的单一权威工具清单。</p>
 */
@Service
public class AgentRunContextService {

    static final int MAX_VISIBLE_DOCUMENTS = 5_000;
    static final int MAX_MESSAGES = 40;
    static final int MEMORY_INDEX_TOKEN_BUDGET = 800;
    static final int MEMORY_SUMMARY_CHARS = 160;

    private final AgentRepository repository;
    private final AgentEventRepository eventRepository;
    private final AgentToolRegistry registry;
    private final AgentRunScenarioResolver scenarios;
    private final com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository documents;
    private final AgentMemoryService memories;
    private final AgentMemoryCacheService memoryCache;
    private final AgentContextProperties contextProperties;
    private final ModelWindowResolver modelWindows;
    private final UserAiProviderService providers;
    private final ProjectAccessGuard access;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public AgentRunContextService(AgentRepository repository, AgentEventRepository eventRepository,
            AgentToolRegistry registry, AgentRunScenarioResolver scenarios,
            com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository documents,
            AgentMemoryService memories, AgentMemoryCacheService memoryCache,
            AgentContextProperties contextProperties, ModelWindowResolver modelWindows,
            UserAiProviderService providers, ProjectAccessGuard access,
            JdbcTemplate jdbc, ObjectMapper json) {
        this.repository = repository;
        this.eventRepository = eventRepository;
        this.registry = registry;
        this.scenarios = scenarios;
        this.documents = documents;
        this.memories = memories;
        this.memoryCache = memoryCache;
        this.contextProperties = contextProperties;
        this.modelWindows = modelWindows;
        this.providers = providers;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    public JsonNode buildContext(AgentRunView run) {
        AgentScenario scenario = scenarios.resolve(run);
        SessionBudgetSnapshot budgetSnapshot = sessionBudget(run);
        var context = json.createObjectNode();
        context.put("schemaVersion", 1);
        context.put("runId", run.id().toString());
        context.put("sessionId", run.sessionId().toString());
        context.put("projectId", run.projectId().toString());
        context.put("userId", run.requesterId().toString());
        context.put("goal", run.goal());
        context.put("scheduled", run.scheduled());

        var scenarioNode = context.putObject("scenario");
        scenarioNode.put("key", scenario.code());
        scenarioNode.put("writeEnabled", true);
        scenarioNode.put("allowExternalTools", true);

        var messages = context.putArray("messages");
        List<AgentMessageView> history = repository.listMessagesForContext(
                run.projectId(), run.sessionId(), MAX_MESSAGES);
        for (AgentMessageView message : history) {
            var node = messages.addObject();
            node.put("role", message.role());
            node.put("content", message.content());
            node.set("citations", message.citations() == null
                    ? json.createArrayNode() : json.valueToTree(message.citations()));
        }

        String planJson = jdbc.queryForObject(
                "SELECT COALESCE(plan_json::text, 'null') FROM agent_run WHERE project_id=? AND id=?",
                String.class, run.projectId(), run.id());
        try {
            context.set("plan", json.readTree(planJson == null ? "null" : planJson));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            context.set("plan", json.createObjectNode());
        }

        List<UUID> focused = focusedDocumentIds(run);
        List<DocumentEntity> visibleEntities = documents.listVisibleForRetrieval(
                run.projectId(), focused, List.of(),
                new com.shitulelv.aicollab.retrieval.query.DocumentFilterCriteria(),
                MAX_VISIBLE_DOCUMENTS + 1);
        Set<UUID> selected = new LinkedHashSet<>(focused);
        var visible = context.putArray("visibleDocumentIds");
        int truncated = Math.max(0, visibleEntities.size() - MAX_VISIBLE_DOCUMENTS);
        for (DocumentEntity document : visibleEntities.stream().limit(MAX_VISIBLE_DOCUMENTS).toList()) {
            visible.add(document.getId().toString());
        }
        context.put("visibleDocumentTruncated", truncated > 0);

        var focusedNode = context.putArray("focusedDocuments");
        if (!selected.isEmpty()) {
            for (DocumentEntity document : visibleEntities) {
                if (!selected.contains(document.getId())) {
                    continue;
                }
                var node = focusedNode.addObject();
                node.put("id", document.getId().toString());
                node.put("filename", document.getOriginalFilename());
                node.put("contentType", document.getMimeType());
                node.put("chunkCount", document.getChunkCount());
            }
        }

        JsonNode memoryIndex = memoryIndex(run.projectId());
        context.set("memoryIndex", memoryIndex);
        persistInjectedMemoryIds(run, memoryIndex);

        String compactionSummary = sessionCompactionSummary(run.sessionId());
        if (compactionSummary == null) {
            context.putNull("compactionSummary");
        } else {
            context.put("compactionSummary", compactionSummary);
        }

        UUID lockedModelId = repository.modelConfigIdOf(run.projectId(), run.id()).orElse(null);
        UserAiProvider provider = provider(run.requesterId(), lockedModelId);
        if (lockedModelId == null) {
            context.putNull("modelConfigId");
        } else {
            context.put("modelConfigId", lockedModelId.toString());
        }
        AgentContextBudget.Budget budget = contextBudget(budgetSnapshot, provider);
        var budgetNode = context.putObject("budget");
        budgetNode.put("modelWindowTokens", modelWindowTokens(provider, budget));
        budgetNode.put("hardInputTokens", budget.hardInputTokens());
        budgetNode.put("softTriggerTokens", budget.softTriggerTokens());
        budgetNode.put("compactionTargetTokens", budget.compactionTargetTokens());
        budgetNode.put("conservativeMode", budget.conservativeMode());
        budgetNode.put("sessionBudgetLevel", contractBudgetLevel(budgetSnapshot.level()));
        budgetNode.put("sessionTokensUsed", budgetSnapshot.usedTokens());
        if (budgetSnapshot.capTokens() != null) {
            budgetNode.put("sessionTokenCap", budgetSnapshot.capTokens());
        } else {
            budgetNode.putNull("sessionTokenCap");
        }

        var legacyBudget = context.putObject("sessionBudget");
        legacyBudget.put("level", contractBudgetLevel(budgetSnapshot.level()));

        if (run.skillCode() != null && !run.skillCode().isBlank()) {
            var activeSkill = context.putObject("activeSkill");
            activeSkill.put("code", run.skillCode());
            activeSkill.put("displayName", scenario.displayName());
        } else {
            context.putNull("activeSkill");
        }

        AgentExecutionContext execution = executionContext(run, scenario);
        var tools = context.putArray("tools");
        for (AgentToolDefinition definition : registry.resolveEffectiveTools(execution, scenario)) {
            var node = tools.addObject();
            node.put("name", definition.name());
            node.put("description", definition.description());
            node.set("parametersSchema", definition.inputSchema());
            node.put("kind", definition.writesBusinessData()
                    ? (definition.name().startsWith("start_task_plan")
                       || definition.name().startsWith("repair_task_plan")
                       || definition.name().startsWith("cancel_task_plan_generation")
                            ? "CONTROLLED_WRITE" : "APPROVAL_WRITE")
                    : ("request_user_input".equals(definition.name())
                            ? "USER_INPUT" : "READ_ONLY"));
        }

        var limits = context.putObject("limits");
        limits.put("maxSteps", run.maxSteps());
        limits.put("maxToolCalls", run.maxToolCalls());
        limits.put("maxChildren", run.maxChildren());
        if (run.maxInputTokens() != null) limits.put("maxInputTokens", run.maxInputTokens());
        if (run.maxOutputTokens() != null) limits.put("maxOutputTokens", run.maxOutputTokens());
        limits.put("stepsUsed", run.stepsUsed());
        limits.put("toolCallsUsed", run.toolCallsUsed());
        limits.put("childrenUsed", run.childrenUsed());
        limits.put("inputTokensUsed", run.inputTokensUsed());
        limits.put("outputTokensUsed", run.outputTokensUsed());

        String pendingResume = jdbc.queryForObject(
                "SELECT COALESCE(pending_resume::text, 'null') FROM agent_run WHERE project_id=? AND id=?",
                String.class, run.projectId(), run.id());
        try {
            var resume = json.readTree(pendingResume == null ? "null" : pendingResume);
            context.set("pendingResume", resume == null || resume.isNull()
                    ? json.createObjectNode().put("kind", "NONE") : resume);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            context.set("pendingResume", json.createObjectNode().put("kind", "NONE"));
        }

        context.put("eventSeqBase", eventRepository.lastSequence(run.projectId(), run.id()));
        context.put("timeContext", TimeContext.beijingTimeContext());
        return context;
    }

    public AgentRunView requireRun(UUID projectId, UUID runId) {
        return repository.findRun(projectId, runId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_RUN_NOT_FOUND));
    }

    private SessionBudgetSnapshot sessionBudget(AgentRunView run) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT COALESCE(max_aggregate_tokens,0) AS max_tokens, aggregate_tokens_used "
                        + "FROM agent_session WHERE id=?", run.sessionId());
        long max = ((Number) row.get("max_tokens")).longValue();
        long used = ((Number) row.get("aggregate_tokens_used")).longValue();
        AgentSessionBudgetPolicy.Level level = AgentSessionBudgetPolicy.evaluate(
                used, max > 0 ? max : null);
        return new SessionBudgetSnapshot(level, used, max > 0 ? max : null);
    }

    private AgentContextBudget.Budget contextBudget(SessionBudgetSnapshot session,
            UserAiProvider provider) {
        AgentContextBudget.ModelWindow window = provider == null
                ? AgentContextBudget.ModelWindow.unknown()
                : modelWindows.resolve(provider.providerType().name(), provider.baseUrl(),
                        provider.apiPath(), provider.modelName(), provider.contextWindowTokens());
        int output = provider == null ? 0 : provider.maxOutputTokens();
        return AgentContextBudget.perRequest(contextProperties, window, Integer.MAX_VALUE,
                output, false);
    }

    private int modelWindowTokens(UserAiProvider provider, AgentContextBudget.Budget budget) {
        if (provider == null) {
            return budget.hardInputTokens();
        }
        AgentContextBudget.ModelWindow window = modelWindows.resolve(
                provider.providerType().name(), provider.baseUrl(), provider.apiPath(),
                provider.modelName(), provider.contextWindowTokens());
        return window.known() ? window.windowTokens() : budget.hardInputTokens();
    }

    private UserAiProvider provider(UUID userId, UUID lockedModelId) {
        if (lockedModelId != null) {
            try {
                return providers.requireExplicit(userId, lockedModelId);
            } catch (RuntimeException unavailable) {
                return null;
            }
        }
        try {
            return providers.resolve(userId, ModelPurpose.AGENT);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private String sessionCompactionSummary(UUID sessionId) {
        var rows = jdbc.queryForList(
                "SELECT compaction_summary FROM agent_session WHERE id=?", String.class, sessionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<UUID> focusedDocumentIds(AgentRunView run) {
        if (run.focusedDocumentIdsJson() == null || run.focusedDocumentIdsJson().isBlank()) {
            return List.of();
        }
        try {
            List<UUID> ids = new ArrayList<>();
            for (JsonNode id : json.readTree(run.focusedDocumentIdsJson())) {
                try {
                    ids.add(UUID.fromString(id.asText()));
                } catch (IllegalArgumentException ignored) {
                    // 历史脏数据不阻断上下文；非法 ID 直接忽略。
                }
            }
            return List.copyOf(ids);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return List.of();
        }
    }

    private JsonNode memoryIndex(UUID projectId) {
        Optional<String> cached = memoryCache.read(projectId);
        if (cached.isPresent()) {
            try {
                JsonNode node = json.readTree(cached.get());
                if (node != null && node.isArray()) {
                    return node;
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
                // 缓存损坏视为未命中。
            }
        }
        var index = json.createArrayNode();
        int tokens = 0;
        for (AgentMemoryView memory : memories.recallIndex(projectId)) {
            var node = json.createObjectNode();
            node.put("id", memory.id().toString());
            node.put("type", memory.type());
            node.put("verificationState", memory.verificationState());
            node.put("title", truncate(memory.title(), 80));
            node.put("summary", truncate(oneLine(memory.content()), MEMORY_SUMMARY_CHARS));
            node.put("updatedAt", memory.updatedAt() == null ? null : memory.updatedAt().toString());
            int estimate = TokenEstimator.estimate(json.valueToTree(node).toString());
            if (!index.isEmpty() && tokens + estimate > MEMORY_INDEX_TOKEN_BUDGET) {
                break;
            }
            index.add(node);
            tokens += estimate;
        }
        memoryCache.write(projectId, index);
        return index;
    }

    private void persistInjectedMemoryIds(AgentRunView run, JsonNode memoryIndex) {
        if (memoryIndex == null || !memoryIndex.isArray()) {
            return;
        }
        var ids = json.createArrayNode();
        for (JsonNode memory : memoryIndex) {
            ids.add(memory.path("id").asText());
        }
        String value = ids.toString();
        jdbc.update("""
                UPDATE agent_run SET injected_memory_ids=?::jsonb, updated_at=now()
                WHERE project_id=? AND id=? AND injected_memory_ids IS DISTINCT FROM ?::jsonb
                """, value, run.projectId(), run.id(), value);
    }

    private AgentExecutionContext executionContext(AgentRunView run, AgentScenario scenario) {
        AgentPageContext page = pageContext(run);
        String realRole = access.requireMember(run.projectId(), run.requesterId()).name();
        return new AgentExecutionContext(
                run.id(), run.sessionId(), run.projectId(), run.requesterId(), realRole,
                run.scheduled(), page,
                AgentRuntimeLimits.forRun(run.contextPolicyVersion(), run.depth(), run.skillCode()),
                run.depth(), List.of());
    }

    private AgentPageContext pageContext(AgentRunView run) {
        if (run.pageContextJson() == null || run.pageContextJson().isBlank()) {
            return AgentPageContext.empty();
        }
        try {
            return json.readValue(run.pageContextJson(), AgentPageContext.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            return AgentPageContext.empty();
        }
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static String truncate(String value, int maxCodePoints) {
        if (value == null) return "";
        int count = value.codePointCount(0, value.length());
        if (count <= maxCodePoints) return value;
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end) + "…";
    }

    static String contractBudgetLevel(AgentSessionBudgetPolicy.Level level) {
        return switch (level) {
            case NONE -> "OK";
            case FINALIZE -> "FINALIZE";
            case EXHAUSTED -> "EXHAUSTED";
        };
    }

    private record SessionBudgetSnapshot(AgentSessionBudgetPolicy.Level level,
            long usedTokens, Long capTokens) {
    }
}
