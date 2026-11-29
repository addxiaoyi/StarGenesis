"""Read archived superseded candidate evidence without rerunning any measurement."""
import hashlib,io,json,statistics,tarfile,xml.etree.ElementTree as ET
sha=lambda raw:hashlib.sha256(raw).hexdigest()
def contents(raw):
 with tarfile.open(fileobj=io.BytesIO(raw)) as tar:
  members=[m for m in tar.getmembers() if not m.isdir()]
  assert all(m.isfile() and not m.name.startswith('/') and '..' not in m.name.split('/') for m in members)
  assert len({m.name for m in members})==len(members)
  return {m.name:tar.extractfile(m).read() for m in members}
def audit(base):
 files=contents((base/'first-candidate.tar.gz').read_bytes());index=json.loads((base/'first-candidate-files.json').read_text());assert {n:sha(v) for n,v in files.items()}==index
 read=lambda n:json.loads(files[n]);plan=read('measurement-plan.json');summary=read('measurement-summary.json');artifacts=read('artifacts.json')
 assert read('runtime-state.json')['lifecycle']=='not_run'
 assert read('measurement-state.json')['lifecycle']=='completed' and len(read('measurement-state.json')['completed'])==18
 assert plan['order']==[['baseline','java21'],['java21','baseline'],['baseline','java21']] and plan['warmup_ms']==3000 and plan['sample_ms']==1000
 assert plan['probe_sha256']==sha(files['EcologyDigestProbe.java'])==sha((base/'EcologyDigestProbe.java').read_bytes())
 for name,digest in plan['input_hashes'].items():assert sha(files['inputs/'+name+'.checkpoint'])==digest
 for label in ['java21','java25']:
  assert read(label+'/build.json')['plugin_sha256']==artifacts[label]['sha256']
  suites=[ET.fromstring(raw) for name,raw in contents(files[label+'/reports.tar.gz']).items() if name.split('/')[-1].startswith('TEST-') and name.endswith('.xml')]
  counts={k:sum(int(s.get(k,0)) for s in suites) for k in ['tests','failures','errors','skipped']};counts['suites']=len(suites)
  assert counts==dict(tests=1551,failures=0,errors=0,skipped=0,suites=148)
  assert read(label+'-results/results.json')==read('baseline-results/results.json')
  for name,raw in files.items():
   if name.startswith('baseline-results/') and not name.endswith('results.json'):assert raw==files[name.replace('baseline-results/',label+'-results/',1)]
 runs=[];timeline=[]
 for pair,labels in enumerate(plan['order']):
  for name in plan['inputs']:
   for label in labels:
    key=f'pair-{pair}-{name}-{label}';command=read(key+'-command.json');assert command['exit_code']==0;timeline.append(command)
    rows=[json.loads(l) for l in files[key+'.log'].decode().splitlines()];header,samples=rows[0],rows[1:]
    assert header['input_sha256']==plan['input_hashes'][name]
    operations=sorted({r['operation'] for r in samples})
    for op in operations:
     selected=[r for r in samples if r['operation']==op];assert [r['round'] for r in selected]==list(range(5))
     assert all(r['warmup_iterations']>=300 and r['iterations']>=50 and r['elapsed_ns']>=1000000000 for r in selected)
     runs.append(dict(pair=pair,input=name,artifact=label,operation=op,bytes_per_op=statistics.median(r['bytes_per_op'] for r in selected),ns_per_op=statistics.median(r['ns_per_op'] for r in selected)))
 assert runs==summary['runs'] and summary['fresh_jvms']==18
 assert all(a['finished_utc']<=b['started_utc'] for a,b in zip(timeline,timeline[1:]))
 for g in summary['groups']:
  rows={label:[r for r in runs if r['input']==g['input'] and r['operation']==g['operation'] and r['artifact']==label] for label in ['baseline','java21']}
  for metric in ['bytes_per_op','ns_per_op']:
   before=statistics.median(r[metric] for r in rows['baseline']);after=statistics.median(r[metric] for r in rows['java21'])
   assert g['baseline'][metric]==before and g['candidate'][metric]==after and g['reductions_percent'][metric]==100*(1-after/before)
 prior=next(g for g in summary['groups'] if g['input']=='personal-history' and g['operation']=='personalResumeStepSave')
 assert prior['reductions_percent']['ns_per_op']<0
 processes=json.loads((base/'first-candidate-processes.json').read_text());assert len(processes)==48
 failures={'prepare-inputs-command.json':1,'focused-command.json':1,'validation-command.json':1,'independent-output-review-command.json':1,'continuation-command.json':1}
 for r in processes:
  assert r['exited'] and r['exit_code']==failures.get(r['record'],0)
  assert read(r['record'])['pid']==r['pid'] and read(r['record'])['exit_code']==r['exit_code']
 return dict(files=len(files),processes_exited=len(processes),fresh_measurement_jvms=18,java_tests_per_jdk=1551,personal_save_allocation_reduction_percent=prior['reductions_percent']['bytes_per_op'],personal_save_time_reduction_percent=prior['reductions_percent']['ns_per_op'],runtime='not_run',scope='Superseded BufferedOutputStream candidate; all original measurements and validation failures retained. Not final-artifact or server evidence.')
