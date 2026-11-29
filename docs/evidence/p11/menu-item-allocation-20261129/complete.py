import datetime
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
from run import ROOT, WORK, run

assert json.loads((WORK / 'runtime-sequence-command.json').read_text())['exit_code'] == 0
destination = ROOT / 'docs/evidence/p11/menu-item-allocation-20261129'
command = ['python3', '-B', str(destination / 'audit_evidence.py'), str(destination)]
record = dict(command=command, cwd='/', started_utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
with (WORK / 'portable-audit-root-result.json').open('x') as out, (WORK / 'portable-audit-root-error.log').open('x') as err:
    process = subprocess.Popen(command, cwd='/', stdout=out, stderr=err)
    record['pid'] = process.pid
    (WORK / 'portable-audit-root-command.json').write_text(json.dumps(record, indent=2) + '\n')
    record['exit_code'] = process.wait()
record['finished_utc'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
(WORK / 'portable-audit-root-command.json').write_text(json.dumps(record, indent=2) + '\n')
assert record['exit_code'] == 0, (WORK / 'portable-audit-root-error.log').read_text()
shutil.copyfile(WORK / 'portable-audit-root-result.json', destination.with_name(destination.name + '-audit.json'))
result = json.loads((WORK / 'portable-audit-root-result.json').read_text())
artifacts = json.loads((WORK / 'artifacts.json').read_text())
summary = dict(date='2026-11-29', baseline='c2ea1b1', production='One package-private MenuItems factory replaces ItemMeta snapshot/conversion in fourteen menus; names, lore, four empty-line policies and fresh-item ownership retained.',
    artifacts={name: row['sha256'] for name, row in artifacts.items()},
    builds=dict(java21_tests=1523, java25_tests=1523, suites_each=146, added_unit_tests=0),
    item_comparisons_per_server=5628, isolation_checks_per_server=42,
    allocation={kind: result['item_checks'][kind + '-items']['measurements'] for kind in ['paper', 'folia']},
    personal=result['personal'], common_personal_transactions_identical=result['common_personal_transactions_identical'],
    archive_files=result['files'], runtime_files=result['runtime_files'], recorded_processes=result['processes_exited'],
    source_freeze='404 source/resource/POM files before both builds; one unchanged existing binary test resource verified against baseline during build and archived separately.',
    evidence='menu-item-allocation-20261129/manifest.json', audit='menu-item-allocation-20261129-audit.json',
    retained_audit_failure='First auditor compared the entire enriched server_exit object to only two keys; original audit and logs retained in first-audit/. Corrected auditor validates code, signal and process identity.',
    limitations=['Item allocation uses warmed same-JVM pairs; elapsed time is descriptive on a shared host, not a full-server speedup claim.',
        'Personal clients ran 180 seconds per Paper/Folia server with explicit G1ReservePercent=20; not a new 30-minute or default heap acceptance.',
        'Paper Data Component API verified against the pinned Paper/Folia 1.21.11 artifacts; future API versions require revalidation.',
        'No production settlement, real-player, organization, target-hardware or formal-release acceptance. Overall goal remains active.'])
destination.with_name(destination.name + '.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
print(json.dumps(dict(audit_passed=True, transactions=sum(row['transactions'] for row in result['personal'].values()),
    common=result['common_personal_transactions_identical'], files=result['files'], runtime_files=result['runtime_files'])))
