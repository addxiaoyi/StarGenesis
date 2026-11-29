"""Portable independent file, build, measurement and live-workflow audit."""
import hashlib
import json
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
sha = lambda value: hashlib.sha256(value).hexdigest()
read = lambda name: json.loads((base/name).read_text())
manifest = read('manifest.json')
assert set(manifest) == {str(path.relative_to(base)) for path in base.rglob('*') if path.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    path = base/name
    assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes()) == digest

def extract(name, directory, expected=None):
    with tarfile.open(base/name) as archive:
        members = archive.getmembers(); files = [member for member in members if member.isfile()]
        assert len({member.name for member in files}) == len(files)
        if expected is not None: assert {member.name for member in files} == set(expected)
        for member in members:
            assert not member.name.startswith('/') and '..' not in Path(member.name).parts
            assert member.isdir() or member.isfile()
            if member.isdir(): continue
            value = archive.extractfile(member).read()
            if expected is not None: assert expected[member.name] == dict(bytes=len(value),sha256=sha(value))
            path = directory/member.name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(value)

sys.path[:0] = [str(base),str(base/'tools'),str(base/'reviewers')]
from review_files import audit as file_audit
from summarize_results import measurement_summary, runtime_summary
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields

artifacts = read('artifacts.json')
for label in ['java21','java25']:
    assert read(label+'-verify-command.json')['exit_code'] == 0
    with tarfile.open(base/label/'reports.tar.gz') as archive:
        suites = [ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
                  if member.isfile() and Path(member.name).name.startswith('TEST-') and member.name.endswith('.xml')]
    counts = {key:sum(int(suite.get(key,0)) for suite in suites) for key in ['tests','failures','errors','skipped']}
    counts['suites'] = len(suites)
    assert counts == read(label+'/build.json')['junit'] == dict(tests=1566,failures=0,errors=0,skipped=0,suites=151)
    assert artifacts[label] == read(label+'/build.json')['plugin_sha256']
baseline = ET.parse(base/'baseline-contract/TEST-dev.stargenesis.paper.PlayerStateStoreTest.xml').getroot()
assert [int(baseline.get(key)) for key in ['tests','failures','errors','skipped']] == [12,0,0,0]
assert read('artifact-changes.json') == ['dev/stargenesis/paper/PlayerStateStore$Snapshot.class',
    'dev/stargenesis/paper/PlayerStateStore$UnavailableException.class','dev/stargenesis/paper/PlayerStateStore.class']
measurement = measurement_summary(base); assert measurement == read('measurements-summary.json')
for name, digest in read('tool-hashes.json').items(): assert sha((base/name).read_bytes()) == digest
with tempfile.TemporaryDirectory(prefix='sg-state-load-audit-') as folder:
    root = Path(folder)
    extract('source.tar.gz',root/'source')
    frozen = read('source-hashes.json')
    assert len(frozen) == 422 and {str(path.relative_to(root/'source')) for path in (root/'source').rglob('*') if path.is_file()} == set(frozen)
    assert all(sha((root/'source'/name).read_bytes()) == digest for name, digest in frozen.items())
    extract('baseline-source.tar.gz',root/'baseline-source')
    source = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/PlayerStateStore.java'
    assert sha((root/'baseline-source'/source).read_bytes()) == read('profile-evidence.json')['profiled_source_sha256']
    extract('compatibility.tar.gz',root)
    compatibility = file_audit(root); assert compatibility == read('file-review.log')
    extract('runtime.tar.gz',root,read('runtime-files.json'))
    for label in ['paper-personal','folia-personal']:
        raw = read(label+'.json'); directory = root/label
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['plugin_jar_sha256'] == artifacts['java21']
        assert raw['benchmark_script_sha256'] == read('tool-hashes.json')['tools/server_benchmark.mjs']
        assert raw['requested_duration_seconds'] == 120 and raw['measured_duration_milliseconds'] >= 120000
        assert raw['g1_reserve_percent'] is None and '-Xmx512M' in raw['jvm_arguments']
        assert json.loads((directory/'ops.json').read_text()) == [] and raw['server_exit']['code'] == 0
        metric = metrics(raw,(directory/'benchmark-gc.log').read_text().splitlines(),artifacts['java21'])
        assert metric == read(label+'-metrics.json') and metric['evidence_consistent']
        persisted = records(directory,raw['workload']); persisted['document_transitions'] = fields(directory)
        assert persisted == read(label+'-records.json')
        assert 'StarGenesis stopped cleanly' in (directory/'benchmark-server.log').read_text()
        assert 'real-settlement=disabled' in (directory/'benchmark-server.log').read_text()
        for suffix in ['', '-records', '-metrics']:
            (root/(label+suffix+'.json')).write_bytes((base/(label+suffix+'.json')).read_bytes())
    runtime = runtime_summary(root); assert runtime == read('runtime-summary.json')
for process in read('processes.json'):
    assert process['exited']
    if process['record'] in ['paper-personal-command.json','folia-personal-command.json']:
        expected = 0 if read(process['record'].replace('-command.json','.json'))['passed'] else 1
    else: expected = 0
    assert process['exit_code'] == expected
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),tests_per_jdk=1566,compatibility=compatibility,
    measurement_jvms=measurement['jvms'],measurement_samples=measurement['samples'],runtime=runtime,
    scope='Bounded field registration and allocation reductions in actual player-state reads. Shared host and automated clients; no new default-heap, 30-minute, hardware, human, organization or release acceptance.'),indent=2))
