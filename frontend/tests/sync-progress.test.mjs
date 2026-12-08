import { readFile } from 'node:fs/promises'
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createRequire } from 'node:module'
import React from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import ts from 'typescript'

const nativeRequire = createRequire(import.meta.url)

function loadTsxModule(fileUrl, extraFooter = '') {
  return readFile(fileUrl, 'utf8').then((source) => {
    const { outputText } = ts.transpileModule(source + '\n' + extraFooter, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 },
    })
    const component = ({ children }) => React.createElement('div', null, children)
    const icon = (props) => React.createElement('svg', { className: props?.className })
    const proxy = new Proxy({}, { get: (_t, prop) => (typeof prop === 'string' && /^[A-Z]/.test(prop) ? icon : component) })
    const motionDiv = (props) => React.createElement('div', { className: props?.className, children: props?.children })
    const exports = {}
    new Function('require', 'exports', outputText)((name) => {
      if (name === 'react' || name === 'react/jsx-runtime') return nativeRequire(name)
      if (name === 'framer-motion') {
        return {
          motion: { div: motionDiv },
          AnimatePresence: ({ children }) => React.createElement(React.Fragment, null, children),
        }
      }
      if (name.endsWith('/cn')) return { cn: (...values) => values.filter(Boolean).join(' ') }
      if (name.endsWith('/Badge')) return { Badge: ({ children, variant }) => React.createElement('span', { 'data-variant': variant }, children) }
      if (name.endsWith('/Button')) return { Button: ({ children }) => React.createElement('button', null, children) }
      if (name === 'lucide-react') return proxy
      return proxy
    }, exports)
    return exports
  })
}

const syncMod = await loadTsxModule(new URL('../src/components/sync/SyncProgressSection.tsx', import.meta.url))
const syncHelperMod = await loadTsxModule(new URL('../src/lib/syncStatus.ts', import.meta.url))

test('SyncProgressSection renders completed 6-stage pipeline card with logs toggle', () => {
  const html = renderToStaticMarkup(React.createElement(syncMod.SyncProgressSection, {
    status: {
      id: 1,
      projectId: 7,
      repositoryId: 2,
      repositoryName: 'org/repo',
      status: 'COMPLETED',
      progress: 100,
      stage: 'Finalization',
      statusMessage: 'Knowledge extraction and vector indexing complete',
      logs: 'STATUS: 100 | COMPLETED | Synced cleanly\n',
      startedAt: '2026-12-08T10:00:00Z',
      completedAt: '2026-12-08T10:05:22Z',
      durationSeconds: 322,
      itemsExtracted: 2,
      trustScore: 90,
      errorMessage: null,
      active: false,
    },
  }))

  assert.match(html, /Knowledge Synchronization Completed/)
  assert.match(html, /COMPLETED/)
  assert.match(html, /100%/)
  assert.match(html, /2 items extracted/)
  assert.match(html, /Initialization/)
  assert.match(html, /GitHub Connection/)
  assert.match(html, /Knowledge Extraction/)
  assert.match(html, /Vector Indexing/)
  assert.match(html, /Drift &amp; Freshness/)
  assert.match(html, /Finalization/)
  assert.match(html, /Live Execution Logs/)
  assert.match(html, /Show details/)
})

test('SyncProgressSection shows queued bar cleanly and highlights failed stage on error', () => {
  const queuedHtml = renderToStaticMarkup(React.createElement(syncMod.SyncProgressSection, {
    status: {
      id: 2,
      projectId: 22,
      repositoryId: 3,
      repositoryName: 'u/buy-me-a-coffee',
      status: 'PENDING',
      progress: 10,
      stage: 'Initialization',
      statusMessage: 'Queued for repository synchronization',
      logs: 'STATUS: 10 | QUEUED\n',
      startedAt: '2026-12-08T10:00:00Z',
      completedAt: null,
      durationSeconds: 5,
      itemsExtracted: 0,
      trustScore: null,
      errorMessage: null,
      active: true,
    },
  }))

  assert.match(queuedHtml, /Knowledge Synchronization Queued/)
  assert.match(queuedHtml, /10%/)
  assert.match(queuedHtml, /role="progressbar"/)

  const failedHtml = renderToStaticMarkup(React.createElement(syncMod.SyncProgressSection, {
    status: {
      id: 2,
      projectId: 22,
      repositoryId: 3,
      repositoryName: 'u/buy-me-a-coffee',
      status: 'FAILED',
      progress: 45,
      stage: 'Knowledge Extraction',
      statusMessage: 'Model unavailable',
      logs: 'FAILED: 503 UNAVAILABLE\n',
      startedAt: '2026-12-08T10:00:00Z',
      completedAt: '2026-12-08T10:01:00Z',
      durationSeconds: 60,
      itemsExtracted: 0,
      trustScore: null,
      errorMessage: 'Error code: 503 - UNAVAILABLE',
      active: false,
    },
    onRetry: () => {},
  }))

  assert.match(failedHtml, /Repository Extraction Failed/)
  assert.match(failedHtml, /45%/)
  assert.match(failedHtml, /Extraction Error Details:/)
  assert.match(failedHtml, /Error code: 503 - UNAVAILABLE/)
  assert.match(failedHtml, /Retry Extraction/)
})

test('resolveEffectiveSyncStatus synthesizes progress status when legacy backend status is IDLE', () => {
  const project = { id: 22, syncStatus: 'Syncing', knowledgeItemCount: 0 }
  const repos = [{
    id: 9,
    provider: 'GITHUB',
    url: 'https://github.com/u/r',
    owner: 'u',
    name: 'r',
    syncStatus: 'Syncing',
    lastSyncedAt: null,
    lastSyncMessage: 'Running agent',
    addedAt: '2026-12-08T10:00:00Z',
  }]

  const idleFromServer = {
    id: null,
    projectId: 22,
    repositoryId: null,
    repositoryName: null,
    status: 'IDLE',
    progress: 0,
    stage: 'Idle',
    statusMessage: 'No sync jobs found',
    logs: null,
    startedAt: null,
    completedAt: null,
    durationSeconds: 0,
    itemsExtracted: 0,
    trustScore: null,
    errorMessage: null,
    active: false,
  }

  const effective = syncHelperMod.resolveEffectiveSyncStatus(idleFromServer, project, repos, false)
  assert.equal(effective.status, 'RUNNING')
  assert.equal(effective.active, true)
  assert.equal(effective.progress, 35)

  const queuedOnClick = syncHelperMod.resolveEffectiveSyncStatus(
    { ...idleFromServer, status: 'FAILED', errorMessage: 'old failure' },
    { id: 22, syncStatus: 'Failed', knowledgeItemCount: 0 },
    [{ ...repos[0], syncStatus: 'Failed' }],
    true,
  )
  assert.equal(queuedOnClick.status, 'PENDING')
  assert.equal(queuedOnClick.active, true)
  assert.equal(queuedOnClick.progress, 10)
})
