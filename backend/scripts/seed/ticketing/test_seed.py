import unittest
import subprocess
import sys
from pathlib import Path

import seed


class ExtraVenueSeedTest(unittest.TestCase):
    def test_default_seed_does_not_add_unrequested_extra_venues(self):
        sql = seed.seed_sql()
        self.assertNotIn('아담 소극장 (가상)', sql)
        self.assertIn('올림픽홀 참고 가상 공연장', sql)



class LegacyVenueSeedTest(unittest.TestCase):
    def test_legacy_seed_exits_without_running_and_points_to_replacement(self):
        script = Path(__file__).with_name("seed_venues.py")
        result = subprocess.run([sys.executable, str(script)], capture_output=True, text=True)

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("backend/scripts/seed/ticketing/seed.sh", result.stderr)

if __name__ == "__main__":
    unittest.main()
