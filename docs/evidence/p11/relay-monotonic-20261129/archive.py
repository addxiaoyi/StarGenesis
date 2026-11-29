from pathlib import Path
import hashlib, json, shutil, subprocess, tarfile, zipfile

ROOT = Path('/home/add/stargenesis')
WORK = Path(__file__).resolve().parent
DEST = ROOT / 'docs/evidence/p11/relay-monotonic-20261129'
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
load = lambda p: json.loads(p.read_text())
labels = [kind + '-' + domain for domain in ['protocol', 'factory', 'arena'] for kind in ['paper', 'folia']]
DEST.mkdir()

artifacts = {}
for label in ['java21', 'java25']:
    build = load(WORK / label / 'build.json')
    assert sha(WORK / label / 'plugin.jar') == build['jar_sha256']
    artifacts[label] = build
assert sha(ROOT / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar') == artifacts['java21']['jar_sha256']
source_hashes = load(WORK / 'source-hashes.json')
assert all(sha(ROOT / name) == digest for name, digest in source_hashes.items())
with zipfile.ZipFile(WORK / 'baseline/plugin.jar') as old, zipfile.ZipFile(WORK / 'java21/plugin.jar') as new:
    before, after = set(old.namelist()), set(new.namelist())
    comparison = dict(added=sorted(after-before), removed=sorted(before-after),
                      changed=sorted(name for name in before & after if old.read(name) != new.read(name)))
    expected = ['ArenaRelayOutboxService', 'FactoryRelayOutboxService', 'ProtocolRelayOutboxService']
    assert comparison['added'] == ['dev/stargenesis/paper/RelayRetryTiming.class'] and not comparison['removed']
    assert all(any(name.startswith('dev/stargenesis/paper/' + service) for service in expected) for name in comparison['changed'])
    codecs = ['ProtocolRelayPacketCodec', 'ProtocolRelayAcknowledgementCodec', 'FactoryRelayPacketCodec', 'ArenaRelayPacketCodec']
    comparison['unchanged_wire_codecs'] = {codec: hashlib.sha256(new.read('dev/stargenesis/paper/'+codec+'.class')).hexdigest() for codec in codecs}
    for codec in codecs:
        entry = 'dev/stargenesis/paper/' + codec + '.class'
        assert old.read(entry) == new.read(entry)

runtimes = {}
processes = []
for label in labels:
    result = load(WORK / (label+'-runtime.json'))
    assert result['passed'] and all(result['checks'].values())
    assert result['plugin_jar_sha256'] == artifacts['java21']['jar_sha256']
    for server in result['servers'].values():
        assert server['exit_code'] == 0
        processes.append(server['pid'])
    domain = label.split('-')[1]
    for server in result.get(domain+'_source_restarts', []):
        assert server['exit_code'] == 0 and server.get('signal') is None
        processes.append(server['pid'])
    runtimes[label] = dict(checks=len(result['checks']), passed=True)

first = load(WORK/'first-attempt/paper-protocol-runtime.json')
for server in list(first['servers'].values()) + first['protocol_source_restarts']:
    assert server['exit_code'] == 0 and server.get('signal') is None
    processes.append(server['pid'])
for pid in processes:
    assert not Path('/proc', str(pid)).exists(), pid

names = ['build.py','run.py','runtime.py','archive.py','audit_evidence.py','source-hashes.json','source.tar.gz',
         'targeted.log','targeted-boundaries.log','build.log','boundaries.log','boundaries-command.json',
         'initial-runtime-scripts.tar.gz','initial-runtime-script-hashes.json','observer-failure-review.json','node-helpers.log',
         'protocol_review.py','arena_review.py','factory_review.py','audit_runtime.py','runtime-audit.json','hmac-audit.json']
names += [str(p.relative_to(WORK)) for p in (WORK/'baseline').rglob('*') if p.is_file() and p.suffix != '.jar']
names += [str(p.relative_to(WORK)) for p in (WORK/'targeted-reports').glob('*')]
for label in ['java21','java25']:
    names += [label+'/build.json',label+'/test-reports.tar.gz',label+'-verify.log',label+'-verify-command.json']
for label in labels:
    names += [label+'-runtime.json',label+'-runtime-command.json']
names += ['first-attempt/paper-protocol-runtime.json','first-attempt/paper-protocol-runtime-command.json']
for name in names:
    dest = DEST / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(WORK/name, dest)

with tarfile.open(DEST/'runtime-logs.tar.gz','w:gz') as archive:
    for label in labels + ['first-attempt/paper-protocol']:
        archive.add(WORK/(label+'-runtime.log'),arcname=label+'-runtime.log')
        for p in sorted((WORK/(label+'-runtime')).glob('*.log')):
            archive.add(p,arcname=label+'-runtime/'+p.name)
        for p in sorted((WORK/(label+'-runtime')).rglob('*')):
            if p.is_file() and '-snapshots' in str(p.relative_to(WORK)):
                archive.add(p,arcname=str(p.relative_to(WORK)))
        if label.endswith('-factory'):
            for name in ['factory-v1.checkpoint','factory-relay/inbox-v1.checkpoint']:
                p = WORK/(label+'-runtime/hub_b/plugins/StarGenesis')/name
                archive.add(p,arcname=str(p.relative_to(WORK)))
    p = WORK/'first-attempt/paper-protocol-runtime/hub_b/plugins/StarGenesis/player-state/d0b5e70c-681a-3409-b706-b8dcb1ff5dce/protocol-inbox.state'
    archive.add(p,arcname=str(p.relative_to(WORK)))

script_hashes = {}
with tarfile.open(DEST/'runtime-scripts.tar.gz','w:gz') as archive:
    for name in subprocess.check_output(['git','ls-files','scripts'],cwd=ROOT,text=True).splitlines():
        p = ROOT/name
        archive.add(p,arcname=name)
        script_hashes[name] = sha(p)
(DEST/'runtime-script-hashes.json').write_text(json.dumps(script_hashes,indent=2)+'\n')
(DEST/'artifact-comparison.json').write_text(json.dumps(comparison,indent=2)+'\n')
summary = dict(baseline=load(WORK/'baseline/metadata.json'),artifacts=artifacts,
               targeted_tests=67,baseline_regressions=4,source_files=len(source_hashes),
               runtime=runtimes,owned_server_processes=processes,
               scope='Monotonic retry and throttle correctness. Clock adjustments and signed wraparound are injected only in unit tests. Runtime checks use offline clients, actual Paper/Folia and Velocity, durable outboxes, delayed storage, replay and normal source restart. No host clock changes, performance measurements or external acceptance.')
(DEST/'summary.json').write_text(json.dumps(summary,indent=2)+'\n')
(DEST/'manifest.json').write_text(json.dumps({str(p.relative_to(DEST)):sha(p) for p in sorted(DEST.rglob('*')) if p.is_file()},indent=2)+'\n')
print(json.dumps(summary,indent=2))
