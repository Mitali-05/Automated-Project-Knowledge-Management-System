import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import Mock, patch

import prism_bridge as bridge


class ParallelExtractionTest(unittest.TestCase):
    def test_busy_lanes_use_separate_clients_and_leave_next_job_queued(self):
        api = Mock()
        api.claim_repository.side_effect = [{"repositoryId": index} for index in range(1, 6)]
        clients = [object() for _ in range(5)]
        lanes = [(Mock(), client) for client in clients]
        started = [threading.Event() for _ in clients]
        release = threading.Event()
        observed = {}
        active = {}

        def process(lane_api, repo, *, already_claimed):
            lane = repo["repositoryId"] - 1
            observed[lane] = (lane_api, bridge._get_extraction_client(), already_claimed)
            started[lane].set()
            release.wait(timeout=5)

        with patch.object(bridge, "process", side_effect=process), ThreadPoolExecutor(5) as executor:
            try:
                bridge._fill_extraction_lanes(api, executor, lanes, active)
                self.assertTrue(all(event.wait(timeout=3) for event in started))
                bridge._fill_extraction_lanes(api, executor, lanes, active)
                self.assertEqual(api.claim_repository.call_count, 5)
                self.assertEqual(observed, {
                    lane: (lane_api, client, True)
                    for lane, (lane_api, client) in enumerate(lanes)
                })
            finally:
                release.set()
