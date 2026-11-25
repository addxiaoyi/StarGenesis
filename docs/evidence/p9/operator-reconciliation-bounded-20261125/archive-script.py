import hashlib,json,pathlib,shutil
root=pathlib.Path('/home/add/stargenesis')
out=root/'docs/evidence/p9/operator-reconciliation-bounded-20261125'
assert not out.exists()
out.mkdir(parents=True)
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
sequence=json.loads((root/'.work/p9-recovery-runtime3-sequence-20261125.json').read_text())
assert sequence['lifecycle']=='completed' and sequence['passed']
builds=[]
for jdk in [21,25]:
 name=f'p9-recovery-java{jdk}-verify-03-20261125'
 b=json.loads((root/f'.work/{name}.json').read_text())
 assert b['tests']=={'tests':436,'failures':0,'errors':0,'skipped':0}
 assert sha(pathlib.Path(b['plugin_jar']))==b['plugin_sha256']
 builds.append(b)
 for ext in ['json','log']:shutil.copy2(root/f'.work/{name}.{ext}',out/f'{name}.{ext}')
records=[]
for run in sequence['runs']:
 raw=root/run['result'];d=json.loads(raw.read_text());runtime=raw.with_suffix('');sub=out/run['kind'];sub.mkdir()
 assert d['passed'] and len(d['checks'])==25 and all(d['checks'].values())
 assert d['plugin_sha256']==builds[0]['plugin_sha256']
 assert d['script_sha256']==sha(root/'scripts/settlement_recovery_smoke.mjs')
 assert d['server_log_sha256']==sha(runtime/'server.log')
 for name,digest in d['fixture_sources'].items():assert sha(root/'scripts/fixtures/settlement-observer'/name)==digest
 assert len(d['lifecycles'])==4 and all(l['exit_code']==0 and l['signal'] is None and not pathlib.Path(f'/proc/{l["pid"]}').exists() for l in d['lifecycles'])
 shutil.copy2(raw,sub/'result.json')
 for name in ['server.log','fixture-build.log']:shutil.copy2(runtime/name,sub/name)
 shutil.copy2(raw.with_name(raw.stem+'-launch.log'),sub/'launch.log')
 for entry in d['audit_files']:assert sha(runtime/'plugins/StarGenesis/settlement-recovery'/entry['name'])==entry['sha256']
 for name in ['settlement-sagas','settlement-recovery']:
  shutil.copytree(runtime/'plugins/StarGenesis'/name,sub/name)
 records.append({'kind':run['kind'],'passed':True,'checks':len(d['checks']),'lifecycles':d['lifecycles'],'all_owned_jvms_exited':True,
                 'provider_sha256':d['provider_sha256'],'offline_player_uuid':d['client_uuid'],'command':run['command'],'result':str((sub/'result.json').relative_to(root))})
sources=['scripts/settlement_recovery_smoke.mjs','scripts/server_benchmark.mjs',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementObserver.java',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementRecoveryExtension.java',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementReconciler.java',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementGateway.java',
 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/SettlementSagaCoordinator.java',
 'stargenesis-integrations/src/test/java/dev/stargenesis/integrations/SettlementReconcilerTest.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementRecoveryCommands.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementRecoveryAuditStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementJournalCommands.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/SettlementSagaFileStore.java',
 'stargenesis-paper/src/main/java/dev/stargenesis/paper/StarGenesisPlugin.java',
 'stargenesis-paper/src/test/java/dev/stargenesis/paper/SettlementRecoveryCommandsTest.java',
 'stargenesis-paper/src/main/resources/plugin.yml']
for name in sources:
 target=out/'source'/name;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(root/name,target)
shutil.copytree(root/'scripts/fixtures/settlement-observer',out/'fixture-source')
for name in ['p9-recovery-targeted-20261125.log','p9-recovery-targeted-02-20261125.log',
 'p9-recovery-runtime-sequence-20261125.json','p9-recovery-runtime3-sequence-20261125.json']:
 shutil.copy2(root/'.work'/name,out/name)
shutil.copy2(__file__,out/'archive-script.py')
report={'date':'2026-11-25','phase':'P9 read-only operator reconciliation','passed':True,'builds':builds,'runtime':records,
 'new_unit_tests':16,'initial_targeted_tests':38,
 'test_notes':['The first targeted invocation did not start Maven because mvnw is not executable; using sh mvnw passed 38 targeted tests.',
 'The first P9 runtime worker was stopped while waiting, before launching any server, to add a service-registration generation guard. Both actual runtime runs passed their first execution.',
 'This final build additionally streams audit validation and retains at most 20 full decisions per requested page. A corrupt record beyond that page still blocks reads and reconciliation. The earlier 435-test, 25-check runs remain archived separately.'],
 'limits':['Synthetic receipt-only provider and offline player; not a released StarCore adapter or human acceptance.',
 'Real settlement, transfer/compensation entry points and provider business authorization remain disabled.',
 'Local single-owner journal; no multi-server coordination or physical power-loss acceptance.',
 'A recovery decision precedes the cursor write and does not by itself prove that write committed.',
 'No P11 performance acceptance for this artifact. Isolated host acceptance is deferred by user instruction.']}
report['predecessor_evidence']='docs/evidence/p9/operator-reconciliation-20261125.json'
report['files']=[{'path':str(p.relative_to(root)),'sha256':sha(p),'bytes':p.stat().st_size} for p in sorted(out.rglob('*')) if p.is_file()]
out.with_suffix('.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print(json.dumps({'manifest':str(out.with_suffix('.json').relative_to(root)),'files':len(report['files']),'tests_per_jdk':436,'runtime_checks_per_server':25}))
