"""Exercise the actual Validate steps in scratch space, never a hosted service."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = (ROOT / ".github/workflows/ci.yaml").read_text(encoding="utf-8")
REPORTS = ROOT / "scripts/ci/report_paths.py"
HOST = "/" + "home" + "/" + "runner"
EXECUTOR = "EXECUTOR: ${{ runner.environment }}"


class HostedPaths(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def test_log_prefix_before_checkout_in_every_job(self):
        jobs = re.split(r"^  \w+:\n(?=    (?:runs-on|needs):)", WORKFLOW, flags=re.M)[1:]
        self.assertEqual(len(jobs), 3)
        for job in jobs:
            first = job.split("    steps:\n", 1)[1].split("\n      - ", 1)[0]
            self.assertIn("working-directory: .", first)
            self.assertIn(EXECUTOR, first)
            script = textwrap.dedent(first.split("run: |\n", 1)[1])
            self.assertNotIn(HOST, script)
            for executor, home, allowed in [
                ("github-hosted", HOST, True),
                ("self-hosted", HOST, False),
                ("github-hosted", HOST + "-private", False),
                ("github-hosted", "", False),
            ]:
                result = subprocess.run(
                    ["bash", "--noprofile", "--norc", "-eo", "pipefail", "-c", script],
                    cwd=self.root, env={"HOME": home, "EXECUTOR": executor},
                    text=True, capture_output=True,
                )
                self.assertEqual(result.returncode == 0, allowed)
                self.assertEqual(result.stderr, "")
                self.assertEqual(result.stdout, "::add-mask::" + HOST + "/\n" if allowed else "")

    def test_prebuilt_is_confined_and_uses_real_staging(self):
        job = WORKFLOW.split("\n  integration:\n")[1]
        self.assertNotIn("runner.temp", job)
        dest = re.search(r"name: integration-dists\n +path: (\S+)", job)[1]
        self.assertEqual(dest, "ci-prebuilt")
        check = "test ! -e ci-prebuilt && test ! -L ci-prebuilt"
        self.assertLess(job.index(check), job.index("actions/download-artifact@"))
        self.assertIn("distributed.py --prebuilt-dir " + dest + "\n", job)
        sys.path.insert(0, str(ROOT / "scripts/integration"))
        try:
            import distributed
        finally:
            sys.path.pop(0)
        work = self.root / "work"
        with mock.patch.object(distributed, "WORK", work):
            self.addCleanup(os.chdir, Path.cwd())
            os.chdir(self.root)
            src = Path(dest)
            src.symlink_to("missing")
            self.assertNotEqual(subprocess.run(["bash", "-c", check]).returncode, 0)
            src.unlink()
            self.assertEqual(subprocess.run(["bash", "-c", check]).returncode, 0)
            src.mkdir()
            with self.assertRaisesRegex(SystemExit, "Missing modsync-server.jar"):
                distributed.stage_prebuilt_contexts(dest)
            (src / "modsync-server.jar").write_bytes(b"server")
            for component in ("agent", "client"):
                lib = src / ("modsync-" + component) / "lib"
                lib.mkdir(parents=True)
                (lib / "part.jar").write_bytes(component.encode())
            distributed.stage_prebuilt_contexts(dest)
            contexts = work / "contexts"
            self.assertEqual((contexts / "server/modsync-server.jar").read_bytes(), b"server")
            for component in ("agent", "client"):
                part = contexts / component / "distribution/lib/part.jar"
                self.assertEqual(part.read_bytes(), component.encode())

    def render(self, home=HOST):
        return subprocess.run(
            [sys.executable, "-IB", str(REPORTS)], cwd=self.root,
            env={"HOME": home, "EXECUTOR": "github-hosted"}, capture_output=True,
        )

    def test_published_reports_preserve_failures_and_unrelated_paths(self):
        files = []
        message = b"failure: " + HOST.encode() + b"/work/example:32; " + HOST.encode() + b"2/private\n"
        for name in ("app/build/reports/tests/test/index.html", "build/reports/problems/report.html",
                     "app/build/test-results/test/TEST-a.xml"):
            path = self.root / name
            path.parent.mkdir(parents=True)
            path.write_bytes(message)
            files.append(path)
        untouched = self.root / "build" / "other.xml"
        untouched.write_bytes(message)
        self.assertNotEqual(self.render(HOST + "-private").returncode, 0)
        for p in files:
            self.assertEqual(p.read_bytes(), message)
        result = self.render()
        self.assertEqual(result.returncode, 0)
        self.assertNotIn(HOST.encode(), result.stdout + result.stderr)
        for p in files:
            self.assertEqual(p.read_bytes(), message.replace(HOST.encode() + b"/", b"HOSTED_HOME/"))
        self.assertEqual(untouched.read_bytes(), message)

    def test_linked_report_fails_closed(self):
        path = self.root / "build/reports/tests"
        path.mkdir(parents=True)
        other = self.root / "other"
        other.write_bytes(HOST.encode() + b"/work")
        (path / "index.html").symlink_to(other)
        self.assertTrue(REPORTS.is_file())
        self.assertNotEqual(self.render().returncode, 0)
        self.assertEqual(other.read_bytes(), HOST.encode() + b"/work")

    def test_normalize_even_after_failure_before_upload(self):
        step = WORKFLOW.index("id: report_paths")
        upload = WORKFLOW.index("name: validation-evidence")
        self.assertLess(step, upload)
        block = WORKFLOW[step:upload]
        self.assertIn("if: always()\n", block)
        self.assertIn(EXECUTOR, block)
        self.assertIn("run: python3 -IB scripts/ci/report_paths.py", block)
        self.assertIn("if: always() && steps.report_paths.outcome == 'success'", block)
        self.assertLess(upload, WORKFLOW.index("name: sonar-inputs"))

    def test_refuse_unsafe_report_without_overwriting_content(self):
        directory = self.root / "build/reports/tests"
        directory.mkdir(parents=True)
        other = self.root / "external"
        other.write_bytes(HOST.encode() + b"/work")
        for filename, tail in [("hard.html", None), ("bad.xml", b"\xff"), ("bad.bin", b"")]:
            with self.subTest(filename=filename):
                path = directory / filename
                if tail is None:
                    os.link(other, path)
                else:
                    path.write_bytes(other.read_bytes() + tail)
                before = path.read_bytes()
                self.assertNotEqual(self.render().returncode, 0)
                self.assertEqual(path.read_bytes(), before)
                path.unlink()
        self.assertEqual(other.read_bytes(), HOST.encode() + b"/work")

    def test_xml_failure_count_and_diagnostics_survive(self):
        path = self.root / "build/test-results/test/TEST-example.xml"
        path.parent.mkdir(parents=True)
        body = '<testsuite failures="1"><failure>marker {}/work/a:23</failure></testsuite>'
        path.write_text(body.format(HOST), encoding="utf-8")
        path.chmod(0o640)
        self.assertEqual(self.render().returncode, 0)
        self.assertEqual(path.read_text(encoding="utf-8"), body.format("HOSTED_HOME"))
        self.assertEqual(path.stat().st_mode & 0o777, 0o640)
