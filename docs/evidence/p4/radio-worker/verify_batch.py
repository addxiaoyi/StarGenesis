from pathlib import Path
import argparse
import hashlib
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

parser = argparse.ArgumentParser()
parser.add_argument('--directory', required=True, type=Path)
parser.add_argument('--index', action='store_true')
args = parser.parse_args()
archive = args.directory.resolve()
root = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(root / 'scripts'))
from server_radio_rotation_smoke import read_journal, same_committed_journal, validate_phase_journal, validate_workflow
from server_lifecycle_smoke import WORKER_DIRECTORIES

def read(path):
    return json.loads(path.read_text(encoding='utf-8'))

def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

manifest = read(archive / 'manifest.json')['files']
actual = {path.relative_to(archive).as_posix() for path in archive.rglob('*') if path.is_file()}
assert actual == set(manifest) | {'manifest.json'}
for name, row in manifest.items():
    assert sha(archive / name) == row['sha256'] and (archive / name).stat().st_size == row['bytes'], name
summary = read(archive / 'summary.json')
assert summary['phaseGatesPassed'] is False
hashes = read(archive / 'final-source-hashes.json')
with zipfile.ZipFile(archive / 'final-sources.zip') as sources:
    assert sources.testzip() is None and set(sources.namelist()) == set(hashes)
    for name, expected in hashes.items():
        assert hashlib.sha256(sources.read(name)).hexdigest() == expected and sha(root / name) == expected, name
    for version in ('21', '25'):
        directory = archive / f'full-java{version}'
        result = read(directory / 'result.json')
        reports = list(directory.glob('TEST-*.xml'))
        totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
                  for key in ('tests', 'failures', 'errors', 'skipped')}
        assert totals == result['tests'] == {'tests': 738, 'failures': 0, 'errors': 0, 'skipped': 0}
        assert len(reports) == result['reports'] == 93 and result['passed'] and result['sourceUnchanged']
        for name, expected in read(directory / 'source-hashes.json').items():
            assert hashlib.sha256(sources.read(name)).hexdigest() == expected
        for name, row in result['artifacts'].items():
            assert sha(directory / name) == row['sha256']
probes = read(archive / 'probes/summary.json')
assert probes['passed'] and len(probes['runs']) == 10 and all(run['passed'] for run in probes['runs'])
assert all(hashes[name] == expected for name, expected in probes['sourceHashes'].items())
for run in probes['runs']:
    assert read(archive / 'probes' / f"{run['name']}-java{run['java']}.json")['passed']
regressions = read(archive / 'script-regressions/result.json')
assert regressions['passed'] and [run['tests'] for run in regressions['runs']] == [83, 10]
assert all(hashes[name] == expected for name, expected in regressions['sourceHashes'].items())
expected_plugin = read(archive / 'full-java21/result.json')['artifacts']['stargenesis-paper-4.0.0-SNAPSHOT.jar']['sha256']
for name in ('rotation-paper', 'rotation-folia'):
    skipped = read(archive / name / 'attempt.json')
    assert skipped['passed'] is False and skipped['notStarted']
    assert not (archive / name / 'server').exists()
failed = read(archive / 'rotation-folia-retry/attempt.json')
assert failed['passed'] is False and failed['exitCode'] != 0
failed_server = read(archive / 'rotation-folia-retry/server/radio-rotation-evidence/prepare/smoke-result.json')
assert failed_server['passed'] is False and failed_server['checks']['clean_exit'] is True
assert failed_server['checks']['plugin_enabled'] is True and failed_server['checks']['player_workflow'] is False
failure_log = archive / 'rotation-folia-retry/server/radio-rotation-evidence/prepare/player-workflow.log'
assert 'FATAL ERROR: Zone Allocation failed - process out of memory' in failure_log.read_text(encoding='utf-8')
for kind, record in summary['runtime'].items():
    attempt_path = archive / record['attempt']
    attempt = read(attempt_path)
    assert attempt['phaseGatePassed'] is False
    if not attempt['passed']:
        assert kind == 'folia' and attempt['notStarted']
        assert attempt['minimumHeadroomMiB'] == 1800
        assert not (attempt_path.parent / 'server').exists()
        continue
    assert attempt['sourceUnchanged'] and attempt['inputsUnchanged']
    for name, expected in attempt['sourceHashes'].items():
        assert sha(attempt_path.parent / 'sources' / (name + '.txt')) == expected
        assert sha(root / name) == expected
    directory = attempt_path.parent / 'server/radio-rotation-evidence'
    report = read(directory / 'result.json')
    assert report['passed'] and report['kind'] == kind
    assert [run['phase'] for run in report['runs']] == ['prepare', 'rotate', 'verify']
    previous = None
    for run in report['runs']:
        phase = run['phase']
        assert run['server']['passed'] and run['validatedShutdownJournal']
        assert run['server']['plugin_sha256'] == report['inputs']['pluginSha256'] == expected_plugin
        assert run['server']['server_sha256'] == report['inputs']['serverSha256']
        assert run['releasedWorkerLocks'] == [name + '/.worker.lock' for name in WORKER_DIRECTORIES]
        workflow = read(directory / phase / 'player-workflow-result.json')
        validate_workflow(workflow, phase, True)
        client = read_journal(directory / phase / 'client-journal')
        saved = read_journal(directory / phase / 'shutdown-journal')
        assert workflow['journalAtFinish'] == client and run['shutdownJournal'] == saved
        same_committed_journal(saved, client)
        validate_phase_journal(saved, phase, workflow['identities'], previous)
        previous = saved
    for name, row in report['artifacts'].items():
        assert sha(directory / name) == row['sha256']
if args.index:
    prefix = archive.relative_to(root).as_posix() + '/'
    listed = subprocess.check_output(['git', 'ls-files', '--stage', '-z', '--', prefix], cwd=root).split(b'\0')
    entries = {}
    for line in listed:
        if not line:
            continue
        metadata, name = line.split(b'\t', 1)
        mode, oid, stage = metadata.decode().split()
        assert stage == '0'
        entries[name.decode()[len(prefix):]] = oid
    assert set(entries) == actual
    process = subprocess.Popen(['git', 'cat-file', '--batch'], cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    for name, oid in entries.items():
        process.stdin.write((oid + '\n').encode())
        process.stdin.flush()
        head = process.stdout.readline().decode().split()
        assert head[1] == 'blob'
        data = process.stdout.read(int(head[2]))
        assert process.stdout.read(1) == b'\n'
        assert hashlib.sha256(data).hexdigest() == sha(archive / name), name
    process.stdin.close()
    assert process.wait() == 0
print(json.dumps({'passed': True, 'filesVerified': len(manifest), 'indexVerified': args.index,
                  'testsPerJdk': 738, 'probes': 10, 'successfulServerBoots': 3,
                  'foliaRuntimePassed': False, 'phaseGatesPassed': False}))
