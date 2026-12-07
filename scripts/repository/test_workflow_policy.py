"""Release isolation: scans of branches, experiments and pull requests must never be able to start a release."""
import pathlib
import re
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

    def test_the_experiment_cannot_release_or_use_production_credentials(self):
        experiment = text("sonar-multibranch-experiment.yaml")
        self.assertRegex(experiment, r"(?m)^name: sonar-multibranch-experiment$")
        self.assertNotRegex(experiment, r"(?m)^  (schedule|workflow_run|workflow_dispatch):")
        for forbidden in ("secrets.SONAR_TOKEN", "secrets.TS_OAUTH_CLIENT_ID", "secrets.TS_AUDIENCE", "tag:ci\n", "secrets: inherit", "release.py", "reconcile.py"):
            self.assertNotIn(forbidden, experiment)
        self.assertRegex(experiment, r"branches: \['experiment/sonar-\*'\]")
        self.assertRegex(experiment, r"(?m)^    environment: sonar-experiment$")

    def test_scan_credentials_are_never_passed_to_the_build_as_arguments(self):
        action = text("../actions/sonar-scan/action.yml")
        self.assertNotRegex(action, r"-Dsonar\.(token|login)")
        self.assertRegex(action, r"refusing to analyse a branch or pull request into the production project")
        self.assertTrue(re.search(r"cannot be combined", action))


if __name__ == "__main__":
    unittest.main()
