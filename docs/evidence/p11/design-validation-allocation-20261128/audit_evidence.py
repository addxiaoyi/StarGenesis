"""Portable audit of frozen sources, model outcomes, canonical JSON, profiles and timings."""
import collections,copy,gzip,hashlib,json,math,re,statistics,string,sys,tarfile,xml.etree.ElementTree as ET
from pathlib import Path
root=Path(sys.argv[1]).resolve()
def read(name):return json.loads((root/name).read_text())
def digest(data):return hashlib.sha256(data).hexdigest()
def sha(path):return digest(path.read_bytes())
def unpack(name):
 with tarfile.open(root/name) as archive:
  result={}
  for member in archive.getmembers():
   if not member.isfile():continue
   assert not Path(member.name).is_absolute() and '..' not in Path(member.name).parts
   assert member.name not in result
   result[member.name]=archive.extractfile(member).read()
  return result
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and p.name!='manifest.json'}
for name,hash in manifest.items():assert sha(root/name)==hash,name
sources={}
for label in ['baseline','candidate']:
 hashes=read(label+'-source-hashes.json');files=unpack(label+'-source.tar.gz')
 assert files.keys()==hashes.keys() and len(files)==399
 for name,data in files.items():assert digest(data)==hashes[name],(label,name)
 sources[label]=files
changed=sorted(n for n in sources['candidate'] if sources['candidate'][n]!=sources['baseline'][n])
expected=['stargenesis-api/src/main/java/dev/stargenesis/api/design/'+n+'.java' for n in ['DesignDependency','DesignId','DesignMetadata']]+['stargenesis-api/src/test/java/dev/stargenesis/api/ContractTest.java','stargenesis-design/src/main/java/dev/stargenesis/design/Checks.java','stargenesis-design/src/test/java/dev/stargenesis/design/ProgramNodeEditingTest.java']
assert changed==sorted(expected)
artifacts=read('artifacts.json');comparison=read('artifact-comparison.json')
base_entries=artifacts['baseline']['entries'];candidate_entries=artifacts['java21']['entries']
assert comparison=={'changed':sorted(n for n in candidate_entries if n in base_entries and candidate_entries[n]!=base_entries[n]),'added':sorted(candidate_entries.keys()-base_entries.keys()),'removed':sorted(base_entries.keys()-candidate_entries.keys())}
assert comparison=={'changed':['dev/stargenesis/api/design/'+n+'.class' for n in ['DesignDependency','DesignId','DesignMetadata']]+['dev/stargenesis/design/Checks.class'],'added':[],'removed':[]}
assert read('scope.json')['baseline_plugin_sha256']==artifacts['baseline']['sha256']
assert read('scope.json')['probe_sha256']==sha(root/'DesignCodecAllocationProbe.java')
assert read('target-artifact.json')=={'sha256':artifacts['java21']['sha256'],'matches_java21':True}
for name,values in read('public-api.json').items():
 assert values['baseline']==values['java21']
 for label,hash in values.items():assert sha(root/(label+'-api-'+name+'.txt'))==hash
counts={}
for label in ['java21','java25']:
 reports=unpack(label+'-reports.tar.gz');suites=[ET.fromstring(v) for k,v in reports.items() if Path(k).name.startswith('TEST-') and k.endswith('.xml')]
 actual={key:sum(int(s.get(key,0)) for s in suites) for key in ['tests','failures','errors','skipped']};actual['suites']=len(suites)
 assert actual==read(label+'-build.json')['junit']=={'tests':1480,'failures':0,'errors':0,'skipped':0,'suites':142},(label,actual)
 assert read(label+'-build.json')['plugin_sha256']==artifacts[label]['sha256']
 seen={case.attrib['classname'].split('.')[-1]+'.'+case.attrib['name'] for suite in suites for case in suite.findall('testcase')}
 assert set(read('attribution.json')['new_java_tests'])<=seen
 counts[label]=actual

LOWER=set(string.ascii_lowercase);DIGIT=set(string.digits);HEX=DIGIT|set('abcdef')
def valid(kind,value):
 if value is None:return False
 if kind=='id':
  if len(value)>128 or value.count(':')!=1:return False
  ns,path=value.split(':')
  return (1<=len(ns)<=32 and ns[0] in LOWER and set(ns)<=LOWER|DIGIT|set('_-') and
          1<=len(path)<=95 and path[0] in LOWER|DIGIT and set(path)<=LOWER|DIGIT|set('_./-') and '..' not in value and not value.endswith('/'))
 if kind=='token':return 1<=len(value)<=64 and value[0] in LOWER and set(value)<=LOWER|DIGIT|set('_:-')
 if kind=='version':
  parts=value.split('.')
  return len(parts)==3 and all(1<=len(p)<=6 and set(p)<=DIGIT and (p=='0' or p[0]!='0') for p in parts)
 assert kind in ['metadata-hash','dependency-hash']
 return (kind=='metadata-hash' and value=='') or len(value)==64 and set(value)<=HEX
cases=read('model-cases.json');meta=read('model-cases-summary.json')
assert meta['sha256']==sha(root/'model-cases.json') and meta['cases']==len(cases)==2707
assert meta['accepted']==sum(bool(valid(c['validator'],c['value'])) for c in cases)==1367
models=read('baseline-model-results.json');assert len(models)==2707
for label in ['baseline','java21','java25']:
 result=read(label+'-model-results.json');assert result==models
 for c in cases:
  assert result[c['name']]['accepted']==c['accepted']==bool(valid(c['validator'],c['value']))
  if not c['accepted']:assert result[c['name']]['exception'] in ['java.lang.IllegalArgumentException','java.lang.NullPointerException']

def canonical(value):
 if isinstance(value,dict):
  result={k:canonical(value[k]) for k in sorted(value)}
  if 'editors' in result:result['editors']=sorted(result['editors'])
  return result
 if isinstance(value,list):return [canonical(v) for v in value]
 return value
def wire(value):return json.dumps(canonical(value),ensure_ascii=False,separators=(',',':')).encode()
def document(data):
 value=json.loads(data);assert len(data)<=262144 and wire(value)==data
 body=copy.deepcopy(value);hash=body['metadata'].pop('hash');assert digest(wire(body))==hash
 return value
inputs=unpack('inputs.tar.gz')
assert {k:digest(v) for k,v in inputs.items()}==read('input-hashes.json')
cases=json.loads(inputs['cases.json']);outcomes=json.loads(unpack('baseline-results.tar.gz')['results.json']);verified=0
assert len(cases)==len(outcomes)==142
for label in ['baseline','java21','java25']:
 files=unpack(label+'-results.tar.gz');actual=json.loads(files['results.json']);assert actual==outcomes
 for case in cases:
  result=actual[case['name']];assert result['accepted']==case['accepted']
  path=case['name']+'.json'
  if not case['accepted']:assert path not in files;continue
  node=document(files[path]);verified+=1;assert digest(files[path])==result['sha256']
  source=json.loads(inputs[case['file']])
  if case['method'] in ['load','edit']:assert wire(source)==files[path]
  if case['method']=='seal':
   source['metadata'].pop('hash');source['metadata']['hash']=digest(wire(source));assert wire(source)==files[path]
 assert len(files)==46
 assert files['legacy-migration.json']==files['blueprint-load.json']
 old=document(files['arena_ruleset-load.json']);new=document(files['arena-migration.json'])
 for key in ['id','author','source','dependencies','permissions']:assert old['metadata'][key]==new['metadata'][key]
 assert new['metadata']['schemaVersion']==2 and new['metadata']['version']=='1.0.1'

raw=gzip.decompress((root/'profile-export.json.gz').read_bytes())
projection=read('allocation-samples.json')
assert digest(raw)==projection['source_sha256'] and read('profile-provenance.json')['raw_jfr_sha256']==projection['jfr_sha256']
events=json.loads(raw)['recording']['events'];projected=[];compilation=collections.Counter();samples=collections.Counter();total=0
assert all(event['type']=='jdk.ObjectAllocationSample' for event in events)
for event in events:
 v=event['values'];frames=v.get('stackTrace',{}).get('frames',[]) if v.get('stackTrace') else []
 stack=[f['method']['type']['name']+'.'+f['method']['name'] for f in frames]
 projected.append({'weight':v['weight'],'class':v['objectClass']['name'],'stack':stack});total+=v['weight']
 if 'java/util/regex/Pattern.compile' in stack:
  caller=next((n for n in stack if n.startswith(('dev/stargenesis/design/Checks.','dev/stargenesis/api/design/DesignMetadata.','dev/stargenesis/api/design/DesignId.','dev/stargenesis/api/design/DesignDependency.'))),'other compilation')
  compilation[caller]+=v['weight'];samples[caller]+=1
assert projected==projection['events'] and len(events)==4948
profile=read('profile-compilation.json')
assert profile['compilation_weights']==dict(compilation) and profile['compilation_samples']==dict(samples) and profile['total_weight']==total
assert math.isclose(profile['compilation_weight_percent'],100*sum(compilation.values())/total,rel_tol=1e-12)
# The profiled JVM is diagnostic only and must never enter the elapsed/allocation comparison below.
plan=read('measurement-plan.json')
assert plan['order']==[['baseline','java21'],['java21','baseline'],['baseline','java21']]
assert plan['warmup_ms']==4000 and plan['sample_ms']==1000 and plan['rounds']==5 and plan['profile_run_excluded']
assert plan['input_hashes']=={name:digest(inputs[name+'.json']) for name in ['program','program-64','at-limit']}
assert plan['artifacts']=={label:artifacts[label]['sha256'] for label in ['baseline','java21']}
measurements={};last_finished=''
for pair,labels in enumerate(plan['order']):
 for name in plan['inputs']:
  for label in labels:
   key=f'pair-{pair}-{name}-{label}';cmd=read(key+'-command.json')
   assert cmd['exit_code']==0 and cmd['started_utc']>=last_finished
   last_finished=cmd['finished_utc']
   assert cmd['command'][0]==plan['java'] and cmd['command'][1:5]==plan['jvm']
   assert cmd['command'][6].split(':')[0].endswith('/'+label+'/plugin.jar') and cmd['command'][-2:]==['4000','1000']
   rows=[json.loads(line) for line in (root/(key+'.log')).read_text().splitlines()]
   assert len(rows)==21 and rows[0]=={'warmup_ms':4000,'rounds':5,'bytes':len(inputs[name+'.json']),'sample_ms':1000,'java':'21.0.10','input':name+'.json','input_sha256':plan['input_hashes'][name]}
   for op in ['load','seal','write','writeEdited']:
    group=[r for r in rows[1:] if r['operation']==op];assert [r['round'] for r in group]==list(range(5))
    for r in group:
     assert r['iterations']>=100 and r['warmup_iterations']>=500 and r['elapsed_ns']>=1_000_000_000 and r['allocated_bytes']>0
     assert math.isclose(r['ns_per_op'],r['elapsed_ns']/r['iterations'],rel_tol=1e-12)
     assert math.isclose(r['bytes_per_op'],r['allocated_bytes']/r['iterations'],rel_tol=1e-12)
    measurements[(name,pair,label,op)]={k:statistics.median(r[k] for r in group) for k in ['ns_per_op','bytes_per_op']}
performance=[]
for name in plan['inputs']:
 for op in ['load','seal','write','writeEdited']:
  pairs=[{'baseline':measurements[(name,i,'baseline',op)],'candidate':measurements[(name,i,'java21',op)],
          'time_reduction_percent':100*(1-measurements[(name,i,'java21',op)]['ns_per_op']/measurements[(name,i,'baseline',op)]['ns_per_op']),
          'allocation_reduction_percent':100*(1-measurements[(name,i,'java21',op)]['bytes_per_op']/measurements[(name,i,'baseline',op)]['bytes_per_op'])} for i in range(3)]
  before={k:statistics.median(p['baseline'][k] for p in pairs) for k in ['ns_per_op','bytes_per_op']}
  after={k:statistics.median(p['candidate'][k] for p in pairs) for k in ['ns_per_op','bytes_per_op']}
  performance.append({'input':name,'operation':op,'baseline':before,'candidate':after,'pairs':pairs,
      'time_reduction_percent':100*(1-after['ns_per_op']/before['ns_per_op']),
      'allocation_reduction_percent':100*(1-after['bytes_per_op']/before['bytes_per_op'])})

def tap(name,expected):
 text=(root/name).read_text()
 stats={k:int(re.findall(r'^# '+k+r' (\d+)$',text,re.M)[-1]) for k in ['tests','pass','fail','cancelled','skipped']}
 assert stats=={'tests':expected,'pass':expected,'fail':0,'cancelled':0,'skipped':0},(name,stats)
 return expected
for label in ['java21','java25']:tap(label+'-interop.log',10)
tap('node-design-tools.log',19);tap('java21-organization-signing.log',75)
assert 'Ran 32 tests' in (root/'python-tests.log').read_text() and (root/'python-tests.log').read_text().rstrip().endswith('OK')
signer=read('java21-organization-signing-command.json')
assert signer['environment']['SGDESIGN_VALIDATOR_JAR'].endswith('/java21/plugin.jar')
assert signer['environment']['SGDESIGN_JAVA']=='/usr/lib/jvm/java-21-openjdk-amd64/bin/java'
processes=read('processes.json')
for p in processes:
 assert p['exited'] and p['exit_code']==0,p
 info=read(p['record']);assert info['exit_code']==0 and info['pid']==p['pid']
result={'passed':True,'payload_files':len(manifest),'base_commit':read('scope.json')['base_commit'],
        'frozen_source_files_per_snapshot':399,'changed_source_files':changed,'artifact_comparison':comparison,
        'junit':counts,'new_java_tests':4,'model_cases_per_artifact':2707,'model_cases_accepted':1367,'model_cases_rejected':1340,
        'codec_cases_per_artifact':142,'independently_verified_outputs':verified,
        'profile_allocation_samples':len(events),'baseline_pattern_compilation_weight_percent':profile['compilation_weight_percent'],
        'node_interop_per_jdk':10,'node_design_tools':19,'java21_organization_signing':75,'python_tests':32,
        'benchmark_jvms':18,'performance':performance,'recorded_processes_exited':len(processes),
        'artifacts':{label:info['sha256'] for label,info in artifacts.items()},
        'allocation_reduction_percent_range':[min(p['allocation_reduction_percent'] for p in performance),max(p['allocation_reduction_percent'] for p in performance)],
        'time_reduction_percent_range':[min(p['time_reduction_percent'] for p in performance),max(p['time_reduction_percent'] for p in performance)],
        'limitations':['Shared-host Java21 microbenchmark on three fixed inputs with 256 MiB G1 heap and two active processors; medians of five samples within each of three fresh JVMs per input/artifact.',
                      'JFR weighted samples include warmup; the diagnostic JVM is excluded from the quantitative performance comparison.',
                      'Allocation is cumulative, not retained or peak heap. No new Paper/Folia runtime or dedicated-server performance claim.',
                      'Human and external acceptance resources unavailable; all phases remain incomplete and real settlement remains disabled.'],
        'goal_complete':False}
print(json.dumps(result,ensure_ascii=False,indent=2))
