from pathlib import Path
import subprocess,json,hashlib,shutil,datetime
root=Path('/home/add/stargenesis');prefix='arena-read-fence-endurance-20261125';source=root/'.work'/f'{prefix}.json';data=json.loads(source.read_text())
expected='ac1f57a506c683e9534b534a1be15b1955a46b6ee331b38c40dd3ccf89ee9df2'
frozen=root/'.work/arena-read-fence-endurance-tools-20261125'
launch=json.loads((root/'.work/arena-read-fence-endurance-20261125-launch.json').read_text())
assert data['lifecycle']=='completed' and data['passed'] and len(data['rounds'])==60
pids=[data['worker_pid'],*[p['pid'] for p in data['probes']],*[p['pid'] for p in data['members']]]
assert all(not Path('/proc',str(pid)).exists() for pid in pids)
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
assert sha(root/'.work/arena-read-fence-java21.jar')==expected
command=['python3',str(frozen/'scripts/audit_arena_endurance.py'),'--result',str(source),'--expected-plugin-sha256',expected]
verification=subprocess.run(command,cwd=root,capture_output=True,text=True);assert verification.returncode==0,verification.stdout+verification.stderr
audit=json.loads(verification.stdout);assert audit['consistent']
out=root/'docs/evidence/p8/read-fence-endurance-20261125';assert not out.exists();out.mkdir(parents=True)
def copy(path,target):
 target=out/target;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(path,target)
copy(source,'result.json');(out/'portable-audit.json').write_text(json.dumps(audit,indent=2)+'\n')
for name,key in [('scripts/arena_cluster_endurance.py','script_sha256'),('scripts/arena_cluster_faults.py','harness_sha256'),('scripts/fixtures/ArenaClusterProbe.java','fixture_sha256')]:
 assert sha(frozen/name)==data[key];copy(frozen/name,'source/'+name)
for name in ['scripts/audit_arena_endurance.py','scripts/test_audit_arena_endurance.py']:
 copy(frozen/name,'source/'+name)
copy(root/'.work/p8-endurance-auditors-final-20261125.log','auditor-regression.log')
for path in (root/'.work'/prefix).glob('process-*/*.probe.*'):
 copy(path,str(path.relative_to(root/'.work'/prefix)))
for member in data['members']:
 path=Path(member['log']);assert sha(path)==member['sha256'];copy(path,'etcd/'+path.name)
copy(root/'.work'/f'{prefix}-launch.log','launch.log')
summary={'phase':'P8 repeated quorum-replicated room takeover endurance','created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'passed':True,'plugin_sha256':expected,'implementation_commit':'17e24ed','result':'read-fence-endurance-20261125/result.json','portable_audit':audit,'elapsed_seconds':data['finished_at']-data['started_at'],'owned_pids_confirmed_exited':pids,'earlier_artifact_run':'cluster-endurance-20261125.json','scope':['One continuous 60-round run against the frozen Java 21 quorum-read-fence plugin. Source, transport and room admission are present in this artifact. No concatenation of separate runs.','Three actual local etcd 3.7.4 members with mutual TLS and two production store probes; six intentional owned probe JVM crashes.','Each round preserves quorum-committed pending inputs across takeover, fences the old owner and completes exactly one turn.','Synthetic UUIDs and a shared host: not Minecraft, human, machine power-loss, geographic deployment or performance acceptance.','This ac1f57 artifact predates the factory target and shared ecology admission builds; their tests are recorded separately. This exercise is storage correctness, not performance.','No temporary private keys, PKCS12 files or etcd databases are archived.'],'reproduce':{'run':'python3 scripts/arena_cluster_endurance.py --etcd ETCD --java JAVA --plugin-jar FROZEN_JAR --directory NEW_DIRECTORY --result NEW_RESULT --rounds 60','audit':'python3 scripts/audit_arena_endurance.py --result docs/evidence/p8/read-fence-endurance-20261125/result.json --expected-plugin-sha256 '+expected}}
assert all(sha(frozen/name)==digest for name,digest in launch['frozen_files'].items())
copy(root/'.work/arena-read-fence-endurance-20261125-launch.json','launch.json')
copy(Path(__file__),'archive.py')
summary['overlap']=['Frozen P11 ledger-allocation reserve20 benchmark on a shared host.', 'Factory target admission and shared ecology admission dual-JDK builds and runtime regressions ran during portions of this endurance test.']
summary['auditor_regression_scope']='auditor-regression.log is the earlier 10-test regression run for the unchanged frozen auditor, not a new regression execution during this run. The portable audit was executed afresh against this 60-round trace.'
summary['files']={str(path.relative_to(out)):sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n');out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps({'passed':True,'audit':audit,'elapsed_seconds':summary['elapsed_seconds'],'files':len(summary['files'])}))
