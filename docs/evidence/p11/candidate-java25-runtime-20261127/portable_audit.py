"""Portable integrity and independent final-state review of Java 25 console smoke evidence."""
from pathlib import Path
import hashlib
import importlib.util
import json
import struct
import sys
import uuid
sys.dont_write_bytecode = True


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def review(root):
    root = Path(root)
    inputs = json.loads((root / 'inputs.json').read_text())
    sequence = json.loads((root / 'sequence.json').read_text())
    assert sequence['lifecycle'] == 'completed'
    assert inputs['plugin_sha256'] == 'b6f71f12621ae5f7ed91f18dc6f7d4b0fc4380dc490111e917ffd9366147ccf4'
    for name, digest in inputs['tools'].items():
        assert sha(root / name) == digest
    spec = importlib.util.spec_from_file_location('factory_state', root / 'review_factory_state.py')
    factory = importlib.util.module_from_spec(spec); spec.loader.exec_module(factory)
    members = [str(uuid.UUID(int=i)) for i in range(1, 5)]
    canonical = factory.canonical_state(members, 0, factory.expected_balances(members))
    expected_checkpoint = struct.pack('>ii', 0x53474643, 2) + canonical + struct.pack('>q', 0) + factory.text(factory.sha(canonical))
    expected = [('paper', 'create'), ('paper', 'recover'), ('folia', 'create'), ('folia', 'recover')]
    assert [(r['kind'], r['mode']) for r in sequence['runs']] == expected
    processes = {sequence['coordinator_pid'], *sequence['previous_coordinator_pids']}
    runs = []
    for index, row in enumerate(sequence['runs']):
        name = row['kind'] + '-' + row['mode']; directory = root / name
        raw = json.loads((directory / 'smoke-result.json').read_text())
        log = (directory / 'smoke-console.log').read_text()
        assert row['passed'] and row['exit_code'] == 0 and row['checks'] == 31
        assert raw['passed'] and len(raw['checks']) == 31 and all(raw['checks'].values())
        assert raw['kind'] == raw['detected_kind'] == row['kind'] and raw['factory_mode'] == row['mode']
        assert raw['plugin_sha256'] == inputs['plugin_sha256'] and raw['log_sha256'] == sha(directory / 'smoke-console.log')
        assert raw['java'].startswith('openjdk version "25.0.2"') and 'Running Java 25 ' in log
        for required in ['StarGenesis ready | phases=P1-P10 development', '虚拟工厂 factory-main',
                         'StarGenesis stopped cleanly', 'real-settlement=disabled']:
            assert required in log
        assert 'allow-real-settlement: false' in (directory / 'plugins/StarGenesis/config.yml').read_text()
        checkpoint = directory / 'plugins/StarGenesis/factory-v1.checkpoint'
        assert checkpoint.read_bytes() == expected_checkpoint
        processes.update([row['worker_pid'], *map(int, row['observed_child_processes'])])
        assert str(row['server_pid']) in row['observed_child_processes']
        if index:
            cmd = row['observed_child_processes'][str(row['server_pid'])]
            assert cmd.startswith('/opt/java/zulu25/bin/java ') and ' --nogui ' in cmd
        else:
            assert row['observed_child_processes'][str(row['server_pid'])] == ''
            assert row['process_identity_record_limit'] == 'See observer-correction.json'
        runs.append({'name': name, 'checks': 31, 'passed': True, 'java': raw['java'],
                     'server_build': raw['detected_build'], 'server_sha256': raw['server_sha256'],
                     'checkpoint_sha256': sha(checkpoint), 'final_tick': 0})
    correction = json.loads((root / 'observer-correction.json').read_text())
    assert correction['runtime_passed'] and not correction['runtime_changed'] and not correction['passed_runtime_repeated']
    return {'consistent': True, 'total_check_flags': 124, 'runs': runs,
            'independent_final_state': {'checkpoints': 4, 'all_checkpoint_bytes_identical': True,
                                        'state_hash': factory.sha(canonical), 'tick': 0,
                                        'credits': 1000, 'material_mass': 224},
            'recorded_processes': sorted(processes),
            'scope': 'Java 25 console lifecycle, initial factory state and normal restart only. No player clients, full Java 25 gameplay matrix, physical loss or performance acceptance. First server PID command line was lost by the observer; original correction record is retained.'}


def audit(manifest):
    manifest = Path(manifest); root = manifest.with_suffix('')
    summary = json.loads(manifest.read_text())
    prefix = 'docs/evidence/p11/' + root.name + '/'; names = set()
    for row in summary['files']:
        assert row['path'].startswith(prefix)
        name = row['path'][len(prefix):]; path = root / name
        assert name not in names and path.resolve().is_relative_to(root.resolve())
        names.add(name)
        assert sha(path) == row['sha256'] and path.stat().st_size == row['bytes']
    assert names == {str(path.relative_to(root)) for path in root.rglob('*') if path.is_file()}
    result = review(root)
    assert result == summary['independent_review']
    assert summary['cleanup']['pids'] == result['recorded_processes']
    assert summary['cleanup']['all_recorded_processes_exited'] is True
    return {'consistent': True, 'files': len(names), 'check_flags': result['total_check_flags'],
            'independent_factory_checkpoints': 4, 'scope': result['scope']}


if __name__ == '__main__':
    print(json.dumps(audit(sys.argv[1]), indent=2))
