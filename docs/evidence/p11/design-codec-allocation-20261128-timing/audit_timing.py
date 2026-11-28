"""Audit the additional alternating-order experiment, retaining the initial comparison."""
import hashlib,json,math,statistics,sys
from pathlib import Path
root=Path(sys.argv[1]).resolve()
def read(name):return json.loads((root/name).read_text())
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest()
manifest=read('manifest.json')
assert set(manifest)=={p.name for p in root.iterdir() if p.is_file() and p.name!='manifest.json'}
for name,digest in manifest.items():assert sha(root/name)==digest,name
plan=read('plan.json');original=read('original-audit.json')
assert plan['order']==[['baseline','java21'],['java21','baseline'],['baseline','java21']]
assert plan['warmup_ms']==4000 and plan['sample_ms']==1000 and plan['rounds']==5
assert all(digest==original['artifacts'][label] for label,digest in plan['artifacts'].items())
assert read('probe-attribution.json')['probe_source_sha256']==sha(root/'DesignCodecAllocationProbe.java')
assert read('processes.json')==[{'record':f'pair-{i}-{label}-command.json','pid':read(f'pair-{i}-{label}-command.json')['pid'],'exit_code':0,'exited':True} for i,labels in enumerate(plan['order']) for label in labels]
samples={};last_finished=''
for pair,labels in enumerate(plan['order']):
    for label in labels:
        name=f'pair-{pair}-{label}';command=read(name+'-command.json')
        assert command['exit_code']==0 and command['started_utc']>=last_finished
        last_finished=command['finished_utc']
        assert command['command'][0]==plan['java'] and command['command'][1:5]==plan['jvm']
        assert command['command'][6].split(':')[0].endswith('/'+label+'/plugin.jar')
        assert command['command'][-2:]==['4000','1000']
        rows=[json.loads(line) for line in (root/(name+'.log')).read_text().splitlines()]
        assert len(rows)==21
        assert rows[0]=={'warmup_ms':4000,'rounds':5,'bytes':262144,'sample_ms':1000,'java':'21.0.10','input':'at-limit.json','input_sha256':plan['input_sha256']}
        for op in ['load','seal','write','writeEdited']:
            group=[r for r in rows[1:] if r['operation']==op]
            assert [r['round'] for r in group]==list(range(5))
            for r in group:
                assert r['iterations']>=100 and r['warmup_iterations']>=500 and r['elapsed_ns']>=1_000_000_000
                assert r['allocated_bytes']>0
                assert math.isclose(r['ns_per_op'],r['elapsed_ns']/r['iterations'],rel_tol=1e-12)
                assert math.isclose(r['bytes_per_op'],r['allocated_bytes']/r['iterations'],rel_tol=1e-12)
            samples[(pair,label,op)]={k:statistics.median(r[k] for r in group) for k in ['ns_per_op','bytes_per_op']}
results=[]
for op in ['load','seal','write','writeEdited']:
    pairs=[{'baseline':samples[(i,'baseline',op)],'candidate':samples[(i,'java21',op)],
            'time_reduction_percent':100*(1-samples[(i,'java21',op)]['ns_per_op']/samples[(i,'baseline',op)]['ns_per_op'])} for i in range(3)]
    before={k:statistics.median(p['baseline'][k] for p in pairs) for k in ['ns_per_op','bytes_per_op']}
    after={k:statistics.median(p['candidate'][k] for p in pairs) for k in ['ns_per_op','bytes_per_op']}
    initial=next(r for r in original['performance'] if r['input']=='at-limit' and r['operation']==op)
    results.append({'operation':op,'baseline':before,'candidate':after,
        'time_reduction_percent':100*(1-after['ns_per_op']/before['ns_per_op']),
        'allocation_reduction_percent':100*(1-after['bytes_per_op']/before['bytes_per_op']),
        'pairs':pairs,'initial_time_reduction_percent':initial['time_reduction_percent']})
print(json.dumps({'passed':True,'benchmark_jvms':6,'payload_files':len(manifest),'recorded_processes_exited':6,
                  'performance':results,'reason':plan['reason'],'artifacts':plan['artifacts'],
                  'limitations':['Shared-host experiment; the initial block-ordered samples remain included separately.',
                                 'No claim of dedicated-server performance or stable timing improvement.']},indent=2))
