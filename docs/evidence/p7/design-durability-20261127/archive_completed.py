"""Archive completed design commit evidence with public fixtures, retained failures and portable audits."""
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p7/design-durability-20261127'
MANIFEST = DEST.with_suffix('.json')
assert not DEST.exists() and not MANIFEST.exists()


def copy(path, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(path, target)


pids = {}
for version in ['21', '25']:
    raw = json.loads((WORK / ('syscalls-java' + version) / 'result.json').read_text()); assert raw['passed']
    for command in raw['commands']:
        assert command['returncode'] == 0
        pids.setdefault(command['pid'], []).append('native-java' + version)
runs = ['review-paper-01', 'review-paper-02', 'review-folia-01', 'archive-paper-01', 'archive-folia-01']
for name in runs:
    worker = json.loads((WORK / (name + '-worker.json')).read_text())
    assert worker['exit_code'] == (1 if name == 'review-paper-01' else 0)
    for field in ['worker_pid', 'coordinator_pid']:
        pids.setdefault(worker[field], []).append(name + ':' + field)
    raw = json.loads((WORK / 'review' / name / 'result.json').read_text())
    assert raw['passed'] == (name != 'review-paper-01') and all(raw['checks'].values())
    for process in raw['restarts'] if name.startswith('review') else raw['lifecycles']:
        assert process['exit_code'] == 0 and not process.get('signal')
        pids.setdefault(process['pid'], []).append(name + ':runtime')
observed = {'observed_at': time.time(), 'processes': [
    {'pid': pid, 'sources': labels, 'present_at_observation': Path('/proc/' + str(pid)).exists()}
    for pid, labels in sorted(pids.items())]}
assert all(not item['present_at_observation'] for item in observed['processes'])
(WORK / 'owned-processes.json').write_text(json.dumps(observed, indent=2) + '\n')
for version in ['21', '25']:
    for path in (WORK / ('java' + version)).rglob('*'):
        if path.is_file() and path.suffix in ['.json', '.xml']: copy(path, path.relative_to(WORK))
    for path in (WORK / ('syscalls-java' + version)).rglob('*'):
        relative = path.relative_to(WORK / ('syscalls-java' + version))
        if path.is_file() and 'classes' not in relative.parts and 'plugin' not in relative.parts and relative.parts[0] != 'baseline':
            copy(path, path.relative_to(WORK))
    copy(WORK / ('native-java' + version + '-independent-review.json'), 'native-java' + version + '-independent-review.json')
for path in WORK.glob('*.log'): copy(path, path.name)
for name in ['plan.json', 'owned-processes.json', 'review_native.py', 'review_runtime.py', 'review_archive.py',
             'audit_runtime.py', 'portable_audit.py', 'build.py', 'archive_completed.py', 'run_check.py', 'stage_runtime.py', 'source-reference.json']:
    copy(WORK / name, name)
for subtree in ['source', 'review', 'previous']:
    for path in (WORK / subtree).rglob('*'):
        if path.is_file(): copy(path, path.relative_to(WORK))
for name in runs: copy(WORK / (name + '-worker.json'), name + '-worker.json')
for path in DEST.rglob('*'):
    if path.is_file():
        data = path.read_bytes()
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', data), path
        assert path.suffix not in ['.p12', '.jar', '.class', '.pem'], path
        if path.suffix == '.key': assert data[:4] in [b'SGT1', b'SGRT'], path
record = {'source_commit': subprocess.check_output(['git', 'rev-parse', '70c823f'], cwd=ROOT, text=True).strip(),
          'archive_directory': DEST.name, 'created_at': time.time(),
          'plugins': {v: json.loads((WORK / ('java' + v) / 'build.json').read_text())['plugin_sha256'] for v in ['21', '25']},
          'scope': 'Durable design submission/decision/publication/cleanup and signed archives. '
                   'Both JDK builds and Linux syscall faults; Java 21 Paper/Folia access and restart recovery. '
                   'No physical power loss, direct in-game uncertain fsync injection, performance, Java 25 Minecraft, '
                   'production identity/custody/settlement or human acceptance claim.',
          'notes': ['Initial Paper run passed 86 checks but its fixture waited for the obsolete release-list heading. '
                    'The fixture now expects current pagination; failed results and old source are retained, JAR unchanged.',
                    'Independent native decoder initially encoded rejection reasons as Base64; the signature format uses raw UTF-8. '
                    'The decoder was corrected and applied to the existing native results; no passed batch was rerun.',
                    'Native signing uses publicly documented RFC 8032 vector #1, not a production credential. '
                    'Runtime keys are ephemeral. Archived .key files contain public pins only.'],
          'files': {str(p.relative_to(DEST)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
MANIFEST.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'manifest': str(MANIFEST), 'files': record['file_count'], 'exited_pids': len(pids)}))
