import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import baseline


class SummarizeTest(unittest.TestCase):
    def test_empty_sample_reports_only_its_size(self):
        self.assertEqual(baseline.summarize([]), {"samples": 0})

    def test_small_sample_has_no_p90_or_p95(self):
        out = baseline.summarize([5, 1, 3])
        self.assertEqual((out["min"], out["max"], out["total"], out["p50"]), (1, 5, 9, 3))
        self.assertNotIn("p90", out)
        self.assertNotIn("p95", out)

    def test_percentiles_use_nearest_rank_once_the_sample_supports_them(self):
        out = baseline.summarize(list(range(1, 21)))
        self.assertEqual((out["p50"], out["p90"], out["p95"]), (10, 18, 19))

    def test_seconds_between_github_timestamps(self):
        self.assertEqual(baseline.seconds("2026-12-12T10:00:00Z", "2026-12-12T10:06:10Z"), 370)


if __name__ == "__main__":
    unittest.main()
