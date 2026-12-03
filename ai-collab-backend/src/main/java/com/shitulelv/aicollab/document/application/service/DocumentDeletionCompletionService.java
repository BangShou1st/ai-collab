package com.shitulelv.aicollab.document.application.service;

import com.shitulelv.aicollab.document.domain.model.DocumentStatus;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentDeletionJob;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentDeletionJobRepository;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
public class DocumentDeletionCompletionService {
    private final DocumentRepository documents;
    private final DocumentDeletionService deletionService;
    private final DocumentDeletionJobRepository jobs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectEventPublicationService projectEvents;

    public DocumentDeletionCompletionService(DocumentRepository documents,
                                             DocumentDeletionService deletionService,
                                             DocumentDeletionJobRepository jobs) {
        this.documents = documents;
        this.deletionService = deletionService;
        this.jobs = jobs;
    }

    /**
     * Row removal, the existing deletion audit, and DONE transition share one transaction.
     * If the row was already removed, DONE is still a valid idempotent outcome.
     */
    @Transactional
    public void purgeAndComplete(DocumentDeletionJob job) {
        Optional<DocumentEntity> document = documents.find(job.projectId(), job.documentId());
        if (document.isPresent()) {
            DocumentEntity entity = document.get();
            if (entity.getStatus() != DocumentStatus.DELETING) {
                throw new IllegalStateException("DOCUMENT_NOT_DELETING");
            }
            publishDeletedEvent(job.projectId(), job.documentId(), entity.getUploadedBy(),
                    entity.getOriginalFilename());
            deletionService.deleteRows(job.projectId(), job.documentId(), entity.getUploadedBy());
        }
        if (!jobs.markDone(job.id())) {
            throw new IllegalStateException("JOB_NOT_RUNNING");
        }
    }

    private void publishDeletedEvent(java.util.UUID projectId, java.util.UUID documentId,
            java.util.UUID actorId, String filename) {
        if (projectEvents == null) return;
        try {
            projectEvents.publish(new ProjectEventDraft(projectId, actorId,
                    ProjectEventType.DOCUMENT_DELETED, "PROJECT_DOCUMENT", documentId,
                    "文档「" + filename + "」已删除",
                    java.util.Map.of("originalFilename", filename)), () -> { });
        } catch (BusinessException unavailable) {
            if (unavailable.getErrorCode() != ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE) {
                throw unavailable;
            }
            org.slf4j.LoggerFactory.getLogger(DocumentDeletionCompletionService.class)
                    .warn("项目事件 MQ 不可用，文档删除事件仅保留本地审计: documentId={}", documentId);
        }
    }
}
