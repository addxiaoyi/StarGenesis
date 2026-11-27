from pathlib import Path
import copy
import hashlib
import json
import shutil
import subprocess

work = Path(__file__).resolve().parent
repo = work.parents[1]
manifest = repo / 'docs/evidence/p9/settlement-async-java25-20261127.json'
record = json.loads(manifest.read_text())
source = manifest.with_suffix('')
destination = work / 'relocation'
destination.mkdir()
results = []
for case in ['complete', 'invented-check', 'wrong-java-version', 'late-cursor-hash']:
    parent = destination / case
    parent.mkdir()
    folder = parent / source.name
    shutil.copytree(source, folder)
    current = copy.deepcopy(record)
    raw_path = folder / 'review/settlement-paper-01/result.json'
    raw = json.loads(raw_path.read_text())
    if case == 'invented-check':
        raw['checks']['invented'] = True
    elif case == 'wrong-java-version':
        log = folder / 'review/settlement-paper-01/server.log'
        log.write_text(log.read_text().replace('Running Java 25', 'Running Java 21'))
        raw['server_log_sha256'] = hashlib.sha256(log.read_bytes()).hexdigest()
    elif case == 'late-cursor-hash':
        raw['timed_out_observation']['after_sha256'] = 'a' * 64
    if case != 'complete':
        raw_path.write_text(json.dumps(raw, indent=2) + '\n')
        current['files'] = {name: hashlib.sha256((folder / name).read_bytes()).hexdigest() for name in current['files']}
    target = parent / manifest.name
    target.write_text(json.dumps(current, indent=2) + '\n')
    result = subprocess.run(['python3', '-B', str(folder / 'portable_audit.py'), str(target)],
                            cwd='/', capture_output=True, text=True)
    (parent / 'stdout.log').write_text(result.stdout)
    (parent / 'stderr.log').write_text(result.stderr)
    assert result.returncode == (0 if case == 'complete' else 1), (case, result.stderr)
    results.append({'case': case, 'exit_code': result.returncode, 'stdout': result.stdout, 'stderr': result.stderr})
report = {'passed': True, 'manifest_sha256': hashlib.sha256(manifest.read_bytes()).hexdigest(),
          'portable_audit': json.loads(results[0]['stdout']), 'cwd': '/',
          'negative_cases': [{'case': r['case'], 'rejected': True} for r in results[1:]],
          'scope': 'Relocated complete archive and rehashed modified copies; no original runtime is repeated.'}
(work / 'relocation-results.json').write_text(json.dumps(results, indent=2) + '\n')
manifest.with_name(manifest.stem + '-audit.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report, indent=2))
