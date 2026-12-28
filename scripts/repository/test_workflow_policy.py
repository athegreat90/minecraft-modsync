"""Release isolation: the SonarQube pull request scan must never be able to start a release, and main never runs SonarQube."""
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
        # A fork pull request from a branch named `main` also matches `branches: [main]`; only a push to main may release.
        self.assertIn("workflow_run.event == 'push'", reconcile)
        self.assertIn("--workflow ci.yaml --branch main", reconcile)

    def test_the_release_workflow_is_manual_only(self):
        release = text("qualification-safe-jvm.yaml")
        self.assertRegex(release, r"(?m)^on:\n  workflow_dispatch:")
        self.assertNotRegex(release, r"(?m)^  (push|pull_request|schedule|workflow_run):")

    def test_gradle_builds_reach_the_maven_mirror_only_through_the_retry_helper(self):
        distributed = (WORKFLOWS.parents[1] / "scripts" / "integration" / "distributed.py").read_text(encoding="utf-8")
        ci, release = text("ci.yaml"), text("qualification-safe-jvm.yaml")
        for content in (ci, release):
            mirror = re.search(r"(?m)^  FALLBACK_MAVEN_MIRROR: (\S+)$", content).group(1)
            self.assertIn(mirror, distributed)
            # MAVEN_MIRROR_URL is the variable the Gradle settings read; only the helper may set it, after a failed attempt.
            self.assertNotRegex(content, r"(?<!FALLBACK_)MAVEN_MIRROR_URL")
            # Every Gradle build goes through the helper.
            self.assertNotRegex(content, r"(?m)^\s*(- run: |if )?gradle --no-daemon")
        self.assertEqual(ci.count("python3 scripts/ci/gradle_retry.py -- gradle "), 1)
        self.assertEqual(release.count('python3 "$RUNNER_TEMP/ci-tools/gradle_retry.py" -- gradle '), 2)

    def test_release_takes_the_retry_helper_from_the_trusted_workflow_commit(self):
        release = text("qualification-safe-jvm.yaml")
        # The released commit may predate the helper, so it is copied from the workflow's own commit before the source checkout.
        trusted = re.findall(
            r"ref: '\$\{\{ github\.sha \}\}'.*\n(?:.*\n){0,3}?.*cp scripts/ci/gradle_retry\.py(?: \.github/trivy\.yaml)? \"\$RUNNER_TEMP/ci-tools/\""
            r"(?:.*\n){1,3}?.*ref: '\$\{\{ inputs\.sha \}\}'", release)
        self.assertEqual(len(trusted), 2)

    def test_no_workflow_builds_untrusted_code_with_privileges(self):
        for path in WORKFLOWS.glob("*.y*ml"):
            self.assertNotIn("pull_request_target", path.read_text(encoding="utf-8"), path.name)

    def test_the_main_pipeline_does_not_run_sonarqube(self):
        for name in ("ci.yaml", "qualification-safe-jvm.yaml", "reconcile.yaml"):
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

    def test_the_native_server_pipeline_stays_off_every_existing_critical_path(self):
        native = text("qualification-safe-native.yaml")
        self.assertRegex(native, r"(?m)^on:\n  workflow_run:\n    workflows: \[development-release\]\n    types: \[completed\]\n  schedule:\n    - cron: '47 \* \* \* \*'\n  workflow_dispatch:")
        self.assertNotRegex(native, r"(?m)^  (push|pull_request|pull_request_target):")
        self.assertIn("github.event.workflow_run.conclusion == 'success'", native)
        # The schedule only ever builds the newest published (non-draft) development release.
        self.assertIn("gh release list --repo \"$GITHUB_REPOSITORY\" --exclude-drafts --limit 1", native)
        # The published JVM release is a precondition, and the ARM and x64 builds run on native runners, never under QEMU.
        self.assertIn("--json isDraft", native)
        self.assertRegex(native, r"os: ubuntu-24\.04, arch: amd64")
        self.assertRegex(native, r"os: ubuntu-24\.04-arm, arch: arm64")
        self.assertEqual(native.count('python3 "$RUNNER_TEMP/ci-tools/gradle_retry.py" -- gradle '), 1)
        self.assertNotRegex(native, r"(?m)^\s*(- run: |if )?gradle --no-daemon")
        for existing in ("ci.yaml", "qualification-safe-jvm.yaml", "reconcile.yaml", "sonar-pull-request.yaml"):
            content = text(existing)
            self.assertNotIn("native-server", content, existing)
            self.assertNotIn(":modsync-server:nativeCompile", content, existing)
        self.assertRegex(text("qualification-safe-jvm.yaml"), r"(?m)^    needs: \[version, validate, integration, native\]$")
        # The plugin is applied to the server only on request, so check, bootJar and the JVM release gain no AOT or native task.
        server = (WORKFLOWS.parents[1] / "modsync-server" / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertNotIn('id("org.graalvm.buildtools.native")', server.split("dependencies {")[0])
        self.assertIn('if (providers.gradleProperty("nativeServer").isPresent) {\n    apply(plugin = "org.graalvm.buildtools.native")', server.replace("\r\n", "\n"))
        self.assertIn("-PnativeServer :modsync-server:nativeCompile", native)
        for existing in ("ci.yaml", "qualification-safe-jvm.yaml"):
            self.assertNotIn("nativeServer", text(existing), existing)

    def test_all_workflow_actions_are_pinned_to_full_commit_shas(self):
        import re
        for path in WORKFLOWS.glob("*.y*ml"):
            for match in re.finditer(r"(?m)^\s*(?:-\s*)?uses:\s*([^\s#]+)", path.read_text(encoding="utf-8")):
                self.assertRegex(match.group(1), r"^[^@]+@[0-9a-f]{40}$", f"{path.name}: {match.group(1)}")


if __name__ == "__main__":
    unittest.main()
