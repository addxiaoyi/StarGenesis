"""Read-only checks for the archived clock regression results; accepts an evidence directory."""
from pathlib import Path
import base64, hashlib, json, subprocess, sys, tarfile, xml.etree.ElementTree as ET

base = Path(sys.argv[1]).resolve()
load = lambda name: json.loads((base/name).read_text())
sha = lambda data: hashlib.sha256(data).hexdigest()
manifest = load('manifest.json')
assert set(manifest) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    assert sha((base/name).read_bytes()) == digest, name

summary = load('summary.json')
for archive_name, hashes_name in [('source.tar.gz','source-hashes.json'), ('runtime-scripts.tar.gz','runtime-script-hashes.json'),
                                ('initial-runtime-scripts.tar.gz','initial-runtime-script-hashes.json')]:
    hashes = load(hashes_name)
    with tarfile.open(base/archive_name) as archive:
        assert set(hashes) == {m.name for m in archive.getmembers() if m.isfile()}
        for name, digest in hashes.items():
            assert sha(archive.extractfile(name).read()) == digest, name

for label in ['java21','java25']:
    total = dict(tests=0, failures=0, errors=0, skipped=0, suites=0)
    with tarfile.open(base/label/'test-reports.tar.gz') as archive:
        for member in archive.getmembers():
            if not member.isfile(): continue
            root = ET.fromstring(archive.extractfile(member).read())
            total['suites'] += 1
            for key in ['tests','failures','errors','skipped']:
                total[key] += int(root.attrib[key])
    assert total == load(label+'/build.json')['junit'] == summary['artifacts'][label]['junit']
    assert total == dict(tests=1596,failures=0,errors=0,skipped=0,suites=154)
    assert load(label+'-verify-command.json')['exit_code'] == 0
    assert '[INFO] BUILD SUCCESS' in (base/(label+'-verify.log')).read_text()

for folder, expected_tests, expected_failures in [('baseline/reports',4,4),('targeted-reports',67,0)]:
    reports = [ET.parse(p).getroot() for p in (base/folder).glob('TEST-*.xml')]
    assert len(reports) == 3
    assert sum(int(r.attrib['tests']) for r in reports) == expected_tests
    assert sum(int(r.attrib['failures']) for r in reports) == expected_failures
    assert all(int(r.attrib['errors']) == int(r.attrib['skipped']) == 0 for r in reports)

packets = 0
with tarfile.open(base/'runtime-logs.tar.gz') as logs:
    for label, observed in summary['runtime'].items():
        result = load(label+'-runtime.json')
        assert result['passed'] and result['checks'] and all(result['checks'].values())
        assert len(result['checks']) == observed['checks']
        assert result['plugin_jar_sha256'] == summary['artifacts']['java21']['jar_sha256']
        scripts = load('initial-runtime-script-hashes.json' if label == 'folia-protocol' else 'runtime-script-hashes.json')
        assert result['benchmark_script_sha256'] == scripts['scripts/protocol_proxy_smoke.mjs']
        assert load(label+'-runtime-command.json')['exit_code'] == 0
        domain = label.split('-')[1]
        servers = list(result['servers'].values()) + result.get(domain+'_source_restarts',[])
        for server in servers:
            assert server['exit_code'] == 0 and server.get('signal') is None
            raw = logs.extractfile(label+'-runtime/'+server['log_file']).read()
            assert sha(raw) == server['log_sha256']
        worker = result[domain+'_outbox_worker']
        for packet in worker.get('packets',[]) + ([worker] if 'packet_base64' in worker else []):
            assert sha(base64.b64decode(packet['packet_base64'],validate=True)) == packet['packet_sha256']
            packets += 1
        for snapshot in worker.get('snapshots',{}).values():
            assert sha(logs.extractfile(label+'-runtime/'+snapshot['file']).read()) == snapshot['sha256']

assert load('boundaries-command.json')['exit_code'] == 0
runtime = json.loads(subprocess.check_output([sys.executable,'-B',str(base/'audit_runtime.py'),str(base)],cwd='/'))
assert runtime == load('runtime-audit.json')
first = load('first-attempt/paper-protocol-runtime.json')
assert not first['passed'] and 'restarted source acknowledgement' in first['error']
assert first['clients']['SgRelaySource']['messages'] == load('observer-failure-review.json')['client_messages']
from protocol_review import packet as protocol_packet, checkpoint as protocol_checkpoint
original = next(p for p in first['protocol_outbox_worker']['packets'] if p['label'] == 'shutdown')
request = protocol_packet(base64.b64decode(original['packet_base64'],validate=True))
with tarfile.open(base/'runtime-logs.tar.gz') as logs:
    name = 'first-attempt/paper-protocol-runtime/hub_b/plugins/StarGenesis/player-state/' + request['owner'] + '/protocol-inbox.state'
    final = protocol_checkpoint(logs.extractfile(name).read())
assert final == load('observer-failure-review.json')['verified_recipient']
assert final['receipts'][request['id']] == dict(expires=request['expires'],request_digest=request['request_digest'])
assert sum(e['payload'] == request['payload'] for e in final['entries']) == 1
print(json.dumps(dict(passed=True,files=len(manifest),tests_per_jdk=1596,suites_per_jdk=154,
                     targeted_tests=67,baseline_failures=4,runtime_checks=sum(x['checks'] for x in summary['runtime'].values()),
                     packet_hashes=packets),indent=2))
