import itertools
import threading
import requests
import re
import os

import time
import jwt

_token_cursor = itertools.count()
_token_lock = threading.Lock()
_branch_cache: dict[tuple[bool, str, str], tuple[str, float]] = {}

def get_github_app_jwt(app_id: str, private_key_path: str) -> str:
    with open(private_key_path, 'r') as f:
        private_key = f.read()

    payload = {
        'iat': int(time.time()),
        'exp': int(time.time()) + (10 * 60),
        'iss': app_id
    }
    return jwt.encode(payload, private_key, algorithm='RS256')

def get_installation_access_token(app_id: str, private_key_path: str, installation_id: str) -> str:
    jwt_token = get_github_app_jwt(app_id, private_key_path)
    
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {jwt_token}",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    
    url = f"https://api.github.com/app/installations/{installation_id}/access_tokens"
    response = requests.post(url, headers=headers)
    if response.status_code == 201:
        return response.json()["token"]
    else:
        raise Exception(f"Failed to get installation token: {response.status_code} - {response.text}")

def fetch_installation_repos(installation_token: str):
    url = "https://api.github.com/installation/repositories"
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {installation_token}",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    params = {"per_page": 100}
    response = requests.get(url, headers=headers, params=params, timeout=30)
    response.raise_for_status()
    return response.json()["repositories"]


def parse_repo_url(url: str):
    m = re.search(r"github\.com[:/]([^/]+)/([^/]+?)(?:\.git)?/?$", url.strip())
    if not m:
        raise ValueError("Invalid URL. Use https://github.com/owner/repository")
    return m.group(1), m.group(2)

class GitHubRateLimitError(RuntimeError):
    """GitHub denied the request because the API quota was exhausted."""


def raise_for_github_status(response):
    if response.status_code in (403, 429) and (
        response.status_code == 429 or response.headers.get('X-RateLimit-Remaining') == '0'
        or response.headers.get('Retry-After') or 'rate limit' in response.text.lower()
    ):
        raise GitHubRateLimitError('GitHub API rate limit reached. Configure a public-only GITHUB_TOKEN or connect the PRISM GitHub App, then retry when the limit resets.')
    response.raise_for_status()


def public_token_pool(token: str | None = None) -> list[str | None]:
    """Return explicit installation token or deduplicated GITHUB_TOKENS/GITHUB_TOKEN pool."""
    if token and token.strip() and token.strip() != "__NONE__":
        return [token.strip()]
    pool: list[str] = []
    for raw in os.getenv("GITHUB_TOKENS", "").split(","):
        cleaned = raw.strip()
        if cleaned and cleaned not in pool:
            pool.append(cleaned)
    single = os.getenv("GITHUB_TOKEN", "").strip()
    if single and single not in pool:
        pool.append(single)
    return pool if pool else [None]


def _github_headers(token: str | None = None) -> dict[str, str]:
    headers = {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
    credential = token
    if credential is None:
        pool = public_token_pool(None)
        credential = pool[0]
    if credential:
        headers["Authorization"] = f"Bearer {credential}"
    return headers


def _is_rate_limit_response(response) -> bool:
    return response.status_code in (403, 429) and (
        response.status_code == 429
        or response.headers.get("X-RateLimit-Remaining") == "0"
        or response.headers.get("Retry-After")
        or "rate limit" in response.text.lower()
    )


def github_get(url: str, *, token: str | None = None, params=None, timeout: int = 30):
    """Issue a GitHub GET request, rotating across GITHUB_TOKENS if a pool token is rate-limited."""
    pool = public_token_pool(token)
    if len(pool) > 1:
        with _token_lock:
            start = next(_token_cursor) % len(pool)
        ordered = pool[start:] + pool[:start]
    else:
        ordered = pool

    last_rate_limited = None
    for idx, cred in enumerate(ordered):
        headers = {"Accept": "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28"}
        if cred:
            headers["Authorization"] = f"Bearer {cred}"
        response = requests.get(url, headers=headers, params=params, timeout=timeout)
        if _is_rate_limit_response(response) and idx < len(ordered) - 1:
            last_rate_limited = response
            continue
        raise_for_github_status(response)
        return response
    raise_for_github_status(last_rate_limited)


def fetch_head_commit(token: str | None, owner: str, repo: str, branch: str | None = None) -> dict:
    """Resolve the default branch and latest HEAD commit SHA from GitHub without downloading the tree."""
    from urllib.parse import quote
    base = f"https://api.github.com/repos/{owner}/{repo}"
    if not branch:
        cached = _branch_cache.get((bool(token), owner.lower(), repo.lower()))
        if cached and (time.monotonic() - cached[1]) < 120.0:
            branch = cached[0]
    if not branch:
        metadata = github_get(base, token=token, timeout=30)
        details = metadata.json()
        if not token and details.get("private") is not False:
            raise RuntimeError("Repository is not confirmed public. Connect GitHub for private access.")
        branch = details["default_branch"]
        _branch_cache[(bool(token), owner.lower(), repo.lower())] = (branch, time.monotonic())
    commit_res = github_get(f"{base}/commits/{quote(branch, safe='')}", token=token, timeout=30)
    commit_data = commit_res.json()
    return {
        "sha": commit_data.get("sha"),
        "branch": branch,
        "message": (commit_data.get("commit") or {}).get("message", ""),
        "author": ((commit_data.get("commit") or {}).get("author") or {}).get("name", ""),
    }


def fetch_commit_compare(token: str | None, owner: str, repo: str, base_sha: str, head_sha: str) -> dict:
    """Fetch changed files between base_sha and head_sha via GitHub Compare API."""
    from urllib.parse import quote
    base = f"https://api.github.com/repos/{owner}/{repo}"
    response = github_get(
        f"{base}/compare/{quote(base_sha, safe='')}...{quote(head_sha, safe='')}",
        token=token,
        timeout=30,
    )
    data = response.json()
    return {
        "status": data.get("status", "unknown"),
        "ahead_by": data.get("ahead_by", 0),
        "total_commits": data.get("total_commits", 0),
        "files": data.get("files") or [],
    }


def fetch_file_content(token: str | None, owner: str, repo: str, path: str, ref: str | None = None) -> str:
    """Fetch one repository file cleanly within MAX_FILE_BYTES without spawning full repo scan."""
    import base64
    from urllib.parse import quote
    from app.core.config import MAX_FILE_BYTES
    clean_path = path.lstrip("/")
    url = f"https://api.github.com/repos/{owner}/{repo}/contents/{quote(clean_path, safe='/')}"
    params = {"ref": ref} if ref else None
    response = github_get(url, token=token, params=params, timeout=30)
    data = response.json()
    if not isinstance(data, dict) or data.get("type") != "file":
        raise ValueError(f"Path '{clean_path}' is not a regular file")
    if data.get("size", 0) > MAX_FILE_BYTES:
        raise ValueError(f"File '{clean_path}' exceeds MAX_FILE_BYTES")
    if data.get("encoding") != "base64":
        raise ValueError(f"Unsupported encoding for '{clean_path}'")
    return base64.b64decode(data["content"], validate=False).decode("utf-8", errors="replace")


def fetch_repo_tree(token: str | None, owner: str, repo: str) -> list:
    """Resolve the real default branch; propagate HTTP and parsing failures."""
    base = f"https://api.github.com/repos/{owner}/{repo}"
    metadata = github_get(base, token=token, timeout=30)
    details = metadata.json()
    if not token and details.get("private") is not False:
        raise RuntimeError("Repository is not confirmed public. Connect GitHub for private access.")
    branch = details["default_branch"]
    _branch_cache[(bool(token), owner.lower(), repo.lower())] = (branch, time.monotonic())
    from urllib.parse import quote
    response = github_get(f"{base}/git/trees/{quote(branch, safe='')}?recursive=1", token=token, timeout=30)
    data = response.json()
    if data.get("truncated"):
        raise RuntimeError("Repository tree is truncated; complete extraction cannot be verified")
    tree = data["tree"]
    if not tree:
        raise RuntimeError("Repository tree is empty")
    return tree


def check_repo_access(token: str, owner: str, repo: str) -> tuple[bool, str]:
    """Checks whether the target repository is accessible, public, or private."""
    url = f"https://api.github.com/repos/{owner}/{repo}"
    headers = {
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if token and token.strip() and token.strip() != "__NONE__":
        headers["Authorization"] = f"Bearer {token.strip()}"
    try:
        r = requests.get(url, headers=headers)
        if r.status_code == 200:
            data = r.json()
            is_private = data.get("private", False)
            return True, f"Repository accessible ({'private' if is_private else 'public'})."
        elif r.status_code == 404:
            return False, "Repository not found or access denied. If this is a private repository, please authorize access via 'Connect GitHub'."
        elif r.status_code in (401, 403):
            return False, "Access forbidden or rate limited. Please authorize access via 'Connect GitHub'."
        return False, f"GitHub API returned HTTP {r.status_code}."
    except Exception as e:
        return False, f"Could not reach GitHub API: {str(e)}"
