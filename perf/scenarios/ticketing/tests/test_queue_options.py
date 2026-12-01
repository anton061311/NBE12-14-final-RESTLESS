"""도착률 queue 실행의 기본 VU·gracefulStop을 k6 inspect로 확인한다(11-30 서버 4대 측정에서 대기자가 잘린 문제)."""
import csv
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(os.environ.get('TICKETING_SCENARIO_ROOT', Path(__file__).resolve().parents[4]))


def inspect(scenario, users, extra=None):
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / 'users.csv'
        with path.open('w', newline='') as f:
            writer = csv.writer(f)
            writer.writerows([['user_id', 'access_token']] + [[str(n), f'fake-{n}'] for n in range(1, users + 1)])
        env = {'BASE_URL': 'http://127.0.0.1:1', 'MANAGEMENT_URL': 'http://127.0.0.1:1', 'PERFORMANCE_ID': '1',
               'PARTICIPANTS': str(users), 'VUS': str(users), 'ARRIVAL_RATE': '500', 'ARRIVAL_SECONDS': str(users // 500),
               'SEAT_CHECK': 'light', 'SETUP': 'csv', 'USERS_CSV': str(path), 'RUN_ID': 'inspect', **(extra or {})}
        args = ['k6', 'inspect'] + [a for k, v in env.items() for a in ('-e', f'{k}={v}')]
        result = subprocess.run(args + [str(ROOT / 'perf/scenarios/ticketing' / f'{scenario}.js')],
                                capture_output=True, text=True, timeout=30)
        out = result.stdout
        return json.loads(out[out.index('{'):])['scenarios']['ticketing']


class QueueOptionsTest(unittest.TestCase):
    def test_queue_arrival_keeps_waiting_users(self):
        s = inspect('queue', 10000)
        # 기다리는 사람마다 VU를 쥐므로 인원만큼 미리 만든다.
        self.assertEqual(s['preAllocatedVUs'], 10000)
        # 도착이 끝난 뒤 대기 상한(기본 180초)보다 1분 더 기다린다.
        self.assertEqual(s['gracefulStop'], '4m0s')

    def test_queue_grace_follows_max_wait_and_can_be_overridden(self):
        self.assertEqual(inspect('queue', 1000, {'QUEUE_MAX_WAIT_SECONDS': '240'})['gracefulStop'], '5m0s')
        self.assertEqual(inspect('queue', 1000, {'GRACEFUL_STOP': '45s', 'ARRIVAL_PRE_VUS': '300'})['gracefulStop'], '45s')

    def test_page_arrival_defaults_unchanged(self):
        s = inspect('page', 10000)
        self.assertEqual((s['preAllocatedVUs'], s['gracefulStop']), (1000, '30s'))


if __name__ == '__main__':
    unittest.main()
