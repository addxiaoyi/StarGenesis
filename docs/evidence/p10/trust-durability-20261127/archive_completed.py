"""Archive completed trust registry checks, retaining public keys and excluding credentials and dependencies."""
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p10/trust-durability-20261127'
MANIFEST = DEST.with_suffix('.json')
assert not DEST.exists() and not MANIFEST.exists()


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(path, target)


pids = {}
for version in ['21', '25']:
    for kind in ['publisher', 'reviewer']:
        name = 'syscalls-java' + version + '-' + kind
        raw = json.loads((WORK / name / 'result.json').read_text())
        assert raw['passed']
        for command in raw['commands']:
            assert command['returncode'] == 0
            pids.setdefault(command['pid'], []).append(name)
for kind in ['paper', 'folia']:
    name = 'trust-' + kind + '-01'
    worker = json.loads((WORK / (name + '-worker.json')).read_text())
    assert worker['exit_code'] == 0
    for field in ['worker_pid', 'coordinator_pid']:
        pids.setdefault(worker[field], []).append(name + ':' + field)
    raw = json.loads((WORK / 'review' / name / 'result.json').read_text())
    assert raw['passed'] and all(raw['checks'].values())
    for process in raw['restarts']:
        assert process['exit_code'] == 0 and not process.get('signal')
        pids.setdefault(process['pid'], []).append(name + ':runtime')
observed = {'observed_at': time.time(), 'processes': [
    {'pid': pid, 'sources': labels, 'present_at_observation': Path('/proc/' + str(pid)).exists()}
    for pid, labels in sorted(pids.items())]}
assert all(not item['present_at_observation'] for item in observed['processes'])
(WORK / 'owned-processes.json').write_text(json.dumps(observed, indent=2) + '\n')
for version in ['21', '25']:
    for path in (WORK / ('java' + version)).rglob('*'):
        if path.is_file() and path.suffix in ['.json', '.xml']:
            copy(path, path.relative_to(WORK))
    for kind in ['publisher', 'reviewer']:
        name = 'syscalls-java' + version + '-' + kind
        for path in (WORK / name).rglob('*'):
            relative = path.relative_to(WORK / name)
            if path.is_file() and 'classes' not in relative.parts and 'plugin' not in relative.parts:
                copy(path, path.relative_to(WORK))
        copy(WORK / (name + '-independent-review.json'), name + '-independent-review.json')
for path in WORK.glob('*.log'): copy(path, path.name)
for name in ['plan.json', 'owned-processes.json', 'review_native.py', 'review_crypto.py', 'portable_audit.py',
             'build.py', 'archive_completed.py', 'run_check.py', 'stage_runtime.py', 'source-reference.json']:
    copy(WORK / name, name)
for subtree in ['source', 'review']:
    for path in (WORK / subtree).rglob('*'):
        if path.is_file(): copy(path, path.relative_to(WORK))
for kind in ['paper', 'folia']:
    name = 'trust-' + kind + '-01'
    copy(WORK / (name + '-worker.json'), name + '-worker.json')
for path in DEST.rglob('*'):
    if path.is_file():
        data = path.read_bytes()
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', data), path
        assert path.suffix not in ['.p12', '.jar', '.class', '.pem'], path
        if path.suffix == '.key': assert data[:4] in [b'SGT1', b'SGRT'], path
record = {'source_commit': subprocess.check_output(['git', 'rev-parse', 'e3d64b1'], cwd=ROOT, text=True).strip(),
          'archive_directory': DEST.name, 'created_at': time.time(),
          'plugins': {v: json.loads((WORK / ('java' + v) / 'build.json').read_text())['plugin_sha256'] for v in ['21', '25']},
          'scope': 'Publisher and reviewer trust durability and independent uncertain-commit pauses. Both JDK builds, '
                   'packaged Linux syscall faults and Java 21 Paper/Folia trust-access and historical review recovery. '
                   'No physical power loss, in-game uncertain fsync injection, performance, Java 25 Minecraft, '
                   'production identity/custody/settlement or human acceptance claim.',
          'notes': ['Archive preparation initially mistook a source-code PEM header check for an actual private key. '
                    'The credential scan now detects complete multiline PEM material; failed staging and logs are retained locally.',
                    'First targeted test compilation referenced a nonexistent signed archive save method. '
                    'The test was corrected to use importSigned; the failed log is retained.',
                    'Native fixtures use only RFC 8032 public keys; runtime keys are ephemeral test identities. '
                    'Archived .key records contain public keys, not private credentials.',
                    'Historical signed decisions keep their recorded authorization; uncertain current trust '
                    'blocks new decisions and publisher gameplay authorization until restart.'],
          'files': {str(p.relative_to(DEST)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
MANIFEST.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'manifest': str(MANIFEST), 'files': record['file_count'], 'exited_pids': len(pids)}))
