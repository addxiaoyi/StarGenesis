"""Audit a relocated copy and independently rehashed alterations."""
from pathlib import Path
import copy
import hashlib
import json
import shutil
import subprocess

work = Path(__file__).resolve().parent; repo = work.parents[1]
manifest = repo / 'docs/evidence/p11/export-release-candidate-20261127.json'
record = json.loads(manifest.read_text()); source = manifest.with_suffix('')
destination = work / 'relocation-final'; destination.mkdir()
results = []
for mode in ['complete', 'fabricated-production-match', 'fabricated-test-execution', 'invalid-design-signature']:
    parent = destination / mode; parent.mkdir(); folder = parent / source.name
    shutil.copytree(source, folder); current = copy.deepcopy(record)
    if mode == 'fabricated-production-match':
        path = folder / 'distribution-review.json'; value = json.loads(path.read_text())
        entry = 'dev/stargenesis/paper/DesignExportStore.class'
        value['jdk_builds']['21']['production_classes'][entry] = '0' * 64
        path.write_text(json.dumps(value, indent=2) + '\n')
    elif mode == 'fabricated-test-execution':
        path = folder / 'distribution-review.json'; value = json.loads(path.read_text())
        value['jdk_builds']['21']['repository_tests_executed_in_packaging'] = True
        current['builds']['21']['repository_tests_executed_in_packaging'] = True
        path.write_text(json.dumps(value, indent=2) + '\n')
    elif mode == 'invalid-design-signature':
        path = folder / 'distribution-fixtures/blueprint.sgdesign'
        data = bytearray(path.read_bytes()); data[-1] ^= 1; path.write_bytes(data)
        path = folder / 'distribution-exercise.json'; value = json.loads(path.read_text())
        value['design_examples'][0]['artifact_sha256'] = hashlib.sha256(data).hexdigest()
        path.write_text(json.dumps(value, indent=2) + '\n')
    if mode != 'complete':
        current['files'] = [{'path': 'docs/evidence/p11/' + source.name + '/' + str(p.relative_to(folder)),
                             'sha256': hashlib.sha256(p.read_bytes()).hexdigest(), 'bytes': p.stat().st_size}
                            for p in sorted(folder.rglob('*')) if p.is_file()]
    path = parent / manifest.name; path.write_text(json.dumps(current, indent=2) + '\n')
    process = subprocess.run(['python3', '-B', str(folder / 'portable_audit.py'), str(path)],
                             cwd='/', text=True, capture_output=True)
    (parent / 'stdout.log').write_text(process.stdout); (parent / 'stderr.log').write_text(process.stderr)
    assert process.returncode == (0 if mode == 'complete' else 1), (mode, process.stderr)
    results.append(dict(case=mode, exit_code=process.returncode, stdout=process.stdout, stderr=process.stderr))
report = {'passed': True, 'manifest_sha256': hashlib.sha256(manifest.read_bytes()).hexdigest(), 'cwd': '/',
          'portable_audit': json.loads(results[0]['stdout']),
          'negative_cases': [{'case': r['case'], 'rejected': True} for r in results[1:]],
          'scope': 'Relocated source, class inventory, packaging and signature review. No build or runtime repeated.'}
(work / 'relocation-results.json').write_text(json.dumps(results, indent=2) + '\n')
manifest.with_name(manifest.stem + '-audit.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report, indent=2))
