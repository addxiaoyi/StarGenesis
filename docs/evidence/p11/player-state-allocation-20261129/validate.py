import hashlib, json, os, sys, zipfile
from run import ROOT, WORK, run

for label in ['baseline', 'java21', 'java25']:
    actual = json.loads((WORK / (label + '-results/results.json')).read_text())
    oracle = json.loads((WORK / 'inputs/oracle.json').read_text())
    assert sum(entry['accepted'] for entry in actual.values()) == len(oracle)
    for name, expected in oracle.items():
        assert all(actual[name][key] == value for key, value in expected.items()), (label, name)
    if label == 'baseline': before = actual
    else: assert actual == before, label
comparison = {}
for label in ['java21', 'java25']:
    with zipfile.ZipFile(WORK / 'baseline' / ('plugin.jar' if label == 'java21' else 'plugin-java25.jar')) as old:
        oldnames = {name for name in old.namelist() if name.startswith('dev/stargenesis/') and name.endswith('.class')}
        with zipfile.ZipFile(WORK / label / 'plugin.jar') as new:
            names = {name for name in new.namelist() if name.startswith('dev/stargenesis/') and name.endswith('.class')}
            comparison[label] = {'added': sorted(names - oldnames), 'removed': sorted(oldnames - names),
                                 'changed': sorted(name for name in names & oldnames if new.read(name) != old.read(name))}
assert (WORK / 'baseline-exception-bytecode.txt').read_bytes() == (WORK / 'java21-exception-bytecode.txt').read_bytes() == (WORK / 'java25-exception-bytecode.txt').read_bytes()
for value in comparison.values():
    assert value == {'added': ['dev/stargenesis/paper/PlayerStateFileStore$RecordBuffer.class'], 'removed': [],
                     'changed': ['dev/stargenesis/paper/PlayerStateFileStore$CommitUncertainException.class',
                                 'dev/stargenesis/paper/PlayerStateFileStore.class']}
(WORK / 'contract-review.json').write_text(json.dumps({'passed': True, 'cases_per_artifact': len(before),
                                                      'independent_accepted_cases': len(oracle), 'class_differences_from_matching_baseline': comparison,
                                                      'exception_instructions_unchanged': True}, indent=2) + '\n')
for label, jdk in [('java21', '/usr/lib/jvm/java-21-openjdk-amd64'), ('java25', '/opt/java/zulu25')]:
    run(label + '-syscall', [sys.executable, 'scripts/player_state_durability_faults.py', '--java', jdk + '/bin/java',
                            '--plugin-jar', WORK / label / 'plugin.jar', '--directory', WORK / (label + '-faults')])
    env = os.environ.copy(); env['SGDESIGN_JAVA'] = jdk + '/bin/java'; env['SGDESIGN_VALIDATOR_JAR'] = str(WORK / label / 'plugin.jar')
    run(label + '-interop', ['node', '--test', 'scripts/design_exchange_interop.test.mjs'], env)
env = os.environ.copy(); env['SGDESIGN_JAVA'] = '/usr/lib/jvm/java-21-openjdk-amd64/bin/java'
env['SGDESIGN_VALIDATOR_JAR'] = str(WORK / 'java21/plugin.jar')
run('node-tests', ['node', '--test', 'scripts/server_benchmark.test.mjs', 'scripts/protocol_proxy_smoke_helpers.test.mjs',
                   'scripts/design_exchange.test.mjs', 'scripts/arena_review_sign.test.mjs', 'scripts/organization_signer.test.mjs'], env)
