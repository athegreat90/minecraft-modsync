"""Release isolation: the SonarQube pull request scan must never be able to start a release, and main never runs SonarQube."""
import pathlib
import unittest

WORKFLOWS = pathlib.Path(__file__).resolve().parents[2] / ".github" / "workflows"


def text(name):
    return (WORKFLOWS / name).read_text(encoding="utf-8")


class WorkflowPolicyTests(unittest.TestCase):
    def test_releases_follow_only_the_validate_workflow_of_main(self):
        reconcile = text("reconcile.yaml")
        self.assertRegex(reconcile, r"workflows:\s*\[validate\]")
        self.assertRegex(reconcile, r"branches:\s*\[main\]")
        self.assertIn("conclusion == 'success'", reconcile)
        self.assertIn("--workflow ci.yaml --branch main", reconcile)

    def test_the_release_workflow_is_manual_only(self):
        release = text("release.yaml")
        self.assertRegex(release, r"(?m)^on:\n  workflow_dispatch:")
        self.assertNotRegex(release, r"(?m)^  (push|pull_request|schedule|workflow_run):")

    def test_no_workflow_builds_untrusted_code_with_privileges(self):
        for path in WORKFLOWS.glob("*.y*ml"):
            self.assertNotIn("pull_request_target", path.read_text(encoding="utf-8"), path.name)

    def test_the_main_pipeline_does_not_run_sonarqube(self):
        for name in ("ci.yaml", "release.yaml", "reconcile.yaml"):
            self.assertNotIn("sonar", text(name).lower(), name)

    def test_the_pull_request_scan_cannot_release_or_use_main_credentials(self):
        scan = text("sonar-pull-request.yaml")
        self.assertRegex(scan, r"(?m)^name: sonar-pull-request$")
        self.assertRegex(scan, r"(?m)^on:\n  pull_request:\n")
        self.assertNotRegex(scan, r"(?m)^  (push|schedule|workflow_run|workflow_dispatch):")
        for forbidden in ("secrets.TS_OAUTH_CLIENT_ID", "secrets.TS_AUDIENCE", "tag:ci\n", "secrets: inherit", "release.py", "reconcile.py", "-Dsonar.token", "-Dsonar.login"):
            self.assertNotIn(forbidden, scan)

    def test_the_pull_request_scan_is_gated_by_an_environment_and_skips_untrusted_pull_requests(self):
        scan = text("sonar-pull-request.yaml")
        self.assertRegex(scan, r"(?m)^    environment: sonar-trusted$")
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", scan)
        self.assertIn("github.event.pull_request.user.login != 'dependabot[bot]'", scan)
        self.assertIn("!github.event.pull_request.draft", scan)
        self.assertEqual(scan.count("id-token: write"), 1)
        self.assertRegex(scan, r"(?m)^concurrency:\n  group: sonar-pull-request-.*\n  cancel-in-progress: true$")


if __name__ == "__main__":
    unittest.main()
