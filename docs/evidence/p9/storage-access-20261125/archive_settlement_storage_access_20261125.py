from pathlib import Path
import datetime,hashlib,importlib.util,json,shutil,subprocess,sys
sys.dont_write_bytecode=True
root=Path('/home/add/stargenesis');w=root/'.work';out=root/'docs/evidence/p9/storage-access-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
copies=[]
def copy(path,name):
    path=Path(path);assert path.is_file(),path;copies.append((path,out/name,sha(path)))
def gone(pids):
    assert all(not Path('/proc',str(pid)).exists() for pid in pids),pids
    return pids
build=json.loads((w/'settlement-storage-access-build-sequence-20261125.json').read_text())
state=json.loads((w/'settlement-storage-access-runtime-sequence-20261125.json').read_text())
assert build['lifecycle']==state['lifecycle']=='completed' and build['passed'] and state['passed']
gone([build['worker_pid'],state['worker_pid']])
for name,digest in (build['source_sha256']|state['source_sha256']).items():assert sha(root/name)==digest
summary={'phase':'P9 unavailable saga storage is not absent state','implementation_commit':'6b8bb95','base_commit':'14ada5a',
         'created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'new_tests':9,'targeted_tests':59,'node_tests':49,'builds':{},'runtime':[],
         'scope':[
             'The prior frozen factory-storage JAR reproduces missing-record responses for journal/parent search denial and empty listing for parent denial. It preserves the record; no overwrite or external mutation was observed.',
             'The new JAR propagates checked lookup errors across read/list/save; reads are bounded and reject final-component symlinks. Recovery audit creation also requires the destination to be definitely absent.',
             'Nine new tests cover data-directory, journal-directory and file permission failures; startup refusal, lookup/list/save, unavailable-state commands, zero provider lookup/query, preserved files, repair and stale retry, real absence and dangling links.',
             'Paper/Folia use an unprivileged POSIX user, a synthetic receipt-only extension and one offline client. Runtime read faults occur after a valid startup. Startup refusal is covered by local command-service tests.',
             'Each server repeats four normal lifecycles and retains existing cursor-write/audit-write failure, repair, stale revision, grant/hash, provider drift and service withdrawal checks. No transfer/compensation method is exposed by this fixture.',
             'Independent Python decoding validates 16 final saga records and 18 decisions, exact predecessor/successor state, operator and artifact binding, unchanged fault snapshots and no queries during access faults.',
             'Shared host builds, probes and runtime activity overlap frozen protocol-task P11 measurements. This new artifact has no performance result.',
             'JARs, worlds and mutable instance configurations are excluded. No real settlement, economic adapter, organizational identity, human, physical power-loss or isolated performance acceptance.'
         ]}
for data in build['builds']:
    jdk=data['jdk'];prefix=f'settlement-storage-access-java{jdk}-20261125'
    assert data['counts']==dict(tests=527,failures=0,errors=0,skipped=0)
    assert data['signing_checks']==28 and data['signing_exit_code']==0
    assert sha(w/f'settlement-storage-access-java{jdk}.jar')==data['plugin_sha256']
    assert sha(w/f'settlement-storage-access-sdk-java{jdk}.jar')==data['sdk_sha256']
    summary['builds'][str(jdk)]=data
    for suffix in ['.json','-verify.log','-signing.log']:copy(w/(prefix+suffix),f'java{jdk}'+suffix)
assert sha(root/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')==summary['builds']['21']['plugin_sha256']
summary['before_plugin_sha256']=sha(w/'factory-storage-access-java21.jar')
assert summary['before_plugin_sha256']=='4c3ed258e3eaf270fba54e0301ed4216535970b3404587dc4674d3ba7e92ec46'
for name in ['SettlementStorageAccessProbe.java','before-probe.log','after-probe.log','targeted-java21.log','node-tests.log','boundaries.log']:
    copy(w/'settlement-storage-access-20261125'/name,'probe/'+name)
for run in state['runs']:
    kind=run['kind'];path=Path(run['result']);directory=path.with_suffix('');raw=json.loads(path.read_text())
    assert run['exit_code']==0 and run['passed'] and raw['passed'] and raw['lifecycle']=='completed' and len(raw['checks'])==31
    assert not raw.get('error') and not raw.get('cleanup_error') and all(raw['checks'].values())
    assert raw['plugin_sha256']==summary['builds']['21']['plugin_sha256'] and raw['sdk_sha256']==summary['builds']['21']['sdk_sha256']
    assert raw['script_sha256']==sha(root/'scripts/settlement_recovery_smoke.mjs')
    assert raw['server_log_sha256']==sha(directory/'server.log')
    assert raw['provider_sha256']==sha(directory/'plugins/SgSettlementFixture.jar')
    for name,digest in raw['fixture_sources'].items():assert sha(root/'scripts/fixtures/settlement-observer'/name)==digest
    assert len(raw['lifecycles'])==4 and all(r['ready'] and r['exit_code']==0 and r['signal'] is None for r in raw['lifecycles'])
    pids=gone([run['worker_pid']]+[r['pid'] for r in raw['lifecycles']])
    assert 'allow-real-settlement: false' in (directory/'plugins/StarGenesis/config.yml').read_text()
    review=json.loads((w/f'settlement-storage-access-20261125/{kind}-independent-review.json').read_text())
    summary['runtime'].append({'kind':kind,'passed':True,'checks':31,'owned_pids_confirmed_exited':pids,'independent_review':review})
    copy(path,kind+'/result.json')
    for name in ['server.log','fixture-build.log']:copy(directory/name,kind+'/'+name)
    copy(path.with_name(path.stem+'-launch.log'),kind+'/launch.log')
    copy(w/f'settlement-storage-access-20261125/{kind}-independent-review.json',kind+'/independent-review.json')
    for name in ['settlement-sagas','settlement-recovery']:
        for file in (directory/'plugins/StarGenesis'/name).iterdir():
            assert file.suffix in ['.saga','.review'];copy(file,kind+'/'+name+'/'+file.name)
for name in ['settlement-storage-access-build-sequence-20261125.json','settlement-storage-access-runtime-sequence-20261125.json',
             'settlement-storage-access-runtime-launch-20261125.json','verify_settlement_storage_access_20261125.py',
             'run_settlement_storage_access_runtime_20261125.py','archive_settlement_storage_access_20261125.py']:
    copy(w/name,name)
copy(w/'review_settlement_storage_access_20261125.py','independent-review.py')
copy(w/'audit_settlement_storage_access_20261125.py','portable-auditor.py')
sources=set(build['source_sha256'])|set(state['source_sha256'])|{
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/BoundedFileReader.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementRecoveryCommands.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementJournalCommands.java',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementReconciler.java'}
for name in sorted(sources):
    assert (root/name).read_bytes()==subprocess.check_output(['git','show','6b8bb95:'+name]),name
    copy(root/name,'source/'+name)
for source,target,digest in copies:
    assert sha(source)==digest;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
performance=json.loads((w/'p11-protocol-tasks-sequence-20261125.json').read_text())
launch=json.loads((w/'p11-protocol-tasks-launch-20261125.json').read_text());pid=launch['worker_pid'];stat=Path('/proc',str(pid),'stat')
overlap={'observed_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'storage_build':build,'storage_runtime':state,
         'performance_queue_snapshot':performance,'performance_worker_live':stat.exists(),
         'performance_worker_identity_matches':stat.exists() and stat.read_text().split()[21]==launch['worker_start_ticks'],
         'note':'Include these build/probe/real-server loads in the final frozen protocol-task P11 archive. New settlement artifact has no performance result.'}
(out/'overlap.json').write_text(json.dumps(overlap,indent=2)+'\n')
(w/'p11-protocol-tasks-overlap-settlement-storage-access-20261125.json').write_text(json.dumps(overlap,indent=2)+'\n')
summary['files']={str(p.relative_to(out)):sha(p) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n');out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
spec=importlib.util.spec_from_file_location('audit',w/'audit_settlement_storage_access_20261125.py');module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
summary['portable_audit']=module.review(out.with_suffix('.json'));out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
assert summary['portable_audit']==module.review(out.with_suffix('.json'))
print(json.dumps(summary['portable_audit']))
