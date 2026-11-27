"""Archive this completed local run once; use portable_audit.py for subsequent read-only review."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

REPO = Path.cwd()
WORK = REPO / '.work/player-state-durability-20261127'
DEST = REPO / 'docs/evidence/player-state/durability-20261127'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')


head = subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
assert head.startswith('9af3dd3')
builds = json.loads((WORK / 'builds.json').read_text())
assert builds['finished_at'] and all(c['returncode'] == 0 for c in builds['commands'])
source_files = json.loads((WORK / 'source-files.json').read_text())
for name, expected in source_files.items():
    assert sha(REPO / name) == expected, name
DEST.mkdir(parents=True, exist_ok=False)
changed = subprocess.check_output(['git', 'diff-tree', '--no-commit-id', '--name-only', '-r', head], text=True).splitlines()
source = set(changed) | {'stargenesis-paper/src/main/resources/config.yml',
    'stargenesis-paper/src/test/java/dev/stargenesis/paper/PlayerStateFileStoreTest.java',
    'scripts/player_state_recovery_smoke.mjs', 'scripts/server_benchmark.mjs', 'scripts/protocol_proxy_smoke_helpers.mjs'}
for name in sorted(source):
    assert (REPO / name).read_bytes() == subprocess.check_output(['git', 'show', head + ':' + name])
    copy(REPO / name, 'source/' + name)
reference = []
for name in subprocess.check_output(['git', 'ls-files'], text=True).splitlines():
    if name == 'pom.xml' or name.startswith('stargenesis-') and ('/src/main/' in name or name.endswith('/pom.xml')):
        assert (REPO / name).read_bytes() == subprocess.check_output(['git', 'show', head + ':' + name])
        reference.append({'path': name, 'sha256': sha(REPO / name), 'bytes': (REPO / name).stat().st_size})
write(DEST / 'source-reference.json', {'commit': head, 'files': reference})
(DEST / 'change.patch').write_bytes(subprocess.check_output(['git', 'show', '--format=fuller', '--binary', head]))
for name in ['builds.json', 'class-diff.json', 'source-files.json', 'independent-review.json',
             'boundaries.log', 'python.log', 'verify-java21.log', 'verify-java25.log',
             'node-java21.log', 'node-java25.log', 'review_candidate.py', 'review_clones.py',
             'review_grid.py', 'review_ecology.py', 'portable_audit.py', 'archive_completed.py']:
    copy(WORK / name, name)
pids = {c['pid'] for c in builds['commands']}
for version in ['21', '25']:
    assert sha(WORK / f'java{version}/plugin.jar') == builds['builds'][version]['plugin_sha256']
    for path in (WORK / f'java{version}/reports').rglob('TEST-*PlayerState*.xml'):
        copy(path, f'java{version}/reports/{path.name}')
    folder = WORK / f'syscalls-java{version}'
    result = json.loads((folder / 'result.json').read_text())
    assert result['passed'] and len(result['cases']) == 8
    pids.update(c['pid'] for c in result['commands'])
    for path in folder.rglob('*'):
        if path.is_file() and path.suffix in ['.json', '.stdout', '.stderr', '.strace', '.state']:
            copy(path, f'syscalls-java{version}/' + str(path.relative_to(folder)))
for kind, worker in [('paper', 3010431), ('folia', 3010432)]:
    folder = WORK / kind
    result = json.loads((folder / 'result.json').read_text())
    assert result['passed'] and result['lifecycle'] == 'completed' and len(result['checks']) == 59
    assert all(result['checks'].values()) and not result.get('error') and not result.get('cleanup_error')
    assert result['plugin_sha256'] == builds['builds']['21']['plugin_sha256']
    assert result['script_sha256'] == sha(REPO / 'scripts/player_state_recovery_smoke.mjs')
    pids.add(worker)
    for life in result['lifecycles']:
        pids.add(life['pid'])
        assert life['exit_code'] == 0 or life['signal'] == 'SIGKILL'
    for name in ['result.json', 'server.log', 'commands.log', 'server.properties', 'ops.json']:
        copy(folder / name, kind + '/' + name)
    copy(folder / 'plugins/StarGenesis/config.yml', kind + '/config.yml')
    for name in ['checkpoints', 'legacy-playerdata']:
        for path in (folder / name).iterdir():
            if path.is_file():
                copy(path, kind + '/' + name + '/' + path.name)
assert not [pid for pid in pids if Path('/proc', str(pid)).exists()]
summary = {
    'source_commit': head, 'source_parent': builds['source_parent'],
    'archived_at': datetime.now(timezone.utc).isoformat(), 'builds': builds['builds'],
    'syscall_cases_per_jdk': 8, 'node_tests_per_jdk': 135, 'python_tests': 32,
    'personal_recovery': json.loads((WORK / 'independent-review.json').read_text()),
    'cleanup': {'recorded_pids': sorted(pids), 'all_recorded_pids_exited': True},
    'scope': [
        'POSIX parent-directory durability and uncertain-commit fencing for personal state only.',
        'Two JDKs, eight actual syscall-fault scenarios each; independent decoding checks complete old/new records.',
        'Java 21 Paper/Folia eight-domain PDC migration and recovery: two offline clients, three lifecycles per flavor.',
        'Independent checks cover 50 personal snapshots, exact PDC fields, grid replay, design/ecology hashes and conservation.',
        'No real players, physical power loss, non-POSIX directory durability, full proxy matrix or new performance acceptance.',
        'No change to other persistent stores, real settlement, SDK contracts, provider authorization or formal release.',
        'Original 20261127 benchmark/release/Java25-runtime evidence remains bound to f1fc750, not this candidate.',
        'Build coordinator corrected a nonexistent validator artifact path after a successful Java 21 build; passed build was not rerun.',
    ],
}
summary['files'] = [{'path': str(path.relative_to(DEST)), 'sha256': sha(path), 'bytes': path.stat().st_size}
                    for path in sorted(DEST.rglob('*')) if path.is_file()]
manifest = DEST.with_suffix('.json')
write(manifest, summary)
subprocess.run(['python3', '-B', str(DEST / 'portable_audit.py'), str(manifest)], check=True)
print(json.dumps({'manifest': str(manifest.relative_to(REPO)), 'files': len(summary['files']), 'recorded_pids_exited': len(pids)}))
