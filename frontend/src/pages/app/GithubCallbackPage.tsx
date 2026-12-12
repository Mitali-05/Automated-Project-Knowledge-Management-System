import { useCallback, useEffect, useRef, useState } from 'react'
import { Link, useNavigate, useSearchParams } from 'react-router-dom'
import { githubApi } from '../../api/endpoints'
import { PageContainer } from '../../components/layout/PageContainer'
import { Alert, LoadingState } from '../../components/ui/States'
import { Button } from '../../components/ui/Button'
import { useOrgs } from '../../context/OrgContext'
import { useAuth } from '../../context/AuthContext'
import { errorMessage } from '../../lib/format'
import { draftKey } from '../../lib/firstRun'

export default function GithubCallbackPage() {
  const [params] = useSearchParams()
  const navigate = useNavigate()
  const { refresh } = useOrgs()
  const { user } = useAuth()
  const [error, setError] = useState<string | null>(null)
  const started = useRef(false)
  const [options, setOptions] = useState<Awaited<ReturnType<typeof githubApi.authorizeConnection>> | null>(null)
  const [selected, setSelected] = useState('')
  const [busy, setBusy] = useState(false)
  const finish = useCallback(async ({ orgId }: { orgId: number }) => {
    await refresh()
    let resume = false
    try { resume = !!user && sessionStorage.getItem(draftKey(user.id, orgId)) !== null } catch { /* storage unavailable */ }
    navigate(resume ? `/app/projects/new?orgId=${orgId}` : `/app/organizations/${orgId}`, { replace: true })
  }, [navigate, refresh, user])

  useEffect(() => {
    if (started.current) return
    started.current = true
    const installationId = params.get('installation_id')
    const state = params.get('state')
    const code = params.get('code')
    window.history.replaceState(window.history.state, '', '/app/github/callback')
    const showError = (err: unknown) => setError(errorMessage(err))
    if (params.has('error')) {
      setError('GitHub authorization was not granted. Start again from your workspace.')
      return
    }
    if (params.get('setup_action') === 'request') {
      setError('Once the GitHub organization approves your installation request, return to your workspace and use Connect existing installation.')
      return
    }
    if (code && state && !installationId) {
      githubApi.authorizeConnection(code, state).then(async (connection) => {
        const installation = connection.installations[0]
        if (connection.fromInstallation && installation) {
          await githubApi.selectConnection(connection.connectionId, installation.id).then(finish)
        } else {
          setOptions(connection)
        }
      }).catch(showError)
      return
    }
    if (!installationId || !state) {
      setError('GitHub did not return the expected details. Please start the connection again.')
      return
    }
    if (!code) {
      githubApi.authorizeInstallation(installationId, state)
        .then(({ authorizationUrl }) => window.location.replace(authorizationUrl))
        .catch(showError)
      return
    }
    githubApi.complete(installationId, state, code).then(finish).catch(showError)
  }, [params, finish])

  return (
    <PageContainer narrow>
      {error ? (
        <div className="space-y-3">
          <Alert>{error}</Alert>
          <Link to="/app/organizations" className="text-sm font-medium text-primary-indigo hover:underline">Back to organizations</Link>
        </div>
      ) : options ? <div className="space-y-4">
        <h1 className="text-xl sm:text-2xl font-bold">Choose your GitHub installation</h1>
        <p className="text-xs sm:text-sm text-text-secondary">Connect an installation you manage to this PRISM workspace. Its selected repositories will be available for workspace projects.</p>
        {options.installations.length > 0 ? <>
          <label className="block text-sm font-medium">GitHub account or organization
            <select value={selected} onChange={(e) => setSelected(e.target.value)} disabled={busy}
              className="mt-2 block w-full rounded-xl border border-surface-border bg-white p-3 text-sm focus:outline-none focus:ring-2 focus:ring-primary-indigo">
              <option value="">Select an installation</option>
              {options.installations.map(i => <option key={i.id} value={i.id}>{i.account}</option>)}
            </select>
          </label>
          <Button disabled={!selected} isLoading={busy} onClick={() => {
            setBusy(true)
            githubApi.selectConnection(options.connectionId, selected)
              .then(finish)
              .catch((err:unknown) => {setError(errorMessage(err));setBusy(false)})
          }}>Connect selected installation</Button>
        </> : <>
          <Alert tone="info">GitHub returned no active PRISM installations managed by this account. Return to your workspace and use Connect GitHub to start setup on GitHub.</Alert>
        </>}
        <Link to="/app/organizations" className="block text-primary-indigo underline text-sm">Back to workspaces</Link>
      </div> : <LoadingState rows={1} />}
    </PageContainer>
  )
}
