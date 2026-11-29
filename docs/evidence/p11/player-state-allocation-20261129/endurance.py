import hashlib, json
from run import WORK, run

plan = {'rounds': 120, 'interval_ms': 500, 'owners': 4, 'threads': 6,
        'field_bytes': [256, 4096, 16384, 65536, 262144, 1048576],
        'domains': ['program', 'blueprint', 'laboratory', 'ecology', 'arena', 'protocol-inbox'],
        'artifacts': {label: hashlib.sha256((WORK / label / 'plugin.jar').read_bytes()).hexdigest() for label in ['java21', 'java25']},
        'fixture_sha256': hashlib.sha256((WORK / 'PlayerStateEnduranceProbe.java').read_bytes()).hexdigest(),
        'scope': 'Synthetic SGPS byte fields with real file/directory barriers; excludes feature payload validation, worker scheduling, Minecraft, human and performance acceptance'}
with (WORK / 'endurance-plan.json').open('x') as output: json.dump(plan, output, indent=2); output.write('\n')

for label, jdk in [('java21', '/usr/lib/jvm/java-21-openjdk-amd64'), ('java25', '/opt/java/zulu25')]:
    assert hashlib.sha256((WORK / label / 'plugin.jar').read_bytes()).hexdigest() == plan['artifacts'][label]
    run(label + '-endurance', [jdk + '/bin/java', '-Xms128m', '-Xmx256m', '-XX:ActiveProcessorCount=4', '-cp',
                              str(WORK / label / 'plugin.jar') + ':' + str(WORK / 'classes'),
                              'dev.stargenesis.paper.PlayerStateEnduranceProbe', WORK / (label + '-endurance')])
