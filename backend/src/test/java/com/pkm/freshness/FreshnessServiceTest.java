package com.pkm.freshness;

import com.pkm.integration.github.GitHubAppService;
import com.pkm.knowledge.KnowledgeEvidence;
import com.pkm.knowledge.KnowledgeItem;
import com.pkm.knowledge.KnowledgeItemRepository;
import com.pkm.project.Project;
import com.pkm.project.ProjectAccess;
import com.pkm.project.ProjectRepository;
import com.pkm.project.ProjectRepositoryLink;
import com.pkm.project.ProjectRepositoryLinkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FreshnessServiceTest {

    @Mock
    private RepositorySnapshotRepository snapshotRepository;
    @Mock
    private RepositoryChangeRepository changeRepository;
    @Mock
    private KnowledgeFreshnessRepository freshnessRepository;
    @Mock
    private KnowledgeChangeLinkRepository linkRepository;
    @Mock
    private KnowledgeItemRepository knowledgeRepository;
    @Mock
    private ProjectRepository projectRepository;
    @Mock
    private ProjectRepositoryLinkRepository repoRepository;
    @Mock
    private ProjectAccess access;
    @Mock
    private GitHubAppService github;

    private FreshnessService service;

    @BeforeEach
    void setUp() {
        service = new FreshnessService(
                snapshotRepository,
                changeRepository,
                freshnessRepository,
                linkRepository,
                knowledgeRepository,
                projectRepository,
                repoRepository,
                access,
                github
        );
    }

    @Test
    void testEvaluateKnowledgeItem_WhenSupportingFileModified_MarksPotentiallyStale() {
        Project project = new Project();
        project.setId(1L);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);

        KnowledgeItem item = new KnowledgeItem();
        item.setId(100L);
        item.setProject(project);
        item.setRepository(repo);
        item.setTitle("Auth Filter Architecture");
        item.setUpdatedAt(Instant.now());

        KnowledgeEvidence ev = new KnowledgeEvidence();
        ev.setId(500L);
        ev.setItem(item);
        ev.setSourceType("FILE");
        ev.setSourceRef("src/main/java/com/pkm/config/JwtAuthFilter.java");
        item.setEvidence(new ArrayList<>(List.of(ev)));

        RepositoryChange change = new RepositoryChange();
        change.setId(1L);
        change.setRepository(repo);
        change.setProject(project);
        change.setFilePath("src/main/java/com/pkm/config/JwtAuthFilter.java");
        change.setChangeType("MODIFIED");
        change.setToCommit("abc1234");

        when(freshnessRepository.findByKnowledgeItemId(100L)).thenReturn(Optional.empty());
        when(freshnessRepository.save(any(KnowledgeFreshness.class))).thenAnswer(inv -> inv.getArgument(0));

        service.evaluateKnowledgeItem(item, List.of(change), "abc1234");

        verify(freshnessRepository).save(argThat(f ->
                "POTENTIALLY_STALE".equals(f.getChangeStatus()) &&
                "FRESH".equals(f.getAgeStatus()) &&
                f.getChangedFiles().contains("JwtAuthFilter.java")
        ));
    }

    @Test
    void testEvaluateKnowledgeItem_WhenSupportingFileDeleted_MarksOutdated() {
        Project project = new Project();
        project.setId(1L);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);

        KnowledgeItem item = new KnowledgeItem();
        item.setId(101L);
        item.setProject(project);
        item.setRepository(repo);
        item.setTitle("Legacy Report Exporter");
        item.setUpdatedAt(Instant.now().minus(40, ChronoUnit.DAYS));

        KnowledgeEvidence ev = new KnowledgeEvidence();
        ev.setId(501L);
        ev.setItem(item);
        ev.setSourceType("FILE");
        ev.setSourceRef("src/LegacyExporter.java");
        item.setEvidence(new ArrayList<>(List.of(ev)));

        RepositoryChange change = new RepositoryChange();
        change.setId(2L);
        change.setRepository(repo);
        change.setProject(project);
        change.setFilePath("src/LegacyExporter.java");
        change.setChangeType("REMOVED");
        change.setToCommit("def5678");

        when(freshnessRepository.findByKnowledgeItemId(101L)).thenReturn(Optional.empty());
        when(freshnessRepository.save(any(KnowledgeFreshness.class))).thenAnswer(inv -> inv.getArgument(0));

        service.evaluateKnowledgeItem(item, List.of(change), "def5678");

        verify(freshnessRepository).save(argThat(f ->
                "OUTDATED".equals(f.getChangeStatus()) &&
                "STALE".equals(f.getAgeStatus())
        ));
    }

    @Test
    void testEvaluateKnowledgeItem_WhenNoChanges_MarksCurrent() {
        Project project = new Project();
        project.setId(1L);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);

        KnowledgeItem item = new KnowledgeItem();
        item.setId(102L);
        item.setProject(project);
        item.setRepository(repo);
        item.setTitle("User Service");
        item.setUpdatedAt(Instant.now());

        KnowledgeEvidence ev = new KnowledgeEvidence();
        ev.setId(502L);
        ev.setItem(item);
        ev.setSourceType("FILE");
        ev.setSourceRef("src/main/java/com/pkm/user/UserService.java");
        item.setEvidence(new ArrayList<>(List.of(ev)));

        RepositoryChange change = new RepositoryChange();
        change.setId(3L);
        change.setRepository(repo);
        change.setProject(project);
        change.setFilePath("frontend/src/App.tsx");
        change.setChangeType("MODIFIED");
        change.setToCommit("xyz9876");

        when(freshnessRepository.findByKnowledgeItemId(102L)).thenReturn(Optional.empty());
        when(freshnessRepository.save(any(KnowledgeFreshness.class))).thenAnswer(inv -> inv.getArgument(0));

        service.evaluateKnowledgeItem(item, List.of(change), "xyz9876");

        verify(freshnessRepository).save(argThat(f ->
                "CURRENT".equals(f.getChangeStatus()) &&
                "FRESH".equals(f.getAgeStatus())
        ));
    }

    @Test
    void testEvaluateKnowledgeItem_WhenNoFileEvidence_MarksUnknown() {
        Project project = new Project();
        project.setId(1L);

        KnowledgeItem item = new KnowledgeItem();
        item.setId(103L);
        item.setProject(project);
        item.setTitle("General Concept");
        item.setUpdatedAt(Instant.now());
        item.setEvidence(new ArrayList<>());

        when(freshnessRepository.findByKnowledgeItemId(103L)).thenReturn(Optional.empty());
        when(freshnessRepository.save(any(KnowledgeFreshness.class))).thenAnswer(inv -> inv.getArgument(0));

        service.evaluateKnowledgeItem(item, List.of(), "abc123");

        verify(freshnessRepository).save(argThat(f -> "UNKNOWN".equals(f.getChangeStatus())));
    }

    @Test
    void testRecheckProject_WhenHeadMatchesCheckpoint_SkipsCompareCommits() {
        Project project = new Project();
        project.setId(1L);
        var org = new com.pkm.org.Organization();
        org.setId(2L);
        project.setOrganization(org);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);
        repo.setRepoOwner("utkarsh");
        repo.setRepoName("buy-me-a-coffee");
        repo.setLastSyncedCommit("sha1111");
        repo.setLastCheckedCommit("sha1111");

        when(projectRepository.findById(1L)).thenReturn(Optional.of(project));
        when(repoRepository.findByProjectIdOrderByAddedAtAsc(1L)).thenReturn(List.of(repo));
        when(github.getHeadCommit("utkarsh", "buy-me-a-coffee", null))
                .thenReturn(new GitHubAppService.CommitInfo("sha1111", "msg", "auth", Instant.now()));
        when(knowledgeRepository.findAllWithEvidence(1L)).thenReturn(List.of());
        when(changeRepository.findByRepositoryIdOrderByDetectedAtDesc(10L)).thenReturn(List.of());

        var overview = service.recheckProject(1L, 99L);

        verify(github, never()).compareCommits(anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("sha1111", overview.lastSnapshotCommit());
        assertEquals("sha1111", overview.lastCheckedCommit());
    }

    @Test
    void testRecheckProject_WhenHeadAdvances_ComparesOnlyAfterCheckpoint() {
        Project project = new Project();
        project.setId(1L);
        var org = new com.pkm.org.Organization();
        org.setId(2L);
        project.setOrganization(org);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);
        repo.setRepoOwner("utkarsh");
        repo.setRepoName("buy-me-a-coffee");
        repo.setLastSyncedCommit("sha1111");
        repo.setLastCheckedCommit("sha1111");

        when(projectRepository.findById(1L)).thenReturn(Optional.of(project));
        when(repoRepository.findByProjectIdOrderByAddedAtAsc(1L)).thenReturn(List.of(repo));
        when(github.getHeadCommit("utkarsh", "buy-me-a-coffee", null))
                .thenReturn(new GitHubAppService.CommitInfo("sha2222", "feat", "dev", Instant.now()));
        when(github.compareCommits("utkarsh", "buy-me-a-coffee", "sha1111", "sha2222", null))
                .thenReturn(new GitHubAppService.CompareResult("sha1111", "sha2222", "ahead",
                        List.of(new GitHubAppService.FileChange("src/App.tsx", "modified", null))));
        when(knowledgeRepository.findAllWithEvidence(1L)).thenReturn(List.of());
        when(changeRepository.findByRepositoryIdOrderByDetectedAtDesc(10L)).thenReturn(List.of());

        var overview = service.recheckProject(1L, 99L);

        verify(github).compareCommits("utkarsh", "buy-me-a-coffee", "sha1111", "sha2222", null);
        verify(changeRepository).save(argThat(c ->
                "sha1111".equals(c.getFromCommit()) &&
                "sha2222".equals(c.getToCommit()) &&
                "src/App.tsx".equals(c.getFilePath())
        ));
        assertEquals("sha2222", repo.getLastCheckedCommit());
        assertEquals("sha1111", overview.lastSnapshotCommit());
        assertEquals("sha2222", overview.lastCheckedCommit());
    }

    @Test
    void testRecheckProject_WhenCompareErrors_DoesNotAdvanceCheckpoint() {
        Project project = new Project();
        project.setId(1L);
        var org = new com.pkm.org.Organization();
        org.setId(2L);
        project.setOrganization(org);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);
        repo.setRepoOwner("utkarsh");
        repo.setRepoName("buy-me-a-coffee");
        repo.setLastSyncedCommit("sha1111");
        repo.setLastCheckedCommit("sha1111");

        when(projectRepository.findById(1L)).thenReturn(Optional.of(project));
        when(repoRepository.findByProjectIdOrderByAddedAtAsc(1L)).thenReturn(List.of(repo));
        when(github.getHeadCommit("utkarsh", "buy-me-a-coffee", null))
                .thenReturn(new GitHubAppService.CommitInfo("sha2222", "feat", "dev", Instant.now()));
        when(github.compareCommits("utkarsh", "buy-me-a-coffee", "sha1111", "sha2222", null))
                .thenReturn(new GitHubAppService.CompareResult("sha1111", "sha2222", "error", List.of()));
        when(knowledgeRepository.findAllWithEvidence(1L)).thenReturn(List.of());
        when(changeRepository.findByRepositoryIdOrderByDetectedAtDesc(10L)).thenReturn(List.of());

        service.recheckProject(1L, 99L);

        assertEquals("sha1111", repo.getLastCheckedCommit());
        verify(changeRepository, never()).save(any());
    }

    @Test
    void testEvaluateKnowledgeItem_IgnoresHistoricalChangesBeforeVerifiedCheckpoint() {
        Project project = new Project();
        project.setId(1L);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(10L);
        repo.setProject(project);

        KnowledgeItem item = new KnowledgeItem();
        item.setId(105L);
        item.setProject(project);
        item.setRepository(repo);
        item.setTitle("Auth Guard");
        item.setUpdatedAt(Instant.now());

        KnowledgeEvidence ev = new KnowledgeEvidence();
        ev.setId(505L);
        ev.setItem(item);
        ev.setSourceType("FILE");
        ev.setSourceRef("src/Auth.java");
        item.setEvidence(new ArrayList<>(List.of(ev)));

        Instant verifiedAt = Instant.now().minusSeconds(120);
        KnowledgeFreshness existing = new KnowledgeFreshness();
        existing.setKnowledgeItem(item);
        existing.setProject(project);
        existing.setRepository(repo);
        existing.setLastVerifiedCommit("sha2222");
        existing.setLastVerifiedAt(verifiedAt);
        existing.setChangeStatus("CURRENT");

        RepositoryChange oldPreSyncChange = new RepositoryChange();
        oldPreSyncChange.setId(10L);
        oldPreSyncChange.setFilePath("src/Auth.java");
        oldPreSyncChange.setToCommit("sha1111");
        oldPreSyncChange.setDetectedAt(verifiedAt.minusSeconds(120));

        when(freshnessRepository.findByKnowledgeItemId(105L)).thenReturn(Optional.of(existing));
        when(freshnessRepository.save(any(KnowledgeFreshness.class))).thenAnswer(inv -> inv.getArgument(0));

        service.evaluateKnowledgeItem(item, List.of(oldPreSyncChange), "sha2222");
        assertEquals("CURRENT", existing.getChangeStatus());

        RepositoryChange newerChange = new RepositoryChange();
        newerChange.setId(11L);
        newerChange.setFilePath("src/Auth.java");
        newerChange.setToCommit("sha3333");
        newerChange.setDetectedAt(Instant.now().plusSeconds(60));

        service.evaluateKnowledgeItem(item, List.of(oldPreSyncChange, newerChange), "sha3333");
        assertEquals("POTENTIALLY_STALE", existing.getChangeStatus());
        assertEquals("sha3333", existing.getAffectedCommit());
        verify(freshnessRepository, times(2)).save(existing);
    }
}
