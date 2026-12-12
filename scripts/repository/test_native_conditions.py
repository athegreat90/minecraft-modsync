"""A `@Conditional` in the server is frozen by Spring AOT while the native image is built, so it must not exist."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class NativeConditionsTest(unittest.TestCase):
    def test_no_server_code_decides_a_bean_at_build_time(self):
        offenders = [
            f"{path.relative_to(ROOT)}: {match}"
            for path in (ROOT / "modsync-server/src/main").rglob("*.kt")
            for match in re.findall(r"@(?:Conditional\w*|Profile)\b", path.read_text(encoding="utf-8"))
        ]
        self.assertEqual(offenders, [], "Spring AOT evaluates these when the native image is built, on a machine without the runtime configuration")


if __name__ == "__main__":
    unittest.main()
