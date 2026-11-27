"""Archive the completed, unchanged 120-round candidate run after owned cleanup."""
from datetime import datetime, timezone
from pathlib import Path
import hashlib
import importlib.util
import json
import shutil
import subprocess
import sys

sys.dont_write_bytecode = True
WORK = Path(__file__).resolve().parent
REPO = WORK.parent.parent
DEST = REPO / 'docs/evidence/p8/candidate-endurance-20261127'
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
plan = json.loads((WORK / 'plan.json').read_text())
worker = json.loads((WORK / 'worker.json').read_text())
result = json.loads((WORK / 'result.json').read_text())
assert not DEST.exists() and not DEST.with_suffix('.json').exists()
assert result['lifecycle'] == 'completed' and result['passed'] and len(result['rounds']) == 120
assert worker['exit_code'] == 0 and worker['command'] == plan['command']
assert worker['worker_pid'] == result['worker_pid']
pids = [worker['coordinator_pid'], worker['worker_pid'],
        *[p['pid'] for p in result['probes']], *[p['pid'] for p in result['members']]]
assert len(pids) == len(set(pids)) == 19
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
assert sha(WORK / 'java21.jar') == plan['plugin_sha256'] == result['plugin_sha256']
for name, digest in plan['sources'].items():
    assert sha(WORK / 'source' / name) == sha(REPO / name) == digest, name
for key, name in [('script_sha256', 'scripts/arena_cluster_endurance.py'),
                  ('harness_sha256', 'scripts/arena_cluster_faults.py'),
                  ('fixture_sha256', 'scripts/fixtures/ArenaClusterProbe.java')]:
    assert result[key] == plan['sources'][name]
assert sha(REPO / '.work/etcd-tools-validated/etcd') == plan['etcd_sha256'] == result['cluster']['etcd_sha256']
reference_path = REPO / 'docs/evidence/p11/candidate-recovery-20261127/production-source-reference.json'
production = json.loads(reference_path.read_text())
for row in production['files']:
    assert sha(REPO / row['path']) == row['sha256'], row['path']
environment = json.loads((WORK / 'environment.json').read_text())
for row in environment['dependency_jars']:
    assert sha(Path(row['path'])) == row['sha256'], row['path']

command = ['python3', str(WORK / 'source/scripts/audit_arena_endurance.py'),
           '--result', str(WORK / 'result.json'), '--expected-plugin-sha256', plan['plugin_sha256'],
           '--minimum-rounds', '120']
check = subprocess.run(command, cwd=REPO, capture_output=True, text=True)
assert check.returncode == 0, check.stdout + check.stderr
audit = json.loads(check.stdout)
from review_endurance import review
independent = review(WORK)
assert independent['consistent'] and audit['consistent']
DEST.mkdir(parents=True)


def copy(source, name):
    target = DEST / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)


for name in ['plan.json', 'environment.json', 'worker.json', 'worker.log', 'result.json',
             'run.py', 'review_arena.py', 'review_endurance.py', 'reviewer_negative_checks.py',
             'reviewer-negative-checks.json', 'upstream-release-recheck.json',
             'review_endurance-preflight01.py', 'reviewer-preparation-correction.json',
             'archive_completed.py', 'portable_audit.py']:
    copy(WORK / name, name)
for name in plan['sources']:
    copy(WORK / 'source' / name, 'source/' + name)
copy(reference_path, 'production-source-reference.json')
for name in ['stargenesis-sim/src/main/java/dev/stargenesis/sim/ArenaMatchWorld.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRoom.java',
             'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRoomCheckpointCodec.java',
             'stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json']:
    copy(REPO / name, 'source/' + name)
for path in (WORK / 'runtime').glob('process-*/*.probe.*'):
    copy(path, str(path.relative_to(WORK)))
for path in (WORK / 'runtime/process-0/hub_a-published').rglob('*.json'):
    copy(path, str(path.relative_to(WORK)))
for member in result['members']:
    path = Path(member['log'])
    assert sha(path) == member['sha256']
    copy(path, 'etcd/' + path.name)
for name in ['portable-audit.json', 'independent-review.json']:
    data = audit if name == 'portable-audit.json' else independent
    (DEST / name).write_text(json.dumps(data, indent=2) + '\n')
assert review(DEST) == independent
cleanup = {'checked_at': datetime.now(timezone.utc).isoformat(), 'all_observed_processes_exited': True,
           'coordinator': worker['coordinator_pid'], 'worker': worker['worker_pid'],
           'probe_jvms': [p['pid'] for p in result['probes']],
           'etcd_members': [p['pid'] for p in result['members']]}
(DEST / 'cleanup.json').write_text(json.dumps(cleanup, indent=2) + '\n')
bench = REPO / '.work/candidate-benchmarks-20261127'
overlap = {'checked_at': cleanup['checked_at'], 'started_at': worker['started_at'],
           'finished_at': worker['finished_at'], 'command': worker['command'], 'cleanup': cleanup,
           'elapsed_seconds': result['finished_at'] - result['started_at'],
           'result_sha256': sha(WORK / 'result.json'), 'endurance_rounds': 120,
           'scope': 'Shared-host mTLS etcd store endurance overlapping candidate P11 profiles.',
           'benchmark_sequence_at_endurance_archive': json.loads((bench / 'sequence.json').read_text())}
overlap_path = bench / 'overlap/candidate-endurance-completed-20261127.json'
assert not overlap_path.exists()
overlap_path.write_text(json.dumps(overlap, indent=2) + '\n')
copy(overlap_path, 'benchmark-overlap.json')
summary = {'phase': 'P8 current candidate continuous 120-round storage endurance',
           'checked_at': cleanup['checked_at'], 'base_commit': plan['base_commit'], 'passed': True,
           'plugin_sha256': plan['plugin_sha256'], 'production_source_commit': production['commit'],
           'production_code_changed': False, 'production_files_rechecked': len(production['files']),
           'elapsed_seconds': result['finished_at'] - result['started_at'],
           'portable_audit': audit, 'independent_review': independent, 'cleanup': cleanup,
           'scope': 'One continuous run; no concatenated rounds. Three actual local mutual-TLS etcd members, '
                    'two current production-store probes, 72 ordinary partitions, 36 lost-response partitions, '
                    '12 owned probe JVM crashes. All 120 rounds preserve pending input and fence the previous writer.',
           'limitations': ['Shared host with concurrent P11 profiles and unrelated workloads; no isolated performance claim.',
                          'Production Java stores, not Minecraft clients or human participants; no physical power loss or geographic faults.',
                          'Owners alternate each round; the every-tenth-round crash schedule always kills the current hub_b process. Partition cases exercise both logical owners.',
                          'Independent Python recomputes fixed-map WAIT state hashes and binds every command transcript to result snapshots.',
                          'Authoritative HTTP byte comparisons and final etcd absence remain harness assertions; no independent HTTP capture.',
                          'No private keys, PKCS12 files, etcd databases or JARs are included. No real settlement or release.'],
           'reproduce': {'audit': 'python3 docs/evidence/p8/candidate-endurance-20261127/portable_audit.py '
                                  'docs/evidence/p8/candidate-endurance-20261127.json'}}
summary['files'] = [{'path': str(p.relative_to(REPO)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                    for p in sorted(DEST.rglob('*')) if p.is_file()]
DEST.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'files': len(summary['files']), 'elapsed_seconds': summary['elapsed_seconds'],
                  'portable_audit': audit, 'independent_review': independent}, indent=2))
