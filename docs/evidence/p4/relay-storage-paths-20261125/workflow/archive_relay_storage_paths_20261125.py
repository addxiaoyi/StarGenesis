from pathlib import Path
import base64, datetime, hashlib, importlib.util, json, re, shutil, sys
sys.dont_write_bytecode=True
root=Path('/home/add/stargenesis');work=root/'.work';support=work/'relay-storage-paths-20261125'
out=root/'docs/evidence/p4/relay-storage-paths-20261125'
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert not out.exists() and not out.with_suffix('.json').exists()

def module(name):
    spec=importlib.util.spec_from_file_location(name,support/(name+'.py'))
    result=importlib.util.module_from_spec(spec);spec.loader.exec_module(result);return result

binary=module('binary-review');portable=module('portable-auditor')
build=json.loads((work/'relay-storage-paths-build-sequence-20261125.json').read_text())
first=json.loads((work/'relay-storage-paths-runtime-sequence-20261125.json').read_text())
previous=json.loads((work/'relay-storage-paths-runtime-v2-sequence-20261125.json').read_text())
runtime=json.loads((work/'relay-storage-paths-runtime-v3-sequence-20261125.json').read_text())
assert build['lifecycle']=='completed' and build['passed'] and runtime['lifecycle']=='completed' and runtime['passed']
assert first['lifecycle']=='failed' and first['runs'][0]['exit_code']==1
assert previous['lifecycle']=='failed' and previous['error']=='AssertionError()' and len(previous['runs'])==1
assert previous['runs'][0]['passed'] and previous['runs'][0]['checks']==77
for state in [build,first,previous,runtime]:
    assert not Path('/proc',str(state['worker_pid'])).exists()
    for run in state.get('runs',[]):assert not Path('/proc',str(run['worker_pid'])).exists()
for state in [build,runtime]:
    for path,digest in state['source_sha256'].items():assert sha(root/path)==digest,path
for path,digest in previous['source_sha256'].items():
    saved=support/'runtime-v2-source/ArenaInputFixture.java' if path.endswith('ArenaInputFixture.java') else root/path
    assert sha(saved)==digest,path
expected=build['builds'][0]['plugin_sha256']
assert previous['plugin_sha256']==runtime['plugin_sha256']==expected
assert sha(root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==expected
copies=[]
def copy(source,target):
    source=Path(source);assert source.is_file(),source;copies.append((source,out/target,sha(source)))

summary={'phase':'P4/P6/P8 outbox owned-directory and record-deletion guards',
    'created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'implementation_commit':'46e7569','fixture_commit':'20db591','base_commit':'854d09b',
    'before_probe_plugin_sha256':'73508c2dd52643973b840af5e6a8ff43c21c0c7743eb2aa4b4f5b70644d203db',
    'plugin_sha256':expected,'new_tests':45,'targeted_tests':101,'node_reused_tests':49,'builds':{},'runtime':[],
    'scope':[
        'Temporary pre-fix probes followed protocol/factory/arena relay parent links to read, save and delete records, and deleted record links. All fixtures were restored and removed; no real data or external attack was involved.',
        'Storage checks cover the plugin-data, relay and outbox directories, record deletion types, explicit absence, full-capacity idempotency and repair. Owned components are checked before operations; this is not full protection against arbitrary ancestor links or concurrent filesystem replacement.',
        'Each of six shared-host Paper/Folia and Velocity runs exercises nine source data/relay/outbox/record replacements. A console-only fixture retransmits the original packet through the production carrier; actual target responses reach the unavailable source store. The original source packet remains until restoration and successful retry.',
        'Independent standard-library decoders verify all new checkpoint snapshots, original packet identities/lifetimes, protocol deduplication after clear, factory material/credit conservation and arena state hashes. HMAC is verified locally with temporary test keys, which are excluded from the bundle.',
        'Original protocol quota, unreadable storage and target crash recovery, factory admission/WAL commit boundaries, and arena roster/action/expiry/crash flows also run. This artifact has no cluster-takeover or performance result.',
        'The first coordinator accidentally passed a helper filename as a CLI argument and exited before any server started. Its runner, state and log are retained. The next coordinator completed Paper protocol (77 checks), then its source-hash guard stopped after a planned test-fixture correction. Only the remaining five cases were resumed.',
        'The console retransmission fixture minimum was corrected from protocol-only 100 bytes to the peer codec minimum of 64 because valid factory status packets contain 96 bytes. The first successful protocol run retains its original fixture source and hash. Production JARs did not change.',
        'Offline clients and owned JVM SIGKILL do not establish human or physical power-loss acceptance. Other Minecraft services are observed only. No real settlement, deployment, push or isolated performance claim.']}
for b in build['builds']:
    jdk=b['jdk'];assert b['counts']==dict(tests=699,failures=0,errors=0,skipped=0)
    assert b['signing_checks']==28 and sha(work/f'relay-storage-paths-java{jdk}.jar')==b['plugin_sha256']
    summary['builds'][str(jdk)]=b
    prefix=f'relay-storage-paths-java{jdk}-20261125'
    for suffix in ['.json','-verify.log','-signing.log']:copy(work/(prefix+suffix),f'java{jdk}{suffix}')
all_runs=previous['runs']+runtime['runs'];assert len(all_runs)==6
for run in all_runs:
    assert run['passed'] and run['exit_code']==0
    directory=Path(run['command'][run['command'].index('--directory')+1])
    raw_path=Path(run['command'][run['command'].index('--result')+1]);raw=json.loads(raw_path.read_text())
    mode,kind=run['mode'],run['kind'];label=f'{mode}-{kind}'
    assert raw['passed'] and all(raw['checks'].values()) and raw['plugin_jar_sha256']==expected
    assert len(raw['checks'])==run['checks'] and len(raw['relay_outbox_paths']['faults'])==9
    pids=[run['worker_pid']]+[record['pid'] for record in list(raw['servers'].values())+raw['intentional_restarts']]
    assert all(not Path('/proc',str(pid)).exists() for pid in pids)
    for server in ['hub_a','hub_b']:
        config=(directory/server/'plugins/StarGenesis/config.yml').read_text()
        assert 'allow-real-settlement: false' in config
        assert not list((directory/server/'plugins').glob('**/*.relay-path-saved'))
        assert not list((directory/server/'plugins').glob('**/*.relay-path-missing'))
        for domain in ['protocol','factory','arena']:
            assert not list((directory/server/'plugins/StarGenesis'/f'{domain}-relay/outbox').glob('*.bin'))
    secret=base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$',config,re.M)[1],validate=True)
    report=binary.review(directory,raw,secret)
    review_path=support/f'{label}-independent-review.json';review_path.write_text(json.dumps(report,indent=2)+'\n')
    item={'mode':mode,'kind':kind,'checks':run['checks'],'passed':True,'owned_pids_confirmed_exited':pids,
          'new_faults':9,'new_snapshots':45,'new_packets':9,'hmac_verified_locally':True}
    if mode=='factory':
        historical=work/f'factory-storage-paths-runtime-factory-{kind}-20261125/hub_b/plugins/StarGenesis/factory-v1.checkpoint'
        assert report['final']['sha256']==sha(historical)
        item['historical_final_sha256']=sha(historical);item['final_done_receipts']=report['final_receipts']
        for name in ['factory-v1.checkpoint','factory-relay/inbox-v1.checkpoint']:
            copy(directory/'hub_b/plugins/StarGenesis'/name,label+'/hub_b/plugins/StarGenesis/'+name)
        assert not (directory/'hub_b/plugins/StarGenesis/factory-relay/transaction-v1.checkpoint').exists()
    if mode=='arena':assert not list((directory/'hub_b/plugins/StarGenesis/arena-matches').glob('*.match'))
    summary['runtime'].append(item)
    copy(raw_path,label+'/result.json');copy(review_path,label+'/independent-review.json')
    for file in directory.glob('*.log'):copy(file,label+'/'+file.name)
    for folder in ['relay-path-snapshots','protocol-task-checkpoints']:
        if (directory/folder).exists():
            for file in (directory/folder).iterdir():copy(file,label+'/'+folder+'/'+file.name)
    for name,digest in raw['admission_fixture']['sources'].items():
        saved=support/'runtime-v2-source'/name if mode=='protocol' and kind=='paper' and name=='ArenaInputFixture.java' else root/'scripts/fixtures/arena-input'/name
        assert sha(saved)==digest
for file in ['binary-review.py','portable-auditor.py','protocol-decoder.py','factory-decoder.py','arena-decoder.py']:
    copy(support/file,file)
for file in ['RelayStoragePathsProbe.java','before-probe.log','after-probe.log','fixture-correction.json','decoder-self-check.json','archive-initial.py','archive-initial.log','archive-correction.json']:
    copy(support/file,'probe/'+file)
copy(support/'after-source/RelayStoragePathsProbe.java','probe/after-source/RelayStoragePathsProbe.java')
copy(support/'runtime-v2-source/ArenaInputFixture.java','earlier-fixture/ArenaInputFixture.java')
for name in ['relay-storage-paths-build-sequence-20261125.json',
             'relay-storage-paths-runtime-sequence-20261125.json',
             'relay-storage-paths-runtime-v2-sequence-20261125.json',
             'relay-storage-paths-runtime-v3-sequence-20261125.json',
             'relay-storage-paths-node-reuse-20261125.json',
             'relay-storage-paths-targeted-20261125.json','relay-storage-paths-targeted-20261125.log',
             'relay-storage-paths-boundaries-20261125.log',
             'relay-storage-paths-runtime-protocol-paper-20261125-launch.log']:
    copy(work/name,'workflow/'+name)
for name in ['verify_relay_storage_paths_20261125.py','run_relay_storage_paths_runtime_20261125.py',
             'run_relay_storage_paths_runtime_v2_20261125.py','run_relay_storage_paths_runtime_attempt1_20261125.py',
             'archive_relay_storage_paths_20261125.py']:
    copy(work/name,'workflow/'+name)
reuse=json.loads((work/'relay-storage-paths-node-reuse-20261125.json').read_text())
assert sha(root/reuse['reused_log'])==reuse['log_sha256']
for file,digest in reuse['files'].items():assert sha(root/file)==digest
copy(root/reuse['reused_log'],'node-reused-49.log')
sources=set(build['source_sha256'])|set(runtime['source_sha256'])|set(reuse['files'])|{
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ProtocolNetworkService.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/FactoryCommandRelayService.java',
    'stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaRelayPacketCodec.java'}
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
