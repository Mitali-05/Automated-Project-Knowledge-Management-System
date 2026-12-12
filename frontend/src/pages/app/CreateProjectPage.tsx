import { Plus, Trash2 } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { ApiError } from '../../api/client'
import { githubApi, orgApi, projectApi } from '../../api/endpoints'
import { PageContainer, PageHeader } from '../../components/layout/PageContainer'
import { Button } from '../../components/ui/Button'
import { Card, CardContent, CardHeader, CardTitle } from '../../components/ui/Card'
import { Input, Textarea } from '../../components/ui/Input'
import { Alert, ErrorState } from '../../components/ui/States'
import { useAuth } from '../../context/AuthContext'
import { useOrgs } from '../../context/OrgContext'
import { useAsync } from '../../hooks/useAsync'
import { errorMessage } from '../../lib/format'
import { draftKey, markFirstExtractionStarted, needsExtractionGuide } from '../../lib/firstRun'

function readDraft(userId: number | undefined, orgId: string | null) {
  if (!userId || !orgId) return null
  try {
    const saved = sessionStorage.getItem(draftKey(userId, Number(orgId)))
    return saved ? JSON.parse(saved) as { name: string; description: string } : null
  } catch { return null }
}

function toggle<T>(list: T[], value: T): T[] {
  return list.includes(value) ? list.filter((v) => v !== value) : [...list, value]
}

export default function CreateProjectPage() {
  const navigate = useNavigate()
  const [searchParams] = useSearchParams()
  const { user } = useAuth()
  const { orgs, activeOrg, setActiveOrgId } = useOrgs()
  const [pickedOrg, setPickedOrg] = useState<number | null>(null)
  const requestedOrg = orgs.find((org) => String(org.id) === searchParams.get('orgId'))
  const orgId = pickedOrg ?? requestedOrg?.id ?? activeOrg?.id ?? null
  const org = orgs.find((o) => o.id === orgId) ?? null
  const guided = !!user && needsExtractionGuide(user.id)
  const [draft] = useState(() => guided ? readDraft(user?.id, searchParams.get('orgId')) : null)
  const [step, setStep] = useState(draft ? 2 : 0)
  const [visibility, setVisibility] = useState<'public' | 'private'>(draft ? 'private' : 'public')
  const [name, setName] = useState(draft?.name ?? '')
  const [description, setDescription] = useState(draft?.description ?? '')
  const [urls, setUrls] = useState<string[]>([''])
  const [pickedRepos, setPickedRepos] = useState<string[]>([])
  const [contributors, setContributors] = useState<number[]>([])
  const [error, setError] = useState<string | null>(null)
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({})
  const [busy, setBusy] = useState(false)

  const members = useAsync(() => (orgId ? orgApi.get(orgId).then((d) => d.members) : Promise.resolve([])), [orgId])
  const github = useAsync(async () => {
    if (!orgId) return null
    const status = await githubApi.status(orgId)
    const repos = status.connected ? await githubApi.repositories(orgId) : []
    return { status, repos }
  }, [orgId])

  const teammates = (members.data ?? []).filter((m) => m.userId !== user?.id)
  const next = () => {
    setError(null)
    setFieldErrors({})
    if (step === 0) {
      if (!orgId) return setError('Choose an organization for this project.')
      if (!/^[\p{L}\p{N} ]+$/u.test(name.trim())) {
        return setFieldErrors({ name: 'Enter a name using letters, numbers and spaces only.' })
      }
    }
    setStep(step + 1)
  }

  const saveGitHubDraft = () => {
    if (!guided || !user || !orgId) return
    try { sessionStorage.setItem(draftKey(user.id, orgId), JSON.stringify({ name, description })) } catch { /* storage unavailable */ }
  }

  const changeOrg = (id: number) => {
    setPickedOrg(id)
    setActiveOrgId(id)
    setContributors([])
    setPickedRepos([])
  }

  const onSubmit = async (e: FormEvent) => {
    e.preventDefault()
    if (guided && step < 2) return next()
    setError(null)
    setFieldErrors({})
    if (!orgId) return setError('Choose an organization for this project.')
    const normalized = (guided && visibility === 'private' ? [] : urls).map((url) => url.trim()).filter(Boolean).map((url) => {
      const match = /^(?:https?:\/\/github\.com\/|github\.com\/)?([a-z0-9-]+)\/([a-z0-9_.-]+?)\/?$/i.exec(url)
      if (!match) return null
      const repo = match[2].replace(/\.git$/i, '')
      return repo && repo !== '.' && repo !== '..' ? `https://github.com/${match[1]}/${repo}` : null
    })
    if (normalized.some((url) => url === null)) return setError('Enter a GitHub repository as owner/repo or https://github.com/owner/repo.')
    if (guided && visibility === 'public' && github.data?.repos.some((repo) =>
      repo.isPrivate && normalized.some((url) => url?.toLowerCase() === repo.url.toLowerCase())
    )) return setError('This repository is private. Choose Private and select it from the connected installation.')
    const selectedRepos = guided && visibility === 'public' ? [] : pickedRepos
    const repositoryUrls = [...new Set([...normalized.filter((url): url is string => url !== null), ...selectedRepos])]
    if (guided && !repositoryUrls.length) {
      return setError(visibility === 'private' ? 'Select a private repository from the list.' : 'Paste a public GitHub repository link.')
    }
    setBusy(true)
    try {
      const created = await projectApi.create({ orgId, name: name.trim(), description: description.trim() || undefined, repositoryUrls, contributorIds: contributors })
      if (guided && user) {
        markFirstExtractionStarted(user.id)
        try { sessionStorage.removeItem(draftKey(user.id, orgId)) } catch { /* storage unavailable */ }
      }
      navigate(`/app/projects/${created.project.id}`, { replace: true })
    } catch (err) {
      if (err instanceof ApiError) setFieldErrors(err.fieldErrors)
      setError(errorMessage(err))
    } finally {
      setBusy(false)
    }
  }

  return (
    <PageContainer narrow>
      <PageHeader title={guided ? 'First extraction' : 'Create project'} />
      <form onSubmit={onSubmit} className="space-y-6" noValidate>
        {guided && <p role="status" className="text-sm font-medium text-primary-indigo">
          Step {step + 1} of 3 · {['Project name', 'Description', 'GitHub repository'][step]}
        </p>}
        {error && <Alert>{error}</Alert>}

        {(!guided || step < 2) && <Card><CardContent className="space-y-4 p-4 sm:p-6">
          {(!guided || step === 0) && <><div className="w-full space-y-1.5">
            <label htmlFor="project-org" className="block text-sm font-medium text-text-primary">Organization<span className="ml-1 text-danger">*</span></label>
            <select id="project-org" value={orgId ?? ''} onChange={(e) => changeOrg(Number(e.target.value))}
              className="h-10 w-full rounded-xl border border-surface-border bg-surface-card px-3 text-sm focus:outline-none focus:ring-2 focus:ring-primary-indigo">
              {orgs.map((o) => <option key={o.id} value={o.id}>{o.name}{o.type === 'PERSONAL' ? ' (personal)' : ''}</option>)}
            </select>
            <p className="text-xs text-text-muted">The project, its contributors and its GitHub connection all belong to this organization.</p>
          </div>
          {guided && <p className="text-sm text-text-secondary">Give your project a name using letters, numbers and spaces only.</p>}
          <Input label="Project name" autoFocus={guided} required value={name} maxLength={120} onChange={(e) => setName(e.target.value)} error={fieldErrors.name} /></>}
          {(!guided || step === 1) && <>
            {guided && <p className="text-sm text-text-secondary">Describe what the project does, or skip this step.</p>}
            <Textarea label={guided ? 'Description (optional)' : 'Description'} autoFocus={guided} rows={3} value={description} maxLength={2000} onChange={(e) => setDescription(e.target.value)} error={fieldErrors.description} />
          </>}
        </CardContent></Card>}

        {(!guided || step === 2) && <Card>
          <CardHeader><CardTitle>GitHub repositories</CardTitle></CardHeader>
          <CardContent className="space-y-4 p-4 sm:p-6">
            {guided && <fieldset className="flex flex-wrap gap-4">
              <legend className="mb-2 text-sm font-medium">Repository visibility</legend>
              <label className="flex items-center gap-2"><input type="radio" name="visibility" checked={visibility === 'public'} onChange={() => { setVisibility('public'); setError(null) }} /> Public</label>
              <label className="flex items-center gap-2"><input type="radio" name="visibility" checked={visibility === 'private'} onChange={() => { setVisibility('private'); setError(null) }} /> Private</label>
            </fieldset>}
            {guided && <p className="text-sm text-text-secondary">{visibility === 'public'
              ? 'Make sure the repository is public on GitHub, then paste its link.'
              : 'Connect GitHub first, then select a private repository from the installation. A pasted link alone cannot grant access.'}</p>}
            {(!guided || visibility === 'private') && github.error && <ErrorState message={github.error} onRetry={github.reload} />}
            {(!guided || visibility === 'public') && urls.map((url, i) => (
              <div key={i} className="flex flex-col sm:flex-row sm:items-end gap-2">
                <div className="flex-1">
                  <Input label={`Repository link ${i + 1}`} placeholder="https://github.com/owner/repo" value={url} onChange={(e) => setUrls(urls.map((u, j) => (j === i ? e.target.value : u)))} />
                </div>
                {urls.length > 1 && (
                  <Button variant="ghost" aria-label="Remove repository" onClick={() => setUrls(urls.filter((_, j) => j !== i))} className="self-end sm:self-auto h-10 w-10 p-0 shrink-0">
                    <Trash2 size={16} aria-hidden />
                  </Button>
                )}
              </div>
            ))}
            {fieldErrors.repositoryUrls && <p className="text-xs text-danger">{fieldErrors.repositoryUrls}</p>}
            {(!guided || visibility === 'public') && <Button variant="outline" size="sm" onClick={() => setUrls([...urls, ''])} disabled={urls.length >= 20}><Plus size={15} aria-hidden /> Add another repository</Button>}

            {(!guided || visibility === 'private') && <>
            {github.data?.status.configured && !github.data.status.connected && github.data.status.installUrl && (
              <Alert tone="info"><a className="font-semibold underline" href={github.data.status.installUrl} onClick={saveGitHubDraft}>Connect GitHub</a> for {org?.name ?? 'this organization'}.</Alert>
            )}
            {github.data?.status.configured && !github.data.status.connected && !github.data.status.canManage && (
              <p className="text-xs text-text-muted">Private repositories need GitHub connected for this organization. Ask an owner or admin to connect it.</p>
            )}
            {guided && github.loading && <p role="status">Checking GitHub connection…</p>}
            {guided && github.data && !github.data.status.configured && <Alert>GitHub connection is unavailable for this workspace.</Alert>}
            {guided && github.data?.status.connected && !github.data.repos.some((r) => r.isPrivate) && <Alert tone="info">No private repositories are available. Grant the PRISM GitHub App access to a private repository, then <button type="button" className="underline" onClick={github.reload}>refresh the list</button>.</Alert>}
            {github.data?.repos.some((r) => !guided || r.isPrivate) && (
              <fieldset className="pt-2">
                <legend className="mb-2 text-sm font-medium">Or pick from {org?.name}'s connected GitHub installation</legend>
                <div className="max-h-56 space-y-1 overflow-y-auto rounded-xl border border-surface-border p-2">
                  {github.data.repos.filter((r) => !guided || r.isPrivate).map((r) => (
                    <label key={r.id} className="flex cursor-pointer items-center gap-2 rounded-lg px-2 py-1.5 text-xs sm:text-sm hover:bg-primary-light-indigo/50">
                      <input type="checkbox" checked={pickedRepos.includes(r.url)} onChange={() => setPickedRepos(toggle(pickedRepos, r.url))} />
                      <span className="truncate">{r.fullName}</span>
                      {r.isPrivate && <span className="text-[10px] uppercase text-text-muted ml-auto shrink-0">private</span>}
                    </label>
                  ))}
                </div>
              </fieldset>
            )}
            </>}
          </CardContent>
        </Card>}

        {(!guided || step === 2) && org?.type === 'TEAM' && <Card>
          <CardHeader><CardTitle>Contributors</CardTitle></CardHeader>
          <CardContent className="space-y-1 p-4 sm:p-6">
            {members.error && <p className="text-sm text-danger">{members.error}</p>}
            {!members.loading && teammates.length === 0 && (
              <p className="text-xs sm:text-sm text-text-muted">
                Teammates can join with an organization invite code. You can add them later in project settings.
              </p>
            )}
            {teammates.map((m) => (
              <label key={m.userId} className="flex cursor-pointer items-center gap-2.5 rounded-lg px-2.5 py-2 text-xs sm:text-sm hover:bg-primary-light-indigo/50">
                <input type="checkbox" checked={contributors.includes(m.userId)} onChange={() => setContributors(toggle(contributors, m.userId))} />
                <span className="font-medium text-text-primary">{m.name}</span>
                <span className="text-xs text-text-muted truncate">({m.email})</span>
              </label>
            ))}
          </CardContent>
        </Card>}

        <div className="flex flex-wrap justify-end gap-3">
          {guided && step > 0 && <Button variant="outline" disabled={busy} onClick={() => { setError(null); setStep(step - 1) }}>Back</Button>}
          {guided && step === 1 && <Button variant="ghost" onClick={() => { setDescription(''); next() }}>Skip</Button>}
          <Button type="submit" isLoading={busy} className={guided ? '' : 'h-11 w-full text-base shadow-lg shadow-primary-indigo/30'}>
            {guided ? step === 2 ? 'Extract' : 'Next' : 'Create Project'}
          </Button>
        </div>
      </form>
    </PageContainer>
  )
}
