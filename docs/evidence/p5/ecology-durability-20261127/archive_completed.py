"""Archive completed ecology verification; excludes worlds, JARs and credentials."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p5/ecology-durability-20261127'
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
    name = 'ecology-' + kind + '-01'
    worker = json.loads((WORK / (name + '-worker.json')).read_text())
    assert worker['exit_code'] == 0
    for field in ['worker_pid', 'coordinator_pid']:
        pids.setdefault(worker[field], []).append(name + ':' + field)
    raw = json.loads((WORK / 'review' / name / 'result.json').read_text())
    assert raw['passed'] and all(raw['checks'].values())
    for process in raw['lifecycles']:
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
    path = WORK / ('native-java' + version + '-review.json')
    copy(path, path.name)
for path in WORK.glob('*.log'):
    copy(path, path.name)
for name in ['plan.json', 'owned-processes.json', 'review_native.py', 'portable_audit.py',
             'archive_completed.py', 'run_check.py', 'stage_review.py']:
    copy(WORK / name, name)
for subdir in ['previous', 'pre-correction']:
    for path in (WORK / subdir).rglob('*'):
        if path.is_file():
            copy(path, path.relative_to(WORK))
for path in (WORK / 'review').glob('*.py'):
    copy(path, 'review/' + path.name)
for kind in ['paper', 'folia']:
    name = 'ecology-' + kind + '-01'
    for suffix in ['-worker.json', '-independent-review.json']:
        copy(WORK / (name + suffix), name + suffix)
    for path in (WORK / 'review' / name).rglob('*'):
        if path.is_file():
            copy(path, path.relative_to(WORK))

sources = subprocess.check_output(['git', 'show', '--pretty=', '--name-only', '8afbe49'], cwd=ROOT, text=True).splitlines()
sources += ['pom.xml', 'scripts/shared_ecology_recovery_smoke.mjs', 'scripts/factory_storage_durability_faults.py',
            'scripts/fixtures/arena-input/ArenaInputFixture.java', 'scripts/fixtures/arena-input/plugin.yml',
            'stargenesis-paper/src/main/resources/config.yml']
for path in sorted(set(sources)):
    copy(ROOT / path, 'source/' + path)
record = {'source_commit': subprocess.check_output(['git', 'rev-parse', '8afbe49'], cwd=ROOT, text=True).strip(),
          'archive_directory': DEST.name, 'created_at': time.time(),
          'plugins': {v: json.loads((WORK / ('java' + v) / 'build.json').read_text())['plugin_sha256'] for v in ['21', '25']},
          'scope': 'Shared ecology directory durability and uncertain-commit fencing. Both JDK builds, '
                   'packaged Linux syscall faults, Java 21 Paper/Folia recovery with offline clients. '
                   'No physical power loss, direct in-game uncertain fsync injection, performance, '
                   'Java 25 Minecraft, production settlement or human acceptance claim.',
          'notes': ['Java 21 first syscall attempt stopped during path comparison in case 17. '
                    'The corrected comparison resolves the parent path and the batch resumed without rerunning 16 passed cases. '
                    'The original script, result and correction records are preserved in pre-correction.',
                    'Paper and Folia use separately generated group UUIDs and seeds; their ecological states are not compared for equality.'],
          'files': {str(p.relative_to(DEST)): hashlib.sha256(p.read_bytes()).hexdigest()
                    for p in sorted(DEST.rglob('*')) if p.is_file()}}
record['file_count'] = len(record['files'])
MANIFEST.write_text(json.dumps(record, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'manifest': str(MANIFEST), 'files': record['file_count'], 'exited_pids': len(pids)}))
