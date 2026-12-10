import json
import os
import pathlib
import re
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import verify_sonar_run as vsr

SHA = "a" * 40
TREE = "b" * 40
REPO = "owner/repo"


class VerifySonarRunTests(unittest.TestCase):
    def _event(self, **overrides):
        wr = {
            "event": "pull_request",
            "conclusion": "success",
            "path": ".github/workflows/ci.yaml",
            "head_sha": SHA,
            "head_repository": {"full_name": REPO},
            "pull_requests": [{"number": 42, "head": {"sha": SHA}}],
            "html_url": "https://github.com/owner/repo/actions/runs/123",
        }
        wr.update(overrides)
        return {"workflow_run": wr}

    def _pr(self, **overrides):
        pr = {
            "number": 42,
            "state": "open",
            "draft": False,
            "author_association": "OWNER",
            "user": {"login": "owner"},
            "base": {"ref": "main"},
            "head": {"ref": "feature/x", "sha": SHA, "repo": {"full_name": REPO}},
        }
        pr.update(overrides)
        return pr

    def test_accepts_trusted_same_repo_open_pr(self):
        ok, info = vsr.evaluate_workflow_run(self._event(), REPO, "tok", api_get=lambda *_: self._pr())
        self.assertTrue(ok)
        self.assertEqual(info["pr_number"], "42")
        self.assertEqual(info["pr_head_sha"], SHA)
        self.assertEqual(info["pr_head_ref"], "feature/x")

    def test_rejects_fork_dependabot_draft_and_untrusted_author(self):
        cases = [
            ("fork workflow_run", self._event(head_repository={"full_name": "fork/repo"}), self._pr()),
            ("fork PR head", self._event(), self._pr(head={"ref": "x", "sha": SHA, "repo": {"full_name": "fork/repo"}})),
            ("dependabot", self._event(), self._pr(user={"login": "dependabot[bot]"})),
            ("draft", self._event(), self._pr(draft=True)),
            ("external contributor", self._event(), self._pr(author_association="CONTRIBUTOR")),
            ("non-main base", self._event(), self._pr(base={"ref": "other"})),
            ("moved PR head SHA", self._event(), self._pr(head={"ref": "x", "sha": "c" * 40, "repo": {"full_name": REPO}})),
            ("non-PR event", self._event(event="push"), self._pr()),
            ("failed validate", self._event(conclusion="failure"), self._pr()),
        ]
        for label, event, pr in cases:
            with self.subTest(label=label):
                ok, info = vsr.evaluate_workflow_run(event, REPO, "tok", api_get=lambda *_: pr)
                self.assertFalse(ok)
                self.assertIn("skip_reason", info)

    def test_validate_and_stage_artifacts_generates_properties(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            inputs = root / "inputs"
            lcov = root / "lcov"
            repo = root / "repo"
            out = root / "sonar-project.properties"
            # A pull request that predates a module in the allow-list does not have its directory.
            for mod in (m for m in vsr.MODULES if m != "modsync-curseforge"):
                (repo / mod / "src" / "main" / "kotlin").mkdir(parents=True)
                (repo / mod / "src" / "test" / "kotlin").mkdir(parents=True)
            (inputs / "modsync-server" / "build" / "classes" / "kotlin" / "main").mkdir(parents=True)
            (inputs / "modsync-server" / "build" / "classes" / "kotlin" / "main" / "App.class").write_bytes(b"cafe")
            (inputs / "modsync-server" / "build" / "reports" / "jacoco" / "test").mkdir(parents=True)
            (inputs / "modsync-server" / "build" / "reports" / "jacoco" / "test" / "jacocoTestReport.xml").write_text("<report/>")
            (inputs / "modsync-server" / "build" / "test-results" / "test").mkdir(parents=True)
            (inputs / "modsync-server" / "build" / "test-results" / "test" / "TEST-App.xml").write_text("<testsuite/>")
            (inputs / "build").mkdir(parents=True)
            (inputs / "build" / "sonar-metadata.json").write_text(
                json.dumps({"pr_number": 42, "head_sha": SHA, "tested_tree": TREE})
            )
            lcov.mkdir(parents=True)
            (lcov / "lcov.info").write_text("SF:frontend/src/app/app.ts\nend_of_record\n")

            with patch.object(vsr, "_git_tree", return_value=TREE):
                vsr.validate_and_stage_artifacts(inputs, lcov, repo, SHA, "42", "feature/x", "main", out)

            props = out.read_text(encoding="utf-8")
            self.assertIn("sonar.qualitygate.timeout=180", props)
            self.assertIn(f"sonar.scm.revision={SHA}", props)
            self.assertIn("sonar.javascript.lcov.reportPaths=frontend/coverage/frontend/lcov.info", props)
            self.assertIn("modsync-server.sonar.coverage.jacoco.xmlReportPaths=build/reports/jacoco/test/jacocoTestReport.xml", props)
            self.assertIn("modsync-test-fixtures.sonar.coverage.exclusions=**/*", props)
            self.assertNotIn("modsync-curseforge", props)
            self.assertTrue((repo / "frontend" / "coverage" / "frontend" / "lcov.info").is_file())
            self.assertTrue((repo / "modsync-server" / "build" / "classes" / "kotlin" / "main" / "App.class").is_file())

    def test_validate_rejects_disallowed_file_and_tree_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            inputs = root / "inputs"
            lcov = root / "lcov"
            repo = root / "repo"
            out = root / "sonar.properties"
            repo.mkdir()
            (inputs / "build").mkdir(parents=True)
            (inputs / "build" / "sonar-metadata.json").write_text(json.dumps({"pr_number": 42, "head_sha": SHA, "tested_tree": TREE}))
            (inputs / "modsync-server" / "build").mkdir(parents=True)
            (inputs / "modsync-server" / "build" / "evil.sh").write_text("echo pwn")
            lcov.mkdir()
            (lcov / "lcov.info").write_text("")

            with patch.object(vsr, "_git_tree", return_value=TREE):
                with self.assertRaisesRegex(ValueError, "Disallowed file"):
                    vsr.validate_and_stage_artifacts(inputs, lcov, repo, SHA, "42", "feature/x", "main", out)

            (inputs / "modsync-server" / "build" / "evil.sh").unlink()
            with patch.object(vsr, "_git_tree", side_effect=["c" * 40, "d" * 40]), patch.object(vsr.subprocess, "run"):
                with self.assertRaisesRegex(ValueError, "does not match validated artifact tree"):
                    vsr.validate_and_stage_artifacts(inputs, lcov, repo, SHA, "42", "feature/x", "main", out)

    def test_allowlist_matches_real_gradle_layout_and_repository_modules(self):
        # Regression: the real artifact carries Kotlin module metadata, and build-logic must never be uploaded.
        server = "modsync-server/build/classes/kotlin/main"
        self.assertTrue(vsr._is_allowed_input(f"{server}/META-INF/de.alexandermora.modsync_modsync-server.kotlin_module"))
        self.assertFalse(vsr._is_allowed_input("build-logic/build/classes/kotlin/main/Modsync_conventionsPlugin.class"))
        self.assertTrue(vsr._is_allowed_input("modsync-curseforge/build/classes/kotlin/main/CurseForge.class"))
        root = pathlib.Path(__file__).resolve().parents[2]
        included = re.search(r'^include\((.+)\)$', (root / "settings.gradle.kts").read_text(encoding="utf-8"), re.M).group(1)
        # Every module of the build must be listed; the list may be ahead of a branch that does not have one yet.
        self.assertLessEqual(set(re.findall(r'"([^"]+)"', included)), set(vsr.MODULES))
        workflow = (root / ".github" / "workflows" / "ci.yaml").read_text(encoding="utf-8")
        self.assertNotIn("**/build/classes", workflow)


if __name__ == "__main__":
    unittest.main()
