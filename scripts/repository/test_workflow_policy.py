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
        # A fork pull request from a branch named `main` also matches `branches: [main]`; only a push to main may release.
        self.assertIn("workflow_run.event == 'push'", reconcile)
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
            content = text(name).lower()
            for forbidden in ("sonar_token", "sonar_host_url", "sonar-trusted", "sonar-scanner", "sonarqube", "tailscale", "ts_sonar"):
                self.assertNotIn(forbidden, content, f"{name} must not contain {forbidden}")

    def test_the_pull_request_scan_cannot_release_or_use_main_credentials(self):
        scan = text("sonar-pull-request.yaml")
        self.assertRegex(scan, r"(?m)^name: sonar-pull-request$")
        self.assertRegex(scan, r"(?m)^on:\n  workflow_run:\n    workflows: \[validate\]\n    types: \[completed\]$")
        self.assertNotRegex(scan, r"(?m)^  (push|pull_request|pull_request_target|schedule|workflow_dispatch):")
        for forbidden in ("secrets.TS_OAUTH_CLIENT_ID", "secrets.TS_AUDIENCE", "tag:ci\n", "secrets: inherit", "release.py", "reconcile.py", "-Dsonar.token", "-Dsonar.login"):
            self.assertNotIn(forbidden, scan)

    def test_the_pull_request_scan_runs_trusted_without_executing_pr_build_tools(self):
        scan = text("sonar-pull-request.yaml")
        self.assertRegex(scan, r"(?m)^    environment: sonar-trusted$")
        self.assertIn("scripts/ci/verify_sonar_run.py", scan)
        self.assertIn("-Dproject.settings=${{ runner.temp }}/sonar-project.properties", scan)
        self.assertEqual(scan.count("id-token: write"), 1)
        self.assertRegex(scan, r"(?m)^concurrency:\n  group: sonar-pull-request-.*\n  cancel-in-progress: true$")
        for forbidden in ("gradle ", "gradlew", "npm ", "npx "):
            self.assertNotIn(forbidden, scan)

    def test_all_workflow_actions_are_pinned_to_full_commit_shas(self):
        import re
        for path in WORKFLOWS.glob("*.y*ml"):
            for match in re.finditer(r"(?m)^\s*(?:-\s*)?uses:\s*([^\s#]+)", path.read_text(encoding="utf-8")):
                self.assertRegex(match.group(1), r"^[^@]+@[0-9a-f]{40}$", f"{path.name}: {match.group(1)}")


if __name__ == "__main__":
    unittest.main()
