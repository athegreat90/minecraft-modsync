"""Render the hosted HOME prefix in generated Validate reports before upload."""
import os
from pathlib import Path
import stat
import tempfile


def reports():
    # Match the validation-evidence upload, including XML shared with sonar-inputs.
    for pattern in ("**/build/reports/tests", "**/build/test-results/test",
                    "build/reports/problems"):
        for directory in Path(".").glob(pattern):
            if directory.is_symlink() or directory.resolve() != Path.cwd() / directory:
                raise ValueError("linked report directory")
            if not directory.is_dir():
                raise ValueError("invalid report directory")
            if pattern.endswith("/test"):
                yield from directory.glob("*.xml")
            else:
                for path in directory.rglob("*"):
                    if path.is_symlink() or not path.is_dir():
                        yield path


def render(path, prefix):
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise ValueError("linked or non-regular report")
    if path.resolve() != Path.cwd() / path:
        raise ValueError("report outside its expected location")
    original = path.read_bytes()
    if prefix not in original:
        return 0
    if path.suffix.lower() not in {".xml", ".html", ".js", ".css", ".json", ".txt"}:
        raise ValueError("unexpected report type with a hosted path")
    original.decode("utf-8")
    rendered = original.replace(prefix, b"HOSTED_HOME/")
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        pending = Path(tmp.name)
        try:
            tmp.write(rendered)
            tmp.close()
            pending.chmod(stat.S_IMODE(info.st_mode))
            pending.replace(path)
        finally:
            pending.unlink(missing_ok=True)
    return original.count(prefix)


def main():
    home = os.environ.get("HOME")
    if os.environ.get("EXECUTOR") != "github-hosted" or home != str(Path("/home") / "runner"):
        raise SystemExit("Unexpected execution environment for hosted reports")
    # Keep every failure, file suffix, line number and test verdict. No blanket
    # replacement of other users, credentials, or even similarly named accounts.
    prefix = os.fsencode(home + "/")
    total = sum(render(path, prefix) for path in sorted(set(reports())))
    print(f"Hosted directory prefixes rendered in reports: {total}")


if __name__ == "__main__":
    main()
