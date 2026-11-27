"""Archive six candidate service runs after independent persisted-record and log review."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import re
import shutil
import subprocess
import sys
sys.dont_write_bytecode = True

REPO = Path.cwd()
WORK = REPO / '.work/candidate-services-20261127'
DEST = REPO / 'docs/evidence/p11/candidate-services-20261127'
assert not DEST.exists(), 'Use a fresh archive directory'
plan = json.loads((WORK / 'plan.json').read_text())
assert plan['base_commit'] == subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip()
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
assert sha(WORK / 'java21.jar') == plan['plugin_sha256'] == sha(REPO / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
assert sha(WORK / 'sdk-java21.jar') == plan['sdk_sha256']
DEST.mkdir(parents=True)


def copy(source, name):
    path = DEST / name
    path.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, path)


for name, digest in plan['sources'].items():
    assert sha(WORK / 'source' / name) == sha(REPO / name) == digest
    copy(WORK / 'source' / name, 'source/' + name)
for name in ['plan.json', 'run_check.py', 'stage_review.py', 'archive.py',
             'sdk-bytecode-verification.json', 'verify_sdk.py', 'preflight-corrections.json',
             'sdk-review-initial.py', 'sdk-review-before-folia.py',
             'sdk-review-initial-failure.json', 'sdk-review-validation.json']:
    copy(WORK / name, name)
for path in (WORK / 'review').glob('*.py'):
    copy(path, path.name)
reference = REPO / 'docs/evidence/p11/candidate-recovery-20261127/production-source-reference.json'
production = json.loads(reference.read_text())
for row in production['files']:
    assert sha(REPO / row['path']) == row['sha256'], row['path']
copy(reference, 'production-source-reference.json')
groups = {key: set() for key in ['coordinators', 'workers', 'server_jvms']}
runs = []
reports = {}
for task, command in plan['tasks'].items():
    mode, kind, attempt = task.split('-')
    name = mode + '-' + kind
    raw = json.loads((WORK / (task + '.json')).read_text())
    worker = json.loads((WORK / (task + '-worker.json')).read_text())
    assert raw['passed'] and raw['lifecycle'] == 'completed' and worker['exit_code'] == 0
    assert worker['command'] == command
    assert worker['script_sha256'] == raw['script_sha256'] == plan['sources'][command[1]]
    assert sha(WORK / (task + '.json')) == sha(WORK / 'review' / task / 'result.json')
    groups['workers'].add(worker['worker_pid']); groups['coordinators'].add(worker['coordinator_pid'])
    for row in raw['lifecycles']:
        groups['server_jvms'].add(row['pid'])
    for path in (WORK / 'review' / task).rglob('*'):
        if path.is_file():
            copy(path, name + '/' + str(path.relative_to(WORK / 'review' / task)))
    for suffix, target in [('-worker.json', 'worker.json'), ('-worker.log', 'worker.log'),
                           ('-independent-review.json', 'independent-review.json')]:
        copy(WORK / (task + suffix), name + '/' + target)
    copy(WORK / (task + '-' + Path(command[1]).name), name + '/runtime-script.mjs')
    with (DEST / name / 'independent-review.log').open('w') as output:
        subprocess.run(['python3', str(DEST / 'review_run.py'), str(DEST / name), '--mode', mode],
                       stdout=output, stderr=subprocess.STDOUT, check=True)
    report = json.loads((WORK / (task + '-independent-review.json')).read_text())
    reports[name] = report
    runs.append({'mode': mode, 'kind': kind, 'task': task, 'passed': True, 'checks': len(raw['checks']),
                 'lifecycles': len(raw['lifecycles']), 'command': command})
assert reports['settlement-paper']['decoded']['final_sagas'] == reports['settlement-folia']['decoded']['final_sagas']
for key in ['cases', 'stats_observations', 'capability_observations', 'callback_totals']:
    assert reports['sdk-paper']['decoded'][key] == reports['sdk-folia']['decoded'][key]
assert len(groups['server_jvms']) == 66
for pids in groups.values():
    assert not [pid for pid in pids if Path('/proc', str(pid)).exists()]
for path in DEST.rglob('*'):
    if path.is_file():
        assert path.suffix not in ['.jar', '.p12', '.key', '.pem']
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----', path.read_bytes())
build = REPO / 'docs/evidence/p10/library-20261127.json'
summary = {
    'phase': 'Current candidate shared ecology, read-only settlement recovery and extension SDK lifecycle',
    'checked_at': datetime.now(timezone.utc).isoformat(), 'base_commit': plan['base_commit'],
    'plugin_sha256': plan['plugin_sha256'], 'sdk_sha256': plan['sdk_sha256'],
    'production_code_changed': False, 'runtime': runs, 'total_checks': sum(run['checks'] for run in runs),
    'build_evidence': {'path': str(build.relative_to(REPO)), 'sha256': sha(build),
                       'note': 'Same frozen candidate. Existing Java21/25 each 870 Maven and 85 signing checks, Node50, Python18; no rebuild.'},
    'independent': {'ecology_checkpoints': 20, 'sagas': 16, 'audit_decisions': 18, 'sdk_cases': 34,
                    'sdk_stats_observations': 62, 'sdk_capability_observations': 64,
                    'matching_final_sagas': True, 'matching_sdk_callback_totals': True,
                    'note': 'Ecology group UUIDs and seeds are independently generated per run; each hash/conservation is verified, with no cross-seed state equality claim.'},
    'cleanup': {**{key: sorted(pids) for key, pids in groups.items()}, 'all_observed_processes_exited': True},
    'scope': ['Six Java21 real-server runs on the shared Linux host; Paper and Folia sequences overlap.',
              'Shared ecology: three offline clients, input admission, startup refusal on inaccessible storage, three-minute write faults, four owned JVM SIGKILLs per server and persisted-state recovery.',
              'Settlement: synthetic receipt-only provider, eight seeded saga records and nine operator reviews per server, no economic mutation.',
              'SDK: public integration SDK with all29 classes byte-identical to candidate, synthetic provider grants, callback failures, dynamic registration/revocation/replacement,17 normal lifecycles per server.',
              'Independent standard-library Python decoders recompute ecology hashes and conservation, decode saga/audit bindings, and reconstruct SDK callbacks and capability observations from raw logs.'],
    'limitations': ['No human usability, third-party publisher or actual organizational identity/key custody acceptance.',
                    'No production atomic provider or real settlement; integrations.allow-real-settlement stays false.',
                    'POSIX access faults and owned JVM SIGKILL do not establish machine power-loss behavior.',
                    'No current-candidate long-duration, isolated or target-hardware performance result, and no formal release.',
                    'JARs, worlds, dependency libraries and private keys are excluded; SDK byte equality and process exit are local observations recorded in the archive.']}
summary['files'] = [{'path': str(p.relative_to(REPO)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                    for p in sorted(DEST.rglob('*')) if p.is_file()]
DEST.with_suffix('.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
subprocess.run(['python3', str(DEST / 'portable_audit.py'), str(DEST.with_suffix('.json'))], check=True)
print(json.dumps({'files': len(summary['files']), 'checks': summary['total_checks'],
                  'cleanup': {key: len(pids) for key, pids in groups.items()}}))
