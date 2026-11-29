"""Record completion only after the archived review and documentation update succeed."""
import datetime
import hashlib
import json
from pathlib import Path
from run import ROOT, WORK

sha = lambda raw: hashlib.sha256(raw).hexdigest()
base = ROOT / 'docs/evidence/p5/ecology-digest-buffer-20261129'
audit_path = base.with_name(base.name + '-audit.json')
audit = json.loads(audit_path.read_text())
assert audit['evidence_consistent']
assert json.loads((WORK / 'runtime-state.json').read_text())['lifecycle'] == 'completed'
assert all(sha((ROOT / name).read_bytes()) == digest
           for name, digest in json.loads((WORK / 'source-hashes.json').read_text()).items())
artifacts = json.loads((WORK / 'artifacts.json').read_text())
target = ROOT / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
assert sha(target.read_bytes()) == artifacts['java21']['sha256']
processes = json.loads((base / 'processes.json').read_text())
assert all(not Path('/proc', str(row['pid'])).exists() for row in processes)
final_processes = []
for label in ['archive', 'portable-audit', 'document-results']:
    record = WORK / (label + '-command.json')
    row = json.loads(record.read_text())
    assert row['exit_code'] == 0 and not Path('/proc', str(row['pid'])).exists()
    final_processes.append(dict(record=record.name, **row, exited=True))
result = dict(
    status='completed', finished_utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),
    goal_status='active', evidence_manifest_sha256=sha((base / 'manifest.json').read_bytes()),
    audit_sha256=sha(audit_path.read_bytes()), source_unchanged_since_freeze=True,
    target_matches_java21=True, archive_recorded_processes_exited=len(processes),
    final_processes=final_processes, measurement_jvms=18, server_jvms=2,
    default_heap_gate_completed=False,
    scope='Local ecology state-hash allocation/compatibility improvement complete. '
          'Full goal remains open: default heap gate, P9 production API/adapter/authorization, '
          'external acceptance and formal release. No push/deployment/release performed.')
destination = base.with_name(base.name + '-completion.json')
with destination.open('x') as output:
    output.write(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
