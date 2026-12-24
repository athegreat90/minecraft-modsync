"""CLI-02: the player section of docs/USAGE.md installs the client from a release asset.

The guide is only read, never executed.
"""

import pathlib
import re
import unittest

USAGE = pathlib.Path(__file__).resolve().parents[2] / "docs" / "USAGE.md"
# /releases itself: releases/latest does not resolve while every release is a prerelease.
RELEASES_PAGE = r"https://github\.com/athegreat90/minecraft-modsync/releases(?![\w/-])"
FENCE = re.compile(r"^[ \t]*```(\w*)[^\n]*\n(.*?)^[ \t]*```[ \t]*$", re.MULTILINE | re.DOTALL)


class ClientInstallationTests(unittest.TestCase):
    def setUp(self):
        text = USAGE.read_text(encoding="utf-8")
        section = re.search(r"^## 5\. Player.*?(?=^## 6\. )", text, re.MULTILINE | re.DOTALL)
        self.assertIsNotNone(section, "player section (## 5.) not found")
        self.player = section.group()
        # (offset in the section, commands) of each shell block, with comment lines blanked.
        self.blocks = [
            (match.start(2), re.sub(r"(?m)^[ \t]*#.*$", lambda c: " " * len(c.group()), match.group(2)))
            for match in FENCE.finditer(self.player)
            if match.group(1) in ("bash", "sh", "zsh")
        ]

    def command(self, pattern, after=0):
        """Offset of the first shell command matching pattern at or after the given offset."""
        for start, body in self.blocks:
            match = re.compile(pattern).search(body, max(after - start, 0))
            if match:
                return start + match.start()
        self.fail(f"no shell command matching {pattern!r} after offset {after} of the player section")

    def extraction_block(self):
        unzip = self.command(r"\bunzip\b")
        start, body = next((s, b) for s, b in self.blocks if s <= unzip < s + len(b))
        return start, body, body[: unzip - start]

    def test_release_download_comes_first(self):
        link = re.search(RELEASES_PAGE, self.player)
        self.assertIsNotNone(link, "player section does not link the releases page")
        unzip = self.command(r"\bunzip\b")
        self.assertLess(link.start(), unzip)
        self.assertIn("modsync-client-", self.player[:unzip])
        self.assertIn("SHA256SUMS", self.player[:unzip])
        self.assertNotRegex(self.player[:unzip], r"git clone|gradlew")

    def test_checksum_gates_extraction(self):
        _, body, before_unzip = self.extraction_block()
        self.assertIn("SHA256SUMS", before_unzip)
        self.assertRegex(before_unzip, r"\bsha256sum\b")
        # A failed check must stop the block: errexit, or extraction conditional on success.
        errexit = re.search(r"\bset -\w*e", before_unzip)
        conditional = re.search(r"\bsha256sum\b[\s\S]*(&&|\bthen\b)", before_unzip)
        self.assertTrue(errexit or conditional, "extraction does not depend on the checksum")
        self.assertNotRegex(body, r"\|\|\s*(true\b|:)|--ignore-missing|\bset \+e")

    def test_extracted_launcher_reaches_the_server_with_a_pinned_identity(self):
        position = self.command(r"\bunzip\b")
        for pattern in (
            r"(?:\bmodsync\s*\(\)|\bfunction modsync\b)[\s\S]*?bin/modsync-client",
            r"\bmodsync setup\b[^\n]*--trust-server-id",
            r"\bmodsync login\b",
            r"\bmodsync connection test\b",
            r"\bmodsync servers list\b",
        ):
            position = self.command(pattern, position)

    def test_source_build_remains_as_a_later_alternative(self):
        listed = self.command(r"\bmodsync servers list\b", self.command(r"\bunzip\b"))
        clone = self.command(r"\bgit clone\b", listed)
        self.command(r"gradlew\b[^\n]*:modsync-client:installDist", clone)

    def test_trust_checks_are_never_skipped(self):
        for _, body in self.blocks:
            self.assertNotRegex(body, r"--insecure\b|--no-check-certificate\b|\bcurl\b[^\n]*\s-[a-zA-Z]*k")


if __name__ == "__main__":
    unittest.main()
