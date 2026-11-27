from pathlib import Path
import copy
import hashlib
import json
import shutil
import subprocess

work = Path(__file__).resolve().parent
repo = work.parents[1]
manifest = repo / 'docs/evidence/p11/async-release-rehearsal-20261127.json'
record = json.loads(manifest.read_text())
source = manifest.with_suffix('')
dest = work / 'relocation'
dest.mkdir()
results = []
for mode in ['complete', 'fabricated-class-match', 'quorum-guard-accepted', 'altered-design-signature']:
    parent = dest / mode
    parent.mkdir()
    folder = parent / source.name
    shutil.copytree(source, folder)
    current = copy.deepcopy(record)
    if mode == 'fabricated-class-match':
        path = folder / 'distribution-review.json'
        value = json.loads(path.read_text())
        value['jdk_builds']['21']['production_classes']['dev/stargenesis/paper/SettlementCommandExecutor.class'] = 'a' * 64
        path.write_text(json.dumps(value, indent=2) + '\n')
    elif mode == 'quorum-guard-accepted':
        path = folder / 'java21/arena-cluster-read-fence/hub_a.probe.log'
        value = path.read_text()
        old = '> GUARD\nERROR IOException etcd request did not complete within its bounded deadline'
        assert old in value
        path.write_text(value.replace(old, '> GUARD\nOK', 1))
    elif mode == 'altered-design-signature':
        path = folder / 'distribution-fixtures/blueprint.sgdesign'
        content = bytearray(path.read_bytes())
        content[-1] ^= 1
        path.write_bytes(content)
        exercise_path = folder / 'distribution-exercise.json'
        exercise = json.loads(exercise_path.read_text())
        exercise['design_examples'][0]['artifact_sha256'] = hashlib.sha256(content).hexdigest()
        exercise_path.write_text(json.dumps(exercise, indent=2) + '\n')
    if mode != 'complete':
        for row in current['files']:
            name = row['path'].split('/' + source.name + '/', 1)[1]
            path = folder / name
            row['sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
            row['bytes'] = path.stat().st_size
    target = parent / manifest.name
    target.write_text(json.dumps(current, indent=2) + '\n')
    result = subprocess.run(['python3', '-B', str(folder / 'portable_audit.py'), str(target)],
                            cwd='/', text=True, capture_output=True)
    (parent / 'stdout.log').write_text(result.stdout)
    (parent / 'stderr.log').write_text(result.stderr)
    assert result.returncode == (0 if mode == 'complete' else 1), (mode, result.stderr)
    results.append({'case': mode, 'exit_code': result.returncode, 'stdout': result.stdout, 'stderr': result.stderr})
report = {'passed': True, 'manifest_sha256': hashlib.sha256(manifest.read_bytes()).hexdigest(),
          'portable_audit': json.loads(results[0]['stdout']), 'cwd': '/',
          'negative_cases': [{'case': r['case'], 'rejected': True} for r in results[1:]],
          'scope': 'Relocated full archive and rehashed modified copies; no build, signature operation or etcd scenario was repeated.'}
(work / 'relocation-results.json').write_text(json.dumps(results, indent=2) + '\n')
manifest.with_name(manifest.stem + '-audit.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report, indent=2))
