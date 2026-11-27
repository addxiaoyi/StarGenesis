"""Freeze packaging evidence after successful build, class and bundled CLI checks."""
from pathlib import Path
from datetime import datetime, timezone
import hashlib
import json
import re
import shutil
from review_distribution import review

work = Path(__file__).resolve().parent
repo = work.parents[1]
target = repo / 'docs/evidence/p11/export-release-candidate-20261127'
assert not target.exists() and not target.with_suffix('.json').exists()
state = json.loads((work / 'state.json').read_text())
plan = json.loads((work / 'plan.json').read_text())
exercise = json.loads((work / 'distribution-exercise.json').read_text())
assert state['lifecycle'] == 'completed' and state['passed'] and exercise['passed']
distribution = review(work)
assert distribution == json.loads((work / 'distribution-review.json').read_text())
pids = {state['coordinator_pid'], *(c['pid'] for c in state['checks']), *(c['pid'] for c in exercise['commands'])}
assert all(not Path('/proc', str(pid)).exists() for pid in pids)
target.mkdir()


def copy(source, name):
    dest = target / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, dest)


for name in ['plan.json', 'state.json', 'run.py', 'review_distribution.py', 'exercise_distribution.py',
             'portable_audit.py', 'archive_completed.py', 'relocate_audit.py', 'review_clones.py',
             'review_grid.py', 'frozen-class-reference.json', 'source-verification-reference.json',
             'distribution-review.json', 'distribution-exercise.json', 'distribution-review.stderr']:
    copy(work / name, name)
for row in state['checks']:
    copy(work / (row['name'] + '.log'), 'checks/' + row['name'] + '.log')
for version in ['21', '25']:
    copy(work / ('java' + version + '-github.env'), 'checks/java' + version + '-github.env')
for row in plan['files']:
    name = row['path']
    relative = 'recorded-gitattributes.txt' if name == '.gitattributes' else name
    copy(work / 'java21' / name, 'source/' + relative)
shutil.copytree(work / 'original-source', target / 'original-source')
shutil.copytree(work / 'distribution-fixtures', target / 'distribution-fixtures')
for path in (work / 'java21/dist').iterdir():
    if not path.name.endswith('.jar'): copy(path, 'dist/' + path.name)
for path in target.rglob('*'):
    if path.is_file():
        assert path.suffix not in ['.jar', '.class', '.pem', '.p12']
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----\r?\n[A-Za-z0-9+/=\r\n]+-----END ', path.read_bytes())
summary = {'passed': True, 'phase': 'P11 current export-source local release-candidate packaging',
           'checked_at': datetime.now(timezone.utc).isoformat(), 'local_only': True,
           'published_release': False, 'remote_workflow_executed': False, 'repository_tests_repeated': False,
           'base_commit': plan['base_commit'], 'production_commit': plan['production_commit'],
           'source_files_verified': len(plan['files']), 'version_changes': len(plan['mutations']),
           'source_verification': plan['source_verification'],
           'builds': {j: {k: v for k, v in x.items() if k != 'production_classes'} for j, x in distribution['jdk_builds'].items()},
           'distribution_assets': len(distribution['distribution_assets']) + 1,
           'sbom_components': distribution['sbom_components'],
           'cleanup': {'all_recorded_processes_exited': True, 'pids': sorted(pids)},
           'scope': plan['scope'],
           'limitations': ['Packaging skips tests; prior snapshot tests and native/runtime checks are linked separately, with exact production class equivalence observed for both JDKs.',
                          'This does not execute the full GitHub release workflow, mTLS/provider recovery or a new performance workload.',
                          'Release-version artifacts have distinct hashes; queued snapshot performance outcomes do not certify these distribution hashes.',
                          'No private keys or binaries in this evidence archive; actual distribution stays in the local work directory.',
                          'No target-hardware, human, physical power-loss, production identity/provider or formal publication acceptance.']}
summary['files'] = [{'path': str(p.relative_to(repo)), 'sha256': hashlib.sha256(p.read_bytes()).hexdigest(),
                     'bytes': p.stat().st_size} for p in sorted(target.rglob('*')) if p.is_file()]
target.with_suffix('.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps({'passed': True, 'files': len(summary['files']), 'recorded_exited_pids': len(pids)}, indent=2))
