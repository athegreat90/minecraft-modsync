#!/usr/bin/env python3
"""Run Gradle, retrying only when a dependency repository failed transiently.

Usage: gradle_retry.py -- gradle <args>

Attempt 1 uses the normal repositories. Later attempts set MAVEN_MIRROR_URL to FALLBACK_MAVEN_MIRROR, because a retry
from the same rate-limited address does not help. Dependency verification still checks every artifact.
"""
import os
import re
import shutil
import subprocess
import sys
import time

ATTEMPTS = 3
DELAY_SECONDS = 60
# No retry starts after this much time, so the rest of the job still fits in its timeout.
BUDGET_SECONDS = 720

# Gradle names the URL it could not fetch and gives the reason on the same line or one of the next ones. Requiring both
# keeps an HTTP 429 or a reset connection printed by a test from being mistaken for a repository failure.
REPOSITORY_FAILURE = re.compile(
    r"Could not (?:GET|HEAD) 'https?://(?:[^\n]*\n){0,3}?[^\n]*"
    r"(?:Received status code (?:429|50\d) from server|Read timed out|Connect timed out|Connection reset)"
)


def is_transient(output):
    """True when every failure Gradle reports is a transient repository error."""
    if "Dependency verification failed" in output:
        return False
    failures = output.split("* What went wrong:")[1:]
    return bool(failures) and all(REPOSITORY_FAILURE.search(block.split("* Try:")[0]) for block in failures)


def execute(command, env):
    """Run the command, echoing its output as it arrives; returns (exit code, output)."""
    lines = []
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          encoding="utf-8", errors="replace") as process:
        for line in process.stdout:
            sys.stdout.write(line)
            sys.stdout.flush()
            lines.append(line)
    return process.returncode, "".join(lines)


def run(command, env, execute=execute, sleep=time.sleep, clock=time.monotonic, budget=BUDGET_SECONDS):
    start = clock()
    mirror = env.get("FALLBACK_MAVEN_MIRROR")
    for attempt in range(1, ATTEMPTS + 1):
        attempt_env = dict(env)
        if attempt > 1 and mirror:
            attempt_env["MAVEN_MIRROR_URL"] = mirror
            print(f"::warning::Attempt {attempt} resolves dependencies through the fallback Maven mirror", flush=True)
        code, output = execute(command, attempt_env)
        if code == 0:
            status = "DIRECT_SUCCESS" if attempt == 1 else "MIRROR_FALLBACK_SUCCESS"
            break
        if not is_transient(output):
            status = "NON_RETRYABLE_BUILD_FAILURE"
            break
        if attempt == ATTEMPTS or clock() - start + DELAY_SECONDS >= budget:
            status = "REPOSITORY_RETRIES_EXHAUSTED"
            break
        print(f"::warning::Transient repository error on attempt {attempt}, retrying in {DELAY_SECONDS} s", flush=True)
        sleep(DELAY_SECONDS)
    report = f"Gradle dependency resolution: {status} (attempts: {attempt}, {clock() - start:.0f} s)"
    print(report, flush=True)
    if env.get("GITHUB_STEP_SUMMARY"):
        with open(env["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(report + "\n\n")
    return code


def main(argv):
    if len(argv) < 2 or argv[0] != "--":
        raise SystemExit("usage: gradle_retry.py -- <command> [args...]")
    sys.stdout.reconfigure(errors="replace")
    # shutil.which finds gradle.bat on Windows, which CreateProcess does not do for a bare name.
    command = [shutil.which(argv[1]) or argv[1], *argv[2:]]
    return run(command, dict(os.environ))


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
