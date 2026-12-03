package com.shitulelv.aicollab.infrastructure.ai.shared.api;

import com.shitulelv.aicollab.common.api.ApiResponse;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.infrastructure.ai.shared.AdminAiProviderService;
import com.shitulelv.aicollab.infrastructure.ai.model.ModelProviderType;
import com.shitulelv.aicollab.infrastructure.ai.user.ProviderConnectionService;
import com.shitulelv.aicollab.infrastructure.ai.user.api.DiscoveredModelView;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionRequest;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderConnectionView;
import com.shitulelv.aicollab.infrastructure.ai.user.api.ProviderModelRequest;
import com.shitulelv.aicollab.infrastructure.ai.user.api.UserAiProviderRequest;
import com.shitulelv.aicollab.user.service.UserService;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/ai/providers")
public class AdminAiProviderController {
    private final AdminAiProviderService adminAiService;
    private final UserService userService;
    private final ProviderConnectionService connections;

    @org.springframework.beans.factory.annotation.Autowired
    public AdminAiProviderController(AdminAiProviderService adminAiService, UserService userService,
            ProviderConnectionService connections) {
        this.adminAiService = adminAiService;
        this.userService = userService;
        this.connections = connections;
    }

    /** 兼容既有单测/装配点；连接管理端点只在完整构造下可用。 */
    public AdminAiProviderController(AdminAiProviderService adminAiService, UserService userService) {
        this(adminAiService, userService, null);
    }

    // ------------------------------------------------ 管理员：连接 × 多模型

    @GetMapping("/connections")
    public ApiResponse<List<ProviderConnectionView>> connectionList(
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.list(checkAdmin(jwt), true));
    }

    @PostMapping("/connections")
    public ApiResponse<ProviderConnectionView> createConnection(
            @Valid @RequestBody ProviderConnectionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.create(checkAdmin(jwt), request));
    }

    @PatchMapping("/connections/{connectionId}")
    public ApiResponse<ProviderConnectionView> updateConnection(
            @PathVariable UUID connectionId,
            @Valid @RequestBody ProviderConnectionRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.updateForAdmin(checkAdmin(jwt), connectionId, request));
    }

    @DeleteMapping("/connections/{connectionId}")
    public ApiResponse<Void> deleteConnection(@PathVariable UUID connectionId,
            @AuthenticationPrincipal Jwt jwt) {
        connections.deleteForAdmin(checkAdmin(jwt), connectionId);
        return ApiResponse.success(null);
    }

    @PostMapping("/connections/{connectionId}/models")
    public ApiResponse<ProviderConnectionView.ModelView> createConnectionModel(
            @PathVariable UUID connectionId,
            @Valid @RequestBody ProviderModelRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.createModelForAdmin(checkAdmin(jwt), connectionId, request));
    }

    @PatchMapping("/connections/{connectionId}/models/{modelId}")
    public ApiResponse<ProviderConnectionView.ModelView> updateConnectionModel(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @Valid @RequestBody ProviderModelRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.updateModelForAdmin(checkAdmin(jwt), connectionId, modelId, request));
    }

    @DeleteMapping("/connections/{connectionId}/models/{modelId}")
    public ApiResponse<Void> deleteConnectionModel(@PathVariable UUID connectionId,
            @PathVariable UUID modelId, @AuthenticationPrincipal Jwt jwt) {
        connections.deleteModelForAdmin(checkAdmin(jwt), connectionId, modelId);
        return ApiResponse.success(null);
    }

    @PostMapping("/connections/{connectionId}/models/{modelId}/test")
    public ApiResponse<AdminAiProviderTestView> testConnectionModel(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.test(adminId, modelId));
    }

    @PostMapping("/connections/{connectionId}/models/{modelId}/test-capability")
    public ApiResponse<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Evidence> testConnectionModelCapability(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @RequestParam com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.Mode mode,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(connections.testProbeForAdmin(
                checkAdmin(jwt), connectionId, modelId, mode));
    }

    @GetMapping("/connections/{connectionId}/models/{modelId}/probe-results")
    public ApiResponse<List<com.shitulelv.aicollab.infrastructure.ai.user.AiCapabilityProbeService.ProbeResultView>> connectionModelProbeResults(
            @PathVariable UUID connectionId, @PathVariable UUID modelId,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.probeResultsForAdmin(checkAdmin(jwt), connectionId, modelId));
    }

    @GetMapping("/connections/{connectionId}/models")
    public ApiResponse<List<DiscoveredModelView>> discoverConnectionModels(
            @PathVariable UUID connectionId,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.discoverModelsForAdmin(checkAdmin(jwt), connectionId, refresh));
    }

    @PostMapping("/connections/{connectionId}/model-metadata-discovery")
    public ApiResponse<List<DiscoveredModelView>> discoverConnectionModelMetadata(
            @PathVariable UUID connectionId, @AuthenticationPrincipal Jwt jwt) {
        return ApiResponse.success(
                connections.discoverUnsavedModelsForAdmin(checkAdmin(jwt), connectionId));
    }

    @GetMapping
    public ApiResponse<List<AdminSharedAiProviderView>> list(@AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.listAdminProviders(adminId));
    }

    @PostMapping
    public ApiResponse<AdminSharedAiProviderView> create(
            @Valid @RequestBody UserAiProviderRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.create(adminId, request));
    }

    @PutMapping("/{id}")
    public ApiResponse<AdminSharedAiProviderView> update(
            @PathVariable UUID id,
            @Valid @RequestBody UserAiProviderRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.update(adminId, id, request));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        adminAiService.delete(adminId, id);
        return ApiResponse.success(null);
    }

    @PostMapping("/{id}/test")
    public ApiResponse<AdminAiProviderTestView> test(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.test(adminId, id));
    }

    @GetMapping("/{id}/models")
    public ApiResponse<List<String>> models(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.discoverModels(adminId, id, refresh));
    }

    @PostMapping("/model-discovery")
    public ApiResponse<List<String>> discoverUnsavedModels(
            @Valid @RequestBody UnsavedModelDiscoveryRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.discoverUnsavedModels(
                adminId, request.providerType(), request.baseUrl(), request.apiPath(), request.apiKey()));
    }

    @GetMapping("/{id}/model-metadata")
    public ApiResponse<List<DiscoveredModelView>> modelMetadata(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "false") boolean refresh,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.discoverModelMetadata(adminId, id, refresh));
    }

    @PostMapping("/model-metadata-discovery")
    public ApiResponse<List<DiscoveredModelView>> discoverUnsavedModelMetadata(
            @Valid @RequestBody UnsavedModelDiscoveryRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.discoverUnsavedModelMetadata(
                adminId, request.providerType(), request.baseUrl(), request.apiPath(), request.apiKey()));
    }

    @PostMapping("/{id}/publish")
    public ApiResponse<AdminSharedAiProviderView> publishShared(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.publishShared(adminId, id));
    }

    @PostMapping("/{id}/revoke")
    public ApiResponse<AdminSharedAiProviderView> revokeShared(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt) {
        UUID adminId = checkAdmin(jwt);
        return ApiResponse.success(adminAiService.revokeShared(adminId, id));
    }

    private UUID checkAdmin(Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED);
        }
        UUID userId;
        try {
            userId = UUID.fromString(jwt.getSubject());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHORIZED);
        }
        userService.requireSystemAdmin(userId);
        return userId;
    }

    public record UnsavedModelDiscoveryRequest(
            @jakarta.validation.constraints.NotNull ModelProviderType providerType,
            @jakarta.validation.constraints.NotBlank String baseUrl,
            @jakarta.validation.constraints.NotBlank String apiPath,
            @jakarta.validation.constraints.NotBlank String apiKey) {
    }
}
