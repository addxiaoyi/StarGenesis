from pathlib import Path
import datetime,hashlib,json,os

ROOT=Path(__file__).resolve().parents[2]
WORK=Path(__file__).resolve().parent
load=lambda name:json.loads((WORK/name).read_text())
baseline=load('baseline/metadata.json')
builds={label:load(label+'/build.json') for label in ['java21','java25']}
runtime=load('runtime-audit.json');assert runtime['passed']
performance=load('benchmark-results.json')
groups=[]
for peers in [1,8]:
    for rejected in [False,True]:
        rows=[row for row in performance['summary'] if row['peers']==peers and row['rejected']==rejected]
        groups.append(dict(peers=peers,rejected=rejected,allocation_reduction_percent=[min(r['reduction_percent']['bytes_per_op'] for r in rows),max(r['reduction_percent']['bytes_per_op'] for r in rows)],
                           elapsed_reduction_percent=[min(r['reduction_percent']['ns_per_op'] for r in rows),max(r['reduction_percent']['ns_per_op'] for r in rows)]))
processes=[]
for label in ['paper-protocol','folia-protocol']:
    result=load(label+'-runtime.json')
    assert result['passed'] and len(result['checks'])==70 and all(result['checks'].values())
    for server in result['servers'].values():
        assert server['exit_code']==0 and server['signal'] is None
        pid=server['pid'];assert not Path('/proc',str(pid)).exists(),pid
        processes.append(dict(scenario=label,name=server['name'],pid=pid,exit_code=0))
assert hashlib.sha256((ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar').read_bytes()).hexdigest()==builds['java21']['jar_sha256']
summary=dict(date='2026-11-29',scope='P4 protocol identifier persistence closure and shared relay identifier allocation reduction',
    baseline=baseline,builds=builds,source_files=len(load('source-hashes.json')),added_tests=13,
    implementation=['Shared 127-byte ASCII ProtocolIds validation for definition, contract reference, chip, permissions, message and relay',
                    'Existing four codecs use the shared constant; decoded format and canonical bytes unchanged',
                    'Allocation-free server ID and sender name character validation with original lexical behavior'],
    compatibility=load('compatibility-audit.json'),runtime=runtime,performance=dict(jvms=12,samples=840,groups=groups,
    method='Three alternating baseline/candidate rounds, 1/8 peers, seven complete authentication operations, valid/bad-HMAC input; 400ms warmup + five 200ms samples; G1 256MiB, two active processors; ThreadMXBean current-thread allocated bytes',
    limitations=load('measurement-limitations.json')),
    known_limitations=['Historical 128-character protocol definitions and contract references now reject; author must shorten ID, update references and re-hash/re-sign',
                      'Live regression uses bundled starter protocol; identifier boundary cases use artifact probes and contract tests',
                      'No new whole-server heap, 30-minute endurance, real-player, organization, target-hardware or physical power-loss acceptance',
                      'P9 published upstream atomic API, production adapter/business authorization and formal release remain open; real settlement disabled'],
    retained_failures=['Initial test fixture used 17-character sender name; corrected to legal 16-character boundary without changing production',
                       'Candidate probe and first benchmark driver started prematurely during build; classpath failure and interrupted measurement preserved; all final 840 samples are from the later completed sequence'],
    goal_complete=False,pushed=False,deployed=False,published=False)
(ROOT/'docs/evidence/p4/protocol-identifiers-20261129.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
(WORK/'completion.json').write_text(json.dumps(dict(completed_at=datetime.datetime.now(datetime.timezone.utc).isoformat(),services=processes,
    target_restored_to_java21=True,goal_complete=False),indent=2)+'\n')
print(json.dumps({'tests_per_jdk':1586,'runtime_checks':140,'services_exited':len(processes),'performance':groups},indent=2))
