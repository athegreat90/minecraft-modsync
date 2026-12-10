#!/usr/bin/env python3
"""Trusted gate and artifact-provenance validator for workflow_run SonarQube pull-request scans."""
import argparse
import json
import os
import pathlib
import posixpath
import shutil
import subprocess
import sys
import urllib.error
import urllib.request

MODULES = (
    "modsync-agent",
    "modsync-client",
    "modsync-client-tui",
    "modsync-curseforge",
    "modsync-domain",
    "modsync-modrinth",
    "modsync-protocol",
    "modsync-resolver",
    "modsync-scanner",
    "modsync-server",
    "modsync-test-fixtures",
)
TRUSTED_ASSOCIATIONS = frozenset(("OWNER", "MEMBER", "COLLABORATOR"))


def github_get(path, token, api_base="https://api.github.com"):
    req = urllib.request.Request(
        f"{api_base.rstrip('/')}/{path.lstrip('/')}",
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as response:
        return json.load(response)


def evaluate_workflow_run(event, repo, token, api_get=github_get):
    """Return `(should_run, metadata_or_reason)` after enforcing all trust and scope checks."""
    wr = event.get("workflow_run") or {}
    if wr.get("event") != "pull_request":
        return False, {"skip_reason": f"triggering event is {wr.get('event')!r}, not 'pull_request'"}
    if wr.get("conclusion") != "success":
        return False, {"skip_reason": f"validate conclusion is {wr.get('conclusion')!r}"}
    if wr.get("path") != ".github/workflows/ci.yaml":
        return False, {"skip_reason": f"unexpected workflow path {wr.get('path')!r}"}
    head_repo = (wr.get("head_repository") or {}).get("full_name")
    if head_repo != repo:
        return False, {"skip_reason": f"untrusted fork repository {head_repo!r}"}

    head_sha = wr.get("head_sha") or ""
    prs = wr.get("pull_requests") or []
    pr_number = None
    for candidate in prs:
        if (candidate.get("head") or {}).get("sha") == head_sha:
            pr_number = candidate.get("number")
            break
    if pr_number is None and prs:
        pr_number = prs[0].get("number")
    if pr_number is None and head_sha:
        commit_prs = api_get(f"repos/{repo}/commits/{head_sha}/pulls", token)
        open_same_repo = [
            p for p in commit_prs if p.get("state") == "open" and ((p.get("head") or {}).get("repo") or {}).get("full_name") == repo
        ]
        if open_same_repo:
            pr_number = open_same_repo[0].get("number")
    if pr_number is None:
        return False, {"skip_reason": "no matching pull request found"}

    pr = api_get(f"repos/{repo}/pulls/{pr_number}", token)
    if pr.get("state") != "open":
        return False, {"skip_reason": f"pull request #{pr_number} is {pr.get('state')!r}"}
    if (pr.get("base") or {}).get("ref") != "main":
        return False, {"skip_reason": f"pull request base is {(pr.get('base') or {}).get('ref')!r}, not 'main'"}
    pr_head_repo = ((pr.get("head") or {}).get("repo") or {}).get("full_name")
    if pr_head_repo != repo:
        return False, {"skip_reason": f"untrusted PR head repository {pr_head_repo!r}"}
    if (pr.get("head") or {}).get("sha") != head_sha:
        return False, {"skip_reason": "pull request head SHA moved past validated commit"}
    if pr.get("draft"):
        return False, {"skip_reason": "pull request is a draft"}
    author = (pr.get("user") or {}).get("login")
    if author == "dependabot[bot]":
        return False, {"skip_reason": "dependabot pull requests are skipped"}
    association = pr.get("author_association")
    if association not in TRUSTED_ASSOCIATIONS:
        return False, {"skip_reason": f"untrusted author association {association!r}"}

    return True, {
        "pr_number": str(pr_number),
        "pr_head_sha": head_sha,
        "pr_head_ref": (pr.get("head") or {}).get("ref") or "",
        "pr_base_ref": (pr.get("base") or {}).get("ref") or "main",
        "workflow_run_url": wr.get("html_url") or "",
    }


def _ensure_safe_tree(root_dir):
    root = pathlib.Path(root_dir).resolve()
    if not root.exists():
        raise ValueError(f"Artifact directory missing: {root}")
    for current, dirs, files in os.walk(root, followlinks=False):
        cur_path = pathlib.Path(current)
        for name in [*dirs, *files]:
            entry = cur_path / name
            if entry.is_symlink():
                raise ValueError(f"Symlink rejected in artifact: {entry}")
            resolved = entry.resolve()
            if not resolved.is_relative_to(root):
                raise ValueError(f"Path traversal rejected in artifact: {entry}")


def _is_allowed_input(rel_posix):
    if rel_posix in ("build/sonar-metadata.json", "sonar-metadata.json"):
        return True
    parts = rel_posix.split("/")
    if len(parts) < 4 or parts[0] not in MODULES:
        return False
    tail = "/".join(parts[1:])
    if tail.startswith("build/classes/kotlin/main/") and (tail.endswith(".class") or (tail.startswith("build/classes/kotlin/main/META-INF/") and tail.endswith(".kotlin_module"))):
        return True
    if tail == "build/reports/jacoco/test/jacocoTestReport.xml":
        return True
    if tail.startswith("build/test-results/test/") and posixpath.basename(tail).endswith(".xml") and "/" not in tail[len("build/test-results/test/") :]:
        return True
    return False


def _git_tree(repo_dir, ref="HEAD"):
    return subprocess.check_output(["git", "-C", str(repo_dir), "rev-parse", f"{ref}^{{tree}}"], text=True).strip()


def validate_and_stage_artifacts(inputs_dir, lcov_dir, repo_dir, expected_head_sha, expected_pr, pr_head_ref, pr_base_ref, out_properties):
    """Validate artifact contents and tree provenance, copy into [repo_dir], and write sonar-project.properties."""
    inputs_root = pathlib.Path(inputs_dir).resolve()
    lcov_root = pathlib.Path(lcov_dir).resolve()
    repo_root = pathlib.Path(repo_dir).resolve()
    _ensure_safe_tree(inputs_root)
    _ensure_safe_tree(lcov_root)

    metadata_path = None
    staged_inputs = []
    for path in sorted(inputs_root.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(inputs_root).as_posix()
        if not _is_allowed_input(rel):
            raise ValueError(f"Disallowed file in sonar-inputs artifact: {rel}")
        if rel in ("build/sonar-metadata.json", "sonar-metadata.json"):
            metadata_path = path
        else:
            staged_inputs.append((path, rel))

    if metadata_path is None:
        raise ValueError("Missing sonar-metadata.json in sonar-inputs artifact")
    meta = json.loads(metadata_path.read_text(encoding="utf-8"))
    if int(meta.get("pr_number", -1)) != int(expected_pr):
        raise ValueError(f"Metadata PR mismatch: expected {expected_pr}, got {meta.get('pr_number')}")
    if meta.get("head_sha") != expected_head_sha:
        raise ValueError(f"Metadata head SHA mismatch: expected {expected_head_sha}, got {meta.get('head_sha')}")

    tested_tree = meta.get("tested_tree")
    if not tested_tree:
        raise ValueError("Missing tested_tree in sonar-metadata.json")
    current_tree = _git_tree(repo_root, "HEAD")
    if current_tree != tested_tree:
        subprocess.run(
            ["git", "-C", str(repo_root), "fetch", "--no-tags", "origin", f"refs/pull/{expected_pr}/merge"],
            check=True,
            capture_output=True,
            text=True,
        )
        merge_tree = _git_tree(repo_root, "FETCH_HEAD")
        if merge_tree != tested_tree:
            raise ValueError("Checked-out PR tree does not match validated artifact tree")
        subprocess.run(["git", "-C", str(repo_root), "checkout", "--detach", "FETCH_HEAD"], check=True, capture_output=True)

    lcov_files = [p for p in sorted(lcov_root.rglob("*")) if p.is_file()]
    if not lcov_files:
        raise ValueError("Missing lcov.info in sonar-lcov artifact")
    lcov_source = None
    for p in lcov_files:
        rel = p.relative_to(lcov_root).as_posix()
        if rel not in ("lcov.info", "frontend/coverage/frontend/lcov.info"):
            raise ValueError(f"Disallowed file in sonar-lcov artifact: {rel}")
        lcov_source = p

    for src, rel in staged_inputs:
        dest = repo_root / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dest)

    lcov_dest = repo_root / "frontend" / "coverage" / "frontend" / "lcov.info"
    lcov_dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(lcov_source, lcov_dest)

    # The scanner fails on a module without a directory, and a branch may not have every listed module yet.
    modules = [module for module in MODULES if (repo_root / module).is_dir()]
    lines = [
        "sonar.projectKey=athegreat90_minecraft-modsync",
        f"sonar.projectBaseDir={repo_root.as_posix()}",
        "sonar.qualitygate.wait=true",
        "sonar.qualitygate.timeout=180",
        f"sonar.pullrequest.key={expected_pr}",
        f"sonar.pullrequest.branch={pr_head_ref}",
        f"sonar.pullrequest.base={pr_base_ref}",
        f"sonar.scm.revision={expected_head_sha}",
        "sonar.sources=frontend/src/app",
        "sonar.tests=frontend/src/app",
        "sonar.test.inclusions=frontend/src/app/**/*.spec.ts",
        "sonar.exclusions=frontend/src/app/**/*.spec.ts",
        "sonar.javascript.lcov.reportPaths=frontend/coverage/frontend/lcov.info",
        "sonar.typescript.tsconfigPaths=frontend/tsconfig.json,frontend/tsconfig.app.json,frontend/tsconfig.spec.json",
        f"sonar.modules={','.join(modules)}",
    ]
    for module in modules:
        mod_root = repo_root / module
        lines.append(f"{module}.sonar.sources=src/main/kotlin")
        lines.append(f"{module}.sonar.java.binaries=build/classes/kotlin/main")
        if (mod_root / "src" / "test" / "kotlin").is_dir():
            lines.append(f"{module}.sonar.tests=src/test/kotlin")
        if (mod_root / "build" / "reports" / "jacoco" / "test" / "jacocoTestReport.xml").is_file():
            lines.append(f"{module}.sonar.coverage.jacoco.xmlReportPaths=build/reports/jacoco/test/jacocoTestReport.xml")
        if (mod_root / "build" / "test-results" / "test").is_dir():
            lines.append(f"{module}.sonar.junit.reportPaths=build/test-results/test")
        if module == "modsync-test-fixtures":
            lines.append(f"{module}.sonar.coverage.exclusions=**/*")

    out_path = pathlib.Path(out_properties)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check-run")
    val = sub.add_parser("validate-artifacts")
    val.add_argument("--inputs-dir", required=True)
    val.add_argument("--lcov-dir", required=True)
    val.add_argument("--repo-dir", required=True)
    val.add_argument("--expected-head-sha", required=True)
    val.add_argument("--expected-pr", required=True)
    val.add_argument("--pr-head-ref", required=True)
    val.add_argument("--pr-base-ref", default="main")
    val.add_argument("--out-properties", required=True)
    args = parser.parse_args()

    if args.cmd == "check-run":
        event = json.loads(pathlib.Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        should_run, info = evaluate_workflow_run(event, os.environ["GITHUB_REPOSITORY"], os.environ["GH_TOKEN"])
        output = pathlib.Path(os.environ["GITHUB_OUTPUT"])
        with output.open("a", encoding="utf-8") as handle:
            handle.write(f"should_run={'true' if should_run else 'false'}\n")
            for k, v in info.items():
                handle.write(f"{k}={v}\n")
        print(json.dumps({"should_run": should_run, **info}, indent=2))
        return

    validate_and_stage_artifacts(
        args.inputs_dir,
        args.lcov_dir,
        args.repo_dir,
        args.expected_head_sha,
        args.expected_pr,
        args.pr_head_ref,
        args.pr_base_ref,
        args.out_properties,
    )


if __name__ == "__main__":
    main()
