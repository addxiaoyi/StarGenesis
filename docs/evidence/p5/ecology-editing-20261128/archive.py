from pathlib import Path
import datetime
import hashlib
import json
import os
import shutil
import subprocess

root = Path(__file__).resolve().parent
repo = Path.cwd()
dest = repo / 'docs/evidence/p5/ecology-editing-20261128'
assert not dest.exists()
dest.mkdir()
sha = lambda data: hashlib.sha256(data).hexdigest()


def copy(source, name):
    target = dest / name
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source, target)


for name in ['plan.json', 'baseline-regression.log', 'baseline-regression-command.json',
             'focused.log', 'focused-command.json', 'build-commands.json', 'runtime-commands.json',
             'baseline-probe-commands.json', 'candidate-probe-commands.json', 'baseline-probe-compile.log',
             'additional-checks.json', 'python.log', 'boundaries.log', 'node-syntax.log',
             'paper-runtime.json', 'folia-runtime.json', 'paper-worker.log', 'folia-worker.log',
             'changed-jar-entries.json', 'ecology_review.py', 'audit_evidence.py', 'build.py', 'runtime.py', 'archive.py']:
    copy(root / name, name)
for label in ['baseline', 'java21', 'java25']:
    copy(root / label / 'probe.ndjson', label + '/probe.ndjson')
    for path in (root / label / 'fixtures').iterdir():
        copy(path, str(path.relative_to(root)))
    if label != 'baseline':
        for name in ['build.json', 'verify.log', 'reports.tar.gz']:
            copy(root / label / name, label + '/' + name)
for path in (root / 'baseline').glob('*EcologyEditingBoundaryTest*'):
    name = path.name if path.suffix == '.xml' else path.with_suffix('.log').name
    copy(path, 'baseline/' + name)
copy(root / 'baseline/prepare.log', 'baseline/prepare.log')
for kind in ['paper', 'folia']:
    for name in ['server.log', 'commands.log', 'editing-fixtures.log']:
        copy(root / ('runtime-' + kind) / name, 'runtime-' + kind + '/' + name)
    for folder in ['checkpoints', 'editing-checkpoints', 'editing-fixtures']:
        for path in (root / ('runtime-' + kind) / folder).iterdir():
            copy(path, str(path.relative_to(root)))

sources = ['stargenesis-sim/src/main/java/dev/stargenesis/sim/EcologyWorld.java',
           'stargenesis-paper/src/main/java/dev/stargenesis/paper/EcosystemMenu.java',
           'stargenesis-sim/src/test/java/dev/stargenesis/sim/EcologyEditingBoundaryTest.java',
           'stargenesis-paper/src/test/java/dev/stargenesis/paper/EcologyTerminalMigrationTest.java',
           'scripts/fixtures/EcologyEditingProbe.java', 'scripts/ecology_population_smoke.mjs',
           'docs/ECOLOGY_ENGINE.md']
for path in sources:
    copy(repo / path, 'source/' + path)
for path in sources + ['docs/PHASE_STATUS.md', 'docs/DEVELOPMENT_HANDOFF.md']:
    previous = subprocess.run(['git', 'show', 'HEAD:' + path], capture_output=True)
    if previous.returncode == 0:
        target = dest / 'previous' / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(previous.stdout)
patch = subprocess.check_output(['git', 'diff', 'HEAD', '--', *sources,
                                 'docs/PHASE_STATUS.md', 'docs/DEVELOPMENT_HANDOFF.md'])
for path in sources:
    tracked = subprocess.run(['git', 'ls-files', '--error-unmatch', path], capture_output=True)
    if tracked.returncode:
        diff = subprocess.run(['git', 'diff', '--no-index', '--', '/dev/null', path], capture_output=True)
        assert diff.returncode == 1
        patch += diff.stdout
(dest / 'changes.patch').write_bytes(patch)

pids = set()
for name in ['baseline-regression-command.json', 'focused-command.json', 'build-commands.json',
             'runtime-commands.json', 'baseline-probe-commands.json', 'candidate-probe-commands.json',
             'additional-checks.json']:
    records = json.loads((root / name).read_text())
    for record in records if isinstance(records, list) else [records]:
        assert record['exit_code'] == (1 if name == 'baseline-regression-command.json' else 0)
        pids.add(record['pid'])
for kind in ['paper', 'folia']:
    record = json.loads((root / (kind + '-runtime.json')).read_text())
    assert record['passed'] and record['lifecycle'] == 'completed'
    assert record['script_sha256'] == sha((repo / 'scripts/ecology_population_smoke.mjs').read_bytes())
    for process in record['lifecycles'] + record['fixture_processes']:
        pids.add(process['pid'])
for pid in pids:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        pass
    else:
        raise AssertionError(('Recorded process remains live', pid))
(dest / 'process-exits.json').write_text(json.dumps({
    'recorded_process_count': len(pids), 'exited_pids': sorted(pids),
    'verified_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat()}, indent=2) + '\n')

plan = json.loads((root / 'plan.json').read_text())
manifest = {
    'phase': 'P5 age-safe genome edits and terminal catalog migration',
    'created_at_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'source_base_commit': plan['base_commit'],
    'source_sha256': {path: sha((repo / path).read_bytes()) for path in sources},
    'baseline_plugin_sha256': plan['baseline_artifacts'],
    'builds': {label: json.loads((root / label / 'build.json').read_text()) for label in ['java21', 'java25']},
    'new_junit_tests': 6,
    'changes': [
        'Lifespan decrement is clamped above the current organism age; valid edits retain their prior output.',
        'The private menu shows the lower bound imposed by current age and maturity.',
        'Zero-stock catalog installation can normalize a terminal world; gameplay edits and steps remain bounded.'
    ],
    'checks': {
        'focused': 27, 'junit_per_jdk': 1215, 'python': 32, 'boundaries': 'pass', 'node_syntax': 'pass',
        'runtime_java21': {'paper': 27, 'folia': 27},
        'independently_rehashed_checkpoints': 49, 'matching_runtime_checkpoint_pairs': 16,
        'same_inputs_against_old_and_both_new_artifacts': True,
        'all_population_habitat_energy_fields_preserved_by_terminal_migration': True
    },
    'verification_history': {
        'baseline_junit': {'tests': 4, 'failures': 2, 'errors': 1, 'skipped': 0,
                           'paper_module': 'Skipped after sim dependency failure; no initial paper result claimed.'},
        'baseline_artifact': 'Both the lifespan recovery defect and terminal catalog failure reproduced.',
        'final_builds_and_runtime': 'Passed on first candidate runs.'
    },
    'limitations': [
        'Runtime migration inputs use v4 encoding with an empty legacy catalog; this batch does not test every historical PDC import format.',
        'Offline clients and owned-process SIGKILL do not prove human usability or machine power-loss durability.',
        'No new performance measurements; previous artifact performance results are not reassigned to these JAR hashes.',
        'External acceptance and a pinned published StarCore atomic API remain unavailable; all-stage completion is not claimed.',
        'No remote push, publication or real settlement. Plugin JARs remain local and are bound by their hashes.'
    ],
    'recorded_process_count': len(pids)
}
manifest['files'] = {str(path.relative_to(dest)): {'sha256': sha(path.read_bytes()), 'bytes': path.stat().st_size}
                     for path in sorted(dest.rglob('*')) if path.is_file()}
manifest['file_count'] = len(manifest['files'])
dest.with_suffix('.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n')
print(json.dumps({'manifest': str(dest.with_suffix('.json')), 'files': manifest['file_count'],
                  'bytes': sum(record['bytes'] for record in manifest['files'].values()),
                  'recorded_processes_exited': len(pids)}, indent=2))
