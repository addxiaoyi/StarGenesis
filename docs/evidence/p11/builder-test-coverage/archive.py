from datetime import datetime, timezone
from pathlib import Path
import hashlib, json, shutil, subprocess, zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
out = root / 'docs/evidence/p11/builder-test-coverage'
out.mkdir()
sha = lambda data: hashlib.sha256(data).hexdigest()
read = lambda path: json.loads(path.read_text(encoding='utf-8-sig'))
write = lambda path, value: path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
base = read(work / 'base.json')['commit']
assert subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip() == base
changed = ['scripts/build_release_candidate.py', 'scripts/test_release_candidate_builder.py',
           'scripts/test_refresh_p11_evidence.py', 'scripts/test_release_test_coverage.py', '.github/workflows/verify.yml']
paths = subprocess.check_output(['git', 'ls-files', 'scripts'], cwd=root, text=True).splitlines()
paths = sorted(set(paths + changed))
source_hashes = {}
with zipfile.ZipFile(out / 'current-source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in paths:
        data = (root / name).read_bytes()
        archive.writestr(name, data)
        source_hashes[name] = sha(data)
with zipfile.ZipFile(out / 'base-source.zip', 'x', zipfile.ZIP_DEFLATED) as archive:
    for name in changed:
        if name == 'scripts/test_release_test_coverage.py': continue
        data = subprocess.check_output(['git', 'show', base + ':' + name], cwd=root)
        archive.writestr(name, data)
for name in ('negative-source', 'negative-final-source'):
    with zipfile.ZipFile(out / (name + '.zip'), 'x', zipfile.ZIP_DEFLATED) as archive:
        for path in sorted((work / name).rglob('*')):
            if path.is_file() and '__pycache__' not in path.parts:
                archive.write(path, path.relative_to(work / name).as_posix())
for name in ('base.json', 'negative.log', 'negative-final.log', 'focused.log', 'python-all.log',
             'negative-recorded.json', 'negative-recorded.log', 'final.json', 'final.log',
             'run_units.py', 'validate_reports.py', 'real-report-validation.json', 'archive.py'):
    shutil.copyfile(work / name, out / name)
shutil.copyfile(work / 'verify_archive.py', out / 'verify.py')
(out / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8')
write(out / 'source-hashes.json', source_hashes)
prior = root / 'docs/evidence/p11/unit-refresh-20261129'
original_inputs = read(prior / 'runtime-21.json')['sourceInputs']
input_changes = {name: dict(before=digest, after=sha((root / name).read_bytes()))
                 for name, digest in original_inputs.items() if sha((root / name).read_bytes()) != digest}
assert set(input_changes) == {'scripts/build_release_candidate.py'}
final = read(out / 'final.json')
negative = read(out / 'negative-recorded.json')
assert final['tests'] == len(set(final['cases'])) == 102 and final['passed']
assert not final['failures'] and not final['errors'] and not final['skipped']
assert negative['tests'] == 12 and len(negative['failures']) == 25 and len(negative['errors']) == 1
assert not negative['passed'] and not negative['skipped']
assert len([case for case in final['cases'] if case.startswith('test_release_candidate_builder.')]) == 18
assert len([case for case in final['cases'] if case.startswith('test_release_test_coverage.')]) == 12
write(out / 'summary.json', dict(
    recordedAt=datetime.now(timezone.utc).isoformat(), baseCommit=base,
    change='Bind selected module Surefire reports to source class inventory and actual unique clean testcase outcomes before candidate publication.',
    changedSources={name: source_hashes[name] for name in changed},
    addedPythonTests=12, allPythonTests=102, builderPythonTests=30, failures=0, errors=0, skipped=0,
    negative=dict(tests=12, failingSubcases=25, errors=1, skipped=0,
        detail='Current test fixtures against unchanged old builder. Two positive methods pass. Non-integer count raises ValueError instead of the required RuntimeError; other failures expose invalid reports being accepted.'),
    intermediateAttempts=[
        'negative.log/negative-source.zip: initial direct TestCase helper import also discovered 18 existing methods; 28 methods ran, 19 failing subcases and one error. Fixed import to module before final runs.',
        'negative-final.log/negative-final-source.zip: 12 methods, 24 failing subcases and one error before the final malformed nested-suite subcase and fixture refinements.',
        'focused.log: 12 passed before the last malformed nested-suite subcase. python-all.log: all 102 passed; final.json/final.log repeats final source with exact unique case identities.'
    ],
    archivedReportValidation=dict(testsPerJdk=1568, classesPerJdk=134, jdk=['21', '25'],
        defaultSubsetTests=1451, defaultSubsetClasses=129, missingRealClassRejectedOnBoth=True,
        priorEvidence='docs/evidence/p11/unit-refresh-20261129/summary.json',
        scope='Parser checks exact archived reports and unchanged Java test sources; no new Java execution and no separately executed default-only reactor.'),
    priorBuildInputChanges=input_changes,
    limits=[
        'Source class coverage only: not static method/parameter inventory, fresh execution attestation, or protection against fabricated consistent reports.',
        'Inventory follows this repository standard src/test/java and Surefire file names with declared packages. Generated tests, custom names, default-package classes and empty suites need an explicit contract extension.',
        'Candidate integration tests mock Maven and dependency preparation. No new Maven verify/package, candidate, server/provider/human acceptance or formal signing.',
        'Previous Java matrix still describes unchanged Java sources/classes. The whole 405-input snapshot differs in the builder script and must not be claimed identical.',
        'Nested suite XML elements are rejected; nonempty dollar-named nested class reports map to the selected outer source class.'
    ], acceptance='deferred', push=False))
write(out / 'manifest.json', {path.relative_to(out).as_posix(): dict(bytes=path.stat().st_size, sha256=sha(path.read_bytes()))
                            for path in sorted(out.rglob('*')) if path.is_file()})
print(json.dumps(dict(evidence=out.relative_to(root).as_posix(), sourceFiles=len(source_hashes), tests=102)))
