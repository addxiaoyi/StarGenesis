from pathlib import Path
import base64,datetime,hashlib,hmac,json,re,shutil,struct,uuid
root=Path('/home/add/stargenesis');work=root/'.work'
sha=lambda path:hashlib.sha256(Path(path).read_bytes()).hexdigest()
expected='ac1f57a506c683e9534b534a1be15b1955a46b6ee331b38c40dd3ccf89ee9df2'
expected25='b974b009d81b65b50642a005e749101f18eeb2316e1b1bcae458e62f4f0b60fa'
out=root/'docs/evidence/p8/linearizable-read-fence-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
copies=[]
def copy(source,relative):copies.append((Path(source),out/relative))
def gone(pids):
 assert all(not Path('/proc',str(pid)).exists() for pid in pids),pids
 return pids
def offline_uuid(name):
    return str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3))

def review_packet(record, room, secret, verb, pending):
    packet = base64.b64decode(record['original_packet'], validate=True)
    assert 64 <= len(packet) <= 8192 and hashlib.sha256(packet).hexdigest() == record['packet_sha256']
    body = packet[:-32]
    assert hmac.compare_digest(hmac.digest(secret, body, 'sha256'), packet[-32:])
    offset = 0
    def take(count):
        nonlocal offset
        value = body[offset:offset + count]
        assert len(value) == count
        offset += count
        return value
    def number(fmt):
        return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]
    def text():
        return take(number('>H')).decode('utf-8')
    assert (number('>i'), number('>i'), number('>B')) == (0x53474143, 3, 0)
    assert [text(), text(), text()] == ['hub_b', 'hub_a', 'runtime_test']
    request, actor = str(uuid.UUID(bytes=take(16))), str(uuid.UUID(bytes=take(16)))
    created, expires = number('>q'), number('>q')
    arguments = [text() for _ in range(number('>B'))]
    assert offset == len(body) and request == record['request_id']
    assert actor == offline_uuid('SgRelayTarget') and expires - created == 30_000
    assert arguments == {'match': ['match', room], 'join': ['join', room, '1', 'red:2'],
                         'leave': ['leave', room, '4']}[verb]
    seen = [int(row['seen']) for row in record['observations']]
    assert len(seen) == 4 and all(a < b for a, b in zip(seen, seen[1:]))
    assert all(row['pending'] == pending for row in record['observations'])
    return {'request_id': request, 'actor_id': actor, 'arguments': arguments,
            'created_at_millis': created, 'expires_at_millis': expires, 'lifetime_millis': 30_000,
            'hmac_verified_locally': True, 'observed_retries': 3, 'held_pending': pending,
            'scope': 'Signature verified against temporary test configuration; secret is not archived.'}
summary={'phase':'P8 quorum-backed ownership reads','created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),
 'plugin_sha256':expected,'builds':{},'runtime':[],'scope':[
 'Shared local host and owned mTLS etcd members. Exact production storage probes and Paper/Folia offline clients; no human, physical power-loss, target-hardware or isolated performance acceptance.',
 'A compare-only etcd transaction with empty success/failure branches is serializable and may read member-local state. It cannot confirm a quorum. The production guard now includes a default linearizable owner range under the same fence comparisons.',
 'The regression connects directly to the sole surviving member, verifies its local owner and empty-transaction negative control, and invokes the production guard before the five-second keepalive interval.',
 'Room mutation transactions already require quorum and compare ownership plus room revision. This change corrects standalone ownership validation for read operations.',
 'The earlier Minecraft bootstrap failure had no per-request wire trace. This newly reproduced defect can explain a false stale-member comparison, but is not proven to have caused that original run.'],
 'node_tests':49,'python_auditor_tests':{'benchmark':8,'endurance':10}}
build_state=json.loads((work/'arena-read-fence-build-sequence-20261125.json').read_text())
assert build_state['lifecycle']=='completed' and build_state['passed'];gone([build_state['worker_pid']])
for jdk,digest in [(21,expected),(25,expected25)]:
 prefix=f'arena-read-fence-java{jdk}-20261125';data=json.loads((work/f'{prefix}.json').read_text())
 assert data['counts']==dict(tests=466,failures=0,errors=0,skipped=0)
 assert data['plugin_sha256']==digest==sha(work/f'arena-read-fence-java{jdk}.jar')
 assert data['signing_checks']==28 and data['signing_exit_code']==0
 summary['builds'][str(jdk)]=data
 for suffix in ['.json','-verify.log','-signing.log']:copy(work/f'{prefix}{suffix}',f'java{jdk}{suffix}')
 for scenario,count in [('read-fence',7),('store-faults',16)]:
  case=f'{prefix}-{scenario}';result=json.loads((work/f'{case}.json').read_text());directory=work/case
  assert result['passed'] and not result.get('error') and len(result['checks'])==count and all(result['checks'].values())
  assert result['plugin_sha256']==digest
  if scenario=='read-fence':
   assert sha(root/'scripts/arena_cluster_read_fence.py')==result['script_sha256']
   assert sha(root/'scripts/arena_cluster_faults.py')==result['harness_sha256']
   assert result['seconds_from_acquisition_start_to_quorum_guard']<3 and result['empty_transaction_control']['succeeded']
   assert result['quorum_guard_error'].startswith('ERROR IOException ') and 'ownership is unavailable' in result['second_guard_error']
   transcript=(directory/'hub_a.probe.log').read_text()
   assert '> GUARD\nERROR IOException etcd request did not complete within its bounded deadline\n' in transcript
   assert '> GUARD\nERROR IOException Arena cluster ownership is unavailable\n' in transcript
   assert transcript.count('OK hub_a|true|0')>=2
   probes=[result['probe']];pids=[result['worker_pid']]
  else:
   assert sha(root/'scripts/arena_cluster_faults.py')==result['script_sha256'];probes=result['probes'];pids=[]
  assert all(p['exit_code']==0 for p in probes)
  assert all(m['exit_code']==-15 and sha(m['log'])==m['sha256'] for m in result['members'])
  pids += [p['pid'] for p in probes]+[m['pid'] for m in result['members']];gone(pids)
  summary['builds'][str(jdk)][scenario]['owned_pids_confirmed_exited']=pids
  copy(work/f'{case}.json',f'java{jdk}-{scenario}/result.json')
  for log in list(directory.glob('*.probe.*'))+list((directory/'etcd').glob('*.log')):copy(log,f'java{jdk}-{scenario}/logs/{log.name}')
state_path=work/'arena-read-fence-runtime-sequence-20261125.json';state=json.loads(state_path.read_text())
assert state['lifecycle']=='completed' and state['passed'] and len(state['runs'])==2 and state['plugin_sha256']==expected;gone([state['worker_pid']])
for name,digest in state['source_sha256'].items():assert sha(root/name)==digest
for run in state['runs']:
 assert run['exit_code']==0 and run['passed'];gone([run['worker_pid']])
 result_path=Path(run['command'][run['command'].index('--result')+1]);directory=Path(run['command'][run['command'].index('--directory')+1])
 raw=json.loads(result_path.read_text());assert raw['passed'] and not raw.get('error') and len(raw['checks'])==41 and all(raw['checks'].values()) and raw['plugin_jar_sha256']==expected
 assert sha(root/'scripts/protocol_proxy_smoke.mjs')==raw['benchmark_script_sha256']
 assert sha(root/'scripts/arena_cluster_runtime.mjs')==raw['arena_scenario_sha256']
 assert sha(root/'scripts/arena_cluster_faults.py')==raw['etcd_harness_sha256']
 assert raw['arena_bootstrap']['owner']=='hub_a' and raw['arena_bootstrap']['peer_started'] is False
 for name,digest in raw['admission_fixture']['sources'].items():assert sha(root/'scripts/fixtures/arena-input'/name)==digest
 assert sha(directory/'SgArenaInputFixture.jar')==raw['admission_fixture']['jar_sha256']
 pids=[]
 for record in list(raw['servers'].values())+raw['intentional_restarts']:
  assert sha(directory/record['log_file'])==record['log_sha256'];pids.append(record['pid'])
 assert all(r['exit_code']==0 for r in raw['servers'].values())
 assert len(raw['intentional_restarts'])==1 and raw['intentional_restarts'][0]['signal']=='SIGKILL'
 assert raw['cluster_cleanup']['process_exit_code']==0
 for member in raw['cluster_cleanup']['closed']:
  assert member['exit_code']==-15 and sha(member['log'])==member['sha256'];pids.append(member['pid'])
 gone(pids)
 config=(directory/'hub_b/plugins/StarGenesis/config.yml').read_text();secret=base64.b64decode(re.search(r'^    hub_a: "([^"]+)"$',config,re.M)[1],validate=True)
 packets={name:review_packet(raw[field],raw['arena_room_id'],secret,verb,pending) for name,field,verb,pending in [('ingress','ingress_retry','match',64),('join','admission_join','join',4),('expiry','admission_expiry','leave',4)]}
 summary['runtime'].append({'kind':run['kind'],'checks':41,'passed':True,'owned_pids_confirmed_exited':pids,'independent_packet_review':packets})
 copy(result_path,run['kind']+'/result.json')
 for log in list(directory.glob('*.log'))+list(directory.with_name(directory.name+'-etcd').glob('*.log')):copy(log,run['kind']+'/logs/'+log.name)
previous=json.loads((work/'arena-read-fence-before-20261125.json').read_text());directory=work/'arena-read-fence-before-20261125'
assert not previous['passed'] and len(previous['checks'])==4 and all(previous['checks'].values())
assert previous['error'].endswith('AssertionError: GUARD: OK\n') and previous['seconds_from_acquisition_start_to_quorum_guard']<3
assert previous['plugin_sha256']=='b68dbafda2713ef0f7c45921a4d56cd35fffca91282d554c9ef09adc61a94539'
assert (directory/'hub_a.probe.log').read_text().count('> GUARD\nOK\n')==2
assert sha(root/'scripts/arena_cluster_read_fence.py')==previous['script_sha256'] and sha(root/'scripts/arena_cluster_faults.py')==previous['harness_sha256']
gone([previous['worker_pid'],previous['probe']['pid']]+[m['pid'] for m in previous['members']])
assert previous['probe']['exit_code']==0 and all(m['exit_code']==-15 for m in previous['members'])
summary['before_fix']={'plugin_sha256':previous['plugin_sha256'],'passed':False,'error':previous['error'],'seconds_from_acquisition_start_to_guard':previous['seconds_from_acquisition_start_to_quorum_guard'],'scope':'The same regression against the prior exact plugin returned GUARD: OK without quorum, before keepalive was due.'}
copy(work/'arena-read-fence-before-20261125.json','before/result.json')
for log in list(directory.glob('*.probe.*'))+list((directory/'etcd').glob('*.log')):copy(log,'before/logs/'+log.name)
api=work/'arena-fence-quorum-diagnostic-20261125';diagnostic=json.loads((api/'result.json').read_text())
assert diagnostic['observations'][0]['response']['succeeded'] and 'TimeoutError' in diagnostic['observations'][1]['error']
gone([diagnostic['worker_pid']]+[m['pid'] for m in diagnostic['cleanup']])
copy(api/'result.json','etcd-api-control/result.json');copy(work/'arena-fence-quorum-diagnostic-20261125.py','etcd-api-control/run.py')
copy(work/'arena-bootstrap-diagnostic-20261125/traced_harness.py','etcd-api-control/traced_harness.py')
for log in (api/'etcd').glob('*.log'):copy(log,'etcd-api-control/logs/'+log.name)
for name in ['arena-read-fence-build-sequence-20261125.json','arena-read-fence-runtime-sequence-20261125.json','arena-read-fence-jar-diff-20261125.json','etcd-read-consistency-review-20261125.json','verify_arena_read_fence_20261125.py','run_arena_read_fence_runtime_20261125.py','archive_arena_read_fence_20261125.py']:
 copy(work/name,name)
for name in ['node','benchmark-auditor','endurance-auditor','boundaries']:copy(work/f'arena-read-fence-{name}-20261125.log',name+'.log')
for name in ['scripts/arena_cluster_read_fence.py','scripts/arena_cluster_faults.py','scripts/arena_cluster_runtime.mjs','scripts/protocol_proxy_smoke.mjs','scripts/fixtures/ArenaClusterProbe.java','scripts/fixtures/arena-input/ArenaInputFixture.java','scripts/fixtures/arena-input/plugin.yml','stargenesis-paper/src/main/java/dev/stargenesis/paper/ArenaClusterStore.java','.github/workflows/verify.yml','.github/workflows/release.yml']:
 copy(root/name,'source/'+name)
for source,target in copies:
 target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,target)
summary['files']={str(p.relative_to(out)):sha(p) for p in sorted(out.rglob('*')) if p.is_file()}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n')
out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps({'files':len(summary['files']),'builds':list(summary['builds']),'runtime':[(r['kind'],r['checks']) for r in summary['runtime']]}))
