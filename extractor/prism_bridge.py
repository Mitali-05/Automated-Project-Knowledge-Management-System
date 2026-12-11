"""
PRISM bridge - connects the extraction pipeline (app/...) to the PRISM web backend.

Required stages (failures are reported as FAILED):
  1. polls the backend for repositories waiting for extraction (marked PENDING),
  2. runs the existing pipeline: MCP agent (LLM1) -> Verification agent (LLM2) -> PDF / PPTX generators,
  3. sends the results back through the backend's ingest API (knowledge items, full report, PDF, PPTX),
  4. reports SYNCED or FAILED.

It never touches the database. The backend owns the database; this script needs only the API URL and the
shared service key. Run it from the root of the extraction repository (the folder that contains `app/`):

    python prism_bridge.py

Settings (environment or .env):
    PRISM_API_URL        backend base URL                       (default http://localhost:8081)
    INGEST_SERVICE_KEY   must equal the backend's INGEST_SERVICE_KEY  (required)
    PRISM_POLL_SECONDS   how often to look for work             (default 10)
    PRISM_PARALLEL_EXTRACTION   enable parallel extraction (default false)
    PRISM_EXTRACTION_API_KEY_2 through _5 configure additional extraction slots
    Private GitHub credentials come from the backend workspace installation.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import os
import sys
import time
import traceback
from concurrent.futures import ThreadPoolExecutor
from contextvars import ContextVar
from pathlib import Path
from threading import Lock
from typing import Any, Optional

import requests
from dotenv import load_dotenv

load_dotenv(Path(__file__).resolve().parent / ".env", override=False)

API_URL = os.getenv("PRISM_API_URL", "http://localhost:8080").rstrip("/")
SERVICE_KEY = os.getenv("INGEST_SERVICE_KEY", "").strip()
POLL_SECONDS = int(os.getenv("PRISM_POLL_SECONDS", "10"))
HTTP_TIMEOUT = 60
_extraction_client = ContextVar("extraction_client", default=None)
_export_lock = Lock()


def _get_extraction_client():
    from app.core.llm_client import get_report_agent_client

    return _extraction_client.get() or get_report_agent_client()


def _export_reports(result, owner, name):
    from app.utils.exporter import generate_pdf_report
    from app.utils.pptx_exporter import generate_pptx_deck

    with _export_lock:
        return generate_pdf_report(result, owner, name), generate_pptx_deck(result, owner, name)

# The pipeline's knowledge types -> the labels shown in the web app.
TYPE_LABELS = {
    "TECHNICAL_DECISION": "Decision",
    "MODULE_RESPONSIBILITY": "Module Summary",
    "IMPLEMENTATION_DETAIL": "Implementation",
    "CONFIGURATION": "Configuration",
    "PROBLEM_RESOLUTION": "Troubleshooting",
    "DEPENDENCY": "Dependency",
}

log = logging.getLogger("prism.bridge")


class IngestResourceGone(RuntimeError):
    """The queued job's target is no longer available in the backend."""


class PrismApi:
    """Thin client for the backend's /api/ingest endpoints."""

    def __init__(self, base: str, key: str):
        self.base = base
        self.http = requests.Session()
        self.http.headers["X-Service-Key"] = key

    def _check(self, r: requests.Response) -> requests.Response:
        if r.status_code >= 400:
            message = f"{r.request.method} {r.request.path_url} -> HTTP {r.status_code}: {r.text[:300]}"
            if r.status_code == 404 and r.request.path_url.startswith(('/api/ingest/projects/', '/api/ingest/repositories/')):
                raise IngestResourceGone(message)
            raise RuntimeError(message)
        return r

    def repositories(self, status: str) -> list[dict]:
        r = self.http.get(f"{self.base}/api/ingest/repositories", params={"status": status}, timeout=HTTP_TIMEOUT)
        return self._check(r).json()

    def claim_repository(self) -> Optional[dict]:
        response = self._check(self.http.post(
            f"{self.base}/api/ingest/repositories/claim", timeout=HTTP_TIMEOUT,
        ))
        return None if response.status_code == 204 else response.json()

    def set_status(
        self,
        repo_id: int,
        status: str,
        message: Optional[str] = None,
        *,
        progress: Optional[int] = None,
        stage: Optional[str] = None,
        log_line: Optional[str] = None,
        commit_sha: Optional[str] = None,
        items_extracted: Optional[int] = None,
        trust_score: Optional[float] = None,
    ) -> None:
        body: dict[str, Any] = {"status": status}
        if message:
            body["message"] = message[:490]
        if progress is not None:
            body["progress"] = max(0, min(100, int(progress)))
        if stage:
            body["stage"] = stage[:95]
        if log_line:
            body["logLine"] = log_line[:1950]
        if commit_sha:
            body["commitSha"] = commit_sha[:64]
        if items_extracted is not None:
            body["itemsExtracted"] = max(0, int(items_extracted))
        if trust_score is not None:
            body["trustScore"] = float(trust_score)
        self._check(self.http.post(f"{self.base}/api/ingest/repositories/{repo_id}/status", json=body, timeout=HTTP_TIMEOUT))

    def context(self, repo_id: int) -> dict:
        r = self.http.get(f"{self.base}/api/ingest/repositories/{repo_id}/context", timeout=HTTP_TIMEOUT)
        return self._check(r).json()

    def github_token(self, repo_id: int) -> str:
        """Require the backend workspace installation token; never use global credentials."""
        r = self.http.post(f"{self.base}/api/ingest/repositories/{repo_id}/github-token", timeout=HTTP_TIMEOUT)
        data = self._check(r).json()
        token = data.get("token")
        if not isinstance(token, str) or not token.strip():
            raise RuntimeError("Backend returned no GitHub installation token. Connect GitHub for this workspace.")
        return token

    def knowledge(self, project_id: int, repo_id: int, items: list[dict]) -> None:
        for i in range(0, len(items), 200):
            self._check(self.http.post(f"{self.base}/api/ingest/projects/{project_id}/knowledge",
                                       json={"repositoryId": repo_id, "items": items[i:i + 200]}, timeout=HTTP_TIMEOUT))

    def report(self, repo_id: int, report: dict) -> None:
        self._check(self.http.put(f"{self.base}/api/ingest/repositories/{repo_id}/report", json=report, timeout=HTTP_TIMEOUT))

    def report_file(self, repo_id: int, kind: str, content: bytes) -> None:
        self._check(self.http.put(f"{self.base}/api/ingest/repositories/{repo_id}/report/files/{kind}", data=content,
                                  headers={"Content-Type": "application/octet-stream"}, timeout=300))


def to_ingest_items(result, owner: str, name: str) -> list[dict]:
    """Maps the pipeline's KnowledgeItems to the backend's ingest format."""
    items: list[dict] = []
    for k in result.knowledge_items:
        title = (k.title or "").strip()[:500]
        if not title:
            continue
        details = (k.details or "").strip()
        if k.business_impact:
            details = f"{details}\n\nBusiness impact: {k.business_impact}".strip()
        evidence = []
        for ref in (k.evidence_ids or [])[:50]:
            ref = str(ref).strip()
            if not ref:
                continue
            looks_like_path = " " not in ref and not ref.startswith("http")
            evidence.append({
                "type": "FILE" if looks_like_path else "NOTE",
                "reference": ref[:500],
                "url": f"https://github.com/{owner}/{name}/blob/HEAD/{ref}"[:1000] if looks_like_path else (ref if ref.startswith("http") else None),
                "excerpt": None,
            })
        items.append({
            "externalId": hashlib.sha1(f"{owner}/{name}:{title.lower()}".encode("utf-8")).hexdigest(),
            "title": title,
            "type": TYPE_LABELS.get((k.knowledge_type or "").upper(), (k.knowledge_type or "Knowledge").replace("_", " ").title())[:50],
            "summary": (k.summary or title)[:7900],
            "details": details[:19900] or None,
            "module": (k.module or None) and k.module[:250],
            "confidence": max(0.0, min(1.0, float(k.confidence))) if k.confidence is not None else None,
            "evidence": evidence,
        })
    return items


def _emit_telemetry(
    api: PrismApi,
    repo_id: int,
    progress: int,
    stage: str,
    message: str,
    log_line: Optional[str] = None,
    commit_sha: Optional[str] = None,
) -> None:
    try:
        api.set_status(
            repo_id,
            "SYNCING",
            message,
            progress=progress,
            stage=stage,
            log_line=log_line,
            commit_sha=commit_sha,
        )
    except IngestResourceGone:
        raise
    except Exception as exc:
        log.debug("Non-fatal telemetry update skipped for repo %s: %s", repo_id, exc)


def _is_inspectable_path(path: str) -> bool:
    from app.core.config import SKIP_PATH_FRAGMENTS, SOURCE_FILE_EXTENSIONS
    clean = path.strip().replace("\\", "/").lstrip("/")
    if not clean or any(frag in clean for frag in SKIP_PATH_FRAGMENTS):
        return False
    lower = clean.lower()
    return lower.endswith(SOURCE_FILE_EXTENSIONS) or lower.endswith(("dockerfile", "makefile", "readme"))


def _synthesize_incremental_knowledge(
    owner: str,
    name: str,
    base_sha: str,
    head_sha: str,
    changed_files: list[dict],
    removed_paths: list[str],
    existing_items: list[dict],
) -> dict:
    llm = _get_extraction_client()
    existing_brief = [
        {
            "title": item.get("title"),
            "type": item.get("type"),
            "module": item.get("module"),
            "summary": (item.get("summary") or "")[:300],
            "evidence_paths": item.get("evidencePaths") or [],
        }
        for item in existing_items[:30]
    ]
    system_prompt = (
        "You are PRISM performing a checkpoint-based incremental architecture update.\n"
        "Only analyze files changed after the stored checkpoint commit.\n"
        "Respond with one valid JSON object matching:\n"
        "{\n"
        '  "updated_items": [\n'
        "    {\n"
        '      "title": "...",\n'
        '      "knowledge_type": "TECHNICAL_DECISION|MODULE_RESPONSIBILITY|IMPLEMENTATION_DETAIL|CONFIGURATION|PROBLEM_RESOLUTION|DEPENDENCY",\n'
        '      "summary": "...",\n'
        '      "details": "...",\n'
        '      "module": "...",\n'
        '      "business_impact": "...",\n'
        '      "confidence": 0.0,\n'
        '      "evidence_ids": ["exact/changed/file/path"]\n'
        "    }\n"
        "  ],\n"
        '  "change_summary": "..."\n'
        "}\n"
        "Every path in evidence_ids MUST come directly from the changed files supplied below."
    )
    user_payload = {
        "repository": f"{owner}/{name}",
        "checkpoint_commit": base_sha,
        "head_commit": head_sha,
        "removed_files": removed_paths,
        "changed_files": [
            {
                "path": f["path"],
                "status": f["status"],
                "patch": (f.get("patch") or "")[:2500],
                "content": (f.get("content") or "")[:6000],
            }
            for f in changed_files
        ],
        "existing_knowledge": existing_brief,
    }
    import json
    return llm.extract_json(system_prompt=system_prompt, user_content=json.dumps(user_payload), temperature=0.1)


def _try_incremental_sync(
    api: PrismApi,
    repo: dict,
    token: Optional[str],
    checkpoint_sha: str,
) -> bool:
    """Checks GitHub HEAD against checkpoint_sha; processes delta changes only when possible.

    Returns True if the sync completed incrementally and reported SYNCED, or False if a full
    repository extraction should run instead.
    """
    from app.github.auth import fetch_commit_compare, fetch_file_content, fetch_head_commit
    from app.core.models import AgentExtractionResult, KnowledgeItem

    repo_id, project_id = repo["repositoryId"], repo["projectId"]
    owner, name = repo["owner"], repo["name"]
    existing_count = int(repo.get("existingKnowledgeCount") or 0)

    _emit_telemetry(
        api, repo_id, 22, "GitHub Connection",
        f"Checking repository HEAD against checkpoint {checkpoint_sha[:7]}...",
        f"STATUS: 22 | CHECKPOINT_CHECK | Comparing {owner}/{name} against baseline {checkpoint_sha[:7]}",
    )
    head_info = fetch_head_commit(token, owner, name)
    head_sha = (head_info or {}).get("sha")
    if not isinstance(head_sha, str) or not head_sha.strip():
        return False

    if head_sha == checkpoint_sha:
        _emit_telemetry(
            api, repo_id, 90, "Drift & Freshness",
            f"Repository matches checkpoint {head_sha[:7]}; 0 new commits found.",
            f"STATUS: 90 | CHECKPOINT_MATCH | Zero new commits since {head_sha[:7]}; skipped full repo fetch.",
            commit_sha=head_sha,
        )
        api.set_status(
            repo_id,
            "SYNCED",
            f"Up to date at checkpoint {head_sha[:7]} (0 new commits)",
            progress=100,
            stage="Finalization",
            log_line=f"STATUS: 100 | INCREMENTAL_SKIP | Verified baseline at {head_sha[:7]} without full re-extraction",
            commit_sha=head_sha,
            items_extracted=existing_count,
        )
        return True

    cmp = fetch_commit_compare(token, owner, name, checkpoint_sha, head_sha)
    cmp_status = (cmp.get("status") or "").lower()
    raw_files = cmp.get("files") or []
    if cmp_status in ("diverged", "unknown", "error") or len(raw_files) > 25:
        _emit_telemetry(
            api, repo_id, 26, "GitHub Connection",
            f"Detected {len(raw_files)} changed files ({cmp_status}); running full repository extraction...",
            f"STATUS: 26 | FULL_SYNC_REQUIRED | Compare {checkpoint_sha[:7]}..{head_sha[:7]} returned status={cmp_status} files={len(raw_files)}",
            commit_sha=head_sha,
        )
        return False

    removed_paths: list[str] = []
    candidate_files: list[dict] = []
    for f in raw_files:
        path = (f.get("filename") or "").strip()
        fstatus = (f.get("status") or "modified").lower()
        if not path:
            continue
        if fstatus == "removed":
            removed_paths.append(path)
        elif _is_inspectable_path(path):
            candidate_files.append({"path": path, "status": fstatus, "patch": f.get("patch") or ""})

    if not candidate_files and not removed_paths:
        _emit_telemetry(
            api, repo_id, 90, "Drift & Freshness",
            f"Only non-architectural assets changed after {checkpoint_sha[:7]}; advancing checkpoint.",
            f"STATUS: 90 | DRIFT_VERIFIED | Checked {len(raw_files)} changed non-source files in {checkpoint_sha[:7]}..{head_sha[:7]}",
            commit_sha=head_sha,
        )
        api.set_status(
            repo_id,
            "SYNCED",
            f"Checkpoint updated to {head_sha[:7]} (no architectural source changes)",
            progress=100,
            stage="Finalization",
            commit_sha=head_sha,
            items_extracted=existing_count,
        )
        return True

    _emit_telemetry(
        api, repo_id, 38, "Knowledge Extraction",
        f"Fetching {len(candidate_files)} modified files after checkpoint {checkpoint_sha[:7]}...",
        f"STATUS: 38 | INCREMENTAL_FETCH | Fetching {len(candidate_files)} modified files ({len(removed_paths)} removed) in {checkpoint_sha[:7]}..{head_sha[:7]}",
        commit_sha=head_sha,
    )

    fetched_files: list[dict] = []
    for cf in candidate_files:
        content = fetch_file_content(token, owner, name, cf["path"], ref=head_sha)
        fetched_files.append({**cf, "content": content})

    allowed_paths = {f["path"] for f in fetched_files}
    ctx = api.context(repo_id)
    saved_report = ctx.get("report")
    if not isinstance(saved_report, dict):
        return False

    try:
        result = AgentExtractionResult.model_validate(saved_report)
    except Exception:
        return False

    if fetched_files:
        _emit_telemetry(
            api, repo_id, 52, "Knowledge Extraction",
            f"Synthesizing knowledge updates for {len(fetched_files)} changed files...",
            f"STATUS: 52 | INCREMENTAL_LLM | Running checkpoint delta synthesis on {', '.join(f['path'] for f in fetched_files[:5])}",
            commit_sha=head_sha,
        )
        delta = _synthesize_incremental_knowledge(
            owner, name, checkpoint_sha, head_sha,
            fetched_files, removed_paths, ctx.get("existingKnowledge") or [],
        )
        raw_updates = delta.get("updated_items")
        if not isinstance(raw_updates, list):
            raise ValueError("AI returned an invalid list of checkpoint updates. The checkpoint was preserved.")
    else:
        raw_updates = []

    valid_updates: list[KnowledgeItem] = []
    for raw in raw_updates:
        if not isinstance(raw, dict):
            raise ValueError("AI returned an invalid checkpoint update. The checkpoint was preserved.")
        ev = raw.get("evidence_ids")
        if not isinstance(ev, list) or not ev or any(
                not isinstance(path, str) or path not in allowed_paths for path in ev):
            raise ValueError("A checkpoint update cited unavailable source. The checkpoint was preserved.")
        try:
            item = KnowledgeItem(
                title=str(raw.get("title") or "").strip()[:500],
                knowledge_type=str(raw.get("knowledge_type") or "IMPLEMENTATION_DETAIL"),
                summary=str(raw.get("summary") or "").strip(),
                details=str(raw.get("details") or "").strip(),
                module=raw.get("module") or "Core",
                business_impact=str(raw.get("business_impact") or "").strip(),
                confidence=float(raw.get("confidence")) if raw.get("confidence") is not None else 0.85,
                evidence_ids=ev,
            )
        except (ValueError, TypeError) as exc:
            raise ValueError("AI returned an invalid checkpoint update. The checkpoint was preserved.") from exc
        if not item.title or not item.summary:
            raise ValueError("A checkpoint update is missing its title or summary. The checkpoint was preserved.")
        valid_updates.append(item)

    if valid_updates:
        _emit_telemetry(
            api, repo_id, 72, "Vector Indexing",
            f"Updating {len(valid_updates)} changed knowledge items and embeddings...",
            f"STATUS: 72 | INCREMENTAL_INDEX | Upserting {len(valid_updates)} updated items from delta commits",
            commit_sha=head_sha,
        )
        merged_by_key = {k.title.lower(): k for k in result.knowledge_items}
        for item in valid_updates:
            merged_by_key[item.title.lower()] = item
        result.knowledge_items = list(merged_by_key.values())
        result.inspected_files = sorted(set(result.inspected_files or []) | allowed_paths)

        context_res = api.http.get(f"{api.base}/api/ingest/jira/context/{project_id}", timeout=HTTP_TIMEOUT)
        result.jira_context = api._check(context_res).json()

        pdf, deck = _export_reports(result, owner, name)

        delta_wrapper = type("DeltaResult", (), {"knowledge_items": valid_updates})()
        api.knowledge(project_id, repo_id, to_ingest_items(delta_wrapper, owner, name))
        api.report(repo_id, result.model_dump(mode="json"))
        api.report_file(repo_id, "pdf", pdf)
        api.report_file(repo_id, "pptx", deck)

    _emit_telemetry(
        api, repo_id, 90, "Drift & Freshness",
        f"Advancing drift baseline from {checkpoint_sha[:7]} to {head_sha[:7]}...",
        f"STATUS: 90 | DRIFT_UPDATED | Checkpoint advanced {checkpoint_sha[:7]} -> {head_sha[:7]} ({len(valid_updates)} items updated)",
        commit_sha=head_sha,
    )
    total_items = max(existing_count, len(result.knowledge_items))
    api.set_status(
        repo_id,
        "SYNCED",
        f"Incremental sync complete ({len(fetched_files)} changed files checked at {head_sha[:7]})",
        progress=100,
        stage="Finalization",
        log_line=f"STATUS: 100 | INCREMENTAL_DONE | Synced delta changes at commit {head_sha[:7]}",
        commit_sha=head_sha,
        items_extracted=total_items,
    )
    return True


def run_pipeline(repo: dict, token: str):
    """Runs the existing extraction pipeline. Returns (result, file_tree)."""
    from app.github.auth import check_repo_access, fetch_file_content, fetch_head_commit, fetch_repo_tree
    from app.mcp.agent import emit_agent_progress, run_autonomous_extraction
    from app.mcp.service import GitHubMCPClientService

    owner, name = repo["owner"], repo["name"]
    log_id = f"repo-{repo['repositoryId']}"

    emit_agent_progress(24, "GitHub Connection", f"Fetching file tree for {owner}/{name}...",
                        f"STATUS: 24 | GITHUB_TREE | Reading repository tree for {owner}/{name}")
    tree = fetch_repo_tree(token, owner, name)
    if not tree:
        ok, reason = check_repo_access(token, owner, name)
        if not ok:
            raise RuntimeError(reason)

    head_sha: Optional[str] = None
    try:
        head_info = fetch_head_commit(token, owner, name)
        if isinstance(head_info, dict) and isinstance(head_info.get("sha"), str):
            head_sha = head_info["sha"]
    except Exception as exc:
        log.debug("Could not prefetch HEAD SHA during run_pipeline for %s/%s: %s", owner, name, exc)

    emit_agent_progress(30, "GitHub Connection", f"Loaded {len(tree)} repository paths; starting AI agent...",
                        f"STATUS: 30 | GITHUB_READY | Loaded {len(tree)} entries" + (f" (HEAD {head_sha[:7]})" if head_sha else ""))

    llm = _get_extraction_client()

    def read_source(path):
        return fetch_file_content(token, owner, name, path, ref=head_sha)

    async def go():
        if token is None:
            from app.mcp.public_session import PublicRepositorySession
            session = PublicRepositorySession(owner, name)
            await asyncio.to_thread(session.verify_public)
            return await run_autonomous_extraction(
                owner, name, llm, session, file_tree=tree, project_id=log_id, read_source=read_source)
        service = GitHubMCPClientService(access_token=token)
        async with service.connect() as session:
            return await run_autonomous_extraction(
                owner, name, llm, session, file_tree=tree, project_id=log_id, read_source=read_source)

    result, tools = asyncio.run(go())
    if not result or not result.knowledge_items:
        raise RuntimeError("AI returned no knowledge findings from the inspected source.")
    log.info("Agent finished (%d tool calls, %d knowledge items)", len(tools), len(result.knowledge_items))

    emit_agent_progress(67, "Knowledge Extraction", "Verification agent auditing claims and grounding...",
                        f"STATUS: 67 | VERIFICATION | Auditing {len(result.knowledge_items)} knowledge items against repository files")
    from app.core.verification_agent import VerificationAgent
    result.verification_report = VerificationAgent().audit_extraction(
        result, file_tree=tree, owner=owner, repo=name, project_id=log_id)
    if result.verification_report.verdict in ("AUDIT_FAILED", "REJECTED"):
        raise RuntimeError("Verification did not pass: " + result.verification_report.verdict)
    if head_sha:
        try:
            setattr(result, "_head_commit_sha", head_sha)
        except Exception:
            pass
    return result, tree


def process(api: PrismApi, repo: dict, *, already_claimed: bool = False) -> None:
    repo_id, project_id = repo["repositoryId"], repo["projectId"]
    owner, name = repo["owner"], repo["name"]
    label = f"{owner}/{name}"
    log.info("Claiming %s (repository %s, project %s)", label, repo_id, project_id)
    try:
        if not already_claimed:
            api.set_status(repo_id, "SYNCING")
        # Access mode is selected before authentication, never after an auth failure.
        if repo.get("githubInstallationId"):
            token = api.github_token(repo_id)
            log.info("Using authorized workspace installation for %s", label)
            _emit_telemetry(api, repo_id, 20, "GitHub Connection",
                            f"Authorized workspace GitHub App installation for {label}",
                            f"STATUS: 20 | GITHUB_AUTH | Obtained installation token for {label}")
        else:
            from app.mcp.public_session import PublicRepositorySession
            PublicRepositorySession(owner, name).verify_public()
            token = None
            log.info("Using confirmed public access for %s", label)
            _emit_telemetry(api, repo_id, 20, "GitHub Connection",
                            f"Confirmed public GitHub access for {label}",
                            f"STATUS: 20 | GITHUB_AUTH | Verified public repository {label}")

        checkpoint_sha = repo.get("lastSyncedCommitSha")
        has_report = bool(repo.get("hasReport"))
        existing_count = int(repo.get("existingKnowledgeCount") or 0)
        if isinstance(checkpoint_sha, str) and checkpoint_sha.strip() and has_report and existing_count > 0:
            if _try_incremental_sync(api, repo, token, checkpoint_sha.strip()):
                log.info("Done (incremental): %s", label)
                return

        from app.mcp.agent import _progress_reporter
        token_ctx = _progress_reporter.set(
            lambda pct, stage, msg, log_line=None: _emit_telemetry(api, repo_id, pct, stage, msg, log_line)
        )
        try:
            result, _tree = run_pipeline(repo, token)
        finally:
            _progress_reporter.reset(token_ctx)

        _emit_telemetry(api, repo_id, 70, "Vector Indexing",
                        "Rendering architecture reports and slides...",
                        f"STATUS: 70 | RENDER_EXPORTS | Generating PDF report and PPTX deck for {label}")
        context = api.http.get(f"{api.base}/api/ingest/jira/context/{project_id}", timeout=HTTP_TIMEOUT)
        result.jira_context = api._check(context).json()

        # Validate both exports before replacing any published content.
        pdf, deck = _export_reports(result, owner, name)
        items = to_ingest_items(result, owner, name)
        api.knowledge(project_id, repo_id, items)
        _emit_telemetry(api, repo_id, 84, "Vector Indexing",
                        f"Saved {len(items)} knowledge items and vector embeddings",
                        f"STATUS: 84 | VECTORS_READY | Stored {len(items)} items and uploaded reports")
        api.report(repo_id, result.model_dump(mode="json"))
        api.report_file(repo_id, "pdf", pdf)
        api.report_file(repo_id, "pptx", deck)

        raw_sha = getattr(result, "_head_commit_sha", None)
        head_sha = raw_sha.strip() if isinstance(raw_sha, str) and raw_sha.strip() else None
        raw_vr = getattr(result, "verification_report", None)
        raw_trust = getattr(raw_vr, "overall_trust_score", None) if raw_vr is not None else None
        trust_score = float(raw_trust) if isinstance(raw_trust, (int, float)) else None

        _emit_telemetry(api, repo_id, 92, "Drift & Freshness",
                        "Recording baseline commit checkpoint and drift metadata...",
                        f"STATUS: 92 | DRIFT_BASELINE | Recording commit baseline for {label}",
                        commit_sha=head_sha)
        if head_sha or trust_score is not None:
            api.set_status(
                repo_id,
                "SYNCED",
                "Knowledge extraction and vector indexing complete",
                progress=100,
                stage="Finalization",
                commit_sha=head_sha,
                items_extracted=len(items),
                trust_score=trust_score,
            )
        else:
            api.set_status(repo_id, "SYNCED")
        log.info("Done: %s", label)
    except IngestResourceGone as e:
        log.warning('Cancelled obsolete extraction target (repository %s, project %s): %s', repo_id, project_id, e)
    except Exception as e:
        curr = e
        while hasattr(curr, "exceptions") and getattr(curr, "exceptions"):
            curr = curr.exceptions[0]
        from app.core.llm_client import provider_failure_message
        from app.github.auth import GitHubRateLimitError
        if isinstance(curr, GitHubRateLimitError):
            err_msg = "GitHub rate limit reached while reading the repository. Retry after quota resets."
        else:
            err_msg = provider_failure_message(curr) or str(curr)
        log.error("Extraction failed for %s: %s", label, err_msg)
        log.debug(traceback.format_exc())
        try:
            api.set_status(repo_id, "FAILED", err_msg)
        except Exception as e2:
            log.error("Could not report the failure: %s", e2)


def refresh_jira_reports(api):
    import json
    import base64
    from app.core.models import AgentExtractionResult
    response = api.http.post(f"{api.base}/api/ingest/jira/reports/claim", timeout=HTTP_TIMEOUT)
    for job in api._check(response).json():
        try:
            result = AgentExtractionResult.model_validate_json(job['report'])
            result.jira_context = job['issues']
            pdf, deck = _export_reports(result, job['repo_owner'], job['repo_name'])
            body = dict(id=job['id'], generatedAt=job['base_version'], report=result.model_dump(mode='json'),
                        pdf=base64.b64encode(pdf).decode(), pptx=base64.b64encode(deck).decode())
        except Exception as exc:
            log.error('Jira report refresh failed: %s', exc)
            body = dict(id=job['id'], generatedAt=job['base_version'], error=str(exc))
        saved = api.http.post(f"{api.base}/api/ingest/jira/reports/complete", json=body, timeout=300)
        api._check(saved)


def _run_extraction_lane(api, repo, client):
    context = _extraction_client.set(client)
    try:
        process(api, repo, already_claimed=True)
    finally:
        _extraction_client.reset(context)


def _fill_extraction_lanes(api, executor, lanes, active):
    for lane, (lane_api, client) in enumerate(lanes):
        future = active.get(lane)
        if future is not None:
            if not future.done():
                continue
            del active[lane]
            try:
                future.result()
            except Exception:
                log.exception("Extraction lane %s stopped unexpectedly", lane + 1)
        repo = api.claim_repository()
        if repo is not None:
            active[lane] = executor.submit(_run_extraction_lane, lane_api, repo, client)


def _parallel_extraction_clients():
    from app.core.llm_client import LLMClient, get_report_agent_client, get_verification_agent_client

    primary = get_report_agent_client()
    extra_keys = [
        os.getenv(f"PRISM_EXTRACTION_API_KEY_{slot}", "").strip()
        for slot in range(2, 6)
    ]
    if any(extra_keys):
        keys = [primary.api_key, *(key for key in extra_keys if key)]
        if len(keys) != len(set(keys)):
            raise ValueError("Each extraction slot requires a distinct credential")
        clients = [primary, *(
            LLMClient(provider=primary.provider, api_key=key, model=primary.model)
            for key in keys[1:]
        )]
    else:
        clients = [primary, get_verification_agent_client()]
    if any(client.client is None for client in clients):
        raise ValueError("Tool-capable clients are required")
    return clients


def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
    if not SERVICE_KEY:
        print("INGEST_SERVICE_KEY is not set. Use the same value as the backend's .env.", file=sys.stderr)
        return 1
    api = PrismApi(API_URL, SERVICE_KEY)
    lanes = []
    if os.getenv("PRISM_PARALLEL_EXTRACTION", "").strip().lower() == "true":
        try:
            clients = _parallel_extraction_clients()
        except Exception:
            log.error("Parallel extraction requires valid tool-capable client configurations.")
            return 1
        lanes = [(PrismApi(API_URL, SERVICE_KEY), client) for client in clients]
        log.info("Parallel extraction enabled with %s slots", len(lanes))
    root = Path(__file__).resolve().parent
    revision = hashlib.sha256()
    for relative in ['prism_bridge.py', 'app/mcp/agent.py', 'app/mcp/report_output.py',
                       'app/prompts/agent_prompts.py', 'app/core/models.py',
                       'app/core/verification_agent.py', 'app/core/llm_client.py', 'app/mcp/render_contract.py',
                       'app/prompts/report_authoring.md', 'app/utils/exporter.py',
                       'app/utils/pptx_exporter.py', 'app/utils/publication_contract.py']:
        revision.update((root / relative).read_bytes())
    log.info('Worker code: %s | revision %s | Python %s',
             Path(__file__).resolve(), revision.hexdigest()[:12], sys.executable)
    log.info("PRISM bridge started. Backend: %s, polling every %ss", API_URL, POLL_SECONDS)

    # A previous run that was killed mid-extraction leaves repositories stuck in SYNCING.
    try:
        for r in api.repositories("SYNCING"):
            api.set_status(r["repositoryId"], "FAILED", "Interrupted when the extractor restarted. Press Sync now to retry.")
    except Exception as e:
        log.warning("Could not check for interrupted work: %s", e)

    active = {}
    with ThreadPoolExecutor(max_workers=max(1, len(lanes))) as executor:
        while True:
            try:
                if lanes:
                    _fill_extraction_lanes(api, executor, lanes, active)
                else:
                    while (repo := api.claim_repository()) is not None:
                        process(api, repo, already_claimed=True)
                refresh_jira_reports(api)
            except requests.RequestException as e:
                log.warning("Backend not reachable (%s). Retrying...", e)
            except Exception as e:
                log.error("Unexpected error: %s", e)
            time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("Stopped.")
