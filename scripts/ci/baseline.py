#!/usr/bin/env python3
"""Record a reproducible GitHub Actions timing baseline.

Usage: baseline.py [--runs 20] [--output docs/performance/baseline-<date>.json] [--workflows validate development-release ...]

Reads only completed, successful runs through `gh api` (cancelled and failed runs are counted apart, never mixed into the
durations) and groups them by workflow and event. A workflow with too few samples gets no percentile it cannot support.
Queue time, cache hit ratio and step timings that the API does not report are left out, never estimated.
"""
import argparse
import datetime
import json
import math
import subprocess
import sys

WORKFLOWS = ("ci", "release", "sonar-pull-request", "reconcile")  # workflow file names under .github/workflows
MIN_P90 = 10
MIN_P95 = 20


def parse_time(value):
    return datetime.datetime.fromisoformat(value.replace("Z", "+00:00"))


def seconds(start, end):
    return round((parse_time(end) - parse_time(start)).total_seconds())


def percentile(values, fraction):
    """Nearest-rank percentile of a non-empty list."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(fraction * len(ordered)) - 1)]


def summarize(values):
    """Median, P90 and P95 only where the sample size supports them; always min, max and total."""
    if not values:
        return {"samples": 0}
    out = {"samples": len(values), "min": min(values), "max": max(values), "total": sum(values), "p50": percentile(values, 0.5)}
    if len(values) >= MIN_P90:
        out["p90"] = percentile(values, 0.9)
    if len(values) >= MIN_P95:
        out["p95"] = percentile(values, 0.95)
    return out


def gh(*args):
    return json.loads(subprocess.check_output(["gh", "api", *args], text=True))


def collect(workflow, limit):
    runs = gh(f"repos/{{owner}}/{{repo}}/actions/workflows/{workflow}.yaml/runs", "-X", "GET", "-f", f"per_page={limit}",
              "-f", "status=completed")["workflow_runs"]
    ok = [r for r in runs if r["conclusion"] == "success"]
    by_event, jobs = {}, {}
    for run in ok:
        by_event.setdefault(run["event"], []).append(seconds(run["run_started_at"], run["updated_at"]))
        for job in gh(f"repos/{{owner}}/{{repo}}/actions/runs/{run['id']}/jobs", "-X", "GET", "-f", "per_page=100")["jobs"]:
            if job["conclusion"] == "success" and job["started_at"] and job["completed_at"]:
                name = job["name"].split(" (")[0]
                jobs.setdefault(name, []).append(seconds(job["started_at"], job["completed_at"]))
    return {
        "successful_runs": [{"id": r["id"], "event": r["event"], "sha": r["head_sha"], "url": r["html_url"]} for r in ok],
        "not_successful": len(runs) - len(ok),
        "wall_clock_seconds_by_event": {event: summarize(v) for event, v in by_event.items()},
        "job_seconds": {name: summarize(v) for name, v in jobs.items()},
        "runner_seconds_total": sum(sum(v) for v in jobs.values()),
    }


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--runs", type=int, default=20)
    parser.add_argument("--output", default=f"docs/performance/baseline-{datetime.date.today().isoformat()}.json")
    parser.add_argument("--workflows", nargs="+", default=list(WORKFLOWS))
    args = parser.parse_args(argv)
    result = {"generated": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
              "workflows": {w: collect(w, args.runs) for w in args.workflows}}
    with open(args.output, "w", encoding="utf-8") as handle:
        json.dump(result, handle, indent=2)
        handle.write("\n")
    print(f"wrote {args.output}")


if __name__ == "__main__":
    main(sys.argv[1:])
