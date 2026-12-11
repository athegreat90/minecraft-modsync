#!/usr/bin/env python3
from pathlib import Path
root=Path(__file__).resolve().parents[1]
for name in ('domain','protocol','agent','client','scanner','resolver'):
    for path in (root/f'modsync-{name}').rglob('*.kt*'):
        source=path.read_text()
        assert 'org.springframework' not in source, path
        assert 'org.mariadb' not in source, path
        assert 'modsync-server' not in source, path
for name in ('agent','client'):
    source=(root/f'docker/{name}/compose.yaml').read_text() if name=='agent' else ''
    assert 'docker.sock' not in source
    if name=='agent': assert ':ro' in source and 'ports:' not in source
updates=(root/'docker/agent/compose.updates.yaml').read_text()
assert not any(word in updates for word in ('ports:','docker.sock','privileged','cap_add','user:','read_only: false'))
server=(root/'docker/server/compose.yaml').read_text()
assert '5432' not in server and 'mariadb:11.4.14' in server
# YAML splits an unquoted flow item at its commas, which turns tmpfs options into extra mount paths.
for path in [*root.glob('docker/*/compose.yaml'),*root.glob('scripts/deploy/*/compose.yml')]:
    for line in path.read_text().splitlines():
        assert not line.strip().startswith('tmpfs:') or '["' in line, f'quote the tmpfs value in {path}'
print('Module and deployment boundary checks passed')
