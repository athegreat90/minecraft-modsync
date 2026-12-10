import pathlib
import tempfile
import unittest

import distributed


class DistributionZipTests(unittest.TestCase):
    def test_client_zip_is_never_the_tui_zip_whatever_the_listing_order(self):
        version = "v0.15.2-dev.20261209223510.d81c1257b96f736bae42a0d4f2b6c2ce2f3c9a11"
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            for name in (f"modsync-client-tui-{version}.zip", f"modsync-client-{version}.zip", f"modsync-agent-{version}.zip"):
                (root / name).write_bytes(b"zip")
            self.assertEqual(distributed.find_distribution_zip(root, "client").name, f"modsync-client-{version}.zip")
            self.assertEqual(distributed.find_distribution_zip(root, "agent").name, f"modsync-agent-{version}.zip")

    def test_a_missing_distribution_is_none(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / "modsync-client-tui-v0.1.0.zip").write_bytes(b"zip")
            self.assertIsNone(distributed.find_distribution_zip(root, "client"))


if __name__ == "__main__":
    unittest.main()
