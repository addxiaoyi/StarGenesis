"""Portable review of factory compatibility, allocation samples, builds and player transactions."""
import hashlib
import json
from pathlib import Path
import re
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET

sys.dont_write_bytecode = True
base = Path(sys.argv[1]).resolve()
sha = lambda data: hashlib.sha256(data).hexdigest()
read = lambda name: json.loads((base / name).read_text())
manifest = read('manifest.json')
assert set(manifest) == {str(p.relative_to(base)) for p in base.rglob('*') if p.is_file()} - {'manifest.json'}
for name, digest in manifest.items():
    path = base / name
    assert path.resolve().is_relative_to(base) and not path.is_symlink() and sha(path.read_bytes()) == digest

def unpack(name):
    with tarfile.open(base / name) as archive:
        members = [m for m in archive.getmembers() if not m.isdir()]
        assert all(m.isfile() and not m.name.startswith('/') and '..' not in Path(m.name).parts for m in members)
        assert len({m.name for m in members}) == len(members)
        return {m.name: archive.extractfile(m).read() for m in members}

old = unpack('baseline-source.tar.gz'); new = unpack('source.tar.gz')
assert {name: sha(raw) for name, raw in old.items()} == read('baseline-source-hashes.json')
assert {name: sha(raw) for name, raw in new.items()} == read('source-hashes.json')
assert len(new) == 404 and len(old) == 403
prefix = 'stargenesis-paper/src/main/java/dev/stargenesis/paper/'
assert set(new) - set(old) == {prefix + 'MenuItems.java'} and not set(old) - set(new)
menus = read('menu-inventory.json')
assert len(menus) == 14
changed = {name for name in old if old[name] != new[name]}
assert changed == {prefix + menu + '.java' for menu in menus}
original_methods = (base / 'fixture/OriginalMenuItems.java').read_text()
for menu, row in menus.items():
    text = old[prefix + menu + '.java'].decode()
    assert row['sha256'] == sha(text.encode()) and row['implementation'] in text
    method = row['implementation'].replace('private static ItemStack item(', 'static ItemStack ' + menu + '(')
    assert method in original_methods
    parameter = 'name' if menu == 'ProgramDebugMenu' else 'title'
    function = 'withoutEmptyLines' if row['filter_empty'] else 'create'
    replacement = f'    private static ItemStack item(Material material, String {parameter}, List<String> lore) {{\n        return MenuItems.{function}(material, {parameter}, lore);\n    }}'
    text = text.replace(row['implementation'], replacement)
    if len(re.findall(r'\bItemMeta\b', text)) == 1: text = text.replace('import org.bukkit.inventory.meta.ItemMeta;\n', '')
    assert new[prefix + menu + '.java'].decode() == text
fixture = read('additional-test-resource.json')
assert fixture['equals_baseline_git_blob'] and sha((base / 'arena-room-v1.match').read_bytes()) == fixture['sha256']
artifacts = read('artifacts.json')
for label in ['java21', 'java25']:
    suites = [ET.fromstring(raw) for name, raw in unpack(label + '-reports.tar.gz').items() if Path(name).name.startswith('TEST-') and name.endswith('.xml')]
    counts = {key: sum(int(s.get(key, 0)) for s in suites) for key in ['tests', 'failures', 'errors', 'skipped']}
    counts['suites'] = len(suites)
    assert counts == read(label + '-build.json')['junit'] == dict(tests=1523, failures=0, errors=0, skipped=0, suites=146)
    assert read(label + '-build.json')['plugin_sha256'] == artifacts[label]['sha256']
    assert read(label + '-verify-command.json')['exit_code'] == 0
    original, current = artifacts['baseline']['entries'], artifacts[label]['entries']
    comparison = dict(added=sorted(current.keys() - original.keys()), removed=sorted(original.keys() - current.keys()),
        changed=sorted(name for name in original.keys() & current.keys() if original[name] != current[name]))
    assert comparison == read('artifact-comparison.json')[label]
    if label == 'java21':
        assert comparison['added'] == ['dev/stargenesis/paper/MenuItems.class'] and not comparison['removed']
        assert len(comparison['changed']) == 35
        assert all(name.split('/')[-1].split('$')[0].split('.')[0] in menus for name in comparison['changed'])
assert read('nested-methods.json')['equal'] and len(read('nested-methods.json')['classes']) == 21
assert (base / 'baseline-nested-methods.log').read_bytes() == (base / 'java21-nested-methods.log').read_bytes()
assert read('target-artifact.json')['sha256'] == artifacts['java21']['sha256']

sys.path.insert(0, str(base)); sys.path.insert(0, str(base / 'load-scripts')); sys.path.insert(0, str(base / 'reviewers'))
from review_items import audit as items
from audit_benchmark_evidence import audit as metrics
from audit_personal_records import audit as records
from audit_transition_fields import audit as fields
materials = (base / 'fixture/materials.txt').read_text().splitlines()
assert materials == sorted({name for row in menus.values() for name in row['materials']}) and len(materials) == 67
item_reviews, personal_reviews, signatures, transactions = {}, {}, None, {}
runtime_files = unpack('runtime.tar.gz'); inventory = read('runtime-files.json')
assert set(runtime_files) == set(inventory)
with tempfile.TemporaryDirectory(prefix='sg-menu-items-audit-') as temporary:
    for name, raw in runtime_files.items():
        assert inventory[name] == dict(bytes=len(raw), sha256=sha(raw))
        path = Path(temporary) / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(raw)
    for label in ['prototype', 'paper-items', 'folia-items']:
        raw = read(label + '.json'); assert raw['passed'] and raw['lifecycle'] == 'finished' and 'error' not in raw
        assert all(row['exit_code'] == 0 for row in raw['processes'])
        assert raw['plugin_sha256'] == artifacts['baseline' if label == 'prototype' else 'java21']['sha256']
        folder = 'prototype-fixture' if label == 'prototype' else 'fixture'
        for name, digest in raw['sources'].items(): assert sha((base / folder / name).read_bytes()) == digest
        driver = 'prototype-driver.py' if label == 'prototype' else 'menu_item_probe.py'
        assert sha((base / driver).read_bytes()) == raw['script_sha256']
        reviewed, current_signatures = items(Path(temporary) / label / 'plugins/SgMenuItemFixture', materials, menus)
        assert reviewed == read(label + ('-review.json' if label != 'prototype' else '-review.json'))
        if signatures is None: signatures = current_signatures
        assert signatures == current_signatures
        item_reviews[label] = reviewed
        log = (Path(temporary) / label / 'server.log').read_text()
        assert 'SGMENU DONE' in log and 'StarGenesis stopped cleanly' in log and 'real-settlement=disabled' in log
    for kind in ['paper', 'folia']:
        label = kind + '-personal'; raw = read(label + '.json'); directory = Path(temporary) / label
        assert raw['lifecycle'] == 'completed' and not raw.get('error') and not raw.get('cleanup_errors')
        assert raw['server_exit']['code'] == 0 and raw['server_exit']['signal'] is None
        assert raw['server_exit']['process_id'] == raw['server_process']['pid']
        assert raw['plugin_jar_sha256'] == artifacts['java21']['sha256']
        assert raw['benchmark_script_sha256'] == sha((base / 'load-scripts/server_benchmark.mjs').read_bytes())
        assert raw['personal_workload_script_sha256'] == sha((base / 'load-scripts/personal_storage_benchmark.mjs').read_bytes())
        assert raw['measured_duration_seconds'] >= 180 and raw['requested_duration_seconds'] == 180
        assert raw['g1_reserve_percent'] == 20 and '-XX:G1ReservePercent=20' in raw['jvm_arguments']
        assert json.loads((directory / 'ops.json').read_text()) == []
        log = (directory / 'benchmark-server.log').read_text()
        assert 'StarGenesis stopped cleanly' in log and 'real-settlement=disabled' in log
        reviewed = metrics(raw, (directory / 'benchmark-gc.log').read_text().splitlines(), artifacts['java21']['sha256'])
        assert reviewed == read(label + '-metrics.json') and reviewed['evidence_consistent']
        persistent = records(directory, raw['workload']); persistent['document_transitions'] = fields(directory)
        assert persistent == read(label + '-records.json')
        personal_reviews[kind] = dict(seconds=raw['measured_duration_seconds'], transactions=persistent['transactions'],
            checkpoints=persistent['checkpoints'], periodic_gate=raw['performance_gate']['passed'],
            all_observed_heap_at_most_480_mib=reviewed['all_observed_heap_at_most_480_mib'])
        rows = [json.loads(line) for line in (directory / 'personal-transactions.jsonl').read_text().splitlines()]
        transactions[kind] = {(r['owner'], r['domain'], r['ordinal']): r['after']['sha256'] for r in rows if r['stage'] == 'transaction'}
common = set(transactions['paper']) & set(transactions['folia'])
assert common and all(transactions['paper'][key] == transactions['folia'][key] for key in common)
processes = read('processes.json')
assert all(row['exited'] and row['exit_code'] == (1 if row['record'] == 'first-audit/portable-audit-command.json' else 0) for row in processes)
timeline = [read(name + '-command.json') for name in ['build-sequence', 'paper-items', 'folia-items', 'paper-personal', 'folia-personal']]
assert all(a['finished_utc'] <= b['started_utc'] for a, b in zip(timeline, timeline[1:]))
print(json.dumps(dict(evidence_consistent=True, files=len(manifest), runtime_files=len(inventory),
    java_tests_per_jdk=1523, suites_per_jdk=146, item_checks=item_reviews, personal=personal_reviews,
    common_personal_transactions_identical=len(common), processes_exited=len(processes),
    scope='Menu construction allocation and functional compatibility only. Pinned Paper/Folia 1.21.11; shared host; no default heap, 30-minute, human, hardware or release acceptance.'), indent=2))
