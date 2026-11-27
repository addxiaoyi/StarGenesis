"""Archive the diagnostic input-selection regression and its limited verification."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
evidence = root / 'docs/evidence/p11/builder-diagnostics'
evidence.mkdir(parents=True, exist_ok=False)
(evidence / '.gitattributes').write_text('* -text -whitespace\n', encoding='utf-8', newline='\n')
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
load = lambda name: json.loads((work / name).read_text(encoding='utf-8'))
before, final, full, probe = [load(name) for name in
                            ('before.json', 'final-builder.json', 'all-python.json', 'input-probe.json')]
assert before['exitCode'] == 1 and final['exitCode'] == full['exitCode'] == 0
assert sha(work / 'builder-before.py') == before['productionSha256']
assert sha(work / 'tests.py') == before['testSha256']
assert 'Ran 2 tests' in (work / 'before.log').read_text(encoding='utf-8')
assert 'FAILED (failures=17)' in (work / 'before.log').read_text(encoding='utf-8')
for name, expected in {**full['inputs'], **final['files']}.items():
    assert sha(root / name) == expected, name
assert re.search(r'Ran 18 tests.*\s+OK\s*$', (work / 'final-builder.log').read_text(encoding='utf-8'), re.S)
assert re.search(r'Ran 90 tests.*\s+OK\s*$', (work / 'all-python.log').read_text(encoding='utf-8'), re.S)
assert len(probe['configurations']) == 5
for config in probe['configurations']:
    assert config['previousCount'] - config['currentCount'] == 2
    assert not config['added'] and not config['changed']
    for name, expected in config['inputs'].items():
        assert sha(root / name) == expected, name
for name, expected in probe['historicalDiagnosticHashesUnchanged'].items():
    assert sha(root / name) == expected, name
for name in ('builder-before.py', 'tests.py', 'before.log', 'before.json', 'final-builder.log',
             'final-builder.json', 'all-python.log', 'all-python.json', 'input-probe.json',
             'probe_inputs.py', 'archive.py'):
    shutil.copy2(work / name, evidence / name)
for name in ('build_release_candidate.py', 'test_release_candidate_builder.py'):
    shutil.copy2(root / 'scripts' / name, evidence / (name + '.txt'))
summary = {
    'recordedAt': datetime.now(timezone.utc).isoformat(),
    'baseCommit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
    'change': 'Exclude strictly named regular JVM diagnostics at selected module roots from source copies; reject newly observed diagnostics at isolated build root/module roots before publication.',
    'newTests': 5,
    'before': {'methods': 2, 'failureAssertions': 17, 'exitCode': 1,
               'meaning': 'One historical-input pollution failure; eight root-level new diagnostic cases previously accepted; eight module-root cases were already rejected as added inputs but lacked the diagnostic-specific error.'},
    'validation': {'builderTests': 18, 'allPythonTests': 90, 'failures': 0, 'errors': 0, 'skipped': 0,
                   'inputSelectionConfigurations': 5, 'baseInputCount': 313, 'allProfileInputCount': 343,
                   'removedOnly': list(probe['historicalDiagnosticHashesUnchanged']),
                   'originalDiagnosticBytesUnchanged': True},
    'limits': [
        'Python unit tests and actual checkout copy/hash probes only; Maven/dependency operations in builder tests are mocked.',
        'No new Java test run, actual dependency preparation, release candidate, server run or acceptance.',
        'Historical source snapshots and candidate identity remain unchanged; new snapshots use the narrower selection.',
        'New diagnostic checks cover the isolated root and selected module roots, not custom error-file locations or separate dependency workspaces.',
        'Input checks are observations at preparation/build boundaries, not a filesystem write lock; reverted intermediate edits remain outside the claim.',
    ],
    'sourceSha256': final['files'],
}
(evidence / 'summary.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')
manifest = {p.relative_to(evidence).as_posix(): {'sha256': sha(p), 'bytes': p.stat().st_size}
            for p in sorted(evidence.rglob('*')) if p.is_file()}
(evidence / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
print(json.dumps(summary, indent=2, ensure_ascii=False))
