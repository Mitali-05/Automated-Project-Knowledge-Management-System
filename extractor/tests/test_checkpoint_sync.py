import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prism_bridge as bridge
from app.core.llm_client import LLMClient, call_sync_with_retry


from report_fixture import report_fixture


class CheckpointSyncAndRetryTests(unittest.TestCase):
    def test_checkpoint_match_skips_full_repo_fetch_and_llm(self):
        api = Mock()
        api.github_token.return_value = "inst-token"
        repo = {
            "repositoryId": 10,
            "projectId": 22,
            "owner": "utkarsh",
            "name": "buy-me-a-coffee",
            "githubInstallationId": "99",
            "lastSyncedCommitSha": "abc1234567890",
            "existingKnowledgeCount": 5,
            "hasReport": True,
        }
        with patch("app.github.auth.fetch_head_commit", return_value={"sha": "abc1234567890"}), \
                patch("app.github.auth.fetch_repo_tree") as tree_fetch, \
                patch.object(bridge, "run_pipeline") as full_pipeline:
            bridge.process(api, repo)

        tree_fetch.assert_not_called()
        full_pipeline.assert_not_called()
        synced_calls = [c for c in api.set_status.call_args_list if len(c.args) >= 2 and c.args[1] == "SYNCED"]
        self.assertEqual(len(synced_calls), 1)
        self.assertEqual(synced_calls[0].kwargs.get("commit_sha"), "abc1234567890")
        self.assertEqual(synced_calls[0].kwargs.get("items_extracted"), 5)

    def test_checkpoint_delta_fetches_only_changed_files_without_full_tree(self):
        api = Mock()
        api.github_token.return_value = "inst-token"
        api._check.return_value.json.return_value = []
        saved_report = report_fixture().model_dump(mode="json")
        api.context.return_value = {
            "repositoryId": 10,
            "projectId": 22,
            "report": saved_report,
            "existingKnowledge": [{"title": "Literal markup & paths", "type": "Configuration", "evidencePaths": ["app/main.py"]}],
        }
        repo = {
            "repositoryId": 10,
            "projectId": 22,
            "owner": "utkarsh",
            "name": "buy-me-a-coffee",
            "githubInstallationId": "99",
            "lastSyncedCommitSha": "sha1111",
            "existingKnowledgeCount": 1,
            "hasReport": True,
        }
        compare_payload = {
            "status": "ahead",
            "ahead_by": 1,
            "files": [{"filename": "app/new_payment.py", "status": "added", "patch": "+def pay(): pass"}],
        }
        delta_llm = {
            "updated_items": [{
                "title": "Payment Flow",
                "knowledge_type": "IMPLEMENTATION_DETAIL",
                "summary": "Processes tip payments.",
                "details": "Added pay() handler in app/new_payment.py.",
                "module": "payments",
                "business_impact": "Enables creator payouts",
                "confidence": 0.92,
                "evidence_ids": ["app/new_payment.py"],
            }],
            "change_summary": "Added payment handler",
        }
        mock_exporter = SimpleNamespace(generate_pdf_report=Mock(return_value=b"%PDF"))
        mock_slides = SimpleNamespace(generate_pptx_deck=Mock(return_value=b"PPTX"))

        with patch("app.github.auth.fetch_head_commit", return_value={"sha": "sha2222"}), \
                patch("app.github.auth.fetch_commit_compare", return_value=compare_payload), \
                patch("app.github.auth.fetch_file_content", return_value="def pay(): pass") as fetch_one, \
                patch("app.github.auth.fetch_repo_tree") as tree_fetch, \
                patch.object(bridge, "_synthesize_incremental_knowledge", return_value=delta_llm), \
                patch.object(bridge, "run_pipeline") as full_pipeline, \
                patch.dict(sys.modules, {"app.utils.exporter": mock_exporter, "app.utils.pptx_exporter": mock_slides}):
            bridge.process(api, repo)

        tree_fetch.assert_not_called()
        full_pipeline.assert_not_called()
        fetch_one.assert_called_once_with("inst-token", "utkarsh", "buy-me-a-coffee", "app/new_payment.py", ref="sha2222")
        api.knowledge.assert_called_once()
        api.report.assert_called_once()
        synced_calls = [c for c in api.set_status.call_args_list if len(c.args) >= 2 and c.args[1] == "SYNCED"]
        self.assertEqual(len(synced_calls), 1)
        self.assertEqual(synced_calls[0].kwargs.get("commit_sha"), "sha2222")

    def test_transient_503_retries_before_succeeding_in_llm_client(self):
        client = object.__new__(LLMClient)
        client.provider = "gemini"
        client.model = "gemini-test"
        client.client = Mock()
        client.client.chat.completions.create.side_effect = [
            RuntimeError("Error code: 503 - UNAVAILABLE"),
            SimpleNamespace(choices=[SimpleNamespace(message=SimpleNamespace(content='{"ok": true}'))]),
        ]
        with patch("app.core.llm_client.time.sleep") as sleep_mock:
            out = client.extract_json("sys", "usr")
        self.assertEqual(out, {"ok": True})
        self.assertEqual(client.client.chat.completions.create.call_count, 2)
        sleep_mock.assert_called_once()

    def test_inspection_deficits_scales_up_coverage_for_larger_repositories(self):
        from app.mcp.inspection_contract import inspection_deficits
        tree = [{"path": "package.json"}] + [{"path": f"src/mod_{i}.ts"} for i in range(16)]
        partial = {"package.json", "src/mod_0.ts", "src/mod_1.ts", "src/mod_2.ts"}
        self.assertTrue(inspection_deficits(tree, partial))
        covered = {"package.json"} | {f"src/mod_{i}.ts" for i in range(8)}
        self.assertFalse(inspection_deficits(tree, covered))

    def test_github_token_pool_rotates_on_rate_limit(self):
        import os
        import requests
        from app.github import auth as gh_auth

        limited = requests.Response()
        limited.status_code = 403
        limited.headers["X-RateLimit-Remaining"] = "0"
        limited._content = b'{"message":"API rate limit exceeded"}'

        ok = Mock(status_code=200)
        ok.json.return_value = {"sha": "head999", "commit": {"message": "m", "author": {"name": "a"}}}

        gh_auth._branch_cache.clear()
        with patch.dict(os.environ, {"GITHUB_TOKENS": "tok_a, tok_b"}, clear=False), \
                patch("app.github.auth.requests.get", side_effect=[limited, ok]) as get:
            res = gh_auth.github_get("https://api.github.com/repos/u/r")
        self.assertEqual(res, ok)
        self.assertEqual(get.call_count, 2)

    def test_public_session_caches_verify_public_for_consecutive_reads(self):
        import asyncio
        from app.mcp.public_session import PublicRepositorySession

        session = PublicRepositorySession("qa", "repo")
        payloads = [
            {"type": "file", "size": 5, "encoding": "base64", "content": "aGVsbG8="},
            {"type": "file", "size": 5, "encoding": "base64", "content": "d29ybGQ="},
        ]
        with patch.object(session, "verify_public") as verify, \
                patch.object(session, "_get", side_effect=payloads):
            asyncio.run(session.call_tool("get_file_contents", {"path": "a.py"}))
            asyncio.run(session.call_tool("get_file_contents", {"path": "b.py"}))
        verify.assert_called_once()


if __name__ == "__main__":
    unittest.main()
