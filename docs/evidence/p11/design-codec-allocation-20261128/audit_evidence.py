"""Portable read-only audit. Does not run Java, servers or benchmarks."""
import copy,hashlib,json,math,re,statistics,sys,xml.etree.ElementTree as ET
from pathlib import Path
root=Path(sys.argv[1]).resolve()
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def read(path):return json.loads((root/path).read_text())
def canonical(value):
    if isinstance(value,dict):
        result={k:canonical(value[k]) for k in sorted(value)}
        if 'editors' in result:
            assert isinstance(result['editors'],list) and all(isinstance(x,str) for x in result['editors'])
            result['editors']=sorted(result['editors'])
        return result
    if isinstance(value,list):return [canonical(x) for x in value]
    return value
def wire(value):return json.dumps(canonical(value),ensure_ascii=False,separators=(',',':')).encode()
def document(path):
    data=path.read_bytes();node=json.loads(data)
    assert len(data)<=262144 and wire(node)==data,path
    body=copy.deepcopy(node);expected=body['metadata'].pop('hash')
    assert hashlib.sha256(wire(body)).hexdigest()==expected,path
    return node
manifest=read('manifest.json')
assert set(manifest)=={str(p.relative_to(root)) for p in root.rglob('*') if p.is_file() and p.name!='manifest.json'}
for path,digest in manifest.items():assert sha(root/path)==digest,path
baseline=read('baseline/source-hashes.json');current=read('source-hashes.json')
assert len(baseline)==len(current)==399 and baseline.keys()==current.keys()
for prefix,values in [('baseline/source',baseline),('source',current)]:
    for path,digest in values.items():assert sha(root/prefix/path)==digest,(prefix,path)
changed=sorted(p for p in current if current[p]!=baseline[p])
assert changed==['stargenesis-design/src/main/java/dev/stargenesis/design/DesignCodec.java',
                 'stargenesis-design/src/test/java/dev/stargenesis/design/DesignCodecTest.java']
artifacts=read('artifacts.json')
comparison={'changed':sorted(n for n in artifacts['java21']['entries'] if n in artifacts['baseline']['entries'] and artifacts['java21']['entries'][n]!=artifacts['baseline']['entries'][n]),
            'added':sorted(artifacts['java21']['entries'].keys()-artifacts['baseline']['entries'].keys()),
            'removed':sorted(artifacts['baseline']['entries'].keys()-artifacts['java21']['entries'].keys())}
assert comparison==read('artifact-comparison.json')
assert comparison=={'changed':['dev/stargenesis/design/DesignCodec'+s+'.class' for s in ['$1','$LegacyArena','$MigrationResult','']],'added':[],'removed':[]},comparison
for suffix,values in read('nested-bytecode.json').items():
    assert values['baseline']==values['java21']
    for label,digest in values.items():assert sha(root/(label+'-nested-'+suffix[1:]+'.txt'))==digest
assert read('scope.json')['plugin_sha256']==artifacts['baseline']['sha256']
assert read('target-artifact.json')=={'sha256':artifacts['java21']['sha256'],'matches_java21':True}
counts={}
for label in ['java21','java25']:
    reports=[ET.parse(p).getroot() for p in sorted((root/label/'reports').rglob('TEST-*.xml'))]
    actual={k:sum(int(r.get(k,0)) for r in reports) for k in ['tests','failures','errors','skipped']};actual['suites']=len(reports)
    assert actual==read(label+'/build.json')['junit']=={'tests':1476,'failures':0,'errors':0,'skipped':0,'suites':142},(label,actual)
    assert read(label+'/build.json')['plugin_sha256']==artifacts[label]['sha256']
    assert 'BUILD SUCCESS' in (root/(label+'-verify.log')).read_text()
    counts[label]=actual

for name,digest in read('input-hashes.json').items():assert sha(root/'inputs'/name)==digest,name
cases=read('inputs/cases.json');assert len(cases)==142
outcomes=read('baseline-results-v2/results.json');assert len(outcomes)==142
verified=0
for label in ['baseline-results-v2','java21-results','java25-results']:
    actual=read(label+'/results.json');assert actual==outcomes,label
    for case in cases:
        outcome=actual[case['name']];assert outcome['accepted']==case['accepted'],case
        output=root/label/(case['name']+'.json')
        if case['accepted']:
            value=document(output);verified+=1
            assert sha(output)==outcome['sha256']
            source=json.loads((root/'inputs'/case['file']).read_text())
            if case['method'] in ['load','edit']:
                assert wire(source)==output.read_bytes(),case
            elif case['method']=='seal':
                source['metadata'].pop('hash')
                source['metadata']['hash']=hashlib.sha256(wire(source)).hexdigest()
                assert wire(source)==output.read_bytes(),case
        else:
            assert not output.exists()
            assert outcome['exception'] in ['dev.stargenesis.design.DesignValidationException','java.lang.SecurityException']
    assert len(list((root/label).glob('*.json')))==46
    migrated=document(root/label/'legacy-migration.json')
    assert migrated==document(root/label/'blueprint-load.json')
    old=document(root/label/'arena_ruleset-load.json');new=document(root/label/'arena-migration.json')
    for key in ['id','author','source','dependencies','permissions']:
        assert new['metadata'][key]==old['metadata'][key]
    assert new['metadata']['schemaVersion']==2 and new['metadata']['version']=='1.0.1'

performance=[]
for name in ['program','program-64','at-limit']:
    samples={}
    for variant in ['baseline','java21']:
        env=read(variant+'-measurement-environment.json')
        assert env['plugin_sha256']==artifacts[variant]['sha256'] and env['shared_host'] and env['isolated_fresh_jvm']
        fork_stats=[]
        for fork in range(3):
            label=f'{variant}-measure-{name}-{fork}'
            rows=[json.loads(line) for line in (root/(label+'.log')).read_text().splitlines()]
            header=rows[0];assert len(rows)==21
            assert header=={'warmup_ms':2000,'rounds':5,'bytes':(root/'inputs'/(name+'.json')).stat().st_size,
                            'sample_ms':400,'java':'21.0.10','input':name+'.json','input_sha256':sha(root/'inputs'/(name+'.json'))}
            command=read(label+'-command.json')
            assert command['exit_code']==0 and command['command'][1:5]==env['jvm']
            assert command['command'][5]=='-cp' and command['command'][6].split(':')[0].endswith('/'+variant+'/plugin.jar')
            stats={}
            for op in ['load','seal','write','writeEdited']:
                group=[r for r in rows[1:] if r['operation']==op];assert [r['round'] for r in group]==list(range(5))
                for r in group:
                    assert r['iterations']>=100 and r['warmup_iterations']>=500 and r['elapsed_ns']>=400_000_000 and r['allocated_bytes']>0
                    assert math.isclose(r['ns_per_op'],r['elapsed_ns']/r['iterations'],rel_tol=1e-12)
                    assert math.isclose(r['bytes_per_op'],r['allocated_bytes']/r['iterations'],rel_tol=1e-12)
                stats[op]={key:statistics.median(r[key] for r in group) for key in ['ns_per_op','bytes_per_op']}
            fork_stats.append(stats)
        samples[variant]={op:{key:statistics.median(f[op][key] for f in fork_stats) for key in ['ns_per_op','bytes_per_op']} for op in ['load','seal','write','writeEdited']}
        samples[variant]['forks']=fork_stats
    for op in ['load','seal','write','writeEdited']:
        before=samples['baseline'][op];after=samples['java21'][op]
        performance.append({'input':name,'operation':op,'baseline':before,'candidate':after,
            'allocation_reduction_percent':100*(1-after['bytes_per_op']/before['bytes_per_op']),
            'time_reduction_percent':100*(1-after['ns_per_op']/before['ns_per_op']),
            'baseline_forks':[f[op] for f in samples['baseline']['forks']],
            'candidate_forks':[f[op] for f in samples['java21']['forks']]})

def tap(name,expected):
    text=(root/name).read_text()
    stats={key:int(re.findall(r'^# '+key+r' (\d+)$',text,re.M)[-1]) for key in ['tests','pass','fail','cancelled','skipped']}
    assert stats=={'tests':expected,'pass':expected,'fail':0,'cancelled':0,'skipped':0},(name,stats)
    return expected
interop={label:tap(label+'-interop.log',10) for label in ['java21','java25']}
signer=tap('java21-organization-signing.log',75)
initial=(root/'node-design-tools.log').read_text()
assert len(re.findall(r'^not ok ',initial,re.M))==65
for n in range(1,20):assert re.search(r'^ok '+str(n)+r' - ',initial,re.M)
assert 'Ran 32 tests' in (root/'python-tests.log').read_text() and (root/'python-tests.log').read_text().rstrip().endswith('OK')
assert 'TypeError' in (root/'prepare-cases.log').read_text()
assert 'NoSuchFileException' in (root/'baseline-compatibility.log').read_text()
allowed_failures={'prepare-cases-command.json','baseline-compatibility-command.json','node-design-tools-command.json'}
processes=read('processes.json')
assert {p['record'] for p in processes if p['exit_code']!=0}==allowed_failures
for item in processes:
    assert item['exited']
    command=read(item['record']);assert command['pid']==item['pid'] and command['exit_code']==item['exit_code']
reductions=[r['allocation_reduction_percent'] for r in performance]
timing=[r['time_reduction_percent'] for r in performance]
result={'passed':True,'payload_files':len(manifest),'base_commit':read('scope.json')['base_commit'],
        'source_files_per_snapshot':399,'changed_source_files':changed,'artifact_comparison':comparison,
        'junit':counts,'compatibility_cases_per_artifact':142,'compatibility_accepted':45,'compatibility_rejected':97,
        'independently_verified_outputs':verified,'node_interop_per_jdk':interop,'node_organization_signing':signer,
        'independent_node_helpers':19,'python_tests':32,'recorded_processes_exited':len(processes),
        'artifacts':{label:info['sha256'] for label,info in artifacts.items()},
        'benchmark_jvms':18,'allocation_reduction_percent_range':[min(reductions),max(reductions)],
        'time_reduction_percent_range':[min(timing),max(timing)],'performance':performance,
        'limitations':['Shared-host Java21 microbenchmark with fixed 256MiB G1 heap and two active processors; medians of five samples per JVM, then three fresh JVMs per input and artifact.',
                      'Cumulative allocation is not retained heap, peak heap, server latency or throughput.',
                      'No new Paper/Folia runtime or dedicated-hardware performance claim; prior runtime evidence remains bound to prior artifacts.',
                      'External resources unavailable; all phases remain incomplete and real settlement remains disabled.'],
        'retained_failures':['First corpus generator could not sort an intentionally malformed editor object; its dependent probe had no cases.json.',
                             'Initial organization signer test run lost its mutable target JAR to concurrent clean; 65 failures retained. Repeated only the organization suite against the immutable candidate JAR.'],
        'goal_complete':False}
print(json.dumps(result,ensure_ascii=False,indent=2))
