const key = (userId: number) => `prism:first-run:${userId}`

export function startFirstRun(userId: number) {
  try { localStorage.setItem(key(userId), 'pending') } catch { /* storage unavailable */ }
}

export function isFirstRunPending(userId: number) {
  try { return localStorage.getItem(key(userId)) === 'pending' } catch { return false }
}

export function finishFirstRun(userId: number) {
  try { localStorage.removeItem(key(userId)) } catch { /* storage unavailable */ }
}
