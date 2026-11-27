from pathlib import Path
import hashlib
import json
import shutil
import sys
import zipfile

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
output = work / 'p11-candidate'
evidence = json.loads((output / 'candidate-evidence.json').read_text())
assert json.loads((output / 'result.json').read_text())['passed']
sys.path.insert(0, str(root / 'scripts'))
from build_release_candidate import copy_build_inputs, tree_sha256, test_totals

builds = list((root / '.work').glob('release-build-' + evidence['version'] + '-*'))
assert len(builds) == 1
build = builds[0]
assert test_totals(build, tuple(evidence['modules'])) == evidence['tests']
source_check = work / 'candidate-source-recheck'
copy_build_inputs(root, source_check)
assert tree_sha256(source_check) == evidence['sourceTreeSha256'], 'Actual candidate inputs differ from the current source'
reports = output / 'reports'
reports.mkdir()
for module in evidence['modules']:
    for report in (build / module / 'target/surefire-reports').glob('TEST-*.xml'):
        shutil.copy2(report, reports / report.name)
with zipfile.ZipFile(output / 'candidate-sources.zip', 'x', zipfile.ZIP_DEFLATED) as bundle:
    for path in sorted(source_check.rglob('*')):
        if path.is_file():
            name = path.relative_to(source_check)
            bundle.write(path, 'before-version/' + name.as_posix())
            bundle.write(build / name, 'built-version/' + name.as_posix())
for record in [evidence['artifact'], evidence['sbom']]:
    path = root / record['file']
    assert hashlib.sha256(path.read_bytes()).hexdigest() == record['sha256']
result = {'passed': True, 'sourceTreeRechecked': True, 'sourceTreeSha256': evidence['sourceTreeSha256'],
          'isolatedBuildDirectory': str(build), 'tests': evidence['tests'],
          'candidateSources': 'candidate-sources.zip', 'reports': len(list(reports.glob('*.xml'))),
          'scope': 'Independent output/input capture for one unsigned base candidate; not a second reproducibility build or optional-profile acceptance.'}
(output / 'capture-result.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
