"""Read-only agent tools for explicitly selected public repositories."""
import asyncio
import base64
import json
import os
import time
from urllib.parse import quote

import requests
from mcp.types import CallToolResult, ListToolsResult, TextContent, Tool
from app.github.auth import public_token_pool, raise_for_github_status


class PublicRepositorySession:
    VERIFY_CACHE_SECONDS = 60.0

    def __init__(self, owner: str, repo: str, fallback_token: str | None = None):
        self.owner, self.repo = owner, repo
        self._explicit_fallback = (fallback_token or "").strip() or None
        self.tokens = public_token_pool(self._explicit_fallback)
        self.token = self.tokens[0] or ""
        self.base = f"https://api.github.com/repos/{quote(owner, safe='')}/{quote(repo, safe='')}"
        self._verified_at: float | None = None

    def _get(self, path='', params=None):
        pool = [self._explicit_fallback] if self._explicit_fallback else public_token_pool(None)
        last_exc = None
        for idx, cred in enumerate(pool):
            headers = {'Accept': 'application/vnd.github+json', 'X-GitHub-Api-Version': '2022-11-28'}
            if cred:
                headers['Authorization'] = f'Bearer {cred}'
            response = requests.get(self.base + path, params=params, headers=headers, timeout=30)
            try:
                raise_for_github_status(response)
                return response.json()
            except Exception as exc:
                if idx < len(pool) - 1 and response.status_code in (403, 429):
                    last_exc = exc
                    continue
                raise
        raise last_exc

    def verify_public(self):
        try:
            metadata = self._get()
        except requests.HTTPError as exc:
            if exc.response is not None and exc.response.status_code == 404:
                raise RuntimeError(
                    'GitHub returned 404 for public repository access. The repository may be private, '
                    'renamed, missing, or the URL may be incorrect. For a private repository, connect the PRISM '
                    'GitHub App in this project\'s workspace, grant this repository access, then retry sync.'
                ) from exc
            raise
        if metadata.get('private') is not False:
            raise RuntimeError('Repository is not confirmed public. Connect GitHub for private access.')
        self._verified_at = time.monotonic()

    async def list_tools(self):
        return ListToolsResult(tools=[Tool(
            name='get_file_contents', description='Read a file or list a directory in this public repository.',
            input_schema={'type': 'object', 'properties': {
                'owner': {'type': 'string'}, 'repo': {'type': 'string'},
                'path': {'type': 'string'}, 'branch': {'type': 'string'}},
                'required': ['path'], 'additionalProperties': False})])

    async def call_tool(self, name, arguments):
        if name != 'get_file_contents':
            raise ValueError('Only get_file_contents is permitted in public mode')
        if arguments.get('owner', self.owner) != self.owner or arguments.get('repo', self.repo) != self.repo:
            raise ValueError('Tool request is outside the selected repository')
        path = arguments['path'].lstrip('/')
        if '..' in path.split('/'):
            raise ValueError('Parent path segments are not allowed')
        # Recheck visibility per session TTL so rapid file reads do not burn GitHub API quota.
        if self._verified_at is None or (time.monotonic() - self._verified_at) >= self.VERIFY_CACHE_SECONDS:
            await asyncio.to_thread(self.verify_public)
            if self._verified_at is None:
                self._verified_at = time.monotonic()
        params = {'ref': arguments['branch']} if arguments.get('branch') else None
        data = await asyncio.to_thread(self._get, '/contents/' + quote(path, safe='/'), params)
        if isinstance(data, dict) and data.get('type') == 'file':
            from app.core.config import MAX_FILE_BYTES
            if data.get('size', 0) > MAX_FILE_BYTES:
                raise ValueError('File exceeds configured MAX_FILE_BYTES')
            if data.get('encoding') != 'base64':
                raise ValueError('GitHub did not return supported file content')
            data['content'] = base64.b64decode(data['content'], validate=False).decode('utf-8')
            data['encoding'] = 'utf-8'
        return CallToolResult(content=[TextContent(type='text', text=json.dumps(data))])
