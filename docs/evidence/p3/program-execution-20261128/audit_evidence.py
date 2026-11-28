"""Portable stdlib evidence audit: reference outputs, fixed expected operation results and replay reconstruction."""
import copy
import hashlib
import io
import json
from pathlib import Path
import statistics
import sys
import tarfile
import xml.etree.ElementTree as ET
import review_replays

ROOT = Path(sys.argv[1]).resolve()
sha = lambda data: hashlib.sha256(data).hexdigest()
inventory = json.loads((ROOT/'inventory.json').read_text())
for name, record in inventory['files'].items():
    data = (ROOT/name).read_bytes()
    assert len(data) == record['bytes'] and sha(data) == record['sha256'], name
with tarfile.open(ROOT/'payload.tar.gz') as archive:
    payload = {member.name: archive.extractfile(member).read() for member in archive.getmembers() if member.isfile()}
assert set(payload) == set(inventory['payload'])
for name, record in inventory['payload'].items():
    assert len(payload[name]) == record['bytes'] and sha(payload[name]) == record['sha256'], name
get = lambda name: payload[name]
js = lambda name: json.loads(get(name))

for label in ['java21','java25']:
    build = js(label+'/build.json')
    assert build['plugin_sha256'] == inventory['artifacts'][label]
    with tarfile.open(fileobj=io.BytesIO(get(label+'/reports.tar.gz'))) as archive:
        reports = [ET.fromstring(archive.extractfile(member).read()) for member in archive.getmembers()
                   if '/TEST-' in member.name and member.name.endswith('.xml')]
    assert len(reports) == build['junit']['suites'] == 124
    for key in ['tests','failures','errors','skipped']:
        assert sum(int(report.get(key,0)) for report in reports) == build['junit'][key]
    assert build['junit']['tests'] == 1252 and all(build['junit'][key] == 0 for key in ['failures','errors','skipped'])
    log = get(label+'-node.log').decode()
    assert all(text in log for text in ['# tests 85','# pass 85','# fail 0'])
    command = js(label+'-node-command.json')
    assert command['exit_code'] == 0
    assert any(arg.startswith('SGDESIGN_VALIDATOR_JAR=') and arg.endswith('/'+label+'/plugin.jar') for arg in command['command'])
    expected_java = '/usr/lib/jvm/java-21-openjdk-amd64/bin/java' if label == 'java21' else '/opt/java/zulu25/bin/java'
    assert 'SGDESIGN_JAVA='+expected_java in command['command']
before = ET.fromstring(get('snapshots-before.xml'))
assert (before.get('tests'), before.get('failures'), before.get('errors')) == ('5', '4', '0')
assert all('assertSame' in failure.text for failure in before.iter('failure'))
assert 'Ran 32 tests' in get('python-tests.log').decode()
assert get('boundaries.log').decode().startswith('PASS:')
log = get('focused-after.log').decode()
assert 'Tests run: 24, Failures: 0, Errors: 0, Skipped: 0' in log
assert 'Tests run: 18, Failures: 0, Errors: 0, Skipped: 0' in log

# Compare every byte across old/new and both Java runtimes, then inspect all snapshots independently.
fixtures = [name.removeprefix('fixtures/') for name in payload if name.startswith('fixtures/')]
assert len(fixtures) == 12
views = 0
operations = set()
for fixture in fixtures:
    source = js('fixtures/'+fixture)
    unsigned = copy.deepcopy(source); digest = unsigned['metadata'].pop('hash')
    assert sha(json.dumps(unsigned,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()) == digest
    operations.update(node['operation'] for node in source['nodes'])
    records = [get('parity/'+label+'-'+variant+'/'+fixture) for label in ['java21','java25'] for variant in ['baseline','current']]
    assert len(set(records)) == 1, fixture
    record = json.loads(records[0])
    final = record['continue']['result']
    if fixture.startswith('error-'):
        assert final['status'] == 'ARITHMETIC_ERROR' and final['instructionsExecuted'] == 3
        assert not final['commands'] and final['trace'][0]['actions'][0]['action'] == 'wait'
    elif fixture.startswith('budget-'):
        assert final['status'] == 'INSTRUCTION_BUDGET_EXHAUSTED'
        assert final['instructionsExecuted'] == source['maxInstructionsPerStep']
        assert not final['commands']
    else:
        assert final['status'] == 'COMPLETED' and final['instructionsExecuted'] == len(source['nodes'])
    assert final['complete']
    for mode, result in record.items():
        assert result['result'] == final
        for current in result['views']:
            views += 1
            executed = current['instructionsExecuted']
            assert not current['complete'] and current['status'] == 'READY'
            assert current['trace'] == final['trace'][:executed]
            assert current['commands'] == [action for event in current['trace'] for action in event['actions']]
        for index, command in enumerate(final['commands']):
            assert command['sequence'] == index and command['agent']['value'] == '00000000-0000-0000-0000-000000000001'
    if fixture.startswith('chain-'):
        length = len(source['nodes'])
        values = {e['nodeId']:e['output'] for e in final['trace']}
        assert values[f'node_{length-2:03d}'] == f'IntegerValue[value={12+length-3}]'
        assert len(final['commands']) == 1 and final['commands'][0]['action'] == 'wait'
assert len(operations) == 25
all_ops = js('parity/java21-current/all-operations.json')['continue']['result']
expected = dict(add='IntegerValue[value=-13]', subtract='IntegerValue[value=-25]', multiply='IntegerValue[value=-114]',
                divide='IntegerValue[value=-4]', remainder='IntegerValue[value=5]', min='IntegerValue[value=-19]',
                max='IntegerValue[value=6]', abs='IntegerValue[value=19]', negate='IntegerValue[value=19]',
                clamp='IntegerValue[value=0]', select='IntegerValue[value=23]',
                compare='BooleanValue[value=true]', and_='BooleanValue[value=false]', or_='BooleanValue[value=true]',
                xor='BooleanValue[value=true]', not_='BooleanValue[value=true]', equal='BooleanValue[value=false]',
                vector='VectorValue[dx=0, dy=-1]', vector_select='VectorValue[dx=1, dy=0]',
                sense='ResourceValue[amount=3]', constant='IntegerValue[value=17]', move='', harvest='', deposit='', wait='')
observed={event['nodeId']:event['output'] for event in all_ops['trace']}
for operation,value in expected.items():
    assert observed['op_'+operation.rstrip('_')] == value, operation
assert {command['action']:command['arguments'] for command in all_ops['commands']} == {'move':{'dx':1,'dy':0},'gather':{},'deposit':{'amount':7},'wait':{}}

# Independent decoder and replay implementation retained from the earlier debugger evidence.
runtime={}
for kind in ['paper','folia']:
    result=js(kind+'-result.json')
    assert result['passed'] and result['lifecycle']=='completed'
    assert len(result['checks'])==18 and all(result['checks'].values())
    assert result['plugin_sha256']==inventory['artifacts']['java21']
    assert result['script_sha256']==sha(get('source/scripts/program_debug_smoke.mjs'))
    assert js('runtime-'+kind+'/ops.json')==[]
    for name,key in [('server.log','server_log_sha256'),('commands.log','command_log_sha256')]:
        assert sha(get('runtime-'+kind+'/'+name))==result[key]
    assert result['lifecycles'][0]['signal']=='SIGKILL' and result['lifecycles'][1]['exit_code']==0
    raw={}
    for name,tick in [('before',0),('applied',1),('advanced',2),('before-crash',2),('recovered-applied',3)]:
        data=get('runtime-'+kind+'/checkpoints/'+name+'.state')
        assert sha(data)==result['checkpoints'][name]
        review_replays.replay(data,result['owners'][0],tick)
        raw[name]=data
    assert raw['advanced']==raw['before-crash']
    for name,status in [('ready','已执行 0/2'),('breakpoint','断点 harvest'),('complete','拟执行动作 1'),
                        ('page-two-breakpoint','已执行 45/47'),('arithmetic-error','执行失败 ARITHMETIC_ERROR'),('restarted','快照 tick 2')]:
        assert len(result['views'][name])==54 and status in result['views'][name][51]
    assert '拟执行动作 0' in result['views']['arithmetic-error'][51]
    runtime[kind]=raw
assert runtime['paper']==runtime['folia']

measure=js('measurement.json')
assert len(measure['runs'])==48
finished=[js(label+'-node-command.json')['finished_utc'] for label in ['java21','java25']]
finished += [js(kind+'-runtime-command.json')['finished_utc'] for kind in ['paper','folia']]
finished += [record['finished_utc'] for record in js('build-commands.json')]
finished += [js(label+'-'+variant+'-probe-command.json')['finished_utc'] for label in ['java21','java25'] for variant in ['baseline','current']]
for row in measure['runs']:
    command=js(row['command']);assert command['exit_code']==0
    assert command['started_utc']>max(finished)
    lines=[json.loads(line) for line in get(row['command'].replace('-command.json','.log')).decode().splitlines() if line.startswith('{')]
    assert lines[0]==row['header'] and lines[1:]==row['rounds'] and len(row['rounds'])==5
    assert row['header']['instructions']==row['size'] and row['header']['mode']==row['mode']
    assert row['header']['warmup']==(8000 if row['mode']=='execution' else 50000)
    assert [s['round'] for s in row['rounds']]==list(range(5))
    assert all(s['iterations']==(2000 if row['mode']=='execution' else 20000) for s in row['rounds'])
for summary in measure['summary']:
    subset=[r for r in measure['runs'] if (r['label'],r['size'],r['mode'],r['variant'])==
            (summary['java'],summary['instructions'],summary['mode'],summary['variant'])]
    assert len(subset)==3 and {r['repetition'] for r in subset}=={0,1,2}
    samples=[sample for r in subset for sample in r['rounds']]
    assert summary['rounds']==len(samples)==15
    assert summary['ns_median']==statistics.median(s['ns_per_op'] for s in samples)
    assert summary['bytes_median']==statistics.median(s['bytes_per_op'] for s in samples)
assert js('processes.json')['all_exited']
print(json.dumps(dict(passed=True,payload_files=len(payload),junit_per_jdk=1252,node_per_jdk=85,
                     equivalent_program_records=48,verified_operations=len(operations),snapshot_views_per_artifact=views,
                     runtime_checks_per_server=18,player_records=10,recomputed_grid_hashes=20,replayed_frames=16,
                     measurement_jvms=48,measurement_rounds=240),indent=2))
