package com.pkm.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pkm.activity.ActivityService;
import com.pkm.assistant.GeminiClient;
import com.pkm.assistant.KnowledgeVectorRepository;
import com.pkm.freshness.FreshnessService;
import com.pkm.freshness.RepositorySnapshotRepository;
import com.pkm.ingest.IngestDtos.StatusUpdate;
import com.pkm.ingest.IngestService;
import com.pkm.integration.github.GitHubAppService;
import com.pkm.knowledge.KnowledgeItemRepository;
import com.pkm.notification.NotificationService;
import com.pkm.org.OrgAccess;
import com.pkm.org.Organization;
import com.pkm.org.OrganizationMember;
import com.pkm.org.OrganizationMemberRepository;
import com.pkm.project.ProjectRepositoryLink.SyncStatus;
import com.pkm.project.dto.CreateProjectRequest;
import com.pkm.report.RepositoryReportRepository;
import com.pkm.user.User;
import com.pkm.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SyncTelemetryAndCheckpointTest {

    @Mock private ProjectRepository projectRepository;
    @Mock private ProjectMemberRepository memberRepository;
    @Mock private ProjectRepositoryLinkRepository repoLinkRepository;
    @Mock private KnowledgeItemRepository knowledgeRepository;
    @Mock private UserRepository userRepository;
    @Mock private ProjectAccess projectAccess;
    @Mock private OrgAccess orgAccess;
    @Mock private OrganizationMemberRepository orgMembers;
    @Mock private ActivityService activity;
    @Mock private NotificationService notifications;
    @Mock private com.pkm.ingest.ExtractionBridgeService bridgeService;
    @Mock private ExtractionJobRepository jobRepository;
    @Mock private GitHubAppService github;
    @Mock private FreshnessService freshnessService;
    @Mock private GeminiClient geminiClient;
    @Mock private KnowledgeVectorRepository vectorRepository;
    @Mock private RepositorySnapshotRepository snapshotRepository;
    @Mock private RepositoryReportRepository reportRepository;

    @Test
    void creatingProjectWithRepositoryEnqueuesInitialExtractionJob() {
        ProjectService projectService = new ProjectService(
                projectRepository, memberRepository, repoLinkRepository, knowledgeRepository,
                userRepository, projectAccess, orgAccess, orgMembers, activity, notifications,
                bridgeService, jobRepository);

        User creator = new User();
        creator.setId(5L);
        creator.setName("Utkarsh");

        Organization org = new Organization();
        org.setId(1L);
        org.setName("Personal");
        org.setType(Organization.Type.PERSONAL);

        OrganizationMember orgMember = new OrganizationMember();
        orgMember.setOrganization(org);
        orgMember.setUser(creator);

        when(userRepository.findById(5L)).thenReturn(Optional.of(creator));
        when(orgAccess.requireMember(1L, 5L)).thenReturn(orgMember);
        when(projectRepository.save(any(Project.class))).thenAnswer(inv -> {
            Project p = inv.getArgument(0);
            p.setId(22L);
            return p;
        });
        when(repoLinkRepository.save(any(ProjectRepositoryLink.class))).thenAnswer(inv -> {
            ProjectRepositoryLink r = inv.getArgument(0);
            r.setId(77L);
            return r;
        });
        when(repoLinkRepository.findByProjectIdOrderByAddedAtAsc(22L)).thenReturn(List.of());
        when(memberRepository.findByProjectIdWithUser(22L)).thenReturn(List.of());

        projectService.create(5L, new CreateProjectRequest(
                1L, "Buy me a coffee", null, List.of("https://github.com/UtkarshMudgal2802droid/buy-me-a-coffee"), List.of()));

        ArgumentCaptor<ExtractionJob> jobCaptor = ArgumentCaptor.forClass(ExtractionJob.class);
        verify(jobRepository).save(jobCaptor.capture());
        ExtractionJob job = jobCaptor.getValue();
        assertEquals("PENDING", job.getStatus());
        assertEquals(10, job.getProgress());
        assertEquals("Initialization", job.getStage());
        assertTrue(job.getLogs().contains("UtkarshMudgal2802droid/buy-me-a-coffee"));
        verify(bridgeService).triggerExtraction();
    }

    @Test
    void legacyRepositoryWithoutJobSynthesizesVisibleSyncStatusInsteadOfIdle() {
        ProjectService projectService = new ProjectService(
                projectRepository, memberRepository, repoLinkRepository, knowledgeRepository,
                userRepository, projectAccess, orgAccess, orgMembers, activity, notifications,
                bridgeService, jobRepository);

        Project project = new Project();
        project.setId(22L);

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(77L);
        repo.setProject(project);
        repo.setRepoOwner("UtkarshMudgal2802droid");
        repo.setRepoName("buy-me-a-coffee");
        repo.setSyncStatus(SyncStatus.FAILED);
        repo.setLastSyncMessage("Error code: 503 - UNAVAILABLE");
        repo.setAddedAt(Instant.now().minusSeconds(60));

        when(jobRepository.findActiveJobs(22L)).thenReturn(List.of());
        when(jobRepository.findFirstByProjectIdOrderByStartedAtDesc(22L)).thenReturn(Optional.empty());
        when(repoLinkRepository.findByProjectIdOrderByAddedAtAsc(22L)).thenReturn(List.of(repo));

        var status = projectService.getSyncStatus(22L, 5L);

        assertEquals("FAILED", status.status());
        assertFalse(status.active());
        assertEquals("Error code: 503 - UNAVAILABLE", status.errorMessage());
        assertTrue(status.progress() > 0);
    }

    @Test
    void ingestUpdateStatusPreservesFailureStageAndRecordsCheckpointOnSynced() {
        IngestService ingestService = new IngestService(
                repoLinkRepository, projectRepository, memberRepository, knowledgeRepository,
                activity, notifications, github, freshnessService, geminiClient, vectorRepository,
                jobRepository, snapshotRepository, reportRepository, new ObjectMapper());

        Project project = new Project();
        project.setId(22L);
        project.setName("Buy me a coffee");

        ProjectRepositoryLink repo = new ProjectRepositoryLink();
        repo.setId(77L);
        repo.setProject(project);
        repo.setUrl("https://github.com/u/r");
        repo.setRepoOwner("u");
        repo.setRepoName("r");
        repo.setSyncStatus(SyncStatus.PENDING);

        ExtractionJob job = new ExtractionJob();
        job.setId(1L);
        job.setProject(project);
        job.setRepository(repo);
        job.setStatus("PENDING");
        job.setProgress(10);
        job.setStartedAt(Instant.now().minusSeconds(5));

        when(repoLinkRepository.findById(77L)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByStartedAtDesc(eq(77L), any()))
                .thenReturn(Optional.of(job));
        when(memberRepository.findByProjectIdWithUser(22L)).thenReturn(List.of());

        ingestService.updateStatus(77L, new StatusUpdate(
                "SYNCING", "AI agent analyzing code", 48, "Knowledge Extraction",
                "STATUS: 48 | AGENT_STEP | Inspecting files", "abc1234", null, null));

        assertEquals("RUNNING", job.getStatus());
        assertEquals(48, job.getProgress());
        assertEquals("Knowledge Extraction", job.getStage());
        assertEquals("abc1234", job.getCommitSha());
        assertTrue(job.getLogs().contains("AGENT_STEP"));

        ingestService.updateStatus(77L, new StatusUpdate("FAILED", "503 UNAVAILABLE"));
        assertEquals("FAILED", job.getStatus());
        assertEquals(48, job.getProgress());
        assertEquals("503 UNAVAILABLE", job.getErrorMessage());

        when(freshnessService.recordSyncBaseline(repo, "def5678")).thenReturn("def5678");
        ingestService.updateStatus(77L, new StatusUpdate(
                "SYNCED", "Done", 100, "Finalization", null, "def5678", 4, 88.5));
        assertEquals("COMPLETED", job.getStatus());
        assertEquals(100, job.getProgress());
        assertEquals("def5678", job.getCommitSha());
        assertEquals(4, job.getItemsExtracted());
        assertEquals(88.5, job.getTrustScore());
        verify(freshnessService).recordSyncBaseline(repo, "def5678");
    }
}
