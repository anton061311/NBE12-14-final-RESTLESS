"""실행기가 받는 시나리오를 Prometheus 수집기도 모두 받는지 확인한다(#616 queue 누락 재발 방지)."""
import os
import re
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(os.environ.get('TICKETING_SCENARIO_ROOT', Path(__file__).resolve().parents[4]))
RUNNER = ROOT / 'perf/scenarios/run-ticketing.sh'
COLLECTOR = ROOT / 'perf/scenarios/ticketing/collect-prometheus-csv.py'


def runner_scenarios():
    text = RUNNER.read_text(encoding='utf-8')
    match = re.search(r'case "\$scenario" in ([a-z|-]+)\)', text)
    if not match:
        raise AssertionError('run-ticketing.sh에서 시나리오 목록을 찾지 못했습니다.')
    return match.group(1).split('|')


class CollectorScenarioTest(unittest.TestCase):
    def test_collector_accepts_every_runner_scenario(self):
        env = {k: v for k, v in os.environ.items() if k not in ('MANAGEMENT_URL', 'PERF_ALLOWED_APP_HOSTS')}
        for scenario in runner_scenarios():
            with self.subTest(scenario=scenario):
                # 관리 주소가 없으면 시나리오 검사를 통과한 뒤 다음 검사에서 멈춘다.
                result = subprocess.run([sys.executable, str(COLLECTOR), scenario], env=env,
                                        capture_output=True, text=True, timeout=10)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn('사용법', result.stderr)
                self.assertIn('MANAGEMENT_URL', result.stderr)


if __name__ == '__main__':
    unittest.main()
