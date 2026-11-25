"""Archive exact SDK and arena runtime evidence after the detached sequence completes."""
import hashlib
import json
import shutil
from pathlib import Path

root = Path('/home/add/stargenesis')
sequence_path = root / '.work/final-validation-sequence-20261125.json'
sequence = json.loads(sequence_path.read_text())
assert sequence['lifecycle'] == 'completed', 'Runtime sequence is not complete'
assert len(sequence['runs']) == 6

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

builds = [json.loads((root / f'.work/p8-authority-java{jdk}-verify-20261125.json').read_text())
          for jdk in [21, 25]]
expected = builds[0]['plugin_sha256']
assert all(b['tests'] == {'tests': 420, 'failures': 0, 'errors': 0, 'skipped': 0} for b in builds)

for phase, label, suites, scripts in [
    ('p10', 'extension-lifecycle-20261125', {'sdk'}, ['scripts/extension_provider_smoke.mjs']),
    ('p8', 'network-authority-20261125', {'arena-peer', 'arena-authority'},
     ['scripts/protocol_proxy_smoke.mjs', 'scripts/arena_proxy_smoke_scenario.mjs', 'scripts/protocol_proxy_smoke_helpers.mjs'])
]:
    out = root / 'docs/evidence' / phase / label
    assert not out.exists(), 'Use a fresh evidence directory'
    out.mkdir(parents=True)
    records = []
    for run in sequence['runs']:
        if run['suite'] not in suites:
            continue
        source = Path(run['result'])
        data = json.loads(source.read_text())
        assert data.get('plugin_sha256', data.get('plugin_jar_sha256')) == expected
        sub = out / f"{run['suite']}-{run['kind']}"
        sub.mkdir()
        shutil.copy2(source, sub / 'result.json')
        runtime = source.with_suffix('')
        shutil.copy2(source.with_name(source.stem + '-launch.log'), sub / 'launch.log')
        if run['suite'] == 'sdk':
            assert data['script_sha256'] == sha(root / scripts[0])
            pids = [row['pid'] for row in data['lifecycles']]
            for name in ['server.log', 'fixture-build.log']:
                shutil.copy2(runtime / name, sub / name)
            assert sha(sub / 'server.log') == data['server_log_sha256']
            for name, digest in data['fixture_sources'].items():
                assert digest == sha(root / 'scripts/fixtures/extension-provider' / name)
        else:
            assert data['benchmark_script_sha256'] == sha(root / scripts[0])
            assert data['arena_scenario_sha256'] == sha(root / scripts[1])
            lifecycles = [*data['servers'].values(), *data['intentional_restarts']]
            pids = [row['pid'] for row in lifecycles]
            for row in lifecycles:
                path = runtime / row['log_file']
                assert sha(path) == row['log_sha256']
                shutil.copy2(path, sub / path.name)
        exited = all(not Path(f'/proc/{pid}').exists() for pid in pids)
        assert exited, 'An owned runtime JVM is still present'
        records.append({'suite': run['suite'], 'kind': run['kind'], 'passed': data['passed'],
                        'checks': len(data['checks']), 'owned_jvm_pids': pids, 'all_owned_jvms_exited': exited,
                        'result': str((sub / 'result.json').relative_to(root)),
                        'command': run['command']})
    for source in scripts:
        shutil.copy2(root / source, out / Path(source).name)
    if phase == 'p10':
        shutil.copytree(root / 'scripts/fixtures/extension-provider', out / 'fixture-source')
    for jdk in [21, 25]:
        for extension in ['log', 'json']:
            path = root / f'.work/p8-authority-java{jdk}-verify-20261125.{extension}'
            shutil.copy2(path, out / path.name)
    for name in ['p8-authority-node-20261125.log', 'p8-authority-interop-20261125.log',
                 'p8-authority-interop-java25-20261125.log']:
        shutil.copy2(root / '.work' / name, out / name)
    shutil.copy2(__file__, out / 'archive-script.py')
    report = {'date': '2026-11-25', 'phase': phase, 'passed': all(r['passed'] for r in records),
              'builds': builds, 'node_tests': 49, 'interop_tests_per_jdk': 10, 'runtime': records,
              'limits': ['Shared local host only; offline clients and the synthetic provider are not human or independent publisher acceptance.',
                         'No real settlement, machine power-loss validation, automatic replica failover, or new-build P11 acceptance.',
                         'P11 in this sequence measures the separately frozen P5 JAR 79b6418712a451baebb3b768915fb8686056b1918cbe96b38d5589e8363959f2.']}
    report['files'] = [{'path': str(p.relative_to(root)), 'sha256': sha(p), 'bytes': p.stat().st_size}
                       for p in sorted(out.rglob('*')) if p.is_file()]
    out.with_suffix('.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'evidence': str(out.relative_to(root)), 'passed': report['passed'], 'files': len(report['files'])}))
