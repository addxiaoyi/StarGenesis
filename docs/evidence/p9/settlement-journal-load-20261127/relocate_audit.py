from pathlib import Path
import copy
import hashlib
import json
import shutil
import subprocess
import zipfile

work = Path(__file__).resolve().parent
repo = work.parents[1]
manifest = repo / 'docs/evidence/p9/settlement-journal-load-20261127.json'
record = json.loads(manifest.read_text())
source = manifest.with_suffix('')
destination = work / 'relocation'
destination.mkdir()
results = []
for case in ['complete', 'wrong-storage-thread', 'invented-response-time', 'valid-record-wrong-identity']:
    parent = destination / case
    parent.mkdir()
    folder = parent / source.name
    shutil.copytree(source, folder)
    current = copy.deepcopy(record)
    if case == 'wrong-storage-thread':
        dump = folder / 'review/paper/thread-dump.txt'
        dump.write_text(dump.read_text().replace('"StarGenesis-settlement-storage"', '"Server thread"'))
    elif case == 'invented-response-time':
        path = folder / 'review/paper/result.json'
        raw = json.loads(path.read_text())
        raw['queries'][1]['status_response_at_seconds'] = raw['queries'][1]['completed_at_seconds'] + 1
        path.write_text(json.dumps(raw, indent=2) + '\n')
    elif case == 'valid-record-wrong-identity':
        path = folder / 'maximum-fixtures.zip'
        with zipfile.ZipFile(path) as archive:
            entries = {info.filename: archive.read(info) for info in archive.infolist()}
        names = sorted(entries)
        entries[names[1]] = entries[names[0]]
        with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            for name, content in entries.items():
                archive.writestr(name, content)
    if case != 'complete':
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
          'scope': 'Complete relocated copy and rehashed modified copies; original server workloads were not repeated.'}
(work / 'relocation-results.json').write_text(json.dumps(results, indent=2) + '\n')
manifest.with_name(manifest.stem + '-audit.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report, indent=2))
