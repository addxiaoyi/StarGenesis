"""Relocate the archive, then verify semantic rejection of three rehashed mutations."""
import copy
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

WORK = Path(__file__).resolve().parent
REPO = WORK.parents[1]
MANIFEST = REPO / 'docs/evidence/p4/relay-durability-20261127.json'
ROOT = MANIFEST.with_suffix('')
manifest = json.loads(MANIFEST.read_text())
report = {'passed': False, 'original_source_commit': manifest['source_commit'], 'negative_cases': []}


def refresh(data, directory, relative):
    path = directory / relative
    item, = [f for f in data['files'] if f['path'] == relative]
    item.update(sha256=hashlib.sha256(path.read_bytes()).hexdigest(), bytes=path.stat().st_size)


def execute(directory, data, name, success):
    manifest_path = directory.with_suffix('.json')
    manifest_path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')
    output = subprocess.run(['python3', '-B', str(directory / 'portable_audit.py'), str(manifest_path)],
                            cwd='/', text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (WORK / (name + '.log')).write_text(output.stdout)
    assert (output.returncode == 0) == success, output.stdout
    if success:
        return json.loads(output.stdout)
    assert 'AssertionError' in output.stdout
    return {'name': name, 'rejected': True, 'exit_code': output.returncode,
            'rehash_applied': True, 'log_sha256': hashlib.sha256(output.stdout.encode()).hexdigest()}


with tempfile.TemporaryDirectory(prefix='sg-relay-archive-review-') as temporary:
    temporary = Path(temporary)
    relocated = temporary / 'relocated'
    shutil.copytree(ROOT, relocated)
    report['relocated_audit'] = execute(relocated, manifest, 'relocated-review', True)
    for name in ['inflated-count', 'missing-final-fsync', 'wrong-visible-packet']:
        directory = temporary / name
        shutil.copytree(ROOT, directory)
        data = copy.deepcopy(manifest)
        if name == 'inflated-count':
            data['maven_tests_per_jdk'] += 1
        elif name == 'missing-final-fsync':
            relative = 'syscalls-java21/protocol-normal.strace'
            path = directory / relative
            lines = path.read_text().splitlines(keepends=True)
            indices = [i for i, line in enumerate(lines) if 'fsync(' in line]
            del lines[indices[-1]]
            path.write_text(''.join(lines))
            refresh(data, directory, relative)
        else:
            result_path = directory / 'syscalls-java21/result.json'
            result = json.loads(result_path.read_text())
            case, = [c for c in result['cases'] if c['domain'] == 'protocol' and c['name'] == 'post-rename-fence']
            identity = '00000000-0000-0000-0000-000000000002'
            relative = 'syscalls-java21/' + case['outbox'] + '/' + identity + '.bin'
            path = directory / relative
            old = path.with_name('00000000-0000-0000-0000-000000000001.bin')
            path.write_bytes(old.read_bytes())
            case['records'][identity] = hashlib.sha256(path.read_bytes()).hexdigest()
            result_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
            refresh(data, directory, relative)
            refresh(data, directory, 'syscalls-java21/result.json')
        report['negative_cases'].append(execute(directory, data, name, False))
report['passed'] = True
(WORK / 'negative-review.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'passed': True, 'negative_cases_rejected': len(report['negative_cases']),
                  'relocated_files': report['relocated_audit']['files']}))
