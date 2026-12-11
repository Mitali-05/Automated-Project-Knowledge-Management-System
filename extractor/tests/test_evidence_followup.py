import asyncio
import json
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from report_fixture import report_fixture
from app.core.llm_client import LLMError
from app.mcp.agent import _chat_completion_with_retry, run_autonomous_extraction
from prism_bridge import _try_incremental_sync


def tool_message(paths):
    return SimpleNamespace(content=None, tool_calls=[SimpleNamespace(
        id=path, function=SimpleNamespace(name='get_file_contents', arguments=json.dumps({'path': path})))
        for path in paths])


class EvidenceFollowupTests(unittest.TestCase):
    def test_worker_reads_required_coverage_before_model_calls(self):
        paths = ["package.json", *[f"src/file{i:02}.ts" for i in range(16)]]
        report = report_fixture()
        report.knowledge_items[0].evidence_ids = ["src/file01.ts"]
        final = SimpleNamespace(content=report.model_dump_json(), tool_calls=None)
        create = Mock(return_value=SimpleNamespace(choices=[SimpleNamespace(message=final)]))
        llm = SimpleNamespace(model="fixture", client=SimpleNamespace(chat=SimpleNamespace(
            completions=SimpleNamespace(create=create))))
        session = SimpleNamespace(
            list_tools=AsyncMock(return_value=SimpleNamespace(tools=[])),
            call_tool=AsyncMock(),
        )

        def read_source(path):
            if path == "src/file00.ts":
                raise OSError("File is unreadable")
            return "Source read successfully"

        result, _ = asyncio.run(run_autonomous_extraction(
            "qa", "fixture", llm, session, validate_rendering=False,
            file_tree=[{"path": path} for path in paths], read_source=read_source,
        ))

        self.assertEqual(set(result.inspected_files), {"package.json", *paths[2:10]})
        self.assertIn("src/file01.ts", create.call_args.kwargs["messages"][-1]["content"])
        create.assert_called_once()
        session.call_tool.assert_not_awaited()

    def run_agent(self, read_missing):
        initially_read = ['app/main.py', 'app/service.py', 'app/model.py', 'requirements.txt']
        report = report_fixture()
        report.knowledge_items[0].evidence_ids = ['app/producer.py']
        final = SimpleNamespace(content=report.model_dump_json(), tool_calls=None)
        replies = [tool_message(initially_read), final]
        replies.extend([final] if read_missing else [final, final])
        create = Mock(side_effect=[SimpleNamespace(choices=[SimpleNamespace(message=m)]) for m in replies])
        llm = SimpleNamespace(model='test-only', client=SimpleNamespace(chat=SimpleNamespace(
            completions=SimpleNamespace(create=create))))
        reads = []

        async def read_tool(name, arguments):
            reads.append(arguments['path'])
            if arguments['path'] == 'app/producer.py' and not read_missing:
                return SimpleNamespace(isError=True, content=[SimpleNamespace(text='GitHub denied the request')])
            return SimpleNamespace(isError=False, content=[SimpleNamespace(text=json.dumps({
                'path': arguments['path'],
                'content': 'MESSAGE = "Permission Denied"\nSOURCE_MARKER = True\n'}))])

        session = SimpleNamespace(list_tools=AsyncMock(return_value=SimpleNamespace(tools=[SimpleNamespace(
            name='get_file_contents', description='Read source', input_schema={'type': 'object'})])), call_tool=read_tool)
        with patch('app.mcp.agent.asyncio.sleep', new_callable=AsyncMock):
            result = asyncio.run(run_autonomous_extraction('qa', 'fixture', llm, session, validate_rendering=False,
                file_tree=[{'path': p} for p in initially_read + ['app/producer.py']]))
        return result, reads, create

    def test_missing_cited_file_is_read_before_accepting_report(self):
        (result, tools), reads, create = self.run_agent(True)
        self.assertIn('app/producer.py', result.inspected_files)
        self.assertEqual(reads.count('app/producer.py'), 1)
        self.assertEqual(len(tools), 5)
        self.assertEqual(create.call_count, 3)
        self.assertIn('SOURCE_MARKER', create.call_args.kwargs['messages'][-1]['content'])

    def test_ignored_followups_remain_a_failure(self):
        with self.assertRaisesRegex(ValueError, 'could not inspect: app/producer.py'):
            self.run_agent(False)

    def test_daily_provider_quota_stops_without_waiting_or_masking_the_cause(self):
        create = Mock(side_effect=RuntimeError('Error code: 429 RESOURCE_EXHAUSTED daily quota'))
        llm = SimpleNamespace(client=SimpleNamespace(chat=SimpleNamespace(
            completions=SimpleNamespace(create=create))))
        with patch('app.core.llm_client.asyncio.sleep', new_callable=AsyncMock) as sleep:
            with self.assertRaisesRegex(LLMError, 'AI provider rate or usage limit'):
                asyncio.run(_chat_completion_with_retry(llm, 'fixture', 1))
        create.assert_called_once()
        sleep.assert_not_awaited()

    def test_failed_delta_read_keeps_existing_checkpoint(self):
        api = Mock()
        repo = dict(repositoryId=1, projectId=2, owner='qa', name='fixture')
        changed = {"status": "ahead", "files": [{"filename": "app/main.py"}]}
        with patch("app.github.auth.fetch_head_commit", return_value={"sha": "new"}), \
                patch("app.github.auth.fetch_commit_compare", return_value=changed), \
                patch("app.github.auth.fetch_file_content", side_effect=RuntimeError("Source unavailable")), \
                patch("prism_bridge._synthesize_incremental_knowledge") as synthesize:
            with self.assertRaisesRegex(RuntimeError, "Source unavailable"):
                _try_incremental_sync(api, repo, None, "original")
        synthesize.assert_not_called()
        api.report.assert_not_called()
        self.assertFalse(any(call.args[1] == "SYNCED" for call in api.set_status.call_args_list))


if __name__ == '__main__':
    unittest.main()
