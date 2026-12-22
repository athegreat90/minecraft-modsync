import hashlib
import os
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import publish_native

ROOT = pathlib.Path(__file__).resolve().parents[2]


def write_artifacts(base, content=b"binary", tamper_arm=False):
    for arch in publish_native.ARCHES:
        folder = pathlib.Path(base) / f"native-server-{arch}"
        folder.mkdir(parents=True)
        (folder / "modsync-server").write_bytes(content)
        digest = hashlib.sha256(b"other" if tamper_arm and arch == "arm64" else content).hexdigest()
        (folder / "modsync-server.sha256").write_text(f"{digest}  modsync-server\n", encoding="utf-8")


class PublishNativeTest(unittest.TestCase):
    def test_public_tags_never_include_a_jvm_tag(self):
        tags = publish_native.public_tags("v0.22.10-dev.1.abc", "0123456789abcdef")
        self.assertEqual(tags, ["v0.22.10-dev.1.abc-native", "native-0123456789abcdef", "latest-native"])
        self.assertTrue(all("native" in tag for tag in tags))

    def test_image_name_is_the_lower_cased_owner_server_image(self):
        self.assertEqual(publish_native.image_name("Owner/repo"), "ghcr.io/owner/minecraft-modsync-server")

    def test_context_has_both_architectures_the_entrypoint_and_the_dockerfile(self):
        with tempfile.TemporaryDirectory() as tmp:
            write_artifacts(pathlib.Path(tmp, "artifacts"))
            context = publish_native.build_context(pathlib.Path(tmp, "artifacts"), pathlib.Path(tmp, "ctx"), ROOT)
            for expected in ("amd64/modsync-server", "arm64/modsync-server", "entrypoint.sh", "Dockerfile.native"):
                self.assertTrue((context / expected).is_file(), expected)

    def test_a_binary_that_does_not_match_its_checksum_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            write_artifacts(pathlib.Path(tmp, "artifacts"), tamper_arm=True)
            with self.assertRaisesRegex(ValueError, "arm64"):
                publish_native.build_context(pathlib.Path(tmp, "artifacts"), pathlib.Path(tmp, "ctx"), ROOT)

    def test_an_empty_binary_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            write_artifacts(pathlib.Path(tmp, "artifacts"), content=b"")
            with self.assertRaises(ValueError):
                publish_native.verified_binary(pathlib.Path(tmp, "artifacts"), "amd64")

    def test_the_dockerfile_only_packages(self):
        text = (ROOT / "docker/server/Dockerfile.native").read_text(encoding="utf-8")
        runs = [line for line in text.splitlines() if line.startswith("RUN ")]
        # The one RUN refreshes OS packages; nothing here may build, install dependencies or compile.
        self.assertEqual(runs, ["RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/*"])
        for forbidden in ("gradle", "npm", "native-image", "javac", "curl", "wget "):
            self.assertNotIn(forbidden, "\n".join(runs))


if __name__ == "__main__":
    unittest.main()
