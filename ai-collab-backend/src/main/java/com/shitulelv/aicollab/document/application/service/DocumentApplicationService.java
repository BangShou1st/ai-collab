package com.shitulelv.aicollab.document.application.service;

import com.shitulelv.aicollab.agent.job.AiIndexJobService;
import com.shitulelv.aicollab.common.exception.BusinessException;
import com.shitulelv.aicollab.common.exception.ErrorCode;
import com.shitulelv.aicollab.collaboration.application.port.ProjectEventDraft;
import com.shitulelv.aicollab.collaboration.application.service.ProjectEventPublicationService;
import com.shitulelv.aicollab.collaboration.domain.model.ProjectEventType;
import com.shitulelv.aicollab.document.application.view.DocumentDownloadResource;
import com.shitulelv.aicollab.document.application.view.DocumentDeletionAcceptedView;
import com.shitulelv.aicollab.document.application.view.DocumentView;
import com.shitulelv.aicollab.document.application.view.DownloadUrlView;
import com.shitulelv.aicollab.document.domain.model.DocumentStatus;
import com.shitulelv.aicollab.document.domain.service.DocumentFilePolicy;
import com.shitulelv.aicollab.document.infrastructure.entity.DocumentEntity;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentDeletionJob;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentDeletionJobRepository;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentRepository;
import com.shitulelv.aicollab.document.infrastructure.repository.DocumentVisibilityRepository;
import com.shitulelv.aicollab.document.infrastructure.storage.DocumentStorageGateway;
import com.shitulelv.aicollab.project.application.service.AuditService;
import com.shitulelv.aicollab.project.domain.policy.ProjectAccessGuard;
import com.shitulelv.aicollab.project.domain.policy.ProjectWriteGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class DocumentApplicationService {
    private static final Logger log = LoggerFactory.getLogger(DocumentApplicationService.class);
    private final DocumentRepository documents;
    private final DocumentStorageGateway storage;
    private final DocumentFilePolicy filePolicy;
    private final ProjectAccessGuard accessGuard;
    private final ProjectWriteGuard writeGuard;
    private final DocumentRegistrationService registration;
    private final DocumentRetryService retryService;
    private final DocumentDeletionJobRepository deletionJobs;
    private final AuditService audit;
    private final ApplicationEventPublisher events;
    private final DocumentVisibilityRepository visibility;
    private final AiIndexJobService indexJobs;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ProjectEventPublicationService projectEvents;

    public DocumentApplicationService(DocumentRepository documents, DocumentStorageGateway storage,
                                      DocumentFilePolicy filePolicy, ProjectAccessGuard accessGuard,
                                      ProjectWriteGuard writeGuard,
                                      DocumentRegistrationService registration,
                                      DocumentRetryService retryService,
                                      DocumentDeletionJobRepository deletionJobs,
                                      AuditService audit,
                                      ApplicationEventPublisher events,
                                      DocumentVisibilityRepository visibility, AiIndexJobService indexJobs) {
        this.documents = documents;
        this.storage = storage;
        this.filePolicy = filePolicy;
        this.accessGuard = accessGuard;
        this.writeGuard = writeGuard;
        this.registration = registration;
        this.retryService = retryService;
        this.deletionJobs = deletionJobs;
        this.audit = audit;
        this.events = events;
        this.visibility = visibility;
        this.indexJobs = indexJobs;
    }

    @Transactional(readOnly = true)
    public List<DocumentView> list(UUID projectId, UUID userId) {
        accessGuard.requireMember(projectId, userId);
        return documents.list(projectId).stream().filter(document -> visibility.readable(projectId, document.getId()))
                .map(DocumentApplicationService::view).toList();
    }

    @Transactional(readOnly = true)
    public DocumentView get(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireMember(projectId, userId);
        return view(requireReadableDocument(projectId, documentId));
    }

    public DocumentView upload(UUID projectId, MultipartFile file, String displayName, UUID userId) {
        accessGuard.requireAdmin(projectId, userId);
        writeGuard.requireWritable(projectId);
        DocumentFilePolicy.ValidatedFile valid = filePolicy.validate(file, displayName);
        UUID documentId = UUID.randomUUID();
        String objectKey = "projects/" + projectId + "/documents/" + documentId
                + "/source." + valid.extension().toLowerCase(Locale.ROOT);
        try (InputStream input = file.getInputStream()) {
            storage.put(objectKey, input, file.getSize(), valid.mimeType());
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.DOCUMENT_STORAGE_UNAVAILABLE);
        }

        DocumentEntity entity = new DocumentEntity();
        entity.setId(documentId);
        entity.setProjectId(projectId);
        entity.setDisplayName(valid.displayName());
        entity.setOriginalFilename(valid.originalFilename());
        entity.setMimeType(valid.mimeType());
        entity.setSizeBytes(file.getSize());
        entity.setObjectKey(objectKey);
        entity.setStatus(DocumentStatus.UPLOADED);
        entity.setChunkCount(0);
        entity.setUploadedBy(userId);
        try {
            registration.registerUploadedDocument(entity);
        } catch (RuntimeException exception) {
            compensateObject(objectKey);
            throw exception;
        }
        return view(requireDocument(projectId, documentId));
    }

    public DocumentView retry(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireAdmin(projectId, userId);
        writeGuard.requireWritable(projectId);
        DocumentEntity document = requireReadableDocument(projectId, documentId);
        if (document.getStatus() != DocumentStatus.FAILED) {
            throw new BusinessException(ErrorCode.DOCUMENT_PROCESSING_CONFLICT);
        }
        try (var ignored = storage.open(document.getObjectKey())) {
            // 仅确认原文件仍然存在，不读取或记录正文。
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.DOCUMENT_STORAGE_UNAVAILABLE);
        }
        retryService.request(projectId, documentId, userId);
        return view(requireDocument(projectId, documentId));
    }

    public DownloadUrlView downloadUrl(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireMember(projectId, userId);
        DocumentEntity document = requireReadableDocument(projectId, documentId);
        if (document.getStatus() == DocumentStatus.DELETING) {
            throw new BusinessException(ErrorCode.DOCUMENT_NOT_READY);
        }
        return storage.presign(document.getObjectKey(), document.getOriginalFilename(), Duration.ofMinutes(5));
    }

    public DocumentDownloadResource download(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireMember(projectId, userId);
        DocumentEntity document = requireReadableDocument(projectId, documentId);
        if (document.getStatus() == DocumentStatus.DELETING) {
            throw new BusinessException(ErrorCode.DOCUMENT_NOT_READY);
        }
        InputStream stream = storage.open(document.getObjectKey());
        return new DocumentDownloadResource(stream, document.getOriginalFilename(),
                document.getMimeType(), document.getSizeBytes());
    }

    @Transactional
    public DocumentDeletionAcceptedView delete(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireAdmin(projectId, userId);
        writeGuard.requireWritable(projectId);
        DocumentEntity document = requireDocument(projectId, documentId);
        if (document.getStatus() != DocumentStatus.DELETING) {
            if (documents.markDeleting(projectId, documentId)) {
                indexJobs.enqueueDeleteDocumentIndex(projectId, documentId);
            } else {
                document = requireDocument(projectId, documentId);
                if (document.getStatus() != DocumentStatus.DELETING) {
                    throw new BusinessException(ErrorCode.DOCUMENT_PROCESSING_CONFLICT);
                }
            }
        }
        DocumentDeletionJob job = deletionJobs.enqueueOrRetry(
                projectId, documentId, document.getObjectKey());
        return new DocumentDeletionAcceptedView(job.id(), job.status());
    }

    @Transactional
    public DocumentView reindex(UUID projectId, UUID documentId, UUID userId) {
        accessGuard.requireAdmin(projectId, userId);
        writeGuard.requireWritable(projectId);
        DocumentEntity document = requireReadableDocument(projectId, documentId);
        if (document.getStatus() != DocumentStatus.READY) {
            throw new BusinessException(ErrorCode.DOCUMENT_PROCESSING_CONFLICT,
                    "只有已完成索引的文档可以重新索引");
        }
        if (!documents.resetForReindex(projectId, documentId)) {
            throw new BusinessException(ErrorCode.DOCUMENT_PROCESSING_CONFLICT);
        }
        audit.write(projectId, userId, "DOCUMENT_REINDEX_REQUESTED", "PROJECT_DOCUMENT", documentId,
                Map.of("originalFilename", document.getOriginalFilename()));
        publishUpdatedEvent(projectId, documentId, userId, document.getOriginalFilename());
        events.publishEvent(new DocumentUploadedEvent(projectId, documentId));
        return view(documents.find(projectId, documentId).orElse(document));
    }

    private DocumentEntity requireDocument(UUID projectId, UUID documentId) {
        return documents.find(projectId, documentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.DOCUMENT_NOT_FOUND));
    }

    private DocumentEntity requireReadableDocument(UUID projectId, UUID documentId) {
        DocumentEntity document = requireDocument(projectId, documentId);
        if (!visibility.readable(projectId, documentId)) throw new BusinessException(ErrorCode.DOCUMENT_NOT_FOUND);
        return document;
    }

    private void compensateObject(String objectKey) {
        try {
            storage.delete(objectKey);
        } catch (RuntimeException exception) {
            log.error("文档注册失败后对象补偿删除失败，objectKeyDigest={}", shortDigest(objectKey));
        }
    }

    private static String shortDigest(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK 缺少 SHA-256", exception);
        }
    }

    private static DocumentView view(DocumentEntity item) {
        return new DocumentView(item.getId(), item.getProjectId(), item.getDisplayName(),
                item.getOriginalFilename(), item.getMimeType(), item.getSizeBytes(), item.getStatus(),
                item.getParserType(), item.getChunkCount(), item.getEmbeddingProvider(),
                item.getEmbeddingModel(), item.getEmbeddingDimension(), item.getErrorMessage(),
                item.getUploadedBy(), item.getUploadedByDisplayName(), item.getIndexedAt(),
                item.getVersion(), item.getCreatedAt(), item.getUpdatedAt());
    }

    private void publishUpdatedEvent(UUID projectId, UUID documentId, UUID actorId, String filename) {
        if (projectEvents == null) return;
        try {
            projectEvents.publish(new ProjectEventDraft(projectId, actorId,
                    ProjectEventType.DOCUMENT_UPDATED, "PROJECT_DOCUMENT", documentId,
                    "文档「" + filename + "」已请求更新索引",
                    Map.of("originalFilename", filename)), () -> { });
        } catch (BusinessException unavailable) {
            if (unavailable.getErrorCode() != ErrorCode.PROJECT_EVENT_PUBLISH_UNAVAILABLE) {
                throw unavailable;
            }
            log.warn("项目事件 MQ 不可用，文档更新事件仅保留本地审计: documentId={}", documentId);
        }
    }
}
