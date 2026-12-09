#!/usr/bin/env python3
"""Pinned, checksum-verified Gradle bootstrap reading the wrapper properties as single source of truth."""
import hashlib, os, pathlib, re, subprocess, sys, tempfile, urllib.request, zipfile

root = pathlib.Path(__file__).resolve().parents[1]
props = (root / "gradle" / "wrapper" / "gradle-wrapper.properties").read_text(encoding="utf-8")
url_match = re.search(r"^distributionUrl=(.+)$", props, re.MULTILINE)
sha_match = re.search(r"^distributionSha256Sum=([0-9a-f]{64})$", props, re.MULTILINE)
if not url_match or not sha_match:
    raise SystemExit("Missing distributionUrl or distributionSha256Sum in gradle-wrapper.properties")
DIST_URL = url_match.group(1).strip().replace("\\:", ":")
VERSION_MATCH = re.search(r"gradle-([0-9][0-9.]*)-(?:bin|all)\.zip$", DIST_URL)
if not VERSION_MATCH:
    raise SystemExit(f"Cannot parse Gradle version from {DIST_URL}")
VERSION = VERSION_MATCH.group(1)
SHA256 = sha_match.group(1)
cache = root / ".gradle" / "bootstrap"
gradle = cache / ("gradle-" + VERSION) / "bin" / ("gradle.bat" if os.name == "nt" else "gradle")
if not gradle.exists():
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=cache) as temp:
        archive = pathlib.Path(temp) / "gradle.zip"
        urllib.request.urlretrieve(DIST_URL, archive)
        if hashlib.sha256(archive.read_bytes()).hexdigest() != SHA256:
            raise SystemExit("Gradle distribution checksum mismatch")
        with zipfile.ZipFile(archive) as source:
            source.extractall(cache)
    gradle.chmod(0o755)
args = [str(gradle), "--no-daemon", *sys.argv[1:]]
raise SystemExit(subprocess.call(args, cwd=root))
