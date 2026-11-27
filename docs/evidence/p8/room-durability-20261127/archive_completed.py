"""Archive completed arena storage checks, excluding worlds, dependencies and credentials."""
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p8/room-durability-20261127'
MANIFEST = DEST.with_suffix('.json')
assert not DEST.exists() and not MANIFEST.exists()


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


pids = {}
for version in ['21', '25']:
    raw = json.loads((WORK / ('syscalls-java' + version) / 'result.json').read_text())
    assert raw['passed']
    for command in raw['commands']:
        assert command['returncode'] == 0
        pids.setdefault(command['pid'], []).append('native-java' + version)
for mode in ['room', 'cluster']:
    for kind in ['paper', 'folia']:
        name = mode + '-' + kind + '-01'
        worker = json.loads((WORK / (name + '-worker.json')).read_text())
        assert worker['exit_code'] == 0
        for field in ['worker_pid', 'coordinator_pid']:
            pids.setdefault(worker[field], []).append(name + ':' + field)
        raw = json.loads((WORK / 'review' / name / 'result.json').read_text())
        assert raw['passed'] and all(raw['checks'].values())
        processes = raw['lifecycles'] if mode == 'room' else [*raw['servers'].values(), *raw['intentional_restarts']]
        for process in processes:
            assert process['exit_code'] == 0 or process['signal'] == 'SIGKILL'
            pids.setdefault(process['pid'], []).append(name + ':runtime')
        if mode == 'cluster':
            cleanup = raw['cluster_cleanup']
            assert cleanup['process_exit_code'] == 0
            for process in cleanup['closed']:
                assert process['exit_code'] is not None
                pids.setdefault(process['pid'], []).append(name + ':etcd')
observed = {'observed_at': time.time(), 'processes': [
    {'pid': pid, 'sources': labels, 'present_at_observation': Path('/proc/' + str(pid)).exists()}
    for pid, labels in sorted(pids.items())]}
assert all(not item['present_at_observation'] for item in observed['processes'])
(WORK / 'owned-processes.json').write_text(json.dumps(observed, indent=2) + '\n')

for version in ['21', '25']:
    for path in (WORK / ('java' + version)).rglob('*'):
        if path.is_file() and path.suffix in ['.json', '.xml']:
            copy(path, path.relative_to(WORK))
    for path in (WORK / ('syscalls-java' + version)).rglob('*'):
        relative = path.relative_to(WORK / ('syscalls-java' + version))
        if path.is_file() and 'classes' not in relative.parts and 'plugin' not in relative.parts:
            copy(path, path.relative_to(WORK))
    path = WORK / ('native-java' + version + '-review.json')
    copy(path, path.name)
for path in WORK.glob('*.log'):
    copy(path, path.name)
for name in ['plan.json', 'owned-processes.json', 'review_native.py', 'portable_audit.py', 'build.py',
             'archive_completed.py', 'run_check.py', 'stage_room_review.py', 'stage_cluster_review.py',
             'source-reference.json', 'upstream-release-recheck.json']:
    copy(WORK / name, name)
for subdir in ['previous', 'pre-correction', 'source']:
    for path in (WORK / subdir).rglob('*'):
        if path.is_file():
            copy(path, path.relative_to(WORK))
for path in (WORK / 'review').glob('*.py'):
    copy(path, 'review/' + path.name)
secrets = []
for mode in ['room', 'cluster']:
    for kind in ['paper', 'folia']:
        name = mode + '-' + kind + '-01'
        for suffix in ['-worker.json', '-independent-review.json']:
            copy(WORK / (name + suffix), name + suffix)
        for path in (WORK / 'review' / name).rglob('*'):
            if path.is_file():
                copy(path, path.relative_to(WORK))
        if mode == 'cluster':
            config = (WORK / name / 'hub_a/plugins/StarGenesis/config.yml').read_text()
            secret, = re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$', config, re.M)
            secrets.append(secret.encode())
            for server in ['hub_a', 'hub_b']:
                config = (WORK / name / server / 'plugins/StarGenesis/config.yml').read_text()
                assert 'allow-real-settlement: false' in config
                target = DEST / 'review' / name / server / 'config-redacted.yml'
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(config.replace(secret, 'EPHEMERAL_LOCAL_TEST_KEY_OMITTED'))
for path in DEST.rglob('*'):
    if path.is_file():
        data = path.read_bytes()
        assert all(secret not in data for secret in secrets), path
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----', data), path
        assert path.suffix not in ['.key', '.p12', '.jar', '.class'], path
record = {'source_commit': subprocess.check_output(['git', 'rev-parse', 'abba5b1'], cwd=ROOT, text=True).strip(),
          'archive_directory': DEST.name, 'created_at': time.time(),
          'plugins': {v: json.loads((WORK / ('java' + v) / 'build.json').read_text())['plugin_sha256'] for v in ['21', '25']},
          'scope': 'Local arena room directory durability and uncertain-commit fencing. Both JDK builds and '
                   'packaged Linux syscall faults; Java 21 Paper/Folia local recovery and Velocity/mTLS etcd cluster regressions. '
                   'No physical power loss, direct in-game uncertain fsync injection, performance, '
                   'Java 25 Minecraft, production settlement or human acceptance claim.',
          'notes': ['Initial unit fixture placed actions beyond their turn deadline and asserted the wrong stale-tick exception type. '
                    'The fixture was corrected and the targeted suite passed; initial failure log preserved.',
                    'Java 25 native audit stopped after case 13 recovery because an unrelated JVM cleanup unlink preceded the directory sync. '
                    'The trace audit now selects fsync barriers and resumes the batch; the first 12 passed cases were retained.',
                    'Original Java 21 script, initial Java 25 trace and both resume records are retained. Production JARs were not changed.',
                    'Local ephemeral keys authenticate cluster relay packets before archiving; portable audit verifies identities and hashes without credentials.'],
          'files': {str(p.relative_to(DEST)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
MANIFEST.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'manifest': str(MANIFEST), 'files': record['file_count'], 'exited_pids': len(pids)}))
