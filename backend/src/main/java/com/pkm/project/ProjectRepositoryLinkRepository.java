package com.pkm.project;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ProjectRepositoryLinkRepository extends JpaRepository<ProjectRepositoryLink, Long> {

    List<ProjectRepositoryLink> findByProjectIdOrderByAddedAtAsc(Long projectId);

    boolean existsByProjectIdAndUrlIgnoreCase(Long projectId, String url);

    long countByProjectId(Long projectId);

    List<ProjectRepositoryLink> findByProjectIdIn(Collection<Long> projectIds);

    // Serialize only job selection and claim, never the extraction itself.
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(724175, 1)", nativeQuery = true)
    int lockExtractionQueue();

    @Query(value = """
            WITH queue AS (
                SELECT r.id, COALESCE(job.triggered_by, p.created_by) AS requester_id,
                       COALESCE(job.started_at, r.added_at) AS queued_at, r.sync_status
                FROM project_repositories r
                JOIN projects p ON p.id = r.project_id
                LEFT JOIN LATERAL (
                    SELECT j.triggered_by, j.started_at
                    FROM extraction_jobs j
                    WHERE j.repository_id = r.id
                      AND j.status IN ('PENDING', 'RUNNING')
                    ORDER BY j.started_at DESC, j.id DESC
                    LIMIT 1
                ) job ON true
                WHERE r.sync_status IN ('PENDING', 'SYNCING')
            )
            SELECT r.* FROM project_repositories r
            JOIN queue candidate ON candidate.id = r.id
            WHERE r.sync_status = 'PENDING' AND candidate.sync_status = 'PENDING'
              AND NOT EXISTS (
                  SELECT 1 FROM queue active
                  WHERE active.sync_status = 'SYNCING'
                    AND active.requester_id = candidate.requester_id
              )
            ORDER BY candidate.queued_at, r.id
            LIMIT 1
            FOR UPDATE OF r SKIP LOCKED
            """, nativeQuery = true)
    Optional<ProjectRepositoryLink> lockNextPending();
}
