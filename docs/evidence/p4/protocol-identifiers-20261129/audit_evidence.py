"""Read-only portable audit. Call with the evidence directory from any cwd."""
from pathlib import Path
import hashlib,json,subprocess,sys,tarfile,xml.etree.ElementTree as ET

BASE=Path(sys.argv[1]).resolve()
sha=lambda data:hashlib.sha256(data).hexdigest()
manifest=json.loads((BASE/'manifest.json').read_text())
for name,digest in manifest.items():assert sha((BASE/name).read_bytes())==digest,name
assert {str(p.relative_to(BASE)) for p in BASE.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
source_hashes=json.loads((BASE/'source-hashes.json').read_text())
with tarfile.open(BASE/'source.tar.gz') as archive:
    assert {m.name for m in archive.getmembers() if m.isfile()}==set(source_hashes)
    for name,digest in source_hashes.items():assert sha(archive.extractfile(name).read())==digest
builds={}
for label in ['java21','java25']:
    result=json.loads((BASE/label/'build.json').read_text());totals=dict(tests=0,failures=0,errors=0,skipped=0,suites=0)
    with tarfile.open(BASE/label/'test-reports.tar.gz') as archive:
        for member in archive.getmembers():
            if not member.isfile():continue
            suite=ET.fromstring(archive.extractfile(member).read());totals['suites']+=1
            for key in ['tests','failures','errors','skipped']:totals[key]+=int(suite.attrib.get(key,0))
    assert totals==result['junit'] and totals['tests']==1586 and totals['suites']==154
    assert totals['failures']==totals['errors']==totals['skipped']==0
    builds[label]=result
compatibility=json.loads(subprocess.check_output([sys.executable,'-B',str(BASE/'audit_compatibility.py'),str(BASE)],cwd='/'))
assert compatibility==json.loads((BASE/'compatibility-audit.json').read_text())
runtime=json.loads(subprocess.check_output([sys.executable,'-B',str(BASE/'audit_protocol.py'),str(BASE)],cwd='/'))
assert runtime==json.loads((BASE/'runtime-audit.json').read_text())
bench=json.loads((BASE/'benchmark-results.json').read_text())
assert len(bench['samples'])==840 and len(bench['summary'])==28
raw_samples=[]
for path in sorted(BASE.glob('measure-*.jsonl')):
    command=json.loads((BASE/(path.stem+'-command.json')).read_text());assert command['exit_code']==0
    for line in path.read_text().splitlines():
        row=json.loads(line)
        if row['type']=='sample':
            row.update(run=path.stem,round=int(path.stem.split('-')[1][1:]),
                       bytes_per_op=row['allocated_bytes']/row['operations'],ns_per_op=row['elapsed_ns']/row['operations'])
            raw_samples.append(row)
assert raw_samples==bench['samples']
from statistics import median
for group in bench['summary']:
    for paired in group['paired']:
        for variant in ['baseline','candidate']:
            rows=[r for r in bench['samples'] if (r['peers'],r['operation'],r['rejected'],r['round'],r['variant'])==
                  (group['peers'],group['operation'],group['rejected'],paired['round'],variant)]
            assert len(rows)==5
            assert paired[variant]['bytes_per_op']==median(r['allocated_bytes']/r['operations'] for r in rows)
            assert paired[variant]['ns_per_op']==median(r['elapsed_ns']/r['operations'] for r in rows)
    for variant in ['baseline','candidate']:
        for key in ['bytes_per_op','ns_per_op']:
            assert group[variant][key]==median(pair[variant][key] for pair in group['paired'])
    for key in ['bytes_per_op','ns_per_op']:
        assert group['reduction_percent'][key]==100*(1-group['candidate'][key]/group['baseline'][key])
for name in ['java21-verify','java25-verify','boundaries','paper-protocol-runtime','folia-protocol-runtime']:
    assert json.loads((BASE/(name+'-command.json')).read_text())['exit_code']==0
print(json.dumps(dict(passed=True,manifest_files=len(manifest),frozen_source_files=len(source_hashes),builds=builds,
                     compatibility=compatibility,runtime=runtime,benchmark_samples=840),indent=2))
