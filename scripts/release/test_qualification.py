"""Offline release entry and selector tests: no network or publication."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest
from unittest.mock import patch

import reconcile


ROOT = Path(__file__).resolve().parents[2] / ".github/workflows"
JVM = "qualification-safe-jvm.yaml"
NATIVE = "qualification-safe-native.yaml"
MARK = "ModSync-Qualification: phase6-no-release"


class ReleaseExclusion(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.cwd = work.name
        self.env = dict(PATH=os.environ["PATH"], HOME=work.name, GIT_CONFIG_NOSYSTEM="1",
                        GIT_AUTHOR_NAME="QA", GIT_COMMITTER_NAME="QA", GIT_AUTHOR_EMAIL="qa@example.invalid",
                        GIT_COMMITTER_EMAIL="qa@example.invalid", GITHUB_OUTPUT=os.devnull)
        self.git("init", "--template=", "-q")
        self.base = self.commit("baseline")
        self.held = self.commit("qualification\n\n" + MARK)
        self.git("update-ref", "refs/remotes/origin/main", self.held)

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.cwd, env=self.env, text=True).strip()

    def commit(self, msg):
        self.git("commit", "-q", "--allow-empty", "-m", msg)
        return self.git("rev-parse", "HEAD")

    def test_retire_unguarded_entry_paths(self):
        for old, new in (("release.yaml", JVM), ("native-server.yaml", NATIVE)):
            self.assertFalse((ROOT / old).exists())
            self.assertTrue((ROOT / new).is_file())

    def gate(self, name, sha, event="workflow_dispatch"):
        self.git("checkout", "--detach", "-q", self.base)
        previous = "release.yaml" if name == JVM else "native-server.yaml"
        workflow = (ROOT / (name if (ROOT / name).exists() else previous)).read_text()
        start = 'sha="$' if name == NATIVE else '[[ "$SOURCE_SHA"'
        lines = workflow.splitlines()
        first = next(i for i, line in enumerate(lines) if line.strip().startswith(start))
        last = next(i for i, line in enumerate(lines) if line.strip().startswith("git checkout --detach"))
        check = textwrap.dedent("\n".join(lines[first:last+1]))
        self.assertIn("git merge-base --is-ancestor", check)
        fake = 'gh() { [[ "$1 $2" == "release list" ]] || exit 99; echo "v1.0.0-dev.20260101000000.$SOURCE_SHA"; }\n'
        env = dict(self.env, SOURCE_SHA=sha, GITHUB_EVENT_NAME=event, GITHUB_REPOSITORY="qa/example",
                   INPUT_SHA=sha if event == "workflow_dispatch" else "", RUN_TITLE="release:" + sha)
        result = subprocess.run(["bash", "-ec", fake + check], cwd=self.cwd, env=env, capture_output=True)
        return result.returncode, result.stdout, self.git("rev-parse", "HEAD")

    def test_manual_schedule_stale_and_retry_before_checkout(self):
        later = self.commit("unrelated\n\n" + MARK + "-suffix")
        for tip in (self.held, later):
            self.git("update-ref", "refs/remotes/origin/main", tip)
            for name, event in ((JVM, "workflow_dispatch"), (NATIVE, "workflow_dispatch"),
                                (NATIVE, "schedule"), (NATIVE, "workflow_run")):
                for attempt in range(2):
                    with self.subTest(tip=tip, name=name, event=event, attempt=attempt):
                        code, out, head = self.gate(name, self.held, event)
                        self.assertEqual((code, head), (1, self.base))
                        self.assertIn(b"qualification", out)
        for name in (JVM, NATIVE):
            self.assertEqual(self.gate(name, later)[::2], (0, later))
            self.git("update-ref", "refs/remotes/origin/main", self.held)
            for invalid in ("main", later):
                self.assertNotEqual(self.gate(name, invalid)[0], 0)
            self.git("update-ref", "refs/remotes/origin/main", later)

    def select(self, commits, runs):
        def read(*args):
            if args[0] == "git":
                if "rev-list" in args:
                    return "\n".join(commits)
                if "log" in args:
                    return self.git(*args[1:])
                return "same"
            if "/releases?" in args[-1]:
                return "[[]]"
            self.assertIn("/actions/runs?", args[-1])
            return json.dumps([{"total_count": len(runs), "workflow_runs": runs}])

        out = io.StringIO()
        git_run = subprocess.run
        def sandbox(cmd, **kwargs):
            if cmd[0] == "git":
                return git_run(cmd, **kwargs)
            self.assertEqual(cmd[0], "gh")
        with patch.dict(os.environ, GITHUB_REPOSITORY="qa/example"), patch.object(reconcile, "run", read), \
                patch.object(reconcile, "RELEASE_FLOOR", self.held), patch.object(reconcile, "source_version", return_value=None), \
                patch.object(reconcile.subprocess, "run", side_effect=sandbox) as called, contextlib.redirect_stdout(out):
            reconcile.main()
        return [c.args[0] for c in called.call_args_list if c.args and c.args[0][0] == "gh"], json.loads(out.getvalue())

    def test_automatic_selector_after_marker_and_retry_history(self):
        self.assertEqual(self.select([self.held], [])[0], [])
        later = self.commit("unrelated")
        self.git("update-ref", "refs/remotes/origin/main", later)
        commits = [self.held, later]
        for name in ("release.yaml", JVM, NATIVE):
            run = {"id": 8, "display_title": "release:" + later, "path": ".github/workflows/" + name,
                   "status": "in_progress", "created_at": "2026-01-01T00:00:00Z"}
            calls, report = self.select(commits, [run])
            self.assertEqual(report["qualificationHolds"], [self.held])
            expected = [["gh", "workflow", "run", JVM, "--ref", "main", "-f", "sha=" + later]]
            self.assertEqual(calls, expected if name == NATIVE else [])

    def test_truncated_duplicate_or_failed_page_never_becomes_a_clear_ledger(self):
        item = {"id": 8, "path": ".github/workflows/release.yaml"}
        for rows in ([item], [item, item]):
            page = {"total_count": 2, "workflow_runs": rows}
            with patch.object(reconcile, "run", return_value=json.dumps([page])):
                with self.assertRaises(ValueError):
                    reconcile.dispatch_history("qa/example")
        with patch.object(reconcile, "run", side_effect=subprocess.CalledProcessError(1, "gh")):
            with self.assertRaises(subprocess.CalledProcessError):
                reconcile.dispatch_history("qa/example")

    def test_partition_capped_history_without_losing_either_path(self):
        def page(items, total):
            return json.dumps([{"total_count": total, "workflow_runs": items}])

        rows = [{"id": i, "path": ".github/workflows/" + (JVM if i % 2 else "release.yaml")}
                for i in range(1001)]
        with patch.object(reconcile, "run", side_effect=[
                page(rows[:1000], 1001), page(rows[:501], 501), page(rows[501:], 500)]) as fetch:
            self.assertEqual(reconcile.dispatch_history("qa/example"), rows)
        self.assertIn("event=workflow_dispatch", fetch.call_args_list[0].args[-1])
        for call in fetch.call_args_list[1:]:
            self.assertIn("&created=", call.args[-1])

    def test_old_and_new_failures_share_one_cooldown(self):
        import datetime as dt
        later = self.commit("retry")
        self.git("update-ref", "refs/remotes/origin/main", later)
        since = dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=7)
        runs = [{"id": i, "display_title": "release:" + later, "path": ".github/workflows/" + name,
                 "status": "completed", "conclusion": "failure", "created_at": since.isoformat()}
                for i, name in enumerate(("release.yaml", JVM))]
        self.assertEqual(self.select([self.held, later], runs)[0], [])
        self.assertEqual(len(self.select([self.held, later], runs[:1])[0]), 1)

    def test_reject_annotated_tag_object_before_checkout(self):
        self.git("tag", "-a", "candidate", "-m", "tag", self.held)
        tag = self.git("rev-parse", "refs/tags/candidate")
        for entry in (JVM, NATIVE):
            code, _, head = self.gate(entry, tag)
            self.assertNotEqual(code, 0)
            self.assertEqual(head, self.base)
