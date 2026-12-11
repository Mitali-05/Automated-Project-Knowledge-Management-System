import { useState } from 'react'
import { Mail, MessageSquarePlus, Search } from 'lucide-react'
import { PageContainer, PageHeader } from '../../components/layout/PageContainer'
import { Card, CardContent } from '../../components/ui/Card'
import { Input } from '../../components/ui/Input'

const feedbackForm = 'https://forms.gle/VQ2JpjMmMWuwUPer7'
const supportEmail = (import.meta.env.VITE_SUPPORT_EMAIL ?? '').trim()
const emailDraft = (subject: string, body = '') =>
  `mailto:${supportEmail}?subject=${encodeURIComponent(subject)}&body=${encodeURIComponent(body)}`

const faqs = [
  ['How do I analyse my first repository?', 'Create a project, then link a GitHub repository in its Settings tab. Start with a public or test repository. Once the sync finishes, open Knowledge to see findings or Ask PRISM to ask a question.'],
  ['How do I connect a private GitHub repository?', 'Connect the PRISM GitHub App from your workspace settings and grant access to the repository. Then add it to your project.'],
  ['How do I add teammates?', 'Share an invite code from a team organization. After your teammate joins, add them from the project Settings tab and choose Contributor or Viewer.'],
  ['Why can a teammate not see my project?', 'Check that they joined your organization and have a role on the project. Personal workspace projects are private.'],
  ['What does Queued mean for a repository?', 'The sync is waiting for a worker. The Overview tab shows progress and any error when the job finishes.'],
  ['How do I check whether knowledge is outdated?', 'Use Recheck drift in Project Overview. PRISM compares repository changes with the saved commit and flags affected findings.'],
  ['How do I delete my account?', 'Open account Settings and choose Delete account. Transfer any shared projects or teams you own and disconnect Jira connections you set up on shared projects first.'],
]

const actionLink = 'inline-flex items-center gap-2 rounded-md border border-surface-border px-4 py-2 text-sm font-medium text-primary-indigo hover:bg-surface-background'

export default function HelpPage() {
  const [search, setSearch] = useState('')
  const [asking, setAsking] = useState(false)
  const [question, setQuestion] = useState('')
  const words = search.toLowerCase().trim().split(/\s+/).filter(Boolean)
  const results = faqs.filter(([title, answer]) =>
    words.every(word => `${title} ${answer}`.toLowerCase().includes(word)),
  )

  return (
    <PageContainer narrow>
      <PageHeader title="Help" subtitle="Find answers, ask a question, or share feedback about PRISM." />
      <Card>
        <CardContent className="space-y-4 p-4 sm:p-6">
          <Input label="Search help" type="search" placeholder="Try GitHub, sync, or account"
            value={search} onChange={(e) => setSearch(e.target.value)} />
          <div className="flex flex-wrap gap-2">
            <button type="button" className={actionLink} onClick={() => setAsking(!asking)} aria-expanded={asking} aria-controls="help-query">
              <MessageSquarePlus size={16} aria-hidden /> New question
            </button>
            <a className={actionLink} href={supportEmail ? emailDraft('PRISM feedback') : feedbackForm}>
              <Mail size={16} aria-hidden /> Share feedback
            </a>
            {supportEmail && <a className={actionLink} href={feedbackForm}>Open feedback form</a>}
          </div>
          {asking && <div id="help-query" className="space-y-3 rounded-lg border border-surface-border p-4">
            {supportEmail ? <>
              <label className="block text-sm font-medium" htmlFor="help-question">Your question</label>
              <textarea id="help-question" rows={4} maxLength={1500} value={question}
                onChange={(event) => setQuestion(event.target.value)}
                className="w-full rounded-md border border-surface-border bg-surface-card p-3 text-sm" />
              <button className={actionLink} type="button" disabled={!question.trim()}
                  onClick={() => { window.location.href = emailDraft('PRISM support question', question.trim()) }}>
                  Open email draft
              </button>
            </> : <a className={actionLink} href={feedbackForm}>Ask through the feedback form</a>}
          </div>}
        </CardContent>
      </Card>
      <section aria-label="Frequently asked questions" className="space-y-2">
        <h2 className="text-lg font-semibold">Frequently asked questions</h2>
        {results.length ? results.map(([q, a]) => (
          <details key={q} className="rounded-lg border border-surface-border bg-surface-card p-4">
            <summary className="cursor-pointer font-medium">{q}</summary>
            <p className="mt-2 text-sm leading-relaxed text-text-secondary">{a}</p>
          </details>
        )) : <p role="status" className="flex items-center gap-2 py-3 text-sm text-text-secondary">
          <Search size={16} aria-hidden /> No results. Try a broader search or open a new question.
        </p>}
      </section>
    </PageContainer>
  )
}
