"""Archive completed factory verification once. Never copies runtime credentials or test JARs."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p6/factory-durability-20261127'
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
for kind in ['paper', 'folia']:
    name = 'factory-' + kind + '-01'
    worker = json.loads((WORK / (name + '-worker.json')).read_text())
    assert worker['exit_code'] == 0
    for field in ['worker_pid', 'coordinator_pid']:
        pids.setdefault(worker[field], []).append(name + ':' + field)
    raw = json.loads((WORK / 'review' / name / 'result.json').read_text())
    assert raw['passed'] and all(raw['checks'].values())
    for process in [*raw['servers'].values(), *raw['intentional_restarts']]:
        assert process['exit_code'] == 0 or process['signal'] == 'SIGKILL'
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
    for path in (WORK / ('syscalls-java' + version)).rglob('*'):
        relative = path.relative_to(WORK / ('syscalls-java' + version))
        if path.is_file() and 'classes' not in relative.parts and 'plugin' not in relative.parts:
            copy(path, path.relative_to(WORK))
    for suffix in ['-review.json']:
        path = WORK / ('native-java' + version + suffix)
        copy(path, path.name)
for path in WORK.glob('*.log'):
    copy(path, path.name)
for name in ['class-delta.json', 'plan.json', 'owned-processes.json', 'review_native.py',
             'portable_audit.py', 'archive_completed.py', 'run_check.py', 'stage_review.py']:
    copy(WORK / name, name)
for path in (WORK / 'previous').glob('*.md'):
    copy(path, 'previous/' + path.name)
for name in ['factory-decoder.py', 'factory-path-review.py', 'protocol-decoder.py', 'arena-decoder.py',
             'binary-review.py', 'review_run.py']:
    copy(WORK / 'review' / name, 'review/' + name)
for kind in ['paper', 'folia']:
    name = 'factory-' + kind + '-01'
    for suffix in ['-worker.json', '-independent-review.json']:
        copy(WORK / (name + suffix), name + suffix)
    for path in (WORK / 'review' / name).rglob('*'):
        if path.is_file():
            copy(path, path.relative_to(WORK))

sources = subprocess.check_output(['git', 'show', '--pretty=', '--name-only', '88468e6'], cwd=ROOT, text=True).splitlines()
sources += ['pom.xml', 'scripts/protocol_proxy_smoke.mjs', 'scripts/protocol_proxy_smoke_helpers.mjs',
            'scripts/relay_outbox_path_scenario.mjs', 'scripts/arena_proxy_smoke_scenario.mjs',
            'scripts/arena_cluster_runtime.mjs', 'scripts/fixtures/arena-input/ArenaInputFixture.java',
            'scripts/fixtures/arena-input/plugin.yml', 'stargenesis-paper/src/main/resources/config.yml']
for path in sorted(set(sources)):
    copy(ROOT / path, 'source/' + path)
record = {'source_commit': subprocess.check_output(['git', 'rev-parse', '88468e6'], cwd=ROOT, text=True).strip(),
          'archive_directory': DEST.name, 'created_at': time.time(),
          'plugins': {v: json.loads((WORK / ('java' + v) / 'build.json').read_text())['plugin_sha256'] for v in ['21', '25']},
          'scope': 'Factory ledger, roster, receipts and WAL directory durability and shared uncertain-commit fencing. '
                   'Both JDK builds, packaged Linux syscall faults, Java 21 Paper/Folia proxy recovery. '
                   'No physical power loss, direct in-game uncertain fsync injection, performance, '
                   'Java 25 Minecraft, production settlement or human acceptance claim.',
          'notes': ['Initial targeted launch invoked non-executable mvnw; rerun via sh passed.',
                    'Paper independent audit first failed before verification because an unused cluster import required review_grid; '
                    'that import was made lazy, and the completed runtime was audited without rerunning it.',
                    'Local test HMAC keys were used to independently verify packets before archiving. Keys are not archived; '
                    'portable audit validates packet identities and hashes, not the HMAC without those keys.'],
          'files': {str(p.relative_to(DEST)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
MANIFEST.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'manifest': str(MANIFEST), 'files': record['file_count'], 'exited_pids': len(pids)}))
