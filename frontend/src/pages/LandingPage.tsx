import { Link } from 'react-router-dom'
import { motion, useScroll, useTransform } from 'framer-motion'
import { ArrowRight, GitPullRequest, Lock, Network, RefreshCw } from 'lucide-react'
import { AnimatedCard } from '../components/ui/Card'
import { PublicPage } from '../components/layout/PublicPage'

const features = [
  { icon: Network, title: 'Explore project knowledge', text: 'Read structured explanations of the repository’s modules, workflows, and technical decisions.', color: 'bg-blue-50 text-primary-blue' },
  { icon: RefreshCw, title: 'Check for changes', text: 'Recheck drift to see which findings may be affected when their supporting files change.', color: 'bg-indigo-50 text-primary-indigo' },
  { icon: GitPullRequest, title: 'Follow the evidence', text: 'Open a finding’s source links to check it against the files on GitHub.', color: 'bg-violet-50 text-primary-violet' },
  { icon: Lock, title: 'Private by Default', text: 'Projects are visible only to their project members - like private repositories.', color: 'bg-emerald-50 text-emerald-600' },
]

export default function LandingPage() {
  const { scrollYProgress } = useScroll()
  const opacity = useTransform(scrollYProgress, [0, 0.2], [1, 0])
  const scale = useTransform(scrollYProgress, [0, 0.2], [1, 0.95])

  return (
    <PublicPage blobs={false}>
      <section className="relative overflow-hidden pb-16 sm:pb-28 pt-12 sm:pt-20 lg:pt-32">
        <div className="absolute inset-0 -z-10 bg-[radial-gradient(ellipse_at_top,_var(--tw-gradient-stops))] from-primary-light-indigo/60 via-surface-background to-surface-background" />
        <div className="container mx-auto max-w-7xl px-4 sm:px-6 lg:px-8">
          <div className="grid grid-cols-1 items-center gap-10 lg:grid-cols-2 lg:gap-12">
            <motion.div initial={{ opacity: 0, x: -20 }} animate={{ opacity: 1, x: 0 }} transition={{ duration: 0.8, ease: 'easeOut' }} className="max-w-2xl">
              <h1 className="mb-5 sm:mb-6 text-3xl sm:text-5xl lg:text-6xl font-bold leading-[1.1] tracking-tight text-text-primary">
                Understand your GitHub repository
              </h1>
              <p className="mb-6 sm:mb-8 max-w-xl text-base sm:text-lg leading-relaxed text-text-secondary">
                PRISM turns source files into a searchable knowledge base with links to the code. Ask questions in plain English and connect Jira for extra project context.
              </p>
              <div className="flex flex-col gap-3 sm:flex-row">
                <Link to="/register" className="inline-flex h-12 items-center justify-center gap-2 rounded-md bg-primary-indigo px-5 font-medium text-white hover:bg-primary-violet">Create account <ArrowRight size={18} aria-hidden /></Link>
                <Link to="/how-it-works" className="inline-flex h-12 items-center justify-center rounded-md border border-surface-border px-5 font-medium hover:bg-surface-card">See how it works</Link>
              </div>
              <p className="mt-4 text-sm text-text-secondary">Start with a public or test repository. Already registered? <Link to="/login" className="font-medium text-primary-indigo underline">Sign in</Link></p>
            </motion.div>

            <motion.div style={{ opacity, scale }} className="relative mx-auto w-full min-w-0 max-w-2xl">
              <div className="relative rotate-1 rounded-xl border border-surface-border bg-surface-card p-2 shadow-2xl transition-transform duration-500 hover:rotate-0">
                <div className="absolute -inset-1 rounded-xl bg-gradient-to-r from-primary-blue via-primary-indigo to-primary-violet opacity-20 blur-lg" />
                <img src="/hero-illustration.jpg" alt="PRISM dashboard illustration" width={900} height={672} className="relative z-10 h-auto w-full rounded-lg object-contain" />
              </div>
            </motion.div>
          </div>
        </div>
      </section>

      <section className="mx-auto max-w-7xl px-4 py-10 sm:px-6 lg:px-8">
        <h2 className="text-2xl font-semibold">Try PRISM with a repository</h2>
        <ol className="mt-4 grid list-decimal gap-4 pl-5 text-sm text-text-secondary sm:grid-cols-3 sm:gap-8">
          <li>Create an account, then add a GitHub repository to a project.</li>
          <li>Start a sync and wait for the analysis to finish.</li>
          <li>Open Knowledge or Ask PRISM and follow the links back to the source files.</li>
        </ol>
        <a href="https://forms.gle/VQ2JpjMmMWuwUPer7" className="mt-5 inline-block font-medium text-primary-indigo underline">Share feedback after trying PRISM</a>
      </section>

      <section id="features" className="border-y border-surface-border bg-surface-card py-14 sm:py-24">
        <div className="container mx-auto max-w-7xl px-4 sm:px-6 lg:px-8">
          <div className="grid gap-4 sm:gap-6 sm:grid-cols-2 lg:grid-cols-4">
            {features.map(({ icon: Icon, title, text, color }, i) => (
              <motion.div key={title} initial={{ opacity: 0, y: 24 }} whileInView={{ opacity: 1, y: 0 }} viewport={{ once: true }} transition={{ duration: 0.5, delay: i * 0.08 }}>
                <AnimatedCard className="h-full p-5 sm:p-6">
                  <div className={`mb-5 sm:mb-6 flex h-12 w-12 items-center justify-center rounded-xl ${color}`}><Icon size={24} aria-hidden /></div>
                  <h3 className="mb-2 text-base sm:text-lg font-semibold">{title}</h3>
                  <p className="text-xs sm:text-sm leading-relaxed text-text-secondary">{text}</p>
                </AnimatedCard>
              </motion.div>
            ))}
          </div>
        </div>
      </section>

      <section className="bg-white py-10 sm:py-12">
        <div className="container mx-auto max-w-7xl px-4 text-center">
          <p className="mb-4 sm:mb-6 text-sm text-text-muted">Built with</p>
          <div className="flex flex-wrap items-center justify-center gap-x-8 sm:gap-x-10 gap-y-3 text-base sm:text-lg font-semibold text-text-secondary">
            {['React', 'TypeScript', 'Spring Boot', 'PostgreSQL', 'GitHub', 'Google Gemini', 'Python Extractor', 'Vector RAG'].map((t) => <span key={t}>{t}</span>)}
          </div>
          <p className="mt-6 text-xs text-text-muted">Connect Jira, explore interactive architecture diagrams, and export PDF reports and PowerPoint decks.</p>
        </div>
      </section>
    </PublicPage>
  )
}
