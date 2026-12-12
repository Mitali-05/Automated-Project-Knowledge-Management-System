const key = (userId: number) => `prism:first-run:${userId}`
export const draftKey = (userId: number, orgId: number) => `prism:extraction-draft:${userId}:${orgId}`

export function startFirstRun(userId: number) {
  try { localStorage.setItem(key(userId), 'pending') } catch { /* storage unavailable */ }
}

export function isFirstRunPending(userId: number) {
  try {
    const value = localStorage.getItem(key(userId))
    return value === 'pending' || value === 'extraction-started'
  } catch { return false }
}

export function needsExtractionGuide(userId: number) {
  try { return localStorage.getItem(key(userId)) === 'pending' } catch { return false }
}

export function markFirstExtractionStarted(userId: number) {
  try { localStorage.setItem(key(userId), 'extraction-started') } catch { /* storage unavailable */ }
}

export function finishFirstRun(userId: number) {
  try { localStorage.removeItem(key(userId)) } catch { /* storage unavailable */ }
}
