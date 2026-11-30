package com.shitulelv.aicollab.document.application.service;

import com.shitulelv.aicollab.document.application.view.DocumentSearchHit;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;

import java.util.List;
import java.util.UUID;

/**
 * P7 之后 Java 侧不再保留检索实现（检索统一由 Python worker 提供，见上位设计 §11 做减法清单）。
 *
 * <p>本类仅作为 Agent / 规划工具测试的<b>桩类型</b>保留：测试用 Mockito 打桩
 * {@link #search} 与 {@link DocumentScopeService#resolveUserDocumentScope}；
 * 真实检索语义（远程检索 + 引用复核）由 {@code P2RemoteProjectKnowledgeSearchTest} 与
 * {@code KnowledgeHitVerifierTest} 覆盖。</p>
 */
public class DocumentSearchService extends DocumentScopeService {

    public DocumentSearchService(DocumentRepository documents) {
        super(documents);
    }

    /** Java 侧检索链已于 P7 删除，调用方必须打桩。 */
    public List<DocumentSearchHit> search(UUID projectId, String query,
                                          List<UUID> documentIds, int topK) {
        throw new UnsupportedOperationException(
                "P7：Java 侧检索链已删除，检索统一由 Python worker 提供；测试必须打桩。");
    }
}