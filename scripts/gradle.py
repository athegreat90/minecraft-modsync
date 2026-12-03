#!/usr/bin/env python3
"""Pinned, checksum-verified Gradle bootstrap (not the official wrapper JAR)."""
import hashlib, os, pathlib, subprocess, sys, tempfile, urllib.request, zipfile
VERSION = "9.9.3"
SHA256 = "4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b"
root = pathlib.Path(__file__).resolve().parents[1]
cache = root / ".gradle" / "bootstrap"
gradle = cache / ("gradle-" + VERSION) / "bin" / ("gradle.bat" if os.name == "nt" else "gradle")
if not gradle.exists():
    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=cache) as temp:
        archive = pathlib.Path(temp) / "gradle.zip"
        urllib.request.urlretrieve("https://services.gradle.org/distributions/gradle-" + VERSION + "-bin.zip", archive)
        if hashlib.sha256(archive.read_bytes()).hexdigest() != SHA256:
            raise SystemExit("Gradle distribution checksum mismatch")
        with zipfile.ZipFile(archive) as source:
            source.extractall(cache)
    gradle.chmod(0o755)
args = [str(gradle), "--no-daemon", *sys.argv[1:]]
raise SystemExit(subprocess.call(args, cwd=root))
