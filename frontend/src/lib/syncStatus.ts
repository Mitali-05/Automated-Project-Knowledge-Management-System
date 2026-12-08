import type { ExtractionSyncStatus, ProjectSummary, Repository } from '../api/types'

/**
 * Resolves the effective sync progress object for the Overview card, synthesizing
 * a truthful fallback from repository/project status if legacy data has no job row yet.
 */
export function resolveEffectiveSyncStatus(
  syncStatus: ExtractionSyncStatus | null,
  project: Pick<ProjectSummary, 'id' | 'syncStatus' | 'knowledgeItemCount'>,
  repositories: Repository[],
  submittingSync = false,
): ExtractionSyncStatus | null {
  if (!submittingSync && syncStatus && syncStatus.status !== 'IDLE') {
    return syncStatus
  }
  if (repositories.length === 0) {
    return syncStatus
  }

  const norm = (s?: string | null) => (s ?? '').toUpperCase()
  const activeRepo =
    repositories.find((r) => norm(r.syncStatus) === 'SYNCING') ??
    repositories.find((r) => ['PENDING', 'QUEUED'].includes(norm(r.syncStatus))) ??
    repositories.find((r) => norm(r.syncStatus) === 'FAILED')

  if (!activeRepo && !submittingSync) {
    return syncStatus
  }

  const target = activeRepo ?? repositories[0]
  const repoStatus = norm(target.syncStatus)
  const repoLabel = `${target.owner}/${target.name}`
  const isRunning = !submittingSync && repoStatus === 'SYNCING'
  const isPending = submittingSync || (!isRunning && (repoStatus === 'PENDING' || repoStatus === 'QUEUED'))
  const isFailed = !submittingSync && !isRunning && !isPending && repoStatus === 'FAILED'

  return {
    id: null,
    projectId: project.id,
    repositoryId: target.id,
    repositoryName: repoLabel,
    status: isFailed ? 'FAILED' : isRunning ? 'RUNNING' : 'PENDING',
    progress: isFailed ? 35 : isRunning ? 35 : 10,
    stage: isFailed ? 'Knowledge Extraction' : isRunning ? 'Knowledge Extraction' : 'Initialization',
    statusMessage: isFailed
      ? target.lastSyncMessage || 'Extraction failed'
      : isRunning
      ? target.lastSyncMessage || 'Extracting architectural knowledge and synthesizing documentation...'
      : submittingSync
      ? 'Submitting synchronization request...'
      : target.lastSyncMessage || 'Queued for repository synchronization',
    logs: isFailed
      ? `FAILED: ${target.lastSyncMessage || 'Unknown failure'}\n`
      : isRunning
      ? `STATUS: 35 | RUNNING | Extracting knowledge for ${repoLabel}\n`
      : `STATUS: 10 | QUEUED | Waiting for extraction worker (${repoLabel})\n`,
    startedAt: submittingSync ? new Date().toISOString() : target.addedAt ?? new Date().toISOString(),
    completedAt: isFailed ? target.lastSyncedAt : null,
    durationSeconds: 0,
    itemsExtracted: project.knowledgeItemCount ?? 0,
    trustScore: null,
    errorMessage: isFailed ? target.lastSyncMessage || 'Extraction failed' : null,
    active: isRunning || isPending,
  }
}
