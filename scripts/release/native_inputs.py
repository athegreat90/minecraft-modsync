#!/usr/bin/env python3
"""Identify the inputs of a native server build, so an unchanged input set is compiled once and then reused.

Usage: native_inputs.py <sha> <graalvm-version>   (prints a 16 character hex identity)

The identity covers the committed content (git object ids, so line endings and file modes cannot differ between machines)
of everything that reaches the server executable: its Gradle modules, the front end, the build logic and Gradle metadata
(dependency verification, plugin and Native Build Tools versions), the OpenAPI document packaged as a resource, and the
packaging and workflow files of the native pipeline. The agent, the client and the TUI are excluded. The release version is
deliberately not part of it: a commit that changes none of these inputs must not compile again.
"""
import hashlib
import subprocess
import sys

INCLUDED = (
    "modsync-", "frontend/", "build-logic/", "gradle/", "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
    "docs/architecture/openapi.json", "docker/server/Dockerfile.native", "docker/server/entrypoint.sh",
    "scripts/integration/native_smoke.py", ".github/workflows/native-server.yaml", ".github/workflows/qualification-safe-native.yaml",
)
EXCLUDED = ("modsync-agent/", "modsync-client/", "modsync-client-tui/")


def selected(path):
    """True when [path] is an input of the server executable (INCLUDED entries match as prefixes)."""
    return path.startswith(INCLUDED) and not path.startswith(EXCLUDED)


def identity(tree_listing, graalvm):
    """16 hex characters naming the listed git objects built with [graalvm]."""
    digest = hashlib.sha256()
    digest.update(graalvm.encode())
    digest.update(b"\0")
    digest.update(tree_listing.encode())
    return digest.hexdigest()[:16]


def listing(sha):
    """The `mode type object<TAB>path` lines of the selected files of commit [sha]."""
    lines = subprocess.check_output(["git", "ls-tree", "-r", sha], text=True).splitlines()
    return "".join(line + "\n" for line in lines if selected(line.split("\t", 1)[1]))


if __name__ == "__main__":
    print(identity(listing(sys.argv[1]), sys.argv[2]))
