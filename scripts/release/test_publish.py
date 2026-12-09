import hashlib
import json
import os
import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import publish
import state
from reconcile import version

SHA = 'a' * 40
VERSION = version(SHA, 0)
REPO = 'owner/repo'


class PublicationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.previous = os.getcwd()
        os.chdir(self.temp.name)
        self.addCleanup(os.chdir, self.previous)
        self.env = patch.dict(os.environ, RELEASE_VERSION=VERSION, GITHUB_REPOSITORY=REPO, GITHUB_ACTOR='owner', GH_TOKEN='test')
        self.env.start()
        self.addCleanup(self.env.stop)
        self.release = dict(tag_name=VERSION, target_commitish=SHA, draft=True, prerelease=True, assets=[])
        for name in state.required_assets(VERSION) - {'release-manifest.json', 'SHA256SUMS'}:
            p = pathlib.Path('artifacts') / name
            p.parent.mkdir(exist_ok=True)
            p.write_bytes(b'build')

    def run_command(self, *args):
        if args[:3] == ('git', 'rev-parse', 'HEAD'):
            return SHA
        if args[:2] == ('git', 'show'):
            return '0'
        if args[:2] == ('git', 'ls-remote'):
            return SHA + '\trefs/tags/' + VERSION
        if '--slurp' in args:
            return json.dumps([[self.release]])
        return '{}'

    def test_draft_retry_uploads_and_finalizes_only_after_verification(self):
        def command(*args):
            return self.run_command(*args)
        def process(args, **kwargs):
            if args[:3] == ['docker', 'buildx', 'build']:
                pathlib.Path(args[args.index('--metadata-file') + 1]).write_text(json.dumps({'containerimage.digest': 'sha256:' + 'b'*64}))
            if args[:3] == ['gh', 'release', 'edit']:
                self.release['draft'] = False
        with patch.object(publish, 'run', side_effect=command), patch.object(publish, 'verify_source'), patch.object(publish, 'verify_complete') as verify, patch.object(publish, 'preflight'), patch.object(state, 'tag_source', return_value=SHA), patch.object(publish.subprocess, 'run', side_effect=process) as calls:
            publish.main()
        self.assertEqual(verify.call_count, 2)
        self.assertTrue(any(c.args[0][:3] == ['gh', 'release', 'upload'] for c in calls.call_args_list))
        self.assertFalse(self.release['draft'])

    def test_existing_release_source_mismatch_fails_without_mutation(self):
        self.release['draft'] = False
        with patch.object(publish, 'run', side_effect=self.run_command), patch.object(state, 'tag_source', return_value='b'*40), patch.object(publish.subprocess, 'run') as mutate:
            with self.assertRaises(ValueError):
                publish.main()
            mutate.assert_not_called()

    def version_check_error(self, candidate):
        """Runs main() with a given RELEASE_VERSION and returns the ValueError message; stops right after the version check."""
        with patch.dict(os.environ, RELEASE_VERSION=candidate), patch.object(publish, 'run', side_effect=self.run_command), patch.object(state, 'tag_source', return_value='b'*40), patch.object(publish.subprocess, 'run') as mutate:
            with self.assertRaises(ValueError) as caught:
                publish.main()
            mutate.assert_not_called()
        return str(caught.exception)

    def test_historical_source_keeps_its_own_version_prefix(self):
        # validate() computes the version with the historical commit's own tooling, so an older semver prefix is legitimate.
        historical = 'v0.0.1-dev.' + VERSION.split('-dev.', 1)[1]
        self.assertNotEqual(historical, VERSION)
        self.assertEqual(self.version_check_error(historical), 'Existing immutable tag points to another revision')

    def test_version_must_still_identify_the_source_commit(self):
        stamp, sha = VERSION.split('-dev.', 1)[1].split('.')
        for wrong in (f'v0.0.1-dev.{stamp}.{"b" * 40}', f'v0.0.1-dev.20000101000000.{sha}', f'v0.0.1-dev.{stamp}.{sha[:7]}', 'v0.0.1', VERSION + 'x', 'x' + VERSION):
            with self.subTest(wrong=wrong):
                self.assertEqual(self.version_check_error(wrong), 'Release version does not identify source commit')

    def test_missing_assets_fail_before_preflight(self):
        pathlib.Path('artifacts/modsync-server.jar').unlink()
        with patch.object(publish, 'run', side_effect=self.run_command), patch.object(state, 'tag_source', return_value=SHA), patch.object(publish, 'verify_source'), patch.object(publish, 'preflight') as preflight:
            with self.assertRaises(ValueError):
                publish.main()
            preflight.assert_not_called()

    def test_denied_registry_permission_prevents_publication(self):
        with patch.object(publish, 'run', return_value=SHA) as commands, patch.object(publish, 'registry_preflight', side_effect=PermissionError('GHCR denied')):
            with self.assertRaises(PermissionError):
                publish.preflight(REPO)
            self.assertEqual(commands.call_args.args[3], 'DELETE')
            self.assertIn('/git/refs/heads/modsync-release-preflight-', commands.call_args.args[4])

    def test_repository_permission_required(self):
        def command(*args):
            if args[0] == 'git':
                return SHA
            raise subprocess.CalledProcessError(1, args)
        with patch.object(publish, 'run', side_effect=command), patch.object(publish, 'registry_preflight') as registry:
            with self.assertRaises(subprocess.CalledProcessError):
                publish.preflight(REPO)
            registry.assert_not_called()

    def test_effective_write_permission_probe_is_cleaned_after_success(self):
        with patch.object(publish, 'run', return_value=SHA) as commands, patch.object(publish, 'registry_preflight') as registry:
            publish.preflight(REPO)
            registry.assert_called_once_with(REPO)
            create = commands.call_args_list[1].args
            delete = commands.call_args_list[2].args
            self.assertEqual(create[3], 'POST')
            self.assertEqual(delete[3], 'DELETE')
            self.assertEqual(create[8], 'sha='+SHA)
            self.assertEqual(create[6].removeprefix('ref=refs/'), delete[4].split('/git/refs/',1)[1])

    def test_image_failure_leaves_draft(self):
        with patch.object(publish, 'run', side_effect=self.run_command), patch.object(state, 'tag_source', return_value=SHA), patch.object(publish, 'verify_source'), patch.object(publish, 'preflight'), patch.object(publish.subprocess, 'run', side_effect=subprocess.CalledProcessError(1, 'docker')) as calls:
            with self.assertRaises(subprocess.CalledProcessError):
                publish.main()
            self.assertEqual(calls.call_count, 1)
            self.assertTrue(self.release['draft'])

    def test_incomplete_remote_assets_rejected(self):
        with patch.object(state, 'verify_source'):
            with self.assertRaises(ValueError):
                state.verify_complete(REPO, self.release, SHA)

    def test_complete_release_checks_hashes_and_registry(self):
        from unittest.mock import MagicMock
        checksums = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in pathlib.Path('artifacts').iterdir()}
        manifest = dict(version=VERSION, sourceCommit=SHA, artifactChecksums=checksums, images={c: {'image': f'ghcr.io/owner/minecraft-modsync-{c}:{VERSION}', 'digest': 'sha256:'+'b'*64} for c in ('server', 'agent')})
        pathlib.Path('artifacts/release-manifest.json').write_text(json.dumps(manifest), encoding='utf-8')
        pathlib.Path('artifacts/SHA256SUMS').write_bytes(''.join(f'{h}  {n}\n' for n, h in checksums.items()).encode('utf-8'))
        # Assets without a GitHub-supplied digest fall back to downloading and hashing locally.
        self.release['assets'] = [dict(id=i, name=n, size=5, state='uploaded') for i, n in enumerate(sorted(state.required_assets(VERSION)), 1)]
        def download(args, check, capture_output):
            self.assertEqual(args[1], 'api')
            self.assertIn('/releases/assets/', args[2])
            name = next(a['name'] for a in self.release['assets'] if str(a['id']) == args[2].rsplit('/', 1)[1])
            return subprocess.CompletedProcess(args, 0, stdout=(pathlib.Path('artifacts') / name).read_bytes())
        ghcr = MagicMock()
        with patch.object(state, 'verify_source'), patch.object(state.subprocess, 'run', side_effect=download) as downloads:
            state.verify_complete(REPO, self.release, SHA, ghcr_client=ghcr)
            self.assertEqual(downloads.call_count, len(self.release['assets']))
            self.assertEqual(ghcr.verify_manifest.call_count, 2)

    def test_complete_release_uses_api_digests_without_downloading_binaries(self):
        from unittest.mock import MagicMock
        checksums = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in pathlib.Path('artifacts').iterdir()}
        manifest = dict(version=VERSION, sourceCommit=SHA, artifactChecksums=checksums, images={c: {'image': f'ghcr.io/owner/minecraft-modsync-{c}:{VERSION}', 'digest': 'sha256:'+'b'*64} for c in ('server', 'agent')})
        pathlib.Path('artifacts/release-manifest.json').write_text(json.dumps(manifest), encoding='utf-8')
        pathlib.Path('artifacts/SHA256SUMS').write_bytes(''.join(f'{h}  {n}\n' for n, h in checksums.items()).encode('utf-8'))
        self.release['assets'] = [
            dict(
                id=i,
                name=n,
                size=5,
                state='uploaded',
                **({'digest': f'sha256:{checksums[n]}'} if n in checksums else {}),
            )
            for i, n in enumerate(sorted(state.required_assets(VERSION)), 1)
        ]
        downloaded = []
        def download(args, check, capture_output):
            name = next(a['name'] for a in self.release['assets'] if str(a['id']) == args[2].rsplit('/', 1)[1])
            downloaded.append(name)
            return subprocess.CompletedProcess(args, 0, stdout=(pathlib.Path('artifacts') / name).read_bytes())
        ghcr = MagicMock()
        with patch.object(state, 'verify_source'), patch.object(state.subprocess, 'run', side_effect=download):
            state.verify_complete(REPO, self.release, SHA, ghcr_client=ghcr)
        self.assertEqual(set(downloaded), {'release-manifest.json', 'SHA256SUMS'})
        self.assertEqual(ghcr.verify_manifest.call_count, 2)

    def test_complete_release_rejects_mismatched_api_digest(self):
        from unittest.mock import MagicMock
        checksums = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in pathlib.Path('artifacts').iterdir()}
        manifest = dict(version=VERSION, sourceCommit=SHA, artifactChecksums=checksums, images={c: {'image': f'ghcr.io/owner/minecraft-modsync-{c}:{VERSION}', 'digest': 'sha256:'+'b'*64} for c in ('server', 'agent')})
        pathlib.Path('artifacts/release-manifest.json').write_text(json.dumps(manifest), encoding='utf-8')
        pathlib.Path('artifacts/SHA256SUMS').write_bytes(''.join(f'{h}  {n}\n' for n, h in checksums.items()).encode('utf-8'))
        self.release['assets'] = [
            dict(
                id=i,
                name=n,
                size=5,
                state='uploaded',
                **({'digest': 'sha256:' + ('0' * 64 if n == 'modsync-server.jar' else checksums[n])} if n in checksums else {}),
            )
            for i, n in enumerate(sorted(state.required_assets(VERSION)), 1)
        ]
        def download(args, check, capture_output):
            name = next(a['name'] for a in self.release['assets'] if str(a['id']) == args[2].rsplit('/', 1)[1])
            return subprocess.CompletedProcess(args, 0, stdout=(pathlib.Path('artifacts') / name).read_bytes())
        with patch.object(state, 'verify_source'), patch.object(state.subprocess, 'run', side_effect=download):
            with self.assertRaisesRegex(ValueError, 'Checksum mismatch: modsync-server.jar'):
                state.verify_complete(REPO, self.release, SHA, ghcr_client=MagicMock())

    def test_ghcr_verifier_checks_manifest_head_and_retries_transient_errors(self):
        import io
        import urllib.error
        from unittest.mock import MagicMock
        calls = []
        attempts = {'head': 0}
        def response(request, **kwargs):
            calls.append((request.get_method(), request.full_url))
            if '/token?' in request.full_url:
                res = io.StringIO(json.dumps({'token': 'pull-token'}))
            else:
                attempts['head'] += 1
                if attempts['head'] == 1:
                    raise urllib.error.HTTPError(request.full_url, 503, 'Service Unavailable', {}, None)
                res = MagicMock()
                res.headers = {'Docker-Content-Digest': 'sha256:' + 'b' * 64}
            ctx = MagicMock()
            ctx.__enter__.return_value = res
            return ctx
        with patch('urllib.request.urlopen', side_effect=response), patch('time.sleep'):
            verifier = state.GhcrVerifier()
            verifier.verify_manifest('owner/minecraft-modsync-server', 'sha256:' + 'b' * 64)
            verifier.verify_manifest('owner/minecraft-modsync-server', 'sha256:' + 'b' * 64)
        self.assertEqual(calls[0][0], 'GET')
        self.assertEqual(sum(1 for m, _ in calls if m == 'GET'), 1)
        self.assertEqual(sum(1 for m, _ in calls if m == 'HEAD'), 3)

    def test_ghcr_verifier_rejects_digest_mismatch(self):
        import io
        from unittest.mock import MagicMock
        def response(request, **kwargs):
            if '/token?' in request.full_url:
                res = io.StringIO(json.dumps({'token': 'pull-token'}))
            else:
                res = MagicMock()
                res.headers = {'Docker-Content-Digest': 'sha256:' + 'c' * 64}
            ctx = MagicMock()
            ctx.__enter__.return_value = res
            return ctx
        with patch('urllib.request.urlopen', side_effect=response):
            with self.assertRaisesRegex(ValueError, 'Image digest mismatch'):
                state.GhcrVerifier().verify_manifest('owner/minecraft-modsync-server', 'sha256:' + 'b' * 64)

    def test_resolve_all_tags_peels_annotated_tags(self):
        stdout = (
            f"{'c' * 40} refs/tags/v0.1.0-dev.1\n"
            f"{'d' * 40} refs/tags/v0.1.0-dev.1^{{}}\n"
            f"{'e' * 40} refs/tags/v0.2.0-dev.2\n"
        )
        with patch.object(state.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, stdout=stdout)):
            tags = state.resolve_all_tags()
        self.assertEqual(tags, {'v0.1.0-dev.1': 'd' * 40, 'v0.2.0-dev.2': 'e' * 40})
        self.release['tag_name'] = 'v0.1.0-dev.1'
        self.release['target_commitish'] = 'd' * 40
        state.verify_source(REPO, self.release, 'd' * 40, tag_map=tags)

    def test_registry_preflight_requests_push_and_cleans_upload_sessions(self):
        import io
        from unittest.mock import MagicMock
        calls = []
        def response(request, **kwargs):
            calls.append(request)
            result = MagicMock()
            result.headers = {'Location': '/v2/owner/image/blobs/uploads/session'}
            if '/token?' in request.full_url:
                result = io.StringIO(json.dumps({'token': 'scoped-test-token'}))
            context = MagicMock()
            context.__enter__.return_value = result
            return context
        with patch('urllib.request.urlopen', side_effect=response):
            publish.registry_preflight(REPO)
        self.assertEqual([r.get_method() for r in calls], ['GET', 'POST'] * 2)
        self.assertIn('pull%2Cpush', calls[0].full_url)

    def test_tag_target_mismatch_is_rejected(self):
        self.release['target_commitish'] = 'b'*40
        with patch.object(state, 'tag_source', return_value=SHA):
            with self.assertRaises(ValueError):
                state.verify_source(REPO, self.release, SHA)

    def test_upload_failure_does_not_finalize(self):
        def process(args, **kwargs):
            if args[:3] == ['docker', 'buildx', 'build']:
                pathlib.Path(args[args.index('--metadata-file') + 1]).write_text(json.dumps({'containerimage.digest': 'sha256:' + 'b'*64}))
            if args[:3] == ['gh', 'release', 'upload']:
                raise subprocess.CalledProcessError(1, args)
        with patch.object(publish, 'run', side_effect=self.run_command), patch.object(state, 'tag_source', return_value=SHA), patch.object(publish, 'verify_source'), patch.object(publish, 'preflight'), patch.object(publish.subprocess, 'run', side_effect=process) as calls:
            with self.assertRaises(subprocess.CalledProcessError):
                publish.main()
            self.assertFalse(any(c.args[0][:3] == ['gh', 'release', 'edit'] for c in calls.call_args_list))

    def test_docker_build_uses_prebuilt_target_when_supported_and_falls_back_for_historical_sources(self):
        import zipfile
        pathlib.Path('docker/server').mkdir(parents=True)
        pathlib.Path('docker/agent').mkdir(parents=True)
        pathlib.Path('docker/server/Health.java').write_text('class Health {}')
        pathlib.Path('docker/server/entrypoint.sh').write_text('#!/bin/sh\n')
        pathlib.Path('docker/agent/entrypoint.sh').write_text('#!/bin/sh\n')
        pathlib.Path('docker/server/Dockerfile').write_text('FROM scratch AS prebuilt\n')
        pathlib.Path('docker/agent/Dockerfile').write_text('FROM scratch\n')
        with zipfile.ZipFile(f'artifacts/modsync-agent-{VERSION}.zip', 'w') as zf:
            zf.writestr(f'modsync-agent-{VERSION}/bin/modsync-agent', '#!/bin/sh\n')
        files = sorted(p for p in pathlib.Path('artifacts').rglob('*') if p.is_file())
        with tempfile.TemporaryDirectory() as staging:
            server_args = publish.docker_build_args('server', VERSION, files, staging)
            agent_args = publish.docker_build_args('agent', VERSION, files, staging)
        self.assertEqual(server_args[:2], ['--target', 'prebuilt'])
        self.assertEqual(agent_args, ['--file', 'docker/agent/Dockerfile', '.'])

    def test_trivy_image_scans_share_cache_directory(self):
        trivy_calls = []
        def process(args, **kwargs):
            if args[:3] == ['docker', 'buildx', 'build']:
                pathlib.Path(args[args.index('--metadata-file') + 1]).write_text(json.dumps({'containerimage.digest': 'sha256:' + 'b' * 64}))
            elif args[:2] == ['docker', 'run']:
                trivy_calls.append(args[args.index('-v') + 1])
            elif args[:3] == ['gh', 'release', 'edit']:
                self.release['draft'] = False
        with tempfile.TemporaryDirectory() as cache_dir, patch.dict(os.environ, TRIVY_CACHE_DIR=cache_dir), patch.object(publish, 'run', side_effect=self.run_command), patch.object(publish, 'verify_source'), patch.object(publish, 'verify_complete'), patch.object(publish, 'preflight'), patch.object(state, 'tag_source', return_value=SHA), patch.object(publish.subprocess, 'run', side_effect=process):
            publish.main()
        self.assertEqual(trivy_calls, [f'{cache_dir}:/root/.cache', f'{cache_dir}:/root/.cache'])
