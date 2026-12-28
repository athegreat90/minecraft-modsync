import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import native_inputs


class NativeInputsTest(unittest.TestCase):
    def test_identity_is_stable_and_sixteen_hex_characters(self):
        value = native_inputs.identity("100644 blob abc\tmodsync-server/a.kt\n", "25.0.4")
        self.assertRegex(value, r"^[0-9a-f]{16}$")
        self.assertEqual(value, native_inputs.identity("100644 blob abc\tmodsync-server/a.kt\n", "25.0.4"))

    def test_a_changed_file_or_graalvm_changes_the_identity(self):
        base = native_inputs.identity("100644 blob abc\tmodsync-server/a.kt\n", "25.0.4")
        self.assertNotEqual(base, native_inputs.identity("100644 blob abd\tmodsync-server/a.kt\n", "25.0.4"))
        self.assertNotEqual(base, native_inputs.identity("100644 blob abc\tmodsync-server/a.kt\n", "25.0.5"))

    def test_the_agent_client_and_tui_are_excluded_and_the_server_and_front_end_are_included(self):
        for excluded in ("modsync-agent/src/A.kt", "modsync-client/build.gradle.kts", "modsync-client-tui/src/B.kt", "README.md", "docs/USAGE.md"):
            self.assertFalse(native_inputs.selected(excluded), excluded)
        for included in ("modsync-server/src/A.kt", "modsync-protocol/src/B.kt", "frontend/src/app/a.ts", "gradle/verification-metadata.xml",
                         "build.gradle.kts", "docker/server/Dockerfile.native", ".github/workflows/native-server.yaml", ".github/workflows/qualification-safe-native.yaml"):
            self.assertTrue(native_inputs.selected(included), included)


if __name__ == "__main__":
    unittest.main()
