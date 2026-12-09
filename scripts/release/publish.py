#!/usr/bin/env python3
import concurrent.futures, hashlib, json, os, pathlib, shutil, subprocess, tempfile, uuid, zipfile
from reconcile import TAG_PATTERN, run, version as release_version
from state import required_assets, verify_complete, verify_source


def docker_build_args(component, version, files, staging_dir):
    """Build from prebuilt validated artifacts when the checked-out Dockerfile supports `--target prebuilt`."""
    dockerfile = pathlib.Path('docker') / component / 'Dockerfile'
    if not dockerfile.is_file() or 'AS prebuilt' not in dockerfile.read_text(encoding='utf-8'):
        return ['--file', f'docker/{component}/Dockerfile', '.']
    by_name = {p.name: p for p in files}
    ctx = pathlib.Path(staging_dir) / f'ctx-{component}'
    ctx.mkdir(parents=True, exist_ok=True)
    if component == 'server':
        jar = by_name.get('modsync-server.jar')
        if jar is None:
            return ['--file', f'docker/{component}/Dockerfile', '.']
        shutil.copy2(jar, ctx / 'modsync-server.jar')
        shutil.copy2(pathlib.Path('docker/server/Health.java'), ctx / 'Health.java')
        shutil.copy2(pathlib.Path('docker/server/entrypoint.sh'), ctx / 'entrypoint.sh')
        (ctx / 'entrypoint.sh').chmod(0o755)
    else:
        zip_path = by_name.get(f'modsync-{component}-{version}.zip')
        if zip_path is None:
            return ['--file', f'docker/{component}/Dockerfile', '.']
        with zipfile.ZipFile(zip_path) as zf:
            zf.extractall(ctx / '_unzipped')
        roots = [p for p in (ctx / '_unzipped').iterdir() if p.is_dir()]
        if len(roots) != 1:
            return ['--file', f'docker/{component}/Dockerfile', '.']
        dist_dest = ctx / 'distribution'
        shutil.move(str(roots[0]), str(dist_dest))
        shutil.rmtree(ctx / '_unzipped')
        bin_dir = dist_dest / 'bin'
        if bin_dir.is_dir():
            for script in bin_dir.iterdir():
                if script.is_file() and script.suffix != '.bat':
                    script.chmod(0o755)
        shutil.copy2(pathlib.Path('docker/agent/entrypoint.sh'), ctx / 'entrypoint.sh')
        (ctx / 'entrypoint.sh').chmod(0o755)
    shutil.copy2(dockerfile, ctx / 'Dockerfile')
    return ['--target', 'prebuilt', '--file', str(ctx / 'Dockerfile'), str(ctx)]


def registry_preflight(repo):
    """Ask GHCR for actual push authorization before creating any draft/tag."""
    import base64
    import urllib.parse
    import urllib.request
    owner = repo.split('/')[0].lower()
    credentials = base64.b64encode((os.environ['GITHUB_ACTOR'] + ':' + os.environ['GH_TOKEN']).encode()).decode()
    for component in ('server', 'agent'):
        name = f'{owner}/minecraft-modsync-{component}'
        query = urllib.parse.urlencode({'service': 'ghcr.io', 'scope': f'repository:{name}:pull,push'})
        request = urllib.request.Request('https://ghcr.io/token?' + query, headers={'Authorization': 'Basic ' + credentials})
        with urllib.request.urlopen(request, timeout=30) as response:
            token = json.load(response)['token']
        headers = {'Authorization': 'Bearer ' + token}
        request = urllib.request.Request(f'https://ghcr.io/v2/{name}/blobs/uploads/', headers=headers, method='POST')
        with urllib.request.urlopen(request, timeout=30) as response:
            location = urllib.parse.urljoin('https://ghcr.io', response.headers['Location'])
        if urllib.parse.urlparse(location).netloc != 'ghcr.io':
            raise ValueError('Unexpected registry upload location')
        # GHCR rejects DELETE on upload sessions (405). Creating the scoped
        # session verifies push permission; its empty session expires server-side.


def release_by_tag(repo, tag):
    """Find visible releases and drafts; GitHub's tag endpoint omits drafts."""
    pages = json.loads(run('gh', 'api', '--paginate', '--slurp', f'repos/{repo}/releases?per_page=100'))
    matches = [release for page in pages for release in page if release['tag_name'] == tag]
    if len(matches) != 1:
        raise ValueError(f'Expected exactly one release or draft for {tag}, found {len(matches)}')
    return matches[0]


def preflight(repo):
    # Repository permissions.push describes user access, not the effective
    # contents permission of an Actions installation token. Verify the write API.
    sha = run('git', 'rev-parse', 'HEAD')
    ref = 'heads/modsync-release-preflight-' + uuid.uuid4().hex
    run('gh', 'api', '--method', 'POST', f'repos/{repo}/git/refs', '-f', f'ref=refs/{ref}', '-f', f'sha={sha}')
    try:
        registry_preflight(repo)
    finally:
        run('gh', 'api', '--method', 'DELETE', f'repos/{repo}/git/refs/{ref}')


def identifies_source(version, expected):
    """True when [version] is a well-formed release tag naming the same commit time and SHA as [expected].

    The `vX.Y.Z-dev.` prefix is deliberately not compared: `validate` derives it from the checked-out
    (possibly historical) source, whereas [expected] comes from the current publication tooling.
    The `<UTC stamp>.<full sha>` suffix is what binds a version to its source commit.
    """
    return bool(TAG_PATTERN.fullmatch(version)) and version.split('-dev.', 1)[1] == expected.split('-dev.', 1)[1]


def main():
    version=os.environ["RELEASE_VERSION"]
    sha=run("git","rev-parse","HEAD")
    repo=os.environ["GITHUB_REPOSITORY"]
    expected = release_version(sha, run('git', 'show', '-s', '--format=%ct', 'HEAD'))
    if not identifies_source(version, expected):
        raise ValueError('Release version does not identify source commit')
    pages = json.loads(run('gh', 'api', '--paginate', '--slurp', f'repos/{repo}/releases?per_page=100'))
    matches = [r for page in pages for r in page if r['tag_name'] == version]
    if len(matches) > 1:
        raise ValueError('Duplicate release tags')
    release = matches[0] if matches else None
    remote = run('git', 'ls-remote', 'origin', f'refs/tags/{version}', f'refs/tags/{version}^{{}}')
    if remote:
        from state import tag_source
        if tag_source(repo, version) != sha:
            raise ValueError('Existing immutable tag points to another revision')
    if release:
        verify_source(repo, release, sha)
        if not release['draft']:
            verify_complete(repo, release, sha)
            print('Existing published release verified')
            return
    artifacts=pathlib.Path('artifacts')
    files=sorted(p for p in artifacts.rglob('*') if p.is_file())
    names=[p.name for p in files]
    if len(names)!=len(set(names)):
        raise ValueError('Release asset filename collision')
    if not required_assets(version) - {'release-manifest.json', 'SHA256SUMS'} <= set(names) or any(p.stat().st_size == 0 for p in files):
        raise ValueError('Missing or empty build artifacts')
    preflight(repo)
    if not remote:
        run('gh', 'api', '--method', 'POST', f'repos/{repo}/git/refs', '-f', f'ref=refs/tags/{version}', '-f', f'sha={sha}')
    if not release:
        run('gh', 'release', 'create', version, '--target', sha, '--draft', '--prerelease', '--title', version, '--notes', f'Exact source: {sha}. Development build; see compatibility manifest.')
    # Tags for this unpublished draft can be rebuilt on retry. Published releases never enter this path.
    digests={}
    owner=repo.split('/')[0].lower()
    trivy_cache=pathlib.Path(os.environ.get('TRIVY_CACHE_DIR') or (pathlib.Path(tempfile.gettempdir()) / f'trivy-cache-{os.getpid()}'))
    trivy_cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path=pathlib.Path(tmp)
        for component in ("server","agent"):
            image=f"ghcr.io/{owner}/minecraft-modsync-{component}:{version}"
            metadata=tmp_path/f"{component}-build.json"
            build_target=docker_build_args(component, version, files, tmp_path)
            subprocess.run(["docker","buildx","build","--platform","linux/amd64,linux/arm64","--tag",image,"--build-arg",f"RELEASE_VERSION={version}","--label",f"org.opencontainers.image.revision={sha}","--provenance=true","--sbom=true","--metadata-file",str(metadata),"--push",*build_target],check=True)
            digest=json.loads(metadata.read_text())["containerimage.digest"]
            # Scan the pushed immutable digest; share the Trivy DB cache across images and fail closed on findings.
            subprocess.run(["docker","run","--rm","-v",f"{trivy_cache}:/root/.cache","-e","TRIVY_USERNAME","-e","TRIVY_PASSWORD","aquasec/trivy:0.76.2","image","--exit-code","1","--severity","HIGH,CRITICAL",image.split(':')[0]+"@"+digest],check=True,env={**os.environ,"TRIVY_USERNAME":os.environ["GITHUB_ACTOR"],"TRIVY_PASSWORD":os.environ["GH_TOKEN"]})
            digests[component]={"image":image,"digest":digest}
    checksums={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in files}
    manifest={"version":version,"sourceCommit":sha,"apiProtocol":1,"agentProtocol":1,"minimumClient":"0.1.0","minimumAgent":"0.1.0","images":digests,"artifactChecksums":checksums,"migrationRequirements":"Apply Flyway migrations; retain database, agent/client state and configured CA trust."}
    pathlib.Path("release-manifest.json").write_text(json.dumps(manifest,indent=2)+'\n')
    pathlib.Path("SHA256SUMS").write_text(''.join(f"{h}  {name}\n" for name,h in checksums.items()))
    upload_paths=[*files,pathlib.Path("release-manifest.json"),pathlib.Path("SHA256SUMS")]
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(lambda p: subprocess.run(["gh","release","upload",version,str(p),"--clobber"],check=True), upload_paths))
    release = release_by_tag(repo, version)
    verify_complete(repo, release, sha)
    subprocess.run(["gh","release","edit",version,"--draft=false","--prerelease"],check=True)
    visible = release_by_tag(repo, version)
    if visible['draft'] or not visible['prerelease']:
        raise ValueError('Release did not become a visible prerelease')
    verify_complete(repo, visible, sha)
if __name__ == "__main__": main()
