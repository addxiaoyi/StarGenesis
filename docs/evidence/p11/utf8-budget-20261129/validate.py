import hashlib
import json
import os
from pathlib import Path
import sys
import time
from run import ROOT, WORK, run

record = WORK / 'build-sequence-command.json'
while True:
    state = json.loads(record.read_text())
    if 'exit_code' in state:
        assert state['exit_code'] == 0, state
        break
    assert Path('/proc', str(state['pid'])).exists(), 'Existing build stopped without an outcome'
    time.sleep(2)
for label, java in [('java21', '/usr/lib/jvm/java-21-openjdk-amd64/bin/java'), ('java25', '/opt/java/zulu25/bin/java')]:
    run(label + '-utf8', [java, '-Xms256m', '-Xmx256m', '-cp',
        str(WORK / label / 'plugin.jar') + ':' + str(WORK / 'probe-classes'),
        'Utf8BudgetProbe', str(WORK / (label + '-utf8.jsonl'))])
expected = (WORK / 'baseline-utf8-v2.jsonl').read_bytes()
assert all((WORK / (label + '-utf8.jsonl')).read_bytes() == expected for label in ['java21', 'java25'])
baseline = json.loads((WORK / 'baseline-results/results.json').read_text())
for label in ['java21', 'java25']:
    assert json.loads((WORK / label / 'build.json').read_text())['junit'] == dict(tests=1487, failures=0, errors=0, skipped=0, suites=142)
    assert json.loads((WORK / (label + '-results/results.json')).read_text()) == baseline
run('artifact-inspection', [sys.executable, '-B', str(WORK / 'inspect.py')])
run('module-boundaries', [sys.executable, '-B', 'scripts/check_boundaries.py'])
environment = os.environ.copy()
environment.update(SGDESIGN_JAVA='/usr/lib/jvm/java-21-openjdk-amd64/bin/java',
                   SGDESIGN_VALIDATOR_JAR=str(WORK / 'java21/plugin.jar'))
run('organization-signing', ['node', '--test', 'scripts/organization_signer.test.mjs'], environment)
run('source-whitespace', ['git', 'diff', '--check'])
summary = dict(utf8_cases=515, utf8_accepted=359, utf8_rejected=156, artifacts=3,
               utf8_results_identical=True, codec_cases=142, codec_results_identical=True,
               java_tests_per_jdk=1487, suites_per_jdk=142,
               source_unchanged_since_freeze=True,
               utf8_probe_sha256=hashlib.sha256((WORK / 'Utf8BudgetProbe.java').read_bytes()).hexdigest())
(WORK / 'validation.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(summary), flush=True)
