"""The Trivy filesystem scan resolves Maven POMs through the trusted mirror and keeps its security gate.

Workflow tests read the checked-in files. Behaviour tests run the real Trivy binary named by TRIVY_BIN against a local
mock repository (never the public Maven Central) and are skipped when it is not set. They need no vulnerability database:
the license scanner walks the same POM analyzer that failed with HTTP 429 in run 48985588741.
"""
import http.server
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import threading
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
CONFIG = ROOT / ".github" / "trivy.yaml"
CI = (ROOT / ".github/workflows/ci.yaml").read_text(encoding="utf-8")
RELEASE = (ROOT / ".github/workflows/qualification-safe-jvm.yaml").read_text(encoding="utf-8")
CENTRAL = "https://repo.maven.apache.org/maven2/"
PARENT = "org/jacoco/org.jacoco.build/0.8.15/org.jacoco.build-0.8.15.pom"
AGENT_POM = """<project><modelVersion>4.0.0</modelVersion>
<parent><groupId>org.jacoco</groupId><artifactId>org.jacoco.build</artifactId><version>0.8.15</version>
<relativePath>../org.jacoco.build</relativePath></parent>
<artifactId>org.jacoco.agent</artifactId></project>"""
PARENT_POM = ("<project><modelVersion>4.0.0</modelVersion><groupId>org.jacoco</groupId>"
              "<artifactId>org.jacoco.build</artifactId><version>0.8.15</version><packaging>pom</packaging></project>")


def trivy_step(workflow):
    steps = re.findall(r"uses: aquasecurity/trivy-action@[0-9a-f]{40} # v[\d.]+\n\s+with: \{(.*)\}", workflow)
    assert len(steps) == 1, steps
    return steps[0]


class ConfigTest(unittest.TestCase):
    def test_central_is_replaced_by_the_one_trusted_mirror(self):
        mirror = re.search(r"FALLBACK_MAVEN_MIRROR: (\S+)", CI).group(1)
        urls = re.findall(r"https://\S+", CONFIG.read_text(encoding="utf-8").split("scan:", 1)[1])
        self.assertEqual(urls, [CENTRAL, mirror])
        self.assertIn(f"FALLBACK_MAVEN_MIRROR: {mirror}", RELEASE)

    def test_no_credentials_in_the_config(self):
        self.assertNotRegex(CONFIG.read_text(encoding="utf-8"), r"https?://[^/\s]*@")

    def test_both_workflows_keep_the_security_gate(self):
        for workflow in (CI, RELEASE):
            step = trivy_step(workflow)
            for required in ("scan-type: fs", "scan-ref: '.'", "exit-code: '1'", "severity: 'HIGH,CRITICAL'"):
                self.assertIn(required, step)
            for forbidden in ("offline-scan", "skip-dirs", "skip-files", "scanners", "ignore"):
                self.assertNotIn(forbidden, step)
            self.assertNotIn("continue-on-error", workflow.split("trivy-action", 1)[1].split("upload-artifact", 1)[0])

    def test_ci_reads_the_config_from_the_checkout(self):
        self.assertIn("trivy-config: .github/trivy.yaml", trivy_step(CI))

    def test_release_uses_the_config_saved_before_the_historical_checkout(self):
        self.assertIn("trivy-config: '${{ runner.temp }}/ci-tools/trivy.yaml'", trivy_step(RELEASE))
        job = RELEASE.split("  validate:", 1)[1].split("  integration:", 1)[0]
        saved = job.index('.github/trivy.yaml "$RUNNER_TEMP/ci-tools/"')
        self.assertLess(saved, job.index("ref: '${{ inputs.sha }}'"))


class Mock(http.server.BaseHTTPRequestHandler):
    """/<status>/... answers that status; /ok/... serves the parent POM."""

    def do_GET(self):
        mode, _, rest = self.path.lstrip("/").partition("/")
        if mode == "ok" and rest == PARENT:
            body = PARENT_POM.encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(int(mode) if mode.isdigit() else 404)
            self.end_headers()

    do_HEAD = do_GET

    def log_message(self, *args):
        pass


@unittest.skipUnless(os.environ.get("TRIVY_BIN"), "set TRIVY_BIN to the pinned Trivy binary to run the behaviour tests")
class TrivyBehaviourTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Mock)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.tmp = pathlib.Path(tempfile.mkdtemp())
        pom = cls.tmp / "tree/build/tmp/.cache/expanded/z/META-INF/maven/org.jacoco/org.jacoco.agent/pom.xml"
        pom.parent.mkdir(parents=True)
        pom.write_text(AGENT_POM, encoding="utf-8")
        cls.tree = cls.tmp / "tree"

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def scan(self, config_text, scanners="license", tree=None):
        config = self.tmp / "trivy.yaml"
        config.write_text(config_text, encoding="utf-8")
        out = self.tmp / "out.json"
        out.unlink(missing_ok=True)
        run = subprocess.run(
            [os.environ["TRIVY_BIN"], "fs", "--config", str(config), "--cache-dir", str(self.tmp / "cache"),
             "--scanners", scanners, "--skip-version-check", "--exit-code", "1", "-f", "json", "-o", str(out),
             str(tree or self.tree)], capture_output=True, text=True, timeout=120)
        return run, out

    def mirrors(self, *modes):
        port = self.server.server_address[1]
        targets = "".join(f"          - http://127.0.0.1:{port}/{mode}/\n" for mode in modes)
        return f"scan:\n  maven:\n    mirrors:\n      - source: {CENTRAL}\n        targets:\n{targets}"

    def test_parent_pom_resolves_through_the_mirror(self):
        run, out = self.scan(self.mirrors("ok"))
        self.assertEqual(run.returncode, 0, run.stderr)

    def test_http_429_is_fatal_and_never_a_green_scan(self):
        run, _ = self.scan(self.mirrors("429"))
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("429", run.stderr)

    def test_invalid_config_fails(self):
        run, _ = self.scan("scan: [unterminated")
        self.assertNotEqual(run.returncode, 0)

    def test_a_synthetic_secret_still_fails_the_scan(self):
        tree = self.tmp / "secret"
        tree.mkdir(exist_ok=True)
        # Built at run time so the repository never holds a token-shaped literal.
        (tree / "leak.txt").write_text("token=" + "ghp_" + "aB3dE5gH7jK9mN1pQ3sT5vW7yZ9bC1dE3fG5", encoding="utf-8")
        run, _ = self.scan(self.mirrors("ok"), scanners="secret", tree=tree)
        self.assertEqual(run.returncode, 1, run.stderr)


if __name__ == "__main__":
    unittest.main()
