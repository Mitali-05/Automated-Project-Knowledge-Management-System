package com.pkm.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkm.activity.ActivityService;
import com.pkm.assistant.GeminiClient;
import com.pkm.assistant.KnowledgeVector;
import com.pkm.assistant.KnowledgeVectorRepository;
import com.pkm.common.ApiException;
import com.pkm.freshness.FreshnessService;
import com.pkm.freshness.RepositorySnapshot;
import com.pkm.freshness.RepositorySnapshotRepository;
import com.pkm.ingest.IngestDtos.*;
import com.pkm.integration.github.GitHubAppService;
import com.pkm.knowledge.KnowledgeEvidence;
import com.pkm.knowledge.KnowledgeItem;
import com.pkm.knowledge.KnowledgeItemRepository;
import com.pkm.notification.NotificationService;
import com.pkm.project.*;
import com.pkm.project.ProjectRepositoryLink.SyncStatus;
import com.pkm.report.RepositoryReport;
import com.pkm.report.RepositoryReportRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Service
public class IngestService {

    private final ProjectRepositoryLinkRepository repoRepository;
    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository memberRepository;
    private final KnowledgeItemRepository knowledgeRepository;
    private final ActivityService activity;
    private final NotificationService notifications;
    private final GitHubAppService github;
    private final FreshnessService freshnessService;
    private final GeminiClient geminiClient;
    private final KnowledgeVectorRepository vectorRepository;
    private final ExtractionJobRepository extractionJobRepository;
    private final RepositorySnapshotRepository snapshotRepository;
    private final RepositoryReportRepository reportRepository;
    private final ObjectMapper objectMapper;

    public IngestService(ProjectRepositoryLinkRepository repoRepository,
                         ProjectRepository projectRepository,
                         ProjectMemberRepository memberRepository,
                         KnowledgeItemRepository knowledgeRepository,
                         ActivityService activity,
                         NotificationService notifications,
                         GitHubAppService github,
                         FreshnessService freshnessService,
                         GeminiClient geminiClient,
                         KnowledgeVectorRepository vectorRepository,
                         ExtractionJobRepository extractionJobRepository,
                         RepositorySnapshotRepository snapshotRepository,
                         RepositoryReportRepository reportRepository,
                         ObjectMapper objectMapper) {
        this.repoRepository = repoRepository;
        this.projectRepository = projectRepository;
        this.memberRepository = memberRepository;
        this.knowledgeRepository = knowledgeRepository;
        this.activity = activity;
        this.notifications = notifications;
        this.github = github;
        this.freshnessService = freshnessService;
        this.geminiClient = geminiClient;
        this.vectorRepository = vectorRepository;
        this.extractionJobRepository = extractionJobRepository;
        this.snapshotRepository = snapshotRepository;
        this.reportRepository = reportRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<PendingRepository> repositories(SyncStatus status) {
        return repoRepository.findAll().stream()
                .filter(r -> status == null || r.getSyncStatus() == status)
                .map(this::repositoryDto)
                .toList();
    }

    @Transactional
    public Optional<PendingRepository> claimRepository() {
        repoRepository.lockExtractionQueue();
        return repoRepository.lockNextPending().map(repo -> {
            updateStatus(repo.getId(), new StatusUpdate("SYNCING", "Worker claimed the queued repository."));
            return repositoryDto(repo);
        });
    }

    private PendingRepository repositoryDto(ProjectRepositoryLink repo) {
        Project project = repo.getProject();
        return new PendingRepository(repo.getId(), project.getId(), project.getName(), repo.getUrl(),
                repo.getRepoOwner(), repo.getRepoName(), repo.getSyncStatus().name(),
                project.getOrganization().getGithubInstallationId(), resolveSyncedCommitSha(repo),
                knowledgeRepository.countByRepositoryId(repo.getId()), reportRepository.existsById(repo.getId()));
    }

    @Transactional(readOnly = true)
    public RepositoryContext getRepositoryContext(Long repositoryId) {
        ProjectRepositoryLink repo = loadRepo(repositoryId);
        Optional<RepositoryReport> reportRow = reportRepository.findById(repositoryId);
        JsonNode reportNode = null;
        if (reportRow.isPresent()) {
            try {
                reportNode = objectMapper.readTree(reportRow.get().getReport());
            } catch (Exception ignored) {
                reportNode = null;
            }
        }
        List<KnowledgeContextItem> items = knowledgeRepository.findAllWithEvidence(repo.getProject().getId()).stream()
                .filter(k -> k.getRepository() != null && k.getRepository().getId().equals(repositoryId))
                .map(k -> new KnowledgeContextItem(
                        k.getExternalId(),
                        k.getTitle(),
                        k.getKnowledgeType(),
                        k.getModule(),
                        k.getSummary(),
                        k.getConfidence(),
                        k.getEvidence().stream().map(KnowledgeEvidence::getSourceRef).toList()))
                .toList();
        return new RepositoryContext(
                repo.getId(),
                repo.getProject().getId(),
                repo.getRepoOwner(),
                repo.getRepoName(),
                resolveSyncedCommitSha(repo),
                repo.getLastCheckedCommit(),
                reportNode != null,
                reportNode,
                items);
    }

    @Transactional(readOnly = true)
    public TokenResponse githubToken(Long repositoryId) {
        ProjectRepositoryLink repo = loadRepo(repositoryId);
        String installationId = repo.getProject().getOrganization().getGithubInstallationId();
        if (installationId == null || installationId.isBlank()) {
            throw ApiException.notFound("Connect the GitHub App for this organization before syncing repositories");
        }
        if (!repo.getProject().getOrganization().isGithubInstallationVerified()) {
            throw ApiException.forbidden("Reconnect GitHub: installation ownership has not been verified");
        }
        return new TokenResponse(github.installationToken(installationId));
    }

    @Transactional
    public void updateStatus(Long repositoryId, StatusUpdate update) {
        ProjectRepositoryLink repo = loadRepo(repositoryId);
        SyncStatus previousStatus = repo.getSyncStatus();
        SyncStatus status = SyncStatus.valueOf(update.status());
        repo.setSyncStatus(status);
        if (update.message() != null || status == SyncStatus.FAILED) {
            repo.setLastSyncMessage(update.message());
        }
        Project project = repo.getProject();
        String label = repo.getRepoOwner() + "/" + repo.getRepoName();

        ExtractionJob job = resolveOrCreateJobForUpdate(repo, status, update);
        if (update.commitSha() != null && !update.commitSha().isBlank()) {
            job.setCommitSha(update.commitSha().trim());
        }
        if (update.itemsExtracted() != null) {
            job.setItemsExtracted(update.itemsExtracted());
        }
        if (update.trustScore() != null) {
            job.setTrustScore(update.trustScore());
        }

        if (status == SyncStatus.SYNCING) {
            job.setStatus("RUNNING");
            int nextProgress = update.progress() != null
                    ? Math.max(job.getProgress(), Math.min(99, update.progress()))
                    : Math.max(job.getProgress(), 20);
            job.setProgress(nextProgress);
            if (update.stage() != null && !update.stage().isBlank()) {
                job.setStage(update.stage().trim());
            } else if (job.getStage() == null || job.getStage().isBlank() || nextProgress >= 20) {
                job.setStage(stageForProgress(nextProgress));
            }
            if (update.message() != null && !update.message().isBlank()) {
                job.setStatusMessage(update.message());
            } else if (job.getStatusMessage() == null || job.getStatusMessage().isBlank()) {
                job.setStatusMessage("Connecting to GitHub repository and executing knowledge extraction...");
            }
            String logEntry = update.logLine() != null && !update.logLine().isBlank()
                    ? update.logLine().trim() + "\n"
                    : (previousStatus != SyncStatus.SYNCING
                        ? "STATUS: " + nextProgress + " | RUNNING | Connected to repository " + label + ". Starting extraction...\n"
                        : null);
            appendJobLog(job, logEntry);
            extractionJobRepository.save(job);
        } else if (status == SyncStatus.SYNCED) {
            String effectiveCommitSha = update.commitSha() != null && !update.commitSha().isBlank()
                    ? update.commitSha().trim()
                    : job.getCommitSha();
            String recordedSha = freshnessService.recordSyncBaseline(repo, effectiveCommitSha);

            repo.setLastSyncedAt(Instant.now());
            repo.setLastSyncMessage(update.message() != null && !update.message().isBlank()
                    ? update.message() : "Knowledge extraction and vector indexing complete");

            job.setStatus("COMPLETED");
            job.setProgress(100);
            job.setStage("Finalization");
            job.setCommitSha(recordedSha);
            job.setStatusMessage(update.message() != null && !update.message().isBlank()
                    ? update.message()
                    : "Knowledge extraction and vector indexing complete");
            if (job.getItemsExtracted() == null || job.getItemsExtracted() == 0) {
                long repoItems = knowledgeRepository.countByRepositoryId(repositoryId);
                if (repoItems > 0) {
                    job.setItemsExtracted((int) repoItems);
                }
            }
            job.setCompletedAt(Instant.now());
            if (job.getStartedAt() != null) {
                job.setDurationSeconds((int) Math.max(0L,
                        java.time.Duration.between(job.getStartedAt(), job.getCompletedAt()).toSeconds()));
            }
            String logEntry = (update.logLine() != null && !update.logLine().isBlank()
                    ? update.logLine().trim() + "\n" : "")
                    + "STATUS: 100 | COMPLETED | Synced " + label + " at checkpoint "
                    + (recordedSha != null ? recordedSha.substring(0, Math.min(7, recordedSha.length())) : "HEAD") + "\n";
            appendJobLog(job, logEntry);
            extractionJobRepository.save(job);

            activity.record(project, "SYNC_COMPLETED", "Knowledge extracted from " + label, "PRISM", repo.getUrl());
            notifyMembers(project, "Knowledge ready: " + project.getName(), "Extraction finished for " + label + ".");
        } else if (status == SyncStatus.FAILED) {
            int failureProgress = Math.max(5, job.getProgress());
            job.setStatus("FAILED");
            job.setProgress(failureProgress);
            job.setStage("Extraction Failed");
            job.setStatusMessage(update.message() != null ? update.message() : "Extraction failed");
            job.setErrorMessage(update.message());
            job.setCompletedAt(Instant.now());
            if (job.getStartedAt() != null) {
                job.setDurationSeconds((int) Math.max(0L,
                        java.time.Duration.between(job.getStartedAt(), job.getCompletedAt()).toSeconds()));
            }
            String logEntry = "FAILED: " + (update.message() != null ? update.message() : "Unknown failure") + "\n";
            appendJobLog(job, logEntry);
            extractionJobRepository.save(job);

            activity.record(project, "SYNC_FAILED", "Sync failed for " + label, "PRISM", repo.getUrl());
            notifyMembers(project, "Sync failed: " + project.getName(),
                    "Extraction for " + label + " failed" + (update.message() == null ? "." : ": " + update.message()));
        }
    }

    @Transactional
    public BatchResult saveKnowledge(Long projectId, KnowledgeBatch batch) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("Project not found"));
        ProjectRepositoryLink repo = null;
        if (batch.repositoryId() != null) {
            repo = loadRepo(batch.repositoryId());
            if (!repo.getProject().getId().equals(projectId)) {
                throw ApiException.badRequest("repositoryId does not belong to this project");
            }
            ExtractionJob job = resolveOrCreateJobForUpdate(repo, SyncStatus.SYNCING, new StatusUpdate("SYNCING", null));
            job.setProgress(Math.max(job.getProgress(), 75));
            job.setStage("Vector Indexing");
            job.setStatusMessage("Saved " + batch.items().size() + " knowledge items and generated embeddings");
            int currentItems = job.getItemsExtracted() != null ? job.getItemsExtracted() : 0;
            job.setItemsExtracted(Math.max(currentItems, batch.items().size()));
            appendJobLog(job, "STATUS: 75 | VECTOR_INDEXING | Indexed " + batch.items().size() + " verified knowledge items\n");
            extractionJobRepository.save(job);
        }
        int created = 0;
        int updated = 0;
        for (KnowledgeIn in : batch.items()) {
            KnowledgeItem item = in.externalId() == null ? null
                    : knowledgeRepository.findByProjectIdAndExternalId(projectId, in.externalId()).orElse(null);
            boolean isNew = item == null;
            if (isNew) {
                item = new KnowledgeItem();
                item.setProject(project);
                item.setExternalId(in.externalId());
            }
            item.setRepository(repo != null ? repo : item.getRepository());
            item.setTitle(in.title().trim());
            item.setKnowledgeType(in.type().trim());
            item.setSummary(in.summary().trim());
            item.setDetails(in.details());
            item.setModule(in.module());
            item.setConfidence(in.confidence());
            item.setUpdatedAt(Instant.now());

            item.getEvidence().clear();
            if (in.evidence() != null) {
                for (EvidenceIn e : in.evidence()) {
                    KnowledgeEvidence ev = new KnowledgeEvidence();
                    ev.setItem(item);
                    ev.setSourceType(e.type());
                    ev.setSourceRef(e.reference());
                    ev.setUrl(e.url());
                    ev.setExcerpt(e.excerpt());
                    item.getEvidence().add(ev);
                }
            }
            knowledgeRepository.save(item);
            if (geminiClient != null && geminiClient.isConfigured()) {
                try {
                    String textToEmbed = item.getTitle() + "\n"
                            + (item.getSummary() != null ? item.getSummary() : "") + "\n"
                            + (item.getDetails() != null ? item.getDetails() : "");
                    List<Double> embedding = geminiClient.generateEmbedding(textToEmbed);
                    if (embedding != null && !embedding.isEmpty()) {
                        KnowledgeVector vector = vectorRepository.findByKnowledgeItemId(item.getId())
                                .orElseGet(KnowledgeVector::new);
                        vector.setKnowledgeItem(item);
                        vector.setProject(project);
                        vector.setRepository(repo != null ? repo : item.getRepository());
                        vector.setEmbeddingText(textToEmbed);
                        vector.setDimensions(embedding.size());
                        vector.setEmbeddingJson(objectMapper.writeValueAsString(embedding));
                        vectorRepository.save(vector);
                    }
                } catch (Exception ignored) {
                }
            }
            if (isNew) {
                created++;
            } else {
                updated++;
            }
        }
        project.setUpdatedAt(Instant.now());
        return new BatchResult(created, updated);
    }

    @Transactional
    public BatchResult saveActivity(Long projectId, ActivityBatch batch) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("Project not found"));
        int created = 0;
        for (ActivityIn e : batch.events()) {
            String repoUrl = null;
            if (e.repositoryId() != null) {
                ProjectRepositoryLink repo = loadRepo(e.repositoryId());
                if (!repo.getProject().getId().equals(projectId)) {
                    throw ApiException.badRequest("repositoryId does not belong to this project");
                }
                repoUrl = repo.getUrl();
            }
            activity.record(project, e.type(), e.title(), e.actor(), repoUrl, e.sourceRef(), e.url(), e.occurredAt());
            created++;
        }
        return new BatchResult(created, 0);
    }

    private ExtractionJob resolveOrCreateJobForUpdate(ProjectRepositoryLink repo, SyncStatus status, StatusUpdate update) {
        Optional<ExtractionJob> active = extractionJobRepository
                .findFirstByRepositoryIdAndStatusInOrderByStartedAtDesc(repo.getId(), List.of("PENDING", "RUNNING"));
        if (active.isPresent()) {
            return active.get();
        }
        if (status != SyncStatus.SYNCING) {
            Optional<ExtractionJob> latest = extractionJobRepository.findFirstByRepositoryIdOrderByStartedAtDesc(repo.getId());
            if (latest.isPresent()) {
                return latest.get();
            }
        }
        ExtractionJob created = new ExtractionJob();
        created.setProject(repo.getProject());
        created.setRepository(repo);
        created.setStatus("RUNNING");
        int initialProgress = update.progress() != null ? update.progress() : 15;
        created.setProgress(initialProgress);
        created.setStage(stageForProgress(initialProgress));
        created.setStartedAt(repo.getAddedAt() != null && status == SyncStatus.FAILED ? repo.getAddedAt() : Instant.now());
        created.setItemsExtracted(0);
        created.setLogs("STATUS: 15 | INITIALIZED | Worker tracking started for " + repo.getRepoOwner() + "/" + repo.getRepoName() + "\n");
        return extractionJobRepository.save(created);
    }

    private String resolveSyncedCommitSha(ProjectRepositoryLink repo) {
        if (repo.getLastSyncedCommit() != null && !repo.getLastSyncedCommit().isBlank()) {
            return repo.getLastSyncedCommit();
        }
        return snapshotRepository.findFirstByRepositoryIdAndSyncStatusOrderByCreatedAtDesc(repo.getId(), "SYNCED")
                .map(RepositorySnapshot::getCommitSha)
                .filter(sha -> sha != null && !sha.isBlank() && !sha.startsWith("baseline-"))
                .orElse(null);
    }

    private static String stageForProgress(int progress) {
        if (progress < 20) return "Initialization";
        if (progress < 35) return "GitHub Connection";
        if (progress < 70) return "Knowledge Extraction";
        if (progress < 85) return "Vector Indexing";
        if (progress < 100) return "Drift & Freshness";
        return "Finalization";
    }

    private static void appendJobLog(ExtractionJob job, String entry) {
        if (entry == null || entry.isBlank()) {
            return;
        }
        String current = job.getLogs() == null ? "" : job.getLogs();
        if (current.endsWith(entry)) {
            return;
        }
        String combined = current + entry;
        if (combined.length() > 80_000) {
            combined = combined.substring(combined.length() - 80_000);
        }
        job.setLogs(combined);
    }

    private ProjectRepositoryLink loadRepo(Long id) {
        return repoRepository.findById(id).orElseThrow(() -> ApiException.notFound("Repository not found"));
    }

    private void notifyMembers(Project project, String title, String description) {
        memberRepository.findByProjectIdWithUser(project.getId())
                .forEach(m -> notifications.notify(m.getUser(), title, description, project.getId()));
    }
}
