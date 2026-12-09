# PRISM — Automated Project Knowledge Management System

**PRISM turns a team's GitHub and Jira activity into a living, searchable knowledge base, with no manual documentation.**

PRISM keeps a structured, source-backed knowledge base of decisions, workflows and module summaries. Projects are private to their owner and contributors. 

**Live demo:** https://honors-project-gules.vercel.app

---

## The problem it solves

In most teams, the reasons behind technical decisions sit in commits, pull requests and tickets. Hand-written
documents go stale within weeks, and new members depend on the few people who "just know how it works".
PRISM reads the project's own activity and keeps that knowledge organised, cited and current.

## What it does

| Capability | In plain words |
|---|---|
| **Connect once** | Link a GitHub repository and a Jira project to a PRISM project. |
| **Automatic analysis** | A background worker reads the repository and extracts decisions, components, workflows and risks. |
| **Evidence for every finding** | Each item links to its source files, so nothing is taken on trust. |
| **Freshness tracking** | Items are marked by age (fresh, stale, outdated) and by *drift*, meaning whether the supporting code has changed since extraction. |
| **Ask PRISM** | Ask a question in plain English and get an answer with citations to the knowledge items behind it. |
| **Jira board** | Epics, stories, tasks, bugs and acceptance criteria are imported and shown on a board. |
| **Reports and exports** | Generate an architecture report with diagrams and download it as PDF or PowerPoint. |
| **Teams and roles** | Organisations, invite codes, and project owners and contributors. Non-members cannot see a project. |

## How it works

```
 Browser (React app, Vercel)
        │  HTTPS
        ▼
 Backend API (Spring Boot, Java 21) ───────►  PostgreSQL (AWS RDS)
        ▲                                      users, projects, knowledge, reports
        │  claims jobs, posts results
        │
 Extraction worker (Python, Docker) ──►  GitHub · Jira · Gemini (AI model)
```

The slow work of reading a repository and calling the AI model runs in a separate worker, so the web app stays
responsive. Each extracted finding is checked against the source before it is published.

## Tech stack

- **Frontend:** React, TypeScript, Vite, Tailwind CSS
- **Backend:** Spring Boot 3.3 (Java 21), Spring Security with JWT, JPA, Flyway migrations
- **Database:** PostgreSQL
- **Extraction worker:** Python, Docker
- **AI:** Google Gemini
- **Integrations:** GitHub App, Jira Cloud (OAuth 2.0)
- **Hosting:** Vercel (frontend), AWS EC2 and RDS (backend, worker and database)

## Repository layout

```
frontend/    React web app
backend/     Spring Boot API, security, database migrations
extractor/   Python worker that analyses repositories and builds reports
docs/        Guides: GitHub and Jira setup, deployment, report generation, worker contract
deploy/      Deployment files (see compose.deploy.yaml)
```

## Run it locally

**You need:** Java 21, Node 20+, Python 3.11+, Docker.

**1. Configuration**

```bash
cp .env.example .env
```

Open `.env` and set at least `DB_*`, `JWT_SECRET` (generate with `openssl rand -base64 48`) and
`INGEST_SERVICE_KEY` (any long random string). The comments in the file explain every value.
Never commit `.env`.

**2. Database** (a local PostgreSQL for development)

```bash
docker volume create pkm-system_pkm_pg_data
docker compose up -d
```

The local database listens on port 5433. Point `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME` and
`DB_PASSWORD` in `.env` at it (the values are in `docker-compose.yml`). Flyway creates the tables on first start.

**3. Backend** → http://localhost:8080 (or the `PORT` you set)

```bash
cd backend
./mvnw spring-boot:run          # Windows: mvnw.cmd spring-boot:run
```

**4. Frontend** → http://localhost:5173

```bash
cd frontend
cp .env.example .env
npm install
npm run dev
```

**5. Extraction worker** (needed to analyse repositories)

```bash
cd extractor
pip install -r requirements.txt
cp .env.example .env            # the service key must match INGEST_SERVICE_KEY in the root .env
python prism_bridge.py
```

Without the worker, the app still runs, but no new repository analysis will happen.

## Using PRISM

1. **Sign up** with a new organisation name. You receive an invite code on the Organization page.
2. **Invite teammates.** They sign up with the same organisation name and the invite code.
3. **Create a project** and link one or more GitHub repositories.
4. **Sync.** The worker analyses the repository, and the Knowledge tab fills with cited findings.
5. **Explore.** Use Ask PRISM for questions, Report for exports, and Jira for the work-item board.

Demo shortcut: set `APP_DEMO_ENABLED=true` to get a "Load sample data" button.

## Roles

| Role | Can do |
|---|---|
| **Owner** | Edit or delete the project, manage repositories and members |
| **Contributor** | Read everything and request a sync |
| **Non-member** | Sees nothing. The project appears not to exist. |

## Quality checks

```bash
cd frontend && npm run lint && npm run build
cd backend && ./mvnw test
cd extractor && python -m pytest tests
```

## Security

- Keep every secret in `.env` files only. They are git-ignored.
- If a key or private key was ever committed or shared, **rotate it** before deploying.
- The extraction worker authenticates with `INGEST_SERVICE_KEY`. Use a long random value and keep the ingest
  endpoint off the public internet where possible.
- Jira tokens are stored encrypted. Keep `JIRA_TOKEN_ENCRYPTION_KEY` stable; changing it makes stored tokens unreadable.
- For setup details, see `docs/GITHUB_CONNECTION.md` and `docs/JIRA_INTEGRATION.md`.

## Deployment

Production runs the frontend on Vercel, and the backend and worker in Docker on AWS EC2 with a PostgreSQL
database on AWS RDS. Steps are in `docs/DOCKER_DEPLOYMENT.md`.

## Current limitations and future scope

- Ask PRISM ranks cited knowledge items by keyword scoring. Semantic (vector) search is planned.
- Planned: tracking of AI-tool prompts and history, scalable background sync, account recovery,
  a benchmark across many repositories, and human review of citations.
- The quality of findings depends on the repository and the AI model.