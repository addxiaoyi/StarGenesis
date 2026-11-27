from datetime import datetime, timezone
from pathlib import Path
import hashlib
import json
import shutil
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
archive = root / 'docs/evidence/p11/candidate-input-integrity'
assert not archive.exists()
assert not (work / 'first').exists() and not (work / 'second').exists()
before = (work / 'builder-before.log').read_text(encoding='utf-8-sig')
after = (work / 'python-regression.log').read_text(encoding='utf-8-sig')
assert 'FAILED (failures=8)' in before and 'Ran 13 tests' in before
assert 'Ran 85 tests' in after and after.rstrip().endswith('OK')
inputs = json.loads((work / 'dependency-input-preflight.json').read_text())
assert inputs['passed'] and inputs['providers']['helstera']['filesVerified'] == 163
assert inputs['providers']['cookery']['filesVerified'] == 558
assert len(inputs['providers']['craftengine']['artifacts']) == 6
admission = [json.loads(line) for line in (work / 'build-admission.jsonl').read_text().splitlines()]
assert admission and all(not row['ready'] for row in admission)
archive.mkdir(parents=True)
for name in ('builder-before.py', 'builder-regression-tests.py', 'builder-before.log', 'builder-after.log',
             'python-regression.log', 'dependency-input-preflight.json', 'build-admission.jsonl',
             'run_candidate.py', 'verify_candidate.py', 'preflight_inputs.py', 'archive_input_guard.py'):
    shutil.copy2(work / name, archive / name)
sources = ['.gitattributes', 'scripts/build_release_candidate.py', 'scripts/test_release_candidate_builder.py',
           'scripts/prepare_helstera_api.py', 'scripts/prepare_cookery_api.py', 'scripts/prepare_craftengine_api.py',
           'scripts/helstera-api-lock.json', 'scripts/cookery-api-lock.json', 'scripts/craftengine-api-lock.json',
           'docs/DEVELOPMENT_PLAN.md', 'docs/PHASE_STATUS.md', 'docs/RELEASE_CANDIDATE_BUILD.md']
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
source_hashes = {}
for name in sources:
    destination = archive / 'sources' / (name + '.txt')
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(root / name, destination)
    source_hashes[name] = sha(destination)
summary = {'schemaVersion': 1, 'archivedAt': datetime.now(timezone.utc).isoformat(),
           'sourceHead': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
           'workingTreeIncludedChanges': True, 'scriptRegressionsPassed': True,
           'pythonTests': 85, 'builderTests': 13, 'reproducedFailingSubcases': 8,
           'sourceHashes': source_hashes,
           'regressionScope': 'Two added tests drive the real candidate CLI functions with simulated build/dependency boundaries and valid fixture outputs. Eight input changes were accepted before the fix. Final Python log covers the current tests; the first targeted after-log precedes extra evidence-field assertions.',
           'inputPreflight': {'passed': True, 'record': 'dependency-input-preflight.json',
                              'scope': 'Pinned cached bytes and patch only; no Java compilation or upstream tests in this batch.'},
           'candidateBuilt': False, 'reproducibilityVerified': False, 'phaseGatesPassed': False,
           'buildAdmission': {'record': 'build-admission.jsonl', 'minimumHeadroomMiB': 1400,
                              'otherJavaProcessesAllowed': 0, 'started': False},
           'remaining': ['Complete Folia three-boot radio-worker flow on the previously captured SNAPSHOT artifact.',
                         'Run both guarded RC6 three-profile candidate builds and compare all four JARs and SBOM.',
                         'Run checks on the candidate bytes; no historical runtime results can be reassigned.'],
           'acceptance': 'Human, real provider, operational trust root and official release acceptance remain deferred by the user.',
           'scope': 'This batch changes Python candidate provenance checks only. No Java plugin behavior or delivered candidate was changed.'}
(archive / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {path.relative_to(archive).as_posix(): {'sha256': sha(path), 'bytes': path.stat().st_size}
            for path in sorted(archive.rglob('*')) if path.is_file()}
(archive / 'manifest.json').write_text(json.dumps({'files': manifest}, indent=2) + '\n')
print(json.dumps({'archive': str(archive), 'files': len(manifest), 'candidateBuilt': False, 'pythonTests': 85}))
