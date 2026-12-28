#!/usr/bin/env python3
"""Reconcile every reachable main commit, rather than just push event head."""
import concurrent.futures
import datetime as dt
import json
import os
import re
import subprocess

# First main commit whose build supports the release pipeline. d9f75f5 was the previous floor, but its native build can never
# pass: Gradle dependency verification lacks the graalvm-reachability-metadata checksum, which was added by this commit.
RELEASE_FLOOR = "7c2945334787ca9f28d15bde513de55134fdf4ed"
COOLDOWN = 6 * 3600
MAX_COOLDOWN = 7 * 24 * 3600
TAG_PATTERN = re.compile(r"v[0-9]+\.[0-9]+\.[0-9]+-dev\.[0-9]{14}\.[0-9a-f]{40}")

def run(*args):
    return subprocess.check_output(args, text=True).strip()


_DEFAULT_RUN = run

def version(sha, timestamp):
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected full commit SHA")
    stamp = dt.datetime.fromtimestamp(int(timestamp),dt.timezone.utc).strftime("%Y%m%d%H%M%S")
    return f"v0.25.5-dev.{stamp}.{sha}"

def tag_version(tag):
    """Application version part of a development tag, for example `0.5.0` for `v0.5.0-dev.<time>.<sha>`."""
    return tag[1:].split("-dev.", 1)[0]

def source_version(sha):
    """Application version a commit builds as, read from that commit's own release tooling; None when it cannot be determined."""
    try:
        text = run("git", "show", f"{sha}:scripts/release/reconcile.py")
    except subprocess.CalledProcessError:
        return None
    match = re.search(r'return f"v([0-9]+\.[0-9]+\.[0-9]+)-dev\.', text)
    return match.group(1) if match else None

def superseded(commits, released, versions):
    """Unreleased commits replaced by a later release of the same version.

    Only the newest build of each version is kept, so a commit that is older than a released commit of its own version
    must not be built again (nor rebuilt after its old release was pruned). Commits whose version is unknown are never
    treated as superseded. `commits` is ordered from oldest to newest.
    """
    newest = {}
    for index, sha in enumerate(commits):
        if sha in released and versions.get(sha):
            newest[versions[sha]] = index
    return {sha for index, sha in enumerate(commits) if sha not in released and versions.get(sha) and newest.get(versions[sha], -1) > index}

def cooldown(failures):
    """Seconds to wait after the last attempt: 6 hours, doubled for every further failure, capped at 7 days."""
    return min(COOLDOWN * 2 ** max(failures - 1, 0), MAX_COOLDOWN)

def workflows_tree(sha):
    """Git tree id of `.github/workflows` at [sha], or None when the directory does not exist."""
    try:
        return run("git","rev-parse",f"{sha}:.github/workflows")
    except subprocess.CalledProcessError:
        return None

def batch_workflow_trees(shas):
    """Resolve `.github/workflows` tree ids for all [shas] in one `git cat-file` invocation."""
    if not shas:
        return {}
    specs = [f"{sha}:.github/workflows" for sha in shas]
    proc = subprocess.run(
        ["git", "cat-file", "--batch-check"],
        input="\n".join(specs) + "\n",
        text=True,
        capture_output=True,
        check=True,
    )
    trees = {}
    for sha, line in zip(shas, proc.stdout.splitlines()):
        parts = line.split()
        trees[sha] = parts[0] if len(parts) >= 2 and parts[1] == "tree" else None
    return trees


def batch_source_versions(shas):
    """Read application versions from `scripts/release/reconcile.py` across [shas] in one `git cat-file` call."""
    if not shas:
        return {}
    specs = [f"{sha}:scripts/release/reconcile.py" for sha in shas]
    proc = subprocess.run(
        ["git", "cat-file", "--batch"],
        input=("\n".join(specs) + "\n").encode("utf-8"),
        capture_output=True,
        check=True,
    )
    data = proc.stdout
    pos = 0
    versions = {}
    for sha in shas:
        nl = data.find(b"\n", pos)
        if nl == -1:
            break
        header = data[pos:nl].decode("utf-8", errors="replace").split()
        pos = nl + 1
        if len(header) >= 3 and header[1] == "blob":
            size = int(header[2])
            body = data[pos : pos + size].decode("utf-8", errors="replace")
            pos += size + 1
            match = re.search(r'return f"v([0-9]+\.[0-9]+\.[0-9]+)-dev\.', body)
            versions[sha] = match.group(1) if match else None
        else:
            versions[sha] = None
    return versions


def unpublishable(commits, released, tree=workflows_tree):
    """Commits the release workflow can never publish.

    The workflow's GITHUB_TOKEN cannot create a branch or tag at a commit whose `.github/workflows` differ from the
    tip of main (HTTP 403 "Resource not accessible by integration", observed for two historical commits while the
    same call at the tip succeeded), so `publish` fails for them and every retry only burns runners.
    Already released commits are not checked.
    """
    if not commits:
        return []
    if tree is workflows_tree and run is _DEFAULT_RUN:
        needed = [sha for sha in commits if sha not in released]
        if commits[-1] not in needed:
            needed.append(commits[-1])
        trees = batch_workflow_trees(needed)
        tip = trees.get(commits[-1])
        return [sha for sha in commits if sha not in released and trees.get(sha) != tip]
    tip = tree(commits[-1])
    return [sha for sha in commits if sha not in released and tree(sha) != tip]

def candidates(commits, released, running, attempted, now, failures=None):
    failures = failures or {}
    eligible = [sha for sha in commits if sha not in released and sha not in running and now-attempted.get(sha,0)>=cooldown(failures.get(sha,0))]
    head = commits[-1] if commits else None
    return sorted(eligible, key=lambda sha: (sha != head, attempted.get(sha,0)))

RELEASE_ENTRY = "qualification-safe-jvm.yaml"
HOLD_PATTERN = "^ModSync-Qualification: phase6-no-release$"


def dispatch_history(repo):
    """Keep old attempts across workflow retirement. Never dispatch from a truncated snapshot."""
    def stamp(second):
        return dt.datetime.fromtimestamp(second, dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    def read(start, end):
        url = f"repos/{repo}/actions/runs?event=workflow_dispatch&per_page=100"
        if end is not None:
            url += f"&created={stamp(start)}..{stamp(end)}"
        pages = json.loads(run("gh", "api", "--paginate", "--slurp", url))
        total = pages[0]["total_count"]
        if total >= 1000:
            # GitHub caps filtered searches. Partition by non-overlapping UTC seconds.
            last = int(dt.datetime.now(dt.timezone.utc).timestamp()) if end is None else end
            if last <= start:
                raise ValueError("unsplittable workflow history")
            mid = (start + last) // 2
            items = read(start, mid) + read(mid + 1, last)
        else:
            items = [item for page in pages for item in page["workflow_runs"]]
        if len(items) != total or len({item["id"] for item in items}) != total:
            raise ValueError("inconsistent workflow history")
        return items

    paths = {".github/workflows/release.yaml", f".github/workflows/{RELEASE_ENTRY}"}
    return [item for item in read(0, None) if item["path"] in paths]


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    commits = run("git","rev-list","--reverse",f"{RELEASE_FLOOR}^..origin/main").splitlines()
    pages = json.loads(run("gh","api","--paginate","--slurp",f"repos/{repo}/releases?per_page=100"))
    import state
    released, invalid, versions = set(), {}, {}
    to_verify = []
    for page in pages:
        for release in page:
            if release['draft'] or not TAG_PATTERN.fullmatch(release['tag_name']):
                continue
            sha = release['tag_name'].rsplit('.', 1)[-1]
            to_verify.append((release, sha))
    if to_verify:
        tag_map = state.resolve_all_tags() if run is _DEFAULT_RUN and hasattr(state, "resolve_all_tags") else None
        ghcr = state.GhcrVerifier() if hasattr(state, "GhcrVerifier") else None

        def verify_one(item):
            release, sha = item
            try:
                if tag_map is not None or ghcr is not None:
                    state.verify_complete(repo, release, sha, tag_map=tag_map, ghcr_client=ghcr)
                else:
                    state.verify_complete(repo, release, sha)
                return sha, tag_version(release['tag_name']), None
            except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
                return sha, None, str(error)

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            for sha, ver, err in pool.map(verify_one, to_verify):
                if err is None:
                    released.add(sha)
                    versions[sha] = ver
                else:
                    invalid[sha] = err
    running, attempted, failed, failures = set(), {}, {}, {}
    for item in dispatch_history(repo):
        match = re.fullmatch(r"release:([0-9a-f]{40})",item["display_title"])
        if not match: continue
        sha=match.group(1)
        if item["status"] in ("queued","in_progress","waiting","pending","requested"): running.add(sha)
        if item.get('conclusion') in ('failure', 'timed_out', 'cancelled', 'action_required'):
            failed.setdefault(sha, item.get('html_url'))
        if item.get('conclusion') in ('failure', 'timed_out'):
            failures[sha] = failures.get(sha, 0) + 1
        at=dt.datetime.fromisoformat(item.get("updated_at", item["created_at"]).replace("Z","+00:00")).timestamp()
        attempted[sha]=max(at,attempted.get(sha,0))
    now=dt.datetime.now(dt.timezone.utc).timestamp()
    skipped = unpublishable(commits, released)
    unreleased = [sha for sha in commits if sha not in released and sha not in versions]
    if unreleased and run is _DEFAULT_RUN:
        versions.update(batch_source_versions(unreleased))
    else:
        for sha in unreleased:
            versions[sha] = source_version(sha)
    replaced = superseded(commits, released, versions)
    held = set(run("git", "--no-replace-objects", "log", "--format=%H", "--grep=" + HOLD_PATTERN,
                   f"{RELEASE_FLOOR}^..origin/main", "--").splitlines())
    selected=candidates([sha for sha in commits if sha not in skipped and sha not in replaced],released,running | held,attempted,now,failures)[:20]
    for sha in selected:
        subprocess.run(["gh","workflow","run",RELEASE_ENTRY,"--ref","main","-f",f"sha={sha}"],check=True)
    print(json.dumps({"reachable":len(commits),"released":len(set(commits)&released),"running":len(running),"dispatched":selected,"failed":failed,"invalidReleases":invalid,"unpublishable":skipped,"superseded":sorted(replaced),"qualificationHolds":sorted(held),"remaining":len(set(commits)-released-set(skipped)-replaced-held)},indent=2))
if __name__ == "__main__": main()
