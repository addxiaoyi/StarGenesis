"""Freeze this local non-SNAPSHOT build rehearsal; never publishes or tags."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import os
import shutil
import subprocess
import sys

sys.dont_write_bytecode = True
WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
DEST = REPO / 'docs/evidence/p11/async-release-rehearsal-20261127'
assert not DEST.exists() and not DEST.with_suffix('.json').exists()
plan = json.loads((WORK / 'plan.json').read_text())
state = json.loads((WORK / 'state.json').read_text())
exercise = json.loads((WORK / 'distribution-exercise.json').read_text())
assert state['lifecycle'] == 'completed' and state['passed'] and exercise['passed']
assert all(r['exit_code'] == 0 for r in state['checks'])
from review_distribution import review
distribution = review(WORK)
from review_etcd import review_store, review_read
etcd = {}
for version in ['21', '25']:
    runtime = WORK / ('java' + version) / '.work'
    # Reuse the unchanged prior independent decoder against the new binary and transcript evidence.
    for case, reviewer, dirname in [('store', review_store, 'arena-cluster-store'),
                                    ('read', review_read, 'arena-cluster-read-fence')]:
        source = runtime / (dirname + '.json')
        target = runtime / dirname / 'result.json'
        assert not target.exists()
        shutil.copy2(source, target)
        etcd['java' + version + '-' + case] = reviewer(target.parent)
assert etcd['java21-store']['normalized_snapshots'] == etcd['java25-store']['normalized_snapshots']
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
recorded_pids = {state['coordinator_pid'], json.loads((WORK / 'state-launch01.json').read_text())['coordinator_pid'],
                 *[r['pid'] for r in state['checks']],
                 *[r['pid'] for r in exercise['commands']]}
for version in ['21', '25']:
    for name in ['arena-cluster-store', 'arena-cluster-read-fence']:
        data = json.loads((WORK / ('java' + version) / '.work' / (name + '.json')).read_text())
        assert data['passed'] and all(data['checks'].values())
        assert data['plugin_sha256'] == distribution['jdk_builds'][version]['plugin_sha256']
        for probe in data.get('probes', [data['probe']] if 'probe' in data else []):
            assert probe['exit_code'] == 0
            recorded_pids.add(probe['pid'])
        for member in data['members']:
            assert member['exit_code'] in [0, -15]
            assert sha(Path(member['log'])) == member['sha256']
            recorded_pids.add(member['pid'])
for version in ['21', '25']:
    for line in (WORK / ('java' + version + '-node.log')).read_text().splitlines():
        if line.startswith('# {"validatorFailure":'):
            event = json.loads(line[2:])
            recorded_pids.update(row['pid'] for row in event['events'] if row.get('pid'))
assert all(not Path('/proc', str(pid)).exists() for pid in recorded_pids)
active_in_directory = []
for proc in Path('/proc').iterdir():
    if proc.name.isdigit():
        try:
            if (proc / 'cwd').resolve(strict=True).is_relative_to(WORK):
                active_in_directory.append(int(proc.name))
        except (OSError, RuntimeError):
            pass
assert not active_in_directory
for version in ['21', '25']:
    assert sha(WORK / 'frozen' / ('java' + version + '.jar')) == plan['frozen_candidates'][version]
assert b'<version>4.0.0-SNAPSHOT</version>' in (REPO / 'pom.xml').read_bytes()
DEST.mkdir(parents=True)


def copy(source, name):
    path = DEST / name
    path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, path)


for name in ['plan.json', 'state.json', 'run.py', 'review_distribution.py', 'exercise_distribution.py',
             'distribution-exercise.json', 'archive_completed.py', 'portable_audit.py',
             'review_etcd.py', 'review_arena.py', 'review_clones.py', 'review_grid.py',
             'frozen-class-reference.json', 'state-launch01.json', 'launch-correction.json',
             'relocate_audit.py', 'finalize.py']:
    copy(WORK / name, name)
copy(WORK.with_name(WORK.name + '-preparation01') / 'failure.json', 'preparation-correction.json')
for row in state['checks']:
    copy(WORK / (row['name'] + '.log'), 'checks/' + row['name'] + '.log')
for version in ['21', '25']:
    prefix = 'java' + version
    root = WORK / prefix
    copy(WORK / (prefix + '-github.env'), prefix + '/github.env')
    for path in root.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'):
        copy(path, prefix + '/reports/' + path.name)
    for name in ['arena-cluster-store', 'arena-cluster-read-fence']:
        runtime = root / '.work' / name
        folder = prefix + '/' + name
        copy(root / '.work' / (name + '.json'), folder + '/result.json')
        for path in runtime.glob('*.probe.*'):
            copy(path, folder + '/' + path.name)
        for path in (runtime / 'etcd').glob('*.log'):
            copy(path, folder + '/etcd/' + path.name)
        for path in (runtime / 'hub_a-published').rglob('*.json'):
            copy(path, folder + '/' + str(path.relative_to(runtime)))
    node = (WORK / (prefix + '-node.log')).read_text()
    assert '# tests 135\n' in node and '# pass 135\n' in node and '# fail 0\n' in node
    assert 'Ran 32 tests' in (WORK / (prefix + '-python.log')).read_text()
    distribution['jdk_builds'][version]['node_tests'] = 135
    distribution['jdk_builds'][version]['python_tests'] = 32
for path in (WORK / 'distribution-fixtures').iterdir():
    copy(path, 'distribution-fixtures/' + path.name)
for path in (WORK / 'java21/dist').iterdir():
    if path.suffix != '.jar':
        copy(path, 'dist/' + path.name)
for name in [row['path'] for row in plan['files']]:
    # Keep source attributes inert so Git cannot rewrite archived wrapper bytes.
    target = 'recorded-gitattributes.txt' if name == '.gitattributes' else name
    copy(WORK / 'java21' / name, 'source/' + target)
for row in plan['mutations']:
    name = row['path']
    copy(WORK / 'java21' / name, 'rehearsal-source/' + name)
    original = subprocess.check_output(['git', 'show', plan['base_commit'] + ':' + name], cwd=REPO)
    path = DEST / 'original-source' / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(original)
    assert hashlib.sha256(original).hexdigest() == row['before_sha256']
for name in ['async-release-rehearsal-start-20261127.json', 'async-release-rehearsal-completed-20261127.json',
             'async-release-distribution-exercise-20261127.json']:
    copy(REPO / '.work/durable-candidate-benchmarks-20261127/overlap' / name, 'overlap/' + name)
(DEST / 'distribution-review.json').write_text(json.dumps(distribution, indent=2) + '\n')
(DEST / 'independent-etcd-review.json').write_text(json.dumps(etcd, indent=2) + '\n')
summary = {'phase': 'P11 current async-source non-SNAPSHOT release assembly rehearsal',
           'checked_at': datetime.now(timezone.utc).isoformat(), 'base_commit': plan['base_commit'],
           'production_commit': plan['production_commit'], 'passed': True,
           'main_working_tree_version': '4.0.0-SNAPSHOT', 'rehearsal_version': '4.0.0',
           'local_only': True, 'published_release': False, 'remote_workflow_executed': False,
           'scope': plan['scope'], 'source_files_verified': len(plan['files']), 'changed_poms_in_temporary_copies': 6,
           'frozen_candidates': plan['frozen_candidates'],
           'builds': {j: {k: v for k, v in data.items() if k != 'production_classes'}
                      for j, data in distribution['jdk_builds'].items()},
           'distribution_assets': len(distribution['distribution_assets']) + 1,
           'sbom_components': distribution['sbom_components'],
           'independent_etcd_snapshots': 8, 'etcd_checks_per_jdk': {'store': 16, 'read_fence': 7},
           'recorded_processes_confirmed_exited': sorted(recorded_pids),
           'no_live_process_with_working_directory_under_rehearsal': True,
           'limitations': ['Only six POM version declarations changed inside isolated copies; main source and candidate JARs unchanged.',
                          'No tag, GitHub workflow execution, upload, provenance attestation or release was created.',
                          'Rehearsal JARs have distinct hashes and are not the artifact measured in the concurrent candidate benchmarks.',
                          'Shared-host Maven, Node, Java and local mTLS etcd activity is recorded as benchmark overlap.',
                          'JARs remain in the local rehearsal directory. This evidence archive includes their hashes and class inventories, not binaries or private test keys.',
                          'No production provider, human, organization-key custody, physical power-loss or target-hardware acceptance. Real settlement stays disabled.']}
import re
for path in DEST.rglob('*'):
    if path.is_file():
        assert path.suffix not in ['.jar', '.class', '.p12', '.pem', '.key']
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', path.read_bytes())
summary['files'] = [{'path': str(path.relative_to(REPO)), 'sha256': sha(path), 'bytes': path.stat().st_size}
                    for path in sorted(DEST.rglob('*')) if path.is_file()]
DEST.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'passed': True, 'manifest_files': len(summary['files']), 'builds': summary['builds'],
                  'assets': summary['distribution_assets'], 'sbom_components': summary['sbom_components']}, indent=2))
