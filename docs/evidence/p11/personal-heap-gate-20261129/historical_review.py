"""Check old result semantics and independently compare new JS GC gates to Python."""
import json
from pathlib import Path
import subprocess
import sys
from run import WORK, ROOT

sys.path.insert(0, str(WORK / 'load-scripts'))
from audit_benchmark_evidence import audit
old = ROOT / '.work/personal-allocation-profile-20261129'
results = {}
for label in ['paper-profile', 'paper-candidate', 'folia-candidate']:
    path = old / (label + '.json'); raw = json.loads(path.read_text())
    log_path = old / label / 'benchmark-gc.log'
    lines = log_path.read_text().splitlines()
    original = audit(raw, lines)
    assert original['evidence_consistent'], original['issues']
    js = """import {readFileSync} from 'node:fs';
import {evaluateGcHeapGate} from './load-scripts/server_benchmark.mjs';
const r=JSON.parse(readFileSync(process.argv[1],'utf8'));
process.stdout.write(JSON.stringify(evaluateGcHeapGate(readFileSync(process.argv[2],'utf8'),r.benchmark_started_at,r.measured_duration_seconds)));"""
    new_gate = json.loads(subprocess.check_output(['node', '--input-type=module', '-e', js, str(path), str(log_path)], cwd=WORK))
    upgraded = json.loads(json.dumps(raw)); upgraded['benchmark_format_version'] = 2
    upgraded['gc_heap_gate'] = new_gate; upgraded['passed'] = raw['passed'] and new_gate['passed']
    current = audit(upgraded, lines)
    assert current['evidence_consistent'] and current['gc_heap_gate'] == new_gate
    assert not new_gate['passed'] and not upgraded['passed']
    results[label] = dict(legacy_passed=raw['passed'], format_two_passed=upgraded['passed'], gc_gate=new_gate,
                         note='In-memory format conversion only; original evidence is never modified.')
with (WORK / 'historical-review.json').open('x') as output:
    json.dump(results, output, indent=2); output.write('\n')
print(json.dumps(results, indent=2))
