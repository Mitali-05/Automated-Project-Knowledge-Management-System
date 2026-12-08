package com.pkm.ingest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.util.List;

/** Request/response shapes of the extraction-service API. See docs/INTEGRATION.md. */
public final class IngestDtos {

    private IngestDtos() {
    }

    public record PendingRepository(Long repositoryId, Long projectId, String projectName, String url,
                                    String owner, String name, String syncStatus, String githubInstallationId,
                                    String lastSyncedCommitSha, Long existingKnowledgeCount, Boolean hasReport) {
        public PendingRepository(Long repositoryId, Long projectId, String projectName, String url,
                                 String owner, String name, String syncStatus, String githubInstallationId) {
            this(repositoryId, projectId, projectName, url, owner, name, syncStatus, githubInstallationId, null, 0L, false);
        }
    }

    public record StatusUpdate(
            @NotBlank(message = "status is required")
            @Pattern(regexp = "SYNCING|SYNCED|FAILED", message = "status must be SYNCING, SYNCED or FAILED") String status,
            @Size(max = 500, message = "message is too long") String message,
            @Min(0) @Max(100) Integer progress,
            @Size(max = 100, message = "stage is too long") String stage,
            @Size(max = 2000, message = "logLine is too long") String logLine,
            @Size(max = 64, message = "commitSha is too long") String commitSha,
            @Min(0) Integer itemsExtracted,
            Double trustScore) {
        public StatusUpdate(String status, String message) {
            this(status, message, null, null, null, null, null, null);
        }
    }

    public record KnowledgeContextItem(
            String externalId,
            String title,
            String type,
            String module,
            String summary,
            Double confidence,
            List<String> evidencePaths) {
    }

    public record RepositoryContext(
            Long repositoryId,
            Long projectId,
            String owner,
            String name,
            String lastSyncedCommitSha,
            String lastCheckedCommitSha,
            boolean hasReport,
            com.fasterxml.jackson.databind.JsonNode report,
            List<KnowledgeContextItem> existingKnowledge) {
    }

    public record TokenResponse(String token) {
    }

    public record EvidenceIn(
            @NotBlank @Size(max = 30) String type,
            @NotBlank @Size(max = 512) String reference,
            @Size(max = 1024) String url,
            @Size(max = 4000) String excerpt) {
    }

    public record KnowledgeIn(
            /** Stable id from the extractor; re-sending the same id updates the item. */
            @Size(max = 128) String externalId,
            @NotBlank @Size(max = 512) String title,
            @NotBlank @Size(max = 50) String type,
            @NotBlank @Size(max = 8000) String summary,
            @Size(max = 20000) String details,
            @Size(max = 255) String module,
            @DecimalMin("0.0") @DecimalMax("1.0") Double confidence,
            @Valid @Size(max = 50) List<EvidenceIn> evidence) {
    }

    public record KnowledgeBatch(
            Long repositoryId,
            @NotNull @Size(min = 1, max = 500, message = "send between 1 and 500 items") List<@Valid KnowledgeIn> items) {
    }

    public record ActivityIn(
            @NotBlank @Size(max = 40) String type,
            @NotBlank @Size(max = 512) String title,
            @Size(max = 255) String actor,
            Long repositoryId,
            @Size(max = 255) String sourceRef,
            @Size(max = 1024) String url,
            Instant occurredAt) {
    }

    public record ActivityBatch(
            @NotNull @Size(min = 1, max = 1000, message = "send between 1 and 1000 events") List<@Valid ActivityIn> events) {
    }

    public record BatchResult(int created, int updated) {
    }
}
