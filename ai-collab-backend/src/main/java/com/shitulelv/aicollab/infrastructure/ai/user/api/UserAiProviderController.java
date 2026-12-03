package com.shitulelv.aicollab.infrastructure.ai.user.api;

import com.shitulelv.aicollab.common.api.ApiResponse;
import com.shitulelv.aicollab.infrastructure.ai.ChatCompletionResult;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelPurpose;
import com.shitulelv.aicollab.infrastructure.ai.user.ProviderProfileCatalog;
import com.shitulelv.aicollab.infrastructure.ai.user.UserAiProviderService;
import com.shitulelv.aicollab.infrastructure.ai.user.api.DiscoveredModelView;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * 个人 AI Provider 接口：Credential 归属永远是当前登录用户。
 */
@RestController
@RequestMapping("/api/v1/user/ai-providers")
public class UserAiProviderController {
    private final UserAiProviderService providers;
    private final com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService probes;
    private final com.shitulelv.aicollab.infrastructure.ai.user.ProviderModelDiscoveryService discovery;
    private final com.shitulelv.aicollab.infrastructure.ai.user.ProviderConnectionService connections;

    @org.springframework.beans.factory.annotation.Autowired
    public UserAiProviderController(
            UserAiProviderService providers,
            com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService probes,
            com.shitulelv.aicollab.infrastructure.ai.user.ProviderModelDiscoveryService discovery,
            com.shitulelv.aicollab.infrastructure.ai.user.ProviderConnectionService connections) {
        this.providers = providers;
        this.probes = probes;
        this.discovery = discovery;
        this.connections = connections;
    }

    /** 兼容既有单测/装配点；连接管理端点只在完整构造下可用。 */
    public UserAiProviderController(
            UserAiProviderService providers,
            com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService probes,
            com.shitulelv.aicollab.infrastructure.ai.user.ProviderModelDiscoveryService discovery) {
        this(providers, probes, discovery, null);
    }

    // ------------------------------------------------ 服务商连接 × 多模型

    @GetMapping("/connections")
    public ApiResponse<List<com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView>> connectionList(
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.list(userId(jwt), false));
    }

    @PostMapping("/connections")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView> createConnection(
            @Valid @RequestBody com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.create(userId(jwt), request));
    }

    @PatchMapping("/connections/{connectionId}")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView> updateConnection(
            @PathVariable UUID connectionId,
            @Valid @RequestBody com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.update(userId(jwt), connectionId, request));
    }

    @DeleteMapping("/connections/{connectionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteConnection(@PathVariable UUID connectionId,
            @AuthenticationPrincipal Jwt jwt) {
        connections.delete(userId(jwt), connectionId);
    }

    @PostMapping("/connections/{connectionId}/models")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView.ModelView> createConnectionModel(
            @PathVariable UUID connectionId,
            @Valid @RequestBody com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderModelRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.createModel(userId(jwt), connectionId, request));
    }

    @PatchMapping("/connections/{connectionId}/models/{modelId}")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView.ModelView> updateConnectionModel(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @Valid @RequestBody com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderModelRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.updateModel(userId(jwt), connectionId, modelId, request));
    }

    @DeleteMapping("/connections/{connectionId}/models/{modelId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteConnectionModel(@PathVariable UUID connectionId, @PathVariable UUID modelId,
            @AuthenticationPrincipal Jwt jwt) {
        connections.deleteModel(userId(jwt), connectionId, modelId);
    }

    @PostMapping("/connections/{connectionId}/models/{modelId}/test")
    public ApiResponse<ChatCompletionResult> testConnectionModel(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.testModel(userId(jwt), connectionId, modelId));
    }

    @PostMapping("/connections/{connectionId}/models/{modelId}/test-capability")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Evidence> testConnectionModelCapability(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @RequestParam com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Mode mode,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.testProbe(userId(jwt), connectionId, modelId, mode));
    }

    @GetMapping("/connections/{connectionId}/models/{modelId}/probe-results")
    public ApiResponse<List<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.ProbeResultView>> connectionModelProbeResults(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.probeResults(userId(jwt), connectionId, modelId));
    }

    @GetMapping("/connections/{connectionId}/models")
    public ApiResponse<List<DiscoveredModelView>> discoverConnectionModels(
            @PathVariable UUID connectionId,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.discoverModels(userId(jwt), connectionId, refresh));
    }

    /** 使用连接已保存凭据做未保存模型元数据发现（不落库、不返回密钥）。 */
    @PostMapping("/connections/{connectionId}/model-metadata-discovery")
    public ApiResponse<List<DiscoveredModelView>> discoverConnectionModelMetadata(
            @PathVariable UUID connectionId, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.discoverUnsavedModels(userId(jwt), connectionId));
    }

    /** 三种自定义协议的接入档案：前端表单默认端点与能力候选的唯一事实源。 */
    @GetMapping("/profiles")
    public ApiResponse<List<ProviderProfileCatalog.ProviderProfile>> profiles() {
        return ApiResponse.success(ProviderProfileCatalog.all());
    }

    @GetMapping
    public ApiResponse<List<UserAiProviderView>> list(@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(providers.list(userId(jwt)));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<UserAiProviderView> create(
            @Valid @RequestBody UserAiProviderRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(providers.create(userId(jwt), request));
    }

    @PatchMapping("/{id}")
    public ApiResponse<UserAiProviderView> update(
            @PathVariable UUID id,
            @Valid @RequestBody UserAiProviderRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(providers.update(userId(jwt), id, request));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        providers.delete(userId(jwt), id);
    }

    @PostMapping("/{id}/test")
    public ApiResponse<ChatCompletionResult> test(
            @PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(providers.test(userId(jwt), id));
    }
    @PostMapping("/{id}/test-capability")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Evidence> testCapability(
            @PathVariable UUID id,
            @RequestParam com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Mode mode,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(probes.test(userId(jwt),id,mode));
    }

    /** 各探针模式最新结果；配置变更后的旧结论以 stale 标记（前端展示为“已过期”）。 */
    @GetMapping("/{id}/probe-results")
    public ApiResponse<List<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.ProbeResultView>> probeResults(
            @PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(probes.results(userId(jwt), id));
    }

    /**
     * 一键「检测并配置」：静态绑定版本 → 串行真实探针 → PASS 能力 CAS 写回。
     * 用户一次确认即授权本次列出的全部请求（连接 1 + 流式 1 + 规划最多 4 + 工具 1）。
     */
    @PostMapping("/{id}/detect-and-configure")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.DetectAndConfigureResult> detectAndConfigure(
            @PathVariable UUID id,
            @RequestBody DetectAndConfigureRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(probes.detectAndConfigure(
                userId(jwt), id, Boolean.TRUE.equals(request.planning()), Boolean.TRUE.equals(request.nativeTools())));
    }

    /** 未保存配置的模型发现：输入 Key 后即可一键获取模型列表；Key 只用于本次只读请求，不落库。 */
    @PostMapping("/model-discovery")
    public ApiResponse<List<String>> discoverUnsavedModels(
            @Valid @RequestBody UnsavedModelDiscoveryRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(discovery.discoverUnsaved(
                userId(jwt), request.providerType(), request.baseUrl(), request.apiPath(), request.apiKey()));
    }

    /** 模型列表发现（只读 GET，不消耗推理）；失败时前端降级为手动填写模型 ID。 */
    @GetMapping("/{id}/models")
    public ApiResponse<List<String>> models(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(discovery.models(userId(jwt), id, refresh));
    }

    @PostMapping("/model-metadata-discovery")
    public ApiResponse<List<DiscoveredModelView>> discoverUnsavedModelMetadata(
            @Valid @RequestBody UnsavedModelDiscoveryRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(discovery.discoverUnsavedModelDetails(
                userId(jwt), request.providerType(), request.baseUrl(), request.apiPath(), request.apiKey()));
    }

    @GetMapping("/{id}/model-metadata")
    public ApiResponse<List<DiscoveredModelView>> modelMetadata(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(discovery.modelDetails(userId(jwt), id, refresh));
    }

    @PutMapping("/defaults")
    public ApiResponse<Void> setDefault(
            @RequestBody SetDefaultRequest request, @AuthenticationPrincipal Jwt jwt) {
        providers.setDefault(userId(jwt), request.providerId());
        return ApiResponse.success(null);
    }

    @GetMapping("/purposes")
    public ApiResponse<java.util.Map<ModelPurpose, UUID>> listPurposes(@AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(providers.listAssignments(userId(jwt)));
    }

    @PutMapping("/purposes/{purpose}")
    public ApiResponse<Void> assignPurpose(
            @PathVariable ModelPurpose purpose,
            @RequestBody AssignPurposeRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        providers.assignPurpose(userId(jwt), purpose, request.providerId());
        return ApiResponse.success(null);
    }

    @DeleteMapping("/purposes/{purpose}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unassignPurpose(
            @PathVariable ModelPurpose purpose, @AuthenticationPrincipal Jwt jwt) {
        providers.unassignPurpose(userId(jwt), purpose);
    }

    private static UUID userId(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }

    public record SetDefaultRequest(UUID providerId) {
    }

    public record AssignPurposeRequest(UUID providerId) {
    }

    /** 可选深度能力测试开关：规划契约与原生工具探针。 */
    public record DetectAndConfigureRequest(Boolean planning, Boolean nativeTools) {
    }

    public record UnsavedModelDiscoveryRequest(
            @jakarta.validation.constraints.NotNull com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType providerType,
            @jakarta.validation.constraints.NotBlank String baseUrl,
            @jakarta.validation.constraints.NotBlank String apiPath,
            @jakarta.validation.constraints.NotBlank String apiKey) {
    }
}
