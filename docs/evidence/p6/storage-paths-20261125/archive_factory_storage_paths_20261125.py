from pathlib import Path
import base64,datetime,hashlib,importlib.util,json,re,shutil,subprocess
root=Path('/home/add/stargenesis');work=root/'.work';out=root/'docs/evidence/p6/storage-paths-20261125'
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()
def module(name,path):
    spec=importlib.util.spec_from_file_location(name,path);obj=importlib.util.module_from_spec(spec);spec.loader.exec_module(obj);return obj
binary=module('binary',work/'review_factory_storage_paths_20261125.py')
portable=module('portable',work/'audit_factory_storage_paths_20261125.py')
build=json.loads((work/'factory-storage-paths-build-sequence-20261125.json').read_text())
runtime=json.loads((work/'factory-storage-paths-runtime-sequence-20261125.json').read_text())
for state in [build,runtime]:
    assert state['lifecycle']=='completed' and state['passed'] and not Path('/proc',str(state['worker_pid'])).exists()
    for path,digest in state['source_sha256'].items():assert sha(root/path)==digest,path
expected=build['builds'][0]['plugin_sha256'];assert runtime['plugin_sha256']==expected
assert sha(root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==expected
copies=[]
def copy(source,target):
    source=Path(source);assert source.is_file(),source;copies.append((source,out/target,sha(source)))
summary={'phase':'P6 factory checkpoint, roster, receipt and WAL path guards','created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),
         'implementation_commit':'bd403ae','base_commit':'4bf5f6a','plugin_sha256':expected,'new_tests':17,'targeted_tests':63,
         'node_reused_tests':49,'builds':{},'runtime':[],
         'scope':['Temporary pre-fix probes replaced record symlinks and followed the relay directory link; all fixtures were restored and removed. No real data or outside attack was involved.',
                  'Checks cover plugin-data/factory-relay directory types, record replacement targets, cached state on failure and replay after repair. Formats and transaction order are unchanged.',
                  'Paper/Folia use offline clients, two backends, Velocity and an owned input fixture on the shared local host. Each run includes one intentional target JVM SIGKILL and two expected plugin-startup refusals.',
                  'New path cases cover readable/dangling roster, factory record, relay directory and receipt links. Original queue admission, search/write failures, WAL recovery and replay regressions also run.',
                  'Python independently decodes all new snapshots, rehashes factory state and checks conserved material mass and credits. Final bytes also match a seven-command production-session replay and the earlier storage-access fixture.',
                  'Independent decoder development initially used the wrong component mass coefficient; the historical fixture rejected it. The initial decoder and correction are retained. Production source and artifacts were unchanged.',
                  'Build/probe/Paper activity overlaps the final Folia reserve20 P11 profile of the older frozen protocol artifact. This new artifact has no performance result.',
                  'No real settlement, human acceptance, physical power-loss, isolated performance, full adversarial filesystem-race or upstream production adapter acceptance. Credentials, HMAC secrets and JARs are excluded.']}
for b in build['builds']:
    jdk=b['jdk'];assert b['counts']==dict(tests=654,failures=0,errors=0,skipped=0)
    assert b['signing_checks']==28 and sha(work/f'factory-storage-paths-java{jdk}.jar')==b['plugin_sha256']
    summary['builds'][str(jdk)]=b
    prefix=f'factory-storage-paths-java{jdk}-20261125'
    for suffix in ['.json','-verify.log','-signing.log']:copy(work/(prefix+suffix),f'java{jdk}{suffix}')
for r in runtime['runs']:
    assert r['passed'] and r['exit_code']==0 and r['checks']==50
    directory=Path(r['command'][r['command'].index('--directory')+1]);raw_path=Path(r['command'][r['command'].index('--result')+1]);raw=json.loads(raw_path.read_text());kind=r['kind']
    assert raw['passed'] and all(raw['checks'].values()) and raw['plugin_jar_sha256']==expected
    assert raw['benchmark_script_sha256']==sha(root/'scripts/protocol_proxy_smoke.mjs')
    pids=[r['worker_pid']]+[p['pid'] for p in list(raw['servers'].values())+raw['intentional_restarts']]
    assert all(not Path('/proc',str(pid)).exists() for pid in pids)
    config=(directory/'hub_b/plugins/StarGenesis/config.yml').read_text();assert 'allow-real-settlement: false' in config
    secret=base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$',config,re.M)[1],validate=True)
    reviewed=binary.review(directory,raw,secret)
    (work/f'factory-storage-paths-20261125/{kind}-independent-review.json').write_text(json.dumps(reviewed,indent=2)+'\n')
    final=directory/'hub_b/plugins/StarGenesis/factory-v1.checkpoint'
    historical=work/f'factory-storage-access-runtime-factory-{kind}-20261125/hub_b/plugins/StarGenesis/factory-v1.checkpoint'
    assert sha(final)==sha(historical)
    replay=work/f'factory-storage-paths-20261125/{kind}-exact-replay.json'
    if not replay.exists():
        run=subprocess.run(['/usr/lib/jvm/java-21-openjdk-amd64/bin/java','-Xmx128m','-XX:ActiveProcessorCount=2','-cp',str(work/'factory-storage-paths-20261125/classes')+':'+str(work/'factory-storage-paths-java21.jar'),'dev.stargenesis.paper.FactoryStorageRuntimeReview',str(final)],capture_output=True,text=True,check=True)
        replay.write_text(run.stdout)
    assert json.loads(replay.read_text())['checkpoint_sha256']==sha(final)
    summary['runtime'].append({'kind':kind,'checks':50,'passed':True,'owned_pids_confirmed_exited':pids,'historical_final_sha256':sha(historical),'independent_review':reviewed})
    copy(raw_path,kind+'/result.json')
    for file in directory.glob('*.log'):copy(file,kind+'/'+file.name)
    for file in (directory/'factory-path-snapshots').glob('*.checkpoint'):copy(file,kind+'/factory-path-snapshots/'+file.name)
    for name in ['factory-v1.checkpoint','factory-organization-v1.checkpoint','factory-relay/inbox-v1.checkpoint']:
        copy(directory/'hub_b/plugins/StarGenesis'/name,kind+'/hub_b/plugins/StarGenesis/'+name)
    copy(replay,kind+'/exact-replay.json');copy(work/f'factory-storage-paths-20261125/{kind}-independent-review.json',kind+'/independent-review.json')
    for name,digest in raw['admission_fixture']['sources'].items():assert sha(root/'scripts/fixtures/arena-input'/name)==digest
    assert not (directory/'hub_b/plugins/StarGenesis/factory-relay/transaction-v1.checkpoint').exists()
    assert not list((directory/'hub_a/plugins/StarGenesis/factory-relay/outbox').glob('*.bin'))
for name in ['FactoryStoragePathsProbe.java','before-probe.log','after-probe.log','targeted-java21.log','FactoryStorageRuntimeReview.java','auditor-correction.json','decoder-self-check.json']:
    copy(work/'factory-storage-paths-20261125'/name,'probe/'+name)
for name in ['factory-storage-paths-build-sequence-20261125.json','factory-storage-paths-runtime-sequence-20261125.json','factory-storage-paths-node-reuse-20261125.json','factory-storage-paths-boundaries-20261125.log','verify_factory_storage_paths_20261125.py','run_factory_storage_paths_runtime_20261125.py','archive_factory_storage_paths_20261125.py','review_factory_storage_paths_initial_20261125.py']:
    copy(work/name,name)
copy(work/'review_factory_storage_paths_20261125.py','binary-review.py')
copy(work/'audit_factory_storage_paths_20261125.py','portable-auditor.py')
reuse=json.loads((work/'factory-storage-paths-node-reuse-20261125.json').read_text());assert sha(root/reuse['reused_log'])==reuse['log_sha256']
for file,digest in reuse['files'].items():assert sha(root/file)==digest
copy(root/reuse['reused_log'],'node-reused-49.log')
copy(work/'p11-protocol-tasks-overlap-factory-storage-paths-20261125.json','p11-overlap.json')
sources=set(build['source_sha256'])|set(runtime['source_sha256'])|set(reuse['files'])|{'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryService.java','stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryOrganizationCodec.java','stargenesis-sim/src/main/java/dev/stargenesis/sim/FactoryCheckpointCodec.java','stargenesis-sim/src/main/java/dev/stargenesis/sim/FactoryWorld.java'}
for name in sorted(sources):copy(root/name,'source/'+name)
for source,target,digest in copies:
    assert sha(source)==digest;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
summary['files']={str(p.relative_to(out)):sha(p) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n')
out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
summary['portable_audit']=portable.review(out.with_suffix('.json'))
out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
assert portable.review(out.with_suffix('.json'))==summary['portable_audit']
print(json.dumps(summary['portable_audit'],indent=2))
