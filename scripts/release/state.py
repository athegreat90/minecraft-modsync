"""Immutable release evidence shared by reconciliation and publication."""
import base64
import hashlib
import json
import os
import pathlib
import re
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from reconcile import run

PLATFORMS = ('linux-x64', 'linux-arm64', 'windows-x64')
MANIFEST_ACCEPT = ', '.join((
    'application/vnd.oci.image.index.v1+json',
    'application/vnd.docker.distribution.manifest.list.v2+json',
    'application/vnd.oci.image.manifest.v1+json',
    'application/vnd.docker.distribution.manifest.v2+json',
))


class GhcrVerifier:
    """Verify published GHCR image digests directly via Registry v2 HTTP HEAD with cached tokens."""

    def __init__(self, timeout=30, attempts=3):
        self.timeout = timeout
        self.attempts = attempts
        self._tokens = {}
        self._lock = threading.Lock()

    def _auth_header(self):
        actor = os.environ.get('GITHUB_ACTOR', '')
        token = os.environ.get('GH_TOKEN', '')
        if not actor or not token:
            return {}
        credentials = base64.b64encode(f'{actor}:{token}'.encode()).decode()
        return {'Authorization': f'Basic {credentials}'}

    def _token(self, repository, refresh=False):
        with self._lock:
            if not refresh and repository in self._tokens:
                return self._tokens[repository]
        query = urllib.parse.urlencode({'service': 'ghcr.io', 'scope': f'repository:{repository}:pull'})
        request = urllib.request.Request(f'https://ghcr.io/token?{query}', headers=self._auth_header())
        with urllib.request.urlopen(request, timeout=self.timeout) as response:
            token = json.load(response)['token']
        with self._lock:
            self._tokens[repository] = token
        return token

    def verify_manifest(self, repository, digest):
        url = f'https://ghcr.io/v2/{repository}/manifests/{digest}'
        refresh = False
        for attempt in range(self.attempts):
            token = self._token(repository, refresh=refresh)
            request = urllib.request.Request(
                url,
                headers={'Authorization': f'Bearer {token}', 'Accept': MANIFEST_ACCEPT},
                method='HEAD',
            )
            try:
                with urllib.request.urlopen(request, timeout=self.timeout) as response:
                    actual = response.headers.get('Docker-Content-Digest')
                    if actual and actual != digest:
                        raise ValueError(f'Image digest mismatch for {repository}: expected {digest}, got {actual}')
                    return
            except urllib.error.HTTPError as error:
                code = error.code
                error.close()
                if code == 401 and not refresh:
                    refresh = True
                    continue
                if code in (429, 500, 502, 503, 504) and attempt + 1 < self.attempts:
                    time.sleep(0.5 * (2 ** attempt))
                    continue
                raise ValueError(f'GHCR manifest check failed for {repository}@{digest}: HTTP {code}') from error
            except (urllib.error.URLError, TimeoutError) as error:
                if attempt + 1 < self.attempts:
                    time.sleep(0.5 * (2 ** attempt))
                    continue
                raise ValueError(f'GHCR manifest check failed for {repository}@{digest}: {error}') from error


def resolve_all_tags():
    """Return a mapping of local tag name -> resolved commit SHA (peeling annotated tags)."""
    result = subprocess.run(['git', 'show-ref', '--tags', '-d'], text=True, capture_output=True)
    if result.returncode != 0 or not result.stdout.strip():
        return {}
    tags = {}
    for line in result.stdout.splitlines():
        parts = line.split(None, 1)
        if len(parts) != 2 or not parts[1].startswith('refs/tags/'):
            continue
        sha, ref = parts[0], parts[1][len('refs/tags/'):]
        if ref.endswith('^{}'):
            tags[ref[:-3]] = sha
        else:
            tags.setdefault(ref, sha)
    return tags


def _download_asset(repo, asset_id):
    result = subprocess.run(
        ['gh', 'api', f'repos/{repo}/releases/assets/{asset_id}', '-H', 'Accept: application/octet-stream'],
        check=True,
        capture_output=True,
    )
    return result.stdout


def required_assets(version):
    names = {'modsync-server.jar', 'release-manifest.json', 'SHA256SUMS'}
    names.update(f'modsync-{component}-{version}.zip' for component in ('agent', 'client', 'client-tui'))
    for platform in PLATFORMS:
        suffix = '.exe' if platform.startswith('windows') else ''
        names.update(f'{component}-{platform}{suffix}' for component in ('modsync', 'modsync-agent'))
        names.add(f'benchmark-{platform}.json')
    return names


def tag_source(repo, tag):
    ref = json.loads(run('gh', 'api', f'repos/{repo}/git/ref/tags/{tag}'))['object']
    for _ in range(10):
        if ref['type'] == 'commit':
            return ref['sha']
        if ref['type'] != 'tag':
            break
        ref = json.loads(run('gh', 'api', f'repos/{repo}/git/tags/{ref["sha"]}'))['object']
    raise ValueError('Tag does not resolve to a commit')


def verify_source(repo, release, sha, tag_map=None):
    tag = release['tag_name']
    resolved = tag_map.get(tag) if tag_map is not None else None
    if resolved is None:
        resolved = tag_source(repo, tag)
    if release['target_commitish'] != sha or resolved != sha:
        raise ValueError('Release target or immutable tag differs from expected source')


def verify_complete(repo, release, sha, *, tag_map=None, ghcr_client=None):
    verify_source(repo, release, sha, tag_map=tag_map)
    tag = release['tag_name']
    assets = release['assets']
    names = [a['name'] for a in assets]
    if len(names) != len(set(names)) or not required_assets(tag) <= set(names):
        raise ValueError('Missing or duplicate release assets')
    if any(a['size'] <= 0 or a['state'] != 'uploaded' for a in assets):
        raise ValueError('Incomplete uploaded assets')
    by_name = {}
    for asset in assets:
        name = asset['name']
        if pathlib.Path(name).name != name:
            raise ValueError('Invalid release asset filename')
        by_name[name] = asset
    manifest = json.loads(_download_asset(repo, by_name['release-manifest.json']['id']).decode('utf-8'))
    if manifest['sourceCommit'] != sha or manifest['version'] != tag:
        raise ValueError('Manifest source/version mismatch')
    checksums = manifest['artifactChecksums']
    expected = set(names) - {'release-manifest.json', 'SHA256SUMS'}
    if set(checksums) != expected:
        raise ValueError('Manifest does not cover every artifact')
    sums_text = _download_asset(repo, by_name['SHA256SUMS']['id']).decode('utf-8')
    if sums_text != ''.join(f'{h}  {name}\n' for name, h in checksums.items()):
        raise ValueError('Checksum index mismatch')
    for name, checksum in checksums.items():
        asset = by_name[name]
        digest = asset.get('digest')
        if digest:
            if not re.fullmatch(r'sha256:[0-9a-f]{64}', digest) or digest != f'sha256:{checksum}':
                raise ValueError(f'Checksum mismatch: {name}')
        else:
            if hashlib.sha256(_download_asset(repo, asset['id'])).hexdigest() != checksum:
                raise ValueError(f'Checksum mismatch: {name}')
    if set(manifest['images']) != {'agent', 'server'}:
        raise ValueError('Missing image digests')
    verifier = ghcr_client or GhcrVerifier()
    owner = repo.split('/')[0].lower()
    for component, image in manifest['images'].items():
        expected_image = f'ghcr.io/{owner}/minecraft-modsync-{component}:{tag}'
        if image['image'] != expected_image or not re.fullmatch(r'sha256:[0-9a-f]{64}', image['digest']):
            raise ValueError('Invalid image identity')
        verifier.verify_manifest(f'{owner}/minecraft-modsync-{component}', image['digest'])
    return manifest
