"""Verify archived builds, authentication measurements and actual relay state independently."""
import hashlib,json,statistics,subprocess,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
import peer_review
ROOT=Path(sys.argv[1]).resolve()
read=lambda name:json.loads((ROOT/name).read_text())
sha=lambda value:hashlib.sha256(value).hexdigest()
report={}
manifest=ROOT/'manifest.json'
if manifest.exists():
 entries=read('manifest.json')
 assert {str(p.relative_to(ROOT)) for p in ROOT.rglob('*') if p.is_file() and p.name!='manifest.json'}==set(entries)
 for name,digest in entries.items():
  path=ROOT/name
  assert path.resolve().is_relative_to(ROOT) and not path.is_symlink() and sha(path.read_bytes())==digest,name
 report['manifest_files']=len(entries)
frozen=read('source-hashes.json')
with tarfile.open(ROOT/'source.tar.gz') as tar:
 actual={p.name:sha(tar.extractfile(p).read()) for p in tar if p.isfile()}
assert actual==frozen
report['frozen_files']=len(frozen)
if (ROOT/'first-candidate.tar.gz').exists():
 with tarfile.open(ROOT/'first-candidate.tar.gz') as tar:
  archived={p.name:sha(tar.extractfile(p).read()) for p in tar if p.isfile()}
  assert archived==read('first-candidate-manifest.json')
  prior=json.loads(tar.extractfile('paper-protocol-runtime.json').read())
  assert prior['passed'] and len(prior['checks'])==70 and all(prior['checks'].values())
  assert prior['plugin_jar_sha256']!=read('artifacts.json')['java21']
 report['superseded_candidate']=dict(files=len(archived),paper_protocol_checks=70,benchmark_samples=1260)

assert (ROOT/'boundaries.log').read_text().startswith('PASS:')
builds={}
for label in ['java21','java25']:
 counts=dict(tests=0,failures=0,errors=0,skipped=0,suites=0)
 with tarfile.open(ROOT/label/'reports.tar.gz') as tar:
  for p in tar:
   if not p.isfile() or '/TEST-' not in p.name or not p.name.endswith('.xml'):continue
   suite=ET.fromstring(tar.extractfile(p).read());counts['suites']+=1
   for k in ['tests','failures','errors','skipped']:counts[k]+=int(suite.get(k,0))
 assert counts==read(label+'/build.json')['junit']==dict(tests=1573,failures=0,errors=0,skipped=0,suites=152)
 assert read(label+'/build.json')['plugin_sha256']==read('artifacts.json')[label]
 builds[label]=counts
report['builds']=builds
comparison=read('artifact-comparison.json')
assert comparison['artifacts']==read('artifacts.json')
for name in ['ProtocolRelayPacketCodec','ProtocolRelayAcknowledgementCodec','FactoryRelayPacketCodec','ArenaRelayPacketCodec','ProtocolRelaySettings']:
 key='dev/stargenesis/paper/'+name+'.class'
 assert comparison['entries']['baseline'][key]==comparison['entries']['java21'][key]
report['wire_codec_classes_unchanged']=True
assert len(read('nested-bytecode.json')['unchanged_instructions'])==13
plan=read('benchmark-plan.json');rows=[]
assert len(plan)==18
for entry in plan:
 command=read(entry['label']+'-command.json');assert command['exit_code']==0
 assert entry['jar_sha256']==read('artifacts.json')['baseline' if entry['variant']=='original' else 'java21']
 lines=[json.loads(line) for line in (ROOT/(entry['label']+'.log')).read_text().splitlines() if line.startswith('{')]
 assert len(lines)==71 and len(lines[0]['order'].split(','))==entry['peers']
 for row in lines[1:]:
  assert row['operations']>=128 and row['operations']%32==0 and row['elapsed_ns']>=200_000_000 and row['allocated_bytes']>0
  assert row['variant']==entry['variant'] and row['peers']==entry['peers']
  row['round']=entry['round'];rows.append(row)
bench=read('benchmark-results.json');assert bench['samples']==len(rows)==1260 and bench['jvms']==18
for result in bench['results']:
 for variant in ['original','selected']:
  values=[r for r in rows if r['variant']==variant and all(r[k]==result[k] for k in ['peers','operation','rejected'])]
  assert len(values)==15
  for key,total in [('bytes','allocated_bytes'),('ns','elapsed_ns')]:
   medians=[statistics.median(r[total]/r['operations'] for r in values if r['round']==i) for i in [1,2,3]]
   assert medians==result[variant+'_'+key+'_rounds']
   assert statistics.median(medians)==result[variant+'_'+key]
 for key in ['bytes','ns']:
  assert result[key+'_reduction_pct']==100*(1-result['selected_'+key]/result['original_'+key])
report['benchmark']=dict(jvms=18,samples=len(rows),workloads=len(bench['results']),all_samples_retained=True)
peer_review.ROOT=ROOT
labels=['paper-factory','folia-factory','paper-arena','folia-arena']
report['peer_runtime']={label:peer_review.audit_runtime(label,True) for label in labels}
assert (ROOT/'paper-factory-runtime/peer-binding-snapshots/after.checkpoint').read_bytes()==(ROOT/'folia-factory-runtime/peer-binding-snapshots/after.checkpoint').read_bytes()
report['cluster']=peer_review.audit_cluster()
protocol=subprocess.run([sys.executable,'-B',str(ROOT/'audit_protocol.py'),str(ROOT)],capture_output=True,text=True)
assert protocol.returncode==0,protocol.stderr
report['protocol']=json.loads(protocol.stdout)
report['runtime_checks']=sum(v['checks'] for v in report['peer_runtime'].values())+report['cluster']['checks']+sum(v['checks'] for v in report['protocol']['runtime'].values())
assert report['runtime_checks']==273
for path in ROOT.glob('*-runtime.json'):
 data=json.loads(path.read_text())
 assert data['benchmark_script_sha256']==read('runtime-script-versions.json')['proxy_driver'][path.stem.removesuffix('-runtime')]
 if 'arena_scenario_sha256' in data:
  name='arena_cluster_runtime.mjs' if 'cluster' in data else 'arena_proxy_smoke_scenario.mjs'
  assert data['arena_scenario_sha256']==sha((ROOT/'runtime-scripts'/name).read_bytes())
if (ROOT/'processes.json').exists():
 processes=read('processes.json');assert all(p['exited'] for p in processes);report['processes_exited']=len(processes)
if (ROOT/'runtime-files.json').exists():
 for name,item in read('runtime-files.json').items():
  raw=(ROOT/name).read_bytes();assert len(raw)==item['bytes'] and sha(raw)==item['sha256']
observer=subprocess.run([sys.executable,'-B',str(ROOT/'audit_observer.py'),str(ROOT)],capture_output=True,text=True)
assert observer.returncode==0,observer.stderr
report['preserved_observer_failure']=json.loads(observer.stdout)
versions=read('runtime-script-versions.json')['peer_response_binding_scenario']
old=sha((ROOT/'first-runtime/peer_response_binding_scenario.mjs').read_bytes())
new=sha((ROOT/'before-line-guard-peer_response_binding_scenario.mjs').read_bytes())
assert versions==dict(folia_factory=new,first_paper_factory=old,paper_factory=new,paper_arena=new,folia_arena=new)
assert sha((ROOT/'second-runtime/protocol_proxy_smoke.mjs').read_bytes())==read('runtime-script-versions.json')['proxy_driver']['paper-protocol']
assert sha((ROOT/'matrix-protocol_proxy_smoke.mjs').read_bytes())==read('runtime-script-versions.json')['proxy_driver']['paper-factory']
assert sha((ROOT/'runtime-scripts/protocol_proxy_smoke.mjs').read_bytes())==read('runtime-script-versions.json')['proxy_driver']['paper-factory-restart']
factory=subprocess.run([sys.executable,'-B',str(ROOT/'audit_factory.py'),str(ROOT)],capture_output=True,text=True)
assert factory.returncode==0,factory.stderr
report['factory_wire_and_preserved_failure']=json.loads(factory.stdout)
assert '# pass 5' in (ROOT/'node-helpers-final.log').read_text()
restart=subprocess.run([sys.executable,'-B',str(ROOT/'audit_restart.py'),str(ROOT)],capture_output=True,text=True)
assert restart.returncode==0,restart.stderr
report['restart']=json.loads(restart.stdout)
report['restart_checks']=sum(report['restart'][label]['checks'] for label in ['paper-factory-restart','folia-factory-restart'])
report['passed']=True
print(json.dumps(report,indent=2,ensure_ascii=False))
