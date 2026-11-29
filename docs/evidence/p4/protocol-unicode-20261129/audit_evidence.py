"""Offline review of protocol Unicode regression, compatibility corpus and real relay records."""
import hashlib,json,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path

sys.dont_write_bytecode=True
base=Path(sys.argv[1]).resolve()
read=lambda name:json.loads((base/name).read_text())
sha=lambda data:hashlib.sha256(data).hexdigest()
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()}-{'manifest.json'}
for name,digest in manifest.items():
    path=base/name
    assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes())==digest
with tarfile.open(base/'candidate-source.tar.gz') as archive:
    members=[m for m in archive.getmembers() if m.isfile()]
    assert len(members)==400
    assert {m.name:sha(archive.extractfile(m).read()) for m in members}==read('source-hashes.json')
tests={}
for label in ['java21','java25']:
    with tarfile.open(base/(label+'-reports.tar.gz')) as archive:
        suites=[ET.fromstring(archive.extractfile(m).read()) for m in archive.getmembers()
                if m.isfile() and Path(m.name).name.startswith('TEST-') and m.name.endswith('.xml')]
    counts={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']}
    counts['suites']=len(suites)
    assert counts==read(label+'-build.json')['junit']==dict(tests=1495,failures=0,errors=0,skipped=0,suites=143)
    assert read(label+'-verify-command.json')['exit_code']==read(label+'-reproduction-command.json')['exit_code']==0
    assert 'message 0061 d800 0062 rejected: Invalid protocol payload' in (base/(label+'-reproduction.log')).read_text()
    tests[label]=counts
assert (base/'baseline-reproduction.log').read_text().count('lossless=false')==6
old=[json.loads(line) for line in (base/'baseline-corpus.jsonl').read_text().splitlines()]
new=[json.loads(line) for line in (base/'java21-corpus.jsonl').read_text().splitlines()]
assert new==[json.loads(line) for line in (base/'java25-corpus.jsonl').read_text().splitlines()]
assert len(old)==len(new)==95 and len({r['case'] for r in old})==95
changed=[]
for previous,current in zip(old,new):
    assert previous['case']==current['case'] and previous['expected']==current['expected']
    assert previous.get('utf16_sha256')==current.get('utf16_sha256')
    assert current['message_accepted']==current['relay_accepted']==current['expected']
    if current['expected']:
        assert previous==current and all(current[k] for k in ['mailbox_lossless','inbox_lossless','relay_lossless'])
    elif previous!=current:
        assert previous['message_accepted'] and previous['relay_accepted']
        assert not any(previous[k] for k in ['mailbox_lossless','inbox_lossless','relay_lossless'])
        assert current['message_error']=='Invalid protocol payload' and current['relay_error']=='Invalid protocol relay payload'
        changed.append(current['case'])
assert len(changed)==13 and sum(r['expected'] for r in new)==51
assert read('artifact-comparison.json')['java21']==dict(changed=['dev/stargenesis/paper/ProtocolRelayPacket.class',
    'dev/stargenesis/sim/ProtocolMessage.class'],added=[],removed=[])
sys.path.insert(0,str(base))
from protocol_review import checkpoint
runtime={}
for kind in ['paper','folia']:
    result=read(kind+'-runtime.json');directory=base/(kind+'-runtime')
    assert result['passed'] and not result.get('error') and len(result['checks'])==12 and all(result['checks'].values())
    assert result['plugin_jar_sha256']==read('java21-build.json')['plugin_sha256']
    assert result['benchmark_script_sha256']==sha((base/'runtime-scripts/protocol_proxy_smoke.mjs').read_bytes())
    assert set(result['servers'])=={'hub_a','hub_b','velocity'}
    for name,server in result['servers'].items():
        assert server['exit_code']==0 and server['signal'] is None
        log=(directory/server['log_file']).read_bytes()
        assert sha(log)==server['log_sha256']
        if name!='velocity':assert b'real-settlement=disabled' in log and b'StarGenesis stopped cleanly' in log
    records=[]
    for path in sorted(directory.rglob('*.state')):
        row=checkpoint(path.read_bytes());assert row['owner']==path.parent.name
        if row['domain']=='protocol-chips':assert row['unlocked']==['genesis:protocol'] and row['equipped']=='genesis:protocol'
        elif row['domain']=='protocol-inbox':assert not row['entries'] and len(row['receipts'])==2
        else:raise AssertionError(row['domain'])
        records.append(row)
    assert len(records)==3
    assert sum(row['domain']=='protocol-inbox' for row in records)==1
    runtime[kind]=dict(checks=12,records=len(records),seconds=result['duration_seconds'])
processes=read('processes.json');assert all(row['exited'] and row.get('exit_code',0)==0 for row in processes)
print(json.dumps(dict(evidence_consistent=True,files=len(manifest),tests=tests,corpus_cases=95,
    compatible_accepted=51,unchanged_rejections=31,lossy_acceptances_now_rejected=13,changed_cases=changed,
    runtime=runtime,processes_exited=len(processes),scope='Strict Unicode admission, unchanged valid wire formats, real proxy retry/deduplication. No server performance, human or production-economy acceptance.'),indent=2))
