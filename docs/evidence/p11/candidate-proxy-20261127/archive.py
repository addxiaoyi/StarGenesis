"""Freeze six current-candidate proxy runs after local independent review."""
from pathlib import Path
from datetime import datetime, timezone
import base64, hashlib, importlib.util, json, re, shutil, subprocess, sys
sys.dont_write_bytecode = True
REPO = Path.cwd()
WORK = REPO / '.work/candidate-proxy-20261127'
DEST = REPO / 'docs/evidence/p11/candidate-proxy-20261127'
DEST.mkdir(parents=True, exist_ok=True)
sha = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()


def copy(path, name):
    target = DEST / name; target.parent.mkdir(parents=True, exist_ok=True); shutil.copy2(path, target)


def normalized(value):
    if isinstance(value,dict):
        return {key:False if key in ['hmac_verified_locally','hmac_verified_against_temporary_local_test_key']
                else normalized(item) for key,item in value.items()}
    if isinstance(value,list): return [normalized(item) for item in value]
    return value


plan = json.loads((WORK/'plan.json').read_text())
assert plan['base_commit'] == subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()
assert sha(WORK/'java21.jar') == plan['plugin_sha256'] == sha(REPO/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
for name,digest in plan['sources'].items():
    assert sha(WORK/'source'/name) == sha(REPO/name) == digest
    copy(WORK/'source'/name,'source/'+name)
for name in ['plan.json','run_check.py','stage_review.py','archive.py','upstream-release-recheck.json','owned-etcd-harnesses.json']:copy(WORK/name,name)
for path in (WORK/'review').glob('*.py'):copy(path,path.name)
production = json.loads((REPO/'docs/evidence/p11/candidate-recovery-20261127/production-source-reference.json').read_text())
for item in production['files']:assert sha(REPO/item['path']) == item['sha256']
copy(REPO/'docs/evidence/p11/candidate-recovery-20261127/production-source-reference.json','production-source-reference.json')
for name in ['ArenaReplicatedRoom','ArenaClusterStore','ArenaRoomCheckpointCodec','ArenaRoom','ArenaRelayPacketCodec',
             'FactoryCheckpointStore','FactoryCommandRelayService','FactoryRelayTransactionStore',
             'FactoryRelayReceiptStore','FactoryStoragePaths','ProtocolMenu','ProtocolInboxStore']:
    path=REPO/f'stargenesis-paper/src/main/java/dev/stargenesis/paper/{name}.java'
    copy(path,'source/'+str(path.relative_to(REPO)))
copy(REPO/'stargenesis-paper/src/main/resources/config.yml','source/stargenesis-paper/src/main/resources/config.yml')

pids={k:set() for k in ['coordinators','workers','server_jvms','etcd_members','etcd_harnesses']}
for record in json.loads((WORK/'owned-etcd-harnesses.json').read_text())['records']:
    pids['etcd_harnesses'].add(record['harness_pid'])
secrets=[];runs=[];reports={}
for task,command in plan['tasks'].items():
    mode,kind,_=task.split('-');prefix=f'{mode}-{kind}'
    worker=json.loads((WORK/(task+'-worker.json')).read_text())
    raw=json.loads((WORK/(task+'.json')).read_text())
    assert worker['exit_code']==0 and raw['passed'] and all(raw['checks'].values())
    assert worker['command']==command and worker['script_sha256']==raw['benchmark_script_sha256']==plan['sources'][command[1]]
    pids['coordinators'].add(worker['coordinator_pid']);pids['workers'].add(worker['worker_pid'])
    for record in [*raw['servers'].values(),*raw['intentional_restarts']]:pids['server_jvms'].add(record['pid'])
    for member in raw.get('cluster_cleanup',{}).get('closed',[]):pids['etcd_members'].add(member['pid'])
    for path in (WORK/'review'/task).rglob('*'):
        if path.is_file() and '__pycache__' not in path.parts:copy(path,prefix+'/'+str(path.relative_to(WORK/'review'/task)))
    for suffix,filename in [('-worker.json','worker.json'),('-worker.log','worker.log'),('-protocol_proxy_smoke.mjs','runtime-script.mjs'),
                            ('-independent-review.json','independent-review-local.json'),('-review-01.log','independent-review-local.log')]:
        copy(WORK/(task+suffix),prefix+'/'+filename)
    config=(WORK/task/'hub_a/plugins/StarGenesis/config.yml').read_text()
    matches=re.findall(r'^    hub_b: "([A-Za-z0-9+/=]+)"$',config,re.M);assert len(matches)==1
    secret=matches[0];assert len(base64.b64decode(secret,validate=True))==32;secrets.append(secret.encode())
    for server in ['hub_a','hub_b']:
        source=WORK/task/server
        config=(source/'plugins/StarGenesis/config.yml').read_text()
        assert 'allow-real-settlement: false' in config
        output=DEST/prefix/server/'config-redacted.yml';output.parent.mkdir(parents=True,exist_ok=True)
        output.write_text(config.replace(secret,'EPHEMERAL_LOCAL_TEST_KEY_OMITTED'))
        for name in ['server.properties','ops.json']:copy(source/name,prefix+'/'+server+'/'+name)
    if mode=='cluster':
        for path in (WORK/(task+'-etcd')/'tls').glob('*.crt'):
            copy(path,prefix+'/etcd/public-certificates/'+path.name)
    result_path=DEST/prefix/'independent-review-portable.json'
    with (DEST/prefix/'independent-review-portable.log').open('w') as output:
        subprocess.run(['python3',str(DEST/'review_run.py'),str(DEST/prefix),'--output',str(result_path)],check=True,
                       stdout=output,stderr=subprocess.STDOUT)
    portable=json.loads(result_path.read_text());local=json.loads((WORK/(task+'-independent-review.json')).read_text())
    assert local['hmac_verified_locally'] and portable==normalized(local)
    reports[prefix]=local
    runs.append(dict(mode=mode,kind=kind,task=task,passed=True,checks=len(raw['checks']),command=command,
                     snapshots=local['snapshot_count'],packets=local['packet_count'],lifecycles=local['lifecycles']))
assert reports['factory-paper']['factory_paths']['final']==reports['factory-folia']['factory_paths']['final']
assert reports['cluster-paper']['cluster']['normalized_snapshots']==reports['cluster-folia']['cluster']['normalized_snapshots']
for group in pids.values():assert not [pid for pid in group if Path('/proc',str(pid)).exists()]
for path in DEST.rglob('*'):
    if path.is_file() and '__pycache__' not in path.parts:
        data=path.read_bytes()
        assert all(secret not in data for secret in secrets),path
        assert not re.search(rb'-----BEGIN (?:RSA |EC |ENCRYPTED )?PRIVATE KEY-----',data),path
        assert path.suffix not in ['.p12','.key','.jar']
build=REPO/'docs/evidence/p10/library-20261127.json'
summary=dict(phase='Current candidate P4/P6 proxy faults and P8 Minecraft cluster takeover',
    checked_at=datetime.now(timezone.utc).isoformat(),base_commit=plan['base_commit'],
    plugin_sha256=plan['plugin_sha256'],production_code_changed=False,
    build_evidence=dict(path=str(build.relative_to(REPO)),sha256=sha(build),
                        note='Exact existing Java 21 candidate; dual-JDK 870 tests and 85 signing checks per JDK, Node 50 and Python 18 were already verified. No rebuild or new performance result.'),
    runtime=runs,total_checks=sum(run['checks'] for run in runs),
    independent=dict(snapshot_count=sum(run['snapshots'] for run in runs),packet_count=sum(run['packets'] for run in runs),
                     all_original_packets_hmac_verified_locally=True,portable_rechecks_without_keys=True,
                     matching_final_factory_state=True,matching_cluster_snapshot_semantics=True),
    harness_change='Record eight replicated-room checkpoints and the immutable uncertain-response request in the cluster runtime scenario. Production behavior unchanged.',
    upstream_release_recheck=json.loads((WORK/'upstream-release-recheck.json').read_text()),
    cleanup={**{name:sorted(group) for name,group in pids.items()},'all_observed_processes_exited':True},
    scope=['Two real Paper or Folia backends plus Velocity for each of six runs, sharing the current Linux host.',
           'Protocol queue and outbox faults, 40-second offline reconnect, source path replacement, target write failure and owned target JVM crash with cleared-inbox replay.',
           'Factory source/target admission, outbox paths, organization and receipt/WAL path faults, prepared transaction crash, startup refusal during unavailable storage, repair and exactly-once production/collection.',
           'Three-member mTLS etcd with real Minecraft backends: ingress and command admission, partition takeover, lost commit response, immutable retry/rerouting, owner JVM crash, deletion and majority loss.',
           'Independent packet identity/expiry/HMAC, checkpoint and design hashes, factory conservation and deterministic arena state; artifacts allow portable rechecks without test secrets.'],
    limitations=['Offline clients and trusted synthetic admission diagnostics are not human testing or an external network attack.',
                 'POSIX faults and owned JVM SIGKILL are not physical power loss; shared-host overlap is not isolated performance.',
                 'This batch runs Java 21 servers only. Cluster duration is a bounded fault scenario, not endurance acceptance.',
                 'HMAC keys, TLS private keys/keystores, worlds, third-party JARs and libraries remain local; archived plugin configurations redact ephemeral relay keys.',
                 'Shared ecology and external provider lifecycle coverage for this exact candidate remain separate work. P9 published atomic provider, human usability, organization identity/key custody, physical faults, target hardware and formal release remain open; real settlement stays disabled.'])
summary['files']=[dict(path=str(path.relative_to(REPO)),sha256=sha(path),bytes=path.stat().st_size)
                  for path in sorted(DEST.rglob('*')) if path.is_file() and '__pycache__' not in path.parts]
DEST.with_suffix('.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(dict(files=len(summary['files']),checks=summary['total_checks'],independent=summary['independent'],
                     cleanup={key:len(value) for key,value in pids.items()}),indent=2))
