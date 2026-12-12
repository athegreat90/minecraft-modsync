#!/usr/bin/env python3
"""Publish the native server image as additional tags of the server image, after the JVM release is already published.

Usage: publish_native.py publish   (needs artifacts/native-server-<arch>/ from the native jobs)
       publish_native.py retag     (an image for these inputs exists: only move latest-native to it)

Environment: RELEASE_VERSION, INPUT_IDENTITY, GITHUB_REPOSITORY, GITHUB_ACTOR, GH_TOKEN, optional TRIVY_CACHE_DIR.

The image is packaging only: it copies executables that were compiled, smoke-tested and checksummed by earlier jobs. It is pushed
under a pending tag first, the pushed digest is scanned, and the public tags are created only when the scan passes, so no
unscanned image is ever reachable under a version or `latest-native` tag. JVM tags are never touched.
"""
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

ARCHES = ("amd64", "arm64")
BINARY = "modsync-server"


def image_name(repository):
    return f"ghcr.io/{repository.split('/')[0].lower()}/minecraft-modsync-server"


def public_tags(version, identity):
    return [f"{version}-native", f"native-{identity}", "latest-native"]


def verified_binary(artifacts, arch):
    """The executable of [arch] when it is non-empty and matches the checksum written by the job that built it."""
    folder = pathlib.Path(artifacts) / f"native-server-{arch}"
    binary = folder / BINARY
    expected = (folder / f"{BINARY}.sha256").read_text(encoding="utf-8").split()[0]
    content = binary.read_bytes()
    if not content or hashlib.sha256(content).hexdigest() != expected:
        raise ValueError(f"Native server for {arch} is empty or does not match its checksum")
    return binary


def build_context(artifacts, context, root="."):
    """Lay out the Docker context: <arch>/modsync-server for every architecture, the entrypoint and the Dockerfile."""
    context = pathlib.Path(context)
    for arch in ARCHES:
        (context / arch).mkdir(parents=True)
        shutil.copy2(verified_binary(artifacts, arch), context / arch / BINARY)
    shutil.copy2(pathlib.Path(root, "docker/server/entrypoint.sh"), context / "entrypoint.sh")
    shutil.copy2(pathlib.Path(root, "docker/server/Dockerfile.native"), context / "Dockerfile.native")
    return context


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def publish(env):
    version, identity, image = env["RELEASE_VERSION"], env["INPUT_IDENTITY"], image_name(env["GITHUB_REPOSITORY"])
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    cache = pathlib.Path(env.get("TRIVY_CACHE_DIR") or pathlib.Path(tempfile.gettempdir()) / "trivy-cache")
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        context = build_context("artifacts", pathlib.Path(tmp) / "ctx")
        metadata = pathlib.Path(tmp) / "build.json"
        run("docker", "buildx", "build", "--platform", "linux/amd64,linux/arm64", "--file", str(context / "Dockerfile.native"),
            "--tag", f"{image}:pending-{identity}", "--label", f"org.opencontainers.image.revision={sha}",
            "--label", f"org.opencontainers.image.version={version}", "--label", f"de.alexandermora.modsync.native-inputs={identity}",
            "--provenance=true", "--sbom=true", "--metadata-file", str(metadata), "--push", str(context))
        digest = json.loads(metadata.read_text(encoding="utf-8"))["containerimage.digest"]
    run("docker", "run", "--rm", "-v", f"{cache}:/root/.cache", "-e", "TRIVY_USERNAME", "-e", "TRIVY_PASSWORD", "aquasec/trivy:0.76.2",
        "image", "--exit-code", "1", "--severity", "HIGH,CRITICAL", f"{image}@{digest}",
        env={**os.environ, "TRIVY_USERNAME": env["GITHUB_ACTOR"], "TRIVY_PASSWORD": env["GH_TOKEN"]})
    tags = [arg for tag in public_tags(version, identity) for arg in ("--tag", f"{image}:{tag}")]
    run("docker", "buildx", "imagetools", "create", *tags, f"{image}@{digest}")
    print(f"published {image}@{digest} as {', '.join(public_tags(version, identity))}")


def retag(env):
    image = image_name(env["GITHUB_REPOSITORY"])
    run("docker", "buildx", "imagetools", "create", "--tag", f"{image}:latest-native", f"{image}:native-{env['INPUT_IDENTITY']}")
    print(f"latest-native now follows native-{env['INPUT_IDENTITY']}")


if __name__ == "__main__":
    {"publish": publish, "retag": retag}[sys.argv[1]](os.environ)
