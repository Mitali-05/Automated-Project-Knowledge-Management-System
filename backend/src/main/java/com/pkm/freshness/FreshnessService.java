package com.pkm.freshness;

import com.pkm.common.ApiException;
import com.pkm.freshness.FreshnessDtos.*;
import com.pkm.integration.github.GitHubAppService;
import com.pkm.integration.github.GitHubAppService.CommitInfo;
import com.pkm.integration.github.GitHubAppService.CompareResult;
import com.pkm.integration.github.GitHubAppService.FileChange;
import com.pkm.knowledge.KnowledgeEvidence;
import com.pkm.knowledge.KnowledgeItem;
import com.pkm.knowledge.KnowledgeItemRepository;
import com.pkm.project.Project;
import com.pkm.project.ProjectAccess;
import com.pkm.project.ProjectRepository;
import com.pkm.project.ProjectRepositoryLink;
import com.pkm.project.ProjectRepositoryLinkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
@Transactional
public class FreshnessService {

    private static final Logger log = LoggerFactory.getLogger(FreshnessService.class);

    private final RepositorySnapshotRepository snapshotRepository;
    private final RepositoryChangeRepository changeRepository;
    private final KnowledgeFreshnessRepository freshnessRepository;
    private final KnowledgeChangeLinkRepository linkRepository;
    private final KnowledgeItemRepository knowledgeRepository;
    private final ProjectRepository projectRepository;
    private final ProjectRepositoryLinkRepository repoRepository;
    private final ProjectAccess access;
    private final GitHubAppService github;

    public FreshnessService(
            RepositorySnapshotRepository snapshotRepository,
            RepositoryChangeRepository changeRepository,
            KnowledgeFreshnessRepository freshnessRepository,
            KnowledgeChangeLinkRepository linkRepository,
            KnowledgeItemRepository knowledgeRepository,
            ProjectRepository projectRepository,
            ProjectRepositoryLinkRepository repoRepository,
            ProjectAccess access,
            GitHubAppService github) {
        this.snapshotRepository = snapshotRepository;
        this.changeRepository = changeRepository;
        this.freshnessRepository = freshnessRepository;
        this.linkRepository = linkRepository;
        this.knowledgeRepository = knowledgeRepository;
        this.projectRepository = projectRepository;
        this.repoRepository = repoRepository;
        this.access = access;
        this.github = github;
    }

    public String recordSyncBaseline(ProjectRepositoryLink repo, String optionalCommitSha) {
        String owner = repo.getRepoOwner();
        String name = repo.getRepoName();
        String installationId = repo.getProject().getOrganization().getGithubInstallationId();

        String commitSha = optionalCommitSha;
        if (commitSha == null || commitSha.isBlank()) {
            CommitInfo head = github.getHeadCommit(owner, name, installationId);
            if (head != null) {
                commitSha = head.sha();
            }
        }
        if (commitSha == null || commitSha.isBlank()) {
            throw ApiException.badRequest("Cannot record sync baseline without a real GitHub commit SHA");
        }

        String prevCheckpoint = resolveCheckedCheckpointCommit(repo);
        Instant syncTimestamp = Instant.now();

        RepositorySnapshot snapshot = new RepositorySnapshot();
        snapshot.setRepository(repo);
        snapshot.setProject(repo.getProject());
        snapshot.setCommitSha(commitSha);
        snapshot.setSyncStatus("SYNCED");
        snapshot.setCreatedAt(syncTimestamp);
        snapshotRepository.save(snapshot);

        repo.setLastSyncedCommit(commitSha);
        repo.setLastCheckedCommit(commitSha);
        repo.setLastDriftCheckedAt(syncTimestamp);
        repoRepository.save(repo);

        if (prevCheckpoint != null && !prevCheckpoint.equals(commitSha)
                && !prevCheckpoint.startsWith("baseline-") && !commitSha.startsWith("baseline-")) {
            CompareResult cmp = github.compareCommits(owner, name, prevCheckpoint, commitSha, installationId);
            if (!"error".equalsIgnoreCase(cmp.status()) && !"unknown".equalsIgnoreCase(cmp.status())) {
                saveCommitChanges(repo, repo.getProject(), prevCheckpoint, commitSha, cmp.files(),
                        "Comparison between " + prevCheckpoint.substring(0, Math.min(7, prevCheckpoint.length()))
                                + " and " + commitSha.substring(0, Math.min(7, commitSha.length())),
                        null, syncTimestamp);
            }
        }

        markRepositoryKnowledgeVerifiedAtCheckpoint(repo, commitSha, syncTimestamp);
        return commitSha;
    }

    public void evaluateDriftForRepository(ProjectRepositoryLink repo, String currentCommit) {
        List<KnowledgeItem> items = knowledgeRepository.findAllWithEvidence(repo.getProject().getId())
                .stream()
                .filter(k -> k.getRepository() != null && k.getRepository().getId().equals(repo.getId()))
                .toList();

        List<RepositoryChange> changes = changeRepository.findByRepositoryIdOrderByDetectedAtDesc(repo.getId());

        for (KnowledgeItem item : items) {
            evaluateKnowledgeItem(item, changes, currentCommit);
        }
    }

    public void evaluateKnowledgeItem(KnowledgeItem item, List<RepositoryChange> changes, String currentCommit) {
        Optional<KnowledgeFreshness> existingOpt = freshnessRepository.findByKnowledgeItemId(item.getId());
        KnowledgeFreshness existing = existingOpt.orElse(null);
        KnowledgeFreshness freshness = existingOpt.orElseGet(() -> {
            KnowledgeFreshness f = new KnowledgeFreshness();
            f.setKnowledgeItem(item);
            f.setProject(item.getProject());
            f.setRepository(item.getRepository());
            return f;
        });

        freshness.setAgeStatus(deriveAgeStatus(item.getUpdatedAt()));

        List<RepositoryChange> relevantChanges = (changes == null ? List.<RepositoryChange>of() : changes).stream()
                .filter(change -> existing == null || isChangeAfterCheckpoint(change, existing))
                .toList();

        List<String> affectedFiles = new ArrayList<>();
        List<KnowledgeChangeLink> newLinks = new ArrayList<>();
        boolean hasFileEvidence = false;
        boolean hasDeletedFile = false;

        for (KnowledgeEvidence ev : item.getEvidence()) {
            String path = extractFilePath(ev);
            if (path != null && !path.isBlank()) {
                hasFileEvidence = true;
                for (RepositoryChange change : relevantChanges) {
                    if (isPathMatch(path, change.getFilePath())) {
                        affectedFiles.add(change.getFilePath());
                        if ("REMOVED".equalsIgnoreCase(change.getChangeType()) || "DELETED".equalsIgnoreCase(change.getChangeType())) {
                            hasDeletedFile = true;
                        }
                        KnowledgeChangeLink link = new KnowledgeChangeLink();
                        link.setKnowledgeItem(item);
                        link.setRepositoryChange(change);
                        link.setMatchedFile(change.getFilePath());
                        link.setMatchedEvidence(ev);
                        newLinks.add(link);
                    }
                }
            }
        }

        if (!hasFileEvidence) {
            freshness.setChangeStatus("UNKNOWN");
            freshness.setReason("No file-level evidence found to track changes against repository commits.");
        } else if (!affectedFiles.isEmpty()) {
            freshness.setChangeStatus(hasDeletedFile ? "OUTDATED" : "POTENTIALLY_STALE");
            freshness.setAffectedCommit(relevantChanges.isEmpty() ? null : relevantChanges.get(0).getToCommit());
            freshness.setChangedFiles(String.join(",", affectedFiles.stream().distinct().toList()));
            freshness.setReason("Supporting source files have been modified after checkpoint: "
                    + String.join(", ", affectedFiles.stream().distinct().limit(3).toList()));
            freshness.setDetectedAt(Instant.now());

            linkRepository.deleteByKnowledgeItemId(item.getId());
            linkRepository.saveAll(newLinks);
        } else {
            freshness.setChangeStatus("CURRENT");
            if (currentCommit != null && !currentCommit.isBlank()) {
                freshness.setLastVerifiedCommit(currentCommit);
            }
            freshness.setChangedFiles(null);
            freshness.setReason("No changes detected in supporting source files since last checkpoint.");
            freshness.setLastVerifiedAt(Instant.now());
        }

        freshnessRepository.save(freshness);
    }

    public FreshnessOverviewDto getOverview(Long projectId, Long userId) {
        access.requireMember(projectId, userId);
        return calculateOverview(projectId);
    }

    public List<AffectedKnowledgeDto> getAffected(Long projectId, Long userId) {
        access.requireMember(projectId, userId);
        return freshnessRepository.findAffectedByProjectId(projectId).stream()
                .map(this::toAffectedDto)
                .toList();
    }

    public KnowledgeFreshnessDetailDto getDetail(Long projectId, Long knowledgeId, Long userId) {
        access.requireMember(projectId, userId);
        KnowledgeItem item = knowledgeRepository.findOneWithEvidence(knowledgeId, projectId)
                .orElseThrow(() -> ApiException.notFound("Knowledge item not found"));

        KnowledgeFreshness freshness = freshnessRepository.findByKnowledgeItemId(knowledgeId)
                .orElseGet(() -> {
                    KnowledgeFreshness f = new KnowledgeFreshness();
                    f.setKnowledgeItem(item);
                    f.setProject(item.getProject());
                    f.setRepository(item.getRepository());
                    f.setAgeStatus(deriveAgeStatus(item.getUpdatedAt()));
                    f.setChangeStatus("CURRENT");
                    return freshnessRepository.save(f);
                });

        List<ChangeHistoryItemDto> history = linkRepository.findByKnowledgeItemId(knowledgeId).stream()
                .map(link -> {
                    RepositoryChange c = link.getRepositoryChange();
                    return new ChangeHistoryItemDto(
                            c.getId(),
                            c.getToCommit(),
                            c.getChangeType(),
                            c.getFilePath(),
                            c.getAuthor(),
                            c.getCommitMessage(),
                            c.getDetectedAt()
                    );
                })
                .toList();

        List<String> files = freshness.getChangedFiles() != null && !freshness.getChangedFiles().isBlank()
                ? Arrays.asList(freshness.getChangedFiles().split(","))
                : List.of();

        return new KnowledgeFreshnessDetailDto(
                item.getId(),
                item.getTitle(),
                item.getModule(),
                freshness.getChangeStatus(),
                freshness.getAgeStatus(),
                freshness.getLastVerifiedCommit(),
                freshness.getAffectedCommit(),
                files,
                freshness.getReason(),
                freshness.getDetectedAt(),
                freshness.getLastVerifiedAt(),
                freshness.getRevalidationStatus(),
                history
        );
    }

    public FreshnessOverviewDto recheckProject(Long projectId, Long userId) {
        access.requireMember(projectId, userId);
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> ApiException.notFound("Project not found"));

        List<ProjectRepositoryLink> repos = repoRepository.findByProjectIdOrderByAddedAtAsc(projectId);
        for (ProjectRepositoryLink repo : repos) {
            String owner = repo.getRepoOwner();
            String name = repo.getRepoName();
            String installationId = project.getOrganization().getGithubInstallationId();

            CommitInfo head = github.getHeadCommit(owner, name, installationId);
            if (head == null || head.sha() == null || head.sha().isBlank()) {
                String fallbackCommit = resolveCheckedCheckpointCommit(repo);
                evaluateDriftForRepository(repo, fallbackCommit);
                continue;
            }

            Instant checkTime = Instant.now();
            String checkpointSha = resolveCheckedCheckpointCommit(repo);

            if (checkpointSha == null) {
                RepositorySnapshot initialSnapshot = new RepositorySnapshot();
                initialSnapshot.setRepository(repo);
                initialSnapshot.setProject(project);
                initialSnapshot.setCommitSha(head.sha());
                initialSnapshot.setSyncStatus("SYNCED");
                initialSnapshot.setCreatedAt(checkTime);
                snapshotRepository.save(initialSnapshot);

                if (repo.getLastSyncedCommit() == null || repo.getLastSyncedCommit().isBlank()) {
                    repo.setLastSyncedCommit(head.sha());
                }
                repo.setLastCheckedCommit(head.sha());
                repo.setLastDriftCheckedAt(checkTime);
                repoRepository.save(repo);
                evaluateDriftForRepository(repo, head.sha());
            } else if (checkpointSha.equals(head.sha())) {
                // Checkpoint matches GitHub HEAD: skip compareCommits & repo fetching.
                repo.setLastDriftCheckedAt(checkTime);
                repoRepository.save(repo);
                evaluateDriftForRepository(repo, head.sha());
            } else {
                CompareResult cmp = github.compareCommits(owner, name, checkpointSha, head.sha(), installationId);
                if ("error".equalsIgnoreCase(cmp.status()) || "unknown".equalsIgnoreCase(cmp.status())) {
                    log.warn("Skipping checkpoint advance for {}/{} because compare {}...{} failed with status {}",
                            owner, name, checkpointSha, head.sha(), cmp.status());
                    evaluateDriftForRepository(repo, checkpointSha);
                    continue;
                }

                saveCommitChanges(repo, project, checkpointSha, head.sha(), cmp.files(), head.message(), head.author(), checkTime);

                RepositorySnapshot checkpointSnapshot = new RepositorySnapshot();
                checkpointSnapshot.setRepository(repo);
                checkpointSnapshot.setProject(project);
                checkpointSnapshot.setCommitSha(head.sha());
                checkpointSnapshot.setSyncStatus("CHECKPOINT");
                checkpointSnapshot.setCreatedAt(checkTime);
                snapshotRepository.save(checkpointSnapshot);

                repo.setLastCheckedCommit(head.sha());
                repo.setLastDriftCheckedAt(checkTime);
                repoRepository.save(repo);
                evaluateDriftForRepository(repo, head.sha());
            }
        }

        return calculateOverview(projectId);
    }

    public KnowledgeFreshnessDetailDto revalidateItem(Long projectId, Long knowledgeId, Long userId) {
        access.requireMember(projectId, userId);
        KnowledgeItem item = knowledgeRepository.findOneWithEvidence(knowledgeId, projectId)
                .orElseThrow(() -> ApiException.notFound("Knowledge item not found"));

        KnowledgeFreshness freshness = freshnessRepository.findByKnowledgeItemId(knowledgeId)
                .orElseGet(() -> {
                    KnowledgeFreshness f = new KnowledgeFreshness();
                    f.setKnowledgeItem(item);
                    f.setProject(item.getProject());
                    f.setRepository(item.getRepository());
                    return f;
                });

        String checkedCommit = item.getRepository() != null ? resolveCheckedCheckpointCommit(item.getRepository()) : null;
        if (checkedCommit != null) {
            freshness.setLastVerifiedCommit(checkedCommit);
        }
        freshness.setChangeStatus("CURRENT");
        freshness.setRevalidationStatus("REVALIDATED");
        freshness.setReason("Revalidated by user verification against recent repository state.");
        freshness.setLastVerifiedAt(Instant.now());
        freshness.setAffectedCommit(null);
        freshness.setChangedFiles(null);
        linkRepository.deleteByKnowledgeItemId(knowledgeId);
        freshnessRepository.save(freshness);

        return getDetail(projectId, knowledgeId, userId);
    }

    private FreshnessOverviewDto calculateOverview(Long projectId) {
        long current = freshnessRepository.countByProjectIdAndChangeStatus(projectId, "CURRENT");
        long stale = freshnessRepository.countByProjectIdAndChangeStatus(projectId, "POTENTIALLY_STALE");
        long outdated = freshnessRepository.countByProjectIdAndChangeStatus(projectId, "OUTDATED");
        long total = knowledgeRepository.countByProjectId(projectId);
        long unknown = Math.max(0L, total - current - stale - outdated);

        List<ProjectRepositoryLink> repos = repoRepository.findByProjectIdOrderByAddedAtAsc(projectId);
        List<RepositorySnapshot> snaps = snapshotRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
        Optional<RepositorySnapshot> syncedSnap = snaps.stream()
                .filter(s -> "SYNCED".equalsIgnoreCase(s.getSyncStatus()))
                .findFirst();

        Instant lastSync = syncedSnap.map(RepositorySnapshot::getCreatedAt)
                .orElse(snaps.isEmpty() ? null : snaps.get(0).getCreatedAt());
        String lastSha = repos.stream()
                .map(ProjectRepositoryLink::getLastSyncedCommit)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(syncedSnap.map(RepositorySnapshot::getCommitSha)
                        .orElse(snaps.isEmpty() ? null : snaps.get(0).getCommitSha()));

        String lastCheckedCommit = repos.stream()
                .map(ProjectRepositoryLink::getLastCheckedCommit)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(lastSha);
        Instant lastCheckedAt = repos.stream()
                .map(ProjectRepositoryLink::getLastDriftCheckedAt)
                .filter(Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElse(lastSync);

        return new FreshnessOverviewDto(projectId, current, stale, outdated, unknown, total,
                lastSync, lastSha, lastCheckedCommit, lastCheckedAt);
    }

    private String resolveCheckedCheckpointCommit(ProjectRepositoryLink repo) {
        if (repo.getLastCheckedCommit() != null && !repo.getLastCheckedCommit().isBlank()) {
            return repo.getLastCheckedCommit();
        }
        if (repo.getLastSyncedCommit() != null && !repo.getLastSyncedCommit().isBlank()) {
            return repo.getLastSyncedCommit();
        }
        return snapshotRepository.findFirstByRepositoryIdAndSyncStatusOrderByCreatedAtDesc(repo.getId(), "SYNCED")
                .map(RepositorySnapshot::getCommitSha)
                .filter(sha -> sha != null && !sha.isBlank())
                .orElse(null);
    }

    private void saveCommitChanges(ProjectRepositoryLink repo, Project project, String fromSha, String toSha,
                                   List<FileChange> files, String message, String author, Instant detectedAt) {
        if (files == null || files.isEmpty()) {
            return;
        }
        for (FileChange fc : files) {
            if (fc.filename() == null || fc.filename().isBlank()) {
                continue;
            }
            if (!changeRepository.existsByRepositoryIdAndToCommitAndFilePath(repo.getId(), toSha, fc.filename())) {
                RepositoryChange c = new RepositoryChange();
                c.setRepository(repo);
                c.setProject(project);
                c.setFromCommit(fromSha);
                c.setToCommit(toSha);
                c.setFilePath(fc.filename());
                c.setChangeType(fc.status() != null ? fc.status().toUpperCase() : "MODIFIED");
                c.setCommitMessage(message);
                c.setAuthor(author);
                c.setDetectedAt(detectedAt);
                changeRepository.save(c);
            }
        }
    }

    private void markRepositoryKnowledgeVerifiedAtCheckpoint(ProjectRepositoryLink repo, String commitSha, Instant syncTimestamp) {
        List<KnowledgeItem> items = knowledgeRepository.findAllWithEvidence(repo.getProject().getId()).stream()
                .filter(k -> k.getRepository() != null && k.getRepository().getId().equals(repo.getId()))
                .toList();
        for (KnowledgeItem item : items) {
            boolean hasFileEvidence = item.getEvidence().stream()
                    .map(this::extractFilePath)
                    .anyMatch(p -> p != null && !p.isBlank());
            KnowledgeFreshness freshness = freshnessRepository.findByKnowledgeItemId(item.getId())
                    .orElseGet(() -> {
                        KnowledgeFreshness f = new KnowledgeFreshness();
                        f.setKnowledgeItem(item);
                        f.setProject(item.getProject());
                        f.setRepository(item.getRepository());
                        return f;
                    });
            freshness.setAgeStatus(deriveAgeStatus(item.getUpdatedAt()));
            freshness.setLastVerifiedCommit(commitSha);
            freshness.setLastVerifiedAt(syncTimestamp);
            freshness.setAffectedCommit(null);
            freshness.setChangedFiles(null);
            freshness.setRevalidationStatus("NONE");
            linkRepository.deleteByKnowledgeItemId(item.getId());
            if (hasFileEvidence) {
                freshness.setChangeStatus("CURRENT");
                freshness.setReason("No changes detected in supporting source files since last sync checkpoint.");
            } else {
                freshness.setChangeStatus("UNKNOWN");
                freshness.setReason("No file-level evidence found to track changes against repository commits.");
            }
            freshnessRepository.save(freshness);
        }
    }

    private static boolean isChangeAfterCheckpoint(RepositoryChange change, KnowledgeFreshness existing) {
        if (existing.getLastVerifiedCommit() != null && Objects.equals(change.getToCommit(), existing.getLastVerifiedCommit())) {
            return false;
        }
        if (existing.getLastVerifiedAt() != null && change.getDetectedAt() != null
                && (existing.getLastVerifiedCommit() != null || "REVALIDATED".equals(existing.getRevalidationStatus()))
                && !change.getDetectedAt().isAfter(existing.getLastVerifiedAt())) {
            return false;
        }
        return true;
    }

    private AffectedKnowledgeDto toAffectedDto(KnowledgeFreshness f) {
        List<String> files = f.getChangedFiles() != null && !f.getChangedFiles().isBlank()
                ? Arrays.asList(f.getChangedFiles().split(","))
                : List.of();

        return new AffectedKnowledgeDto(
                f.getKnowledgeItem().getId(),
                f.getKnowledgeItem().getTitle(),
                f.getKnowledgeItem().getModule(),
                f.getChangeStatus(),
                f.getAgeStatus(),
                f.getLastVerifiedCommit(),
                f.getAffectedCommit(),
                files,
                f.getReason(),
                f.getDetectedAt()
        );
    }

    private String deriveAgeStatus(Instant updatedAt) {
        if (updatedAt == null) return "FRESH";
        long days = Duration.between(updatedAt, Instant.now()).toDays();
        if (days <= 30) return "FRESH";
        return days <= 90 ? "STALE" : "OUTDATED";
    }

    private String extractFilePath(KnowledgeEvidence ev) {
        if (ev.getSourceRef() != null && (ev.getSourceRef().contains("/") || ev.getSourceRef().contains("."))) {
            return cleanPath(ev.getSourceRef());
        }
        if (ev.getUrl() != null && ev.getUrl().contains("/blob/")) {
            String[] parts = ev.getUrl().split("/blob/[^/]+/");
            if (parts.length > 1) {
                return cleanPath(parts[1]);
            }
        }
        return null;
    }

    private String cleanPath(String raw) {
        String p = raw.trim();
        int hashIdx = p.indexOf('#');
        if (hashIdx >= 0) p = p.substring(0, hashIdx);
        int qIdx = p.indexOf('?');
        if (qIdx >= 0) p = p.substring(0, qIdx);
        return p.replace('\\', '/').replaceAll("^/+", "");
    }

    private boolean isPathMatch(String evidencePath, String changedPath) {
        if (evidencePath == null || changedPath == null) return false;
        String e = cleanPath(evidencePath).toLowerCase();
        String c = cleanPath(changedPath).toLowerCase();
        return e.equals(c) || c.endsWith("/" + e) || e.endsWith("/" + c);
    }
}
