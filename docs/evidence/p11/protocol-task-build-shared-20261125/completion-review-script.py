"""Supplement the finished frozen benchmark archive without changing its original outcomes."""
from pathlib import Path
import datetime
import hashlib
import json
import shutil

root = Path('/home/add/stargenesis')
work = root / '.work'
base = root / 'docs/evidence/p11/protocol-task-build-shared-20261125'
expected = 'eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19'
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
state_path = work / 'p11-protocol-tasks-sequence-20261125.json'
state = json.loads(state_path.read_text())
assert state['lifecycle'] == 'completed' and state['portable_audits_consistent'] and state['audit_exit_code'] == 0
assert state['plugin_sha256'] == expected == sha(work / 'p11-protocol-tasks-java21.jar')
assert not Path('/proc', str(state['worker_pid'])).exists()
assert not (base / 'completion-review.json').exists()
manifest = base.with_suffix('.json')
report = json.loads(manifest.read_text())
assert report['plugin_sha256'] == expected
for record in report['files']:
    assert sha(root / record['path']) == record['sha256']
frozen_names = {'archive_benchmarks.py': 'audit-script.py',
                'audit_benchmark_evidence.py': 'portable-auditor.py',
                'server_benchmark.mjs': 'benchmark-script.mjs'}
frozen_copies = []
for source, digest in state['frozen_tools'].items():
    assert sha(source) == digest, source
    target = base / frozen_names[Path(source).name]
    if target.exists():
        assert sha(target) == digest, target
    else:
        frozen_copies.append((source, target))
review = {'reviewed_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'plugin_sha256': expected,
          'sequence_worker_confirmed_exited': state['worker_pid'], 'portable_audits_consistent': True,
          'frozen_tool_sha256': {frozen_names[Path(source).name]: digest for source, digest in state['frozen_tools'].items()},
          'profile_processes': [], 'scope': 'Post-run process and supplemental overlap review; original results '
          'and default failures are preserved. The timeline is not an exhaustive host activity log.',
          'shared_host_activity': [{'activity': 'Unrelated Minecraft services remained running. Raw results retain '
                                   'startup JVM snapshots and newly observed processes; these are shared-host tests.'}]}
for record in state['profiles']:
    prefix = record['kind'] + '-' + record['profile']
    raw = json.loads((base / (prefix + '.json')).read_text())
    audit = json.loads((base / (prefix + '-portable-audit.json')).read_text())
    pids = [record['worker_pid'], raw['server_process']['pid']]
    assert all(not Path('/proc', str(pid)).exists() for pid in pids)
    assert raw['server_exit']['code'] == 0 and audit['evidence_consistent']
    assert audit['plugin_sha256'] == expected
    assert all(value for name, value in audit['full_workload_checks'].items() if name != 'periodic_sample_gate')
    assert sha(base / (prefix + '.json')) == audit['result_sha256']
    assert sha(base / (prefix + '-gc.log')) == audit['gc_log_sha256']
    review['profile_processes'].append({'profile': prefix, 'owned_pids_confirmed_exited': pids,
                                       'regular_samples': len(raw['samples']),
                                       'heap_samples': audit['statistics']['heap_used_mib']['count'],
                                       'full_workload_checks': audit['full_workload_checks'],
                                       'recorded_passed': raw['passed'], 'periodic_heap_mib': audit['statistics']['heap_used_mib']['max'],
                                       'gc_peak_mib_rounded': audit['gc']['maximum_before_mib_rounded'],
                                       'all_observed_heap_at_most_480_mib': audit['all_observed_heap_at_most_480_mib']})
activity_copies = []
required = ['factory-storage-access', 'settlement-storage-access', 'protocol-storage-access',
            'arena-storage-access', 'trust-storage-access', 'review-storage-access',
            'published-storage-access', 'design-archive-access', 'ecology-storage-access', 'arena-directory-delete']
paths = sorted(work.glob('p11-protocol-tasks-overlap-*-20261125.json'))
assert all(work / ('p11-protocol-tasks-overlap-' + name + '-20261125.json') in paths for name in required)
for path in paths:
    data = json.loads(path.read_text())
    assert data.get('performance_worker_identity_matches') is True
    assert data['performance_queue_snapshot']['plugin_sha256'] == expected
    relative = 'overlap/' + path.name
    review['shared_host_activity'].append({'activity': data['note'], 'source': str(path.relative_to(root)),
                                          'archived_snapshot': relative, 'source_sha256': sha(path),
                                          'recorded_at': data.get('recorded_at', data.get('observed_at'))})
    activity_copies.append((path, base / relative))
review['shared_host_activity'].append({'activity': 'Local storage probes, builds and Paper/Folia regressions '
                                      'overlap these measurements. All profiles use the earlier frozen protocol '
                                      'task artifact eccf5e... and do not certify the subsequent storage repairs. '
                                      'Additional shorter diagnostic processes may not be individually enumerated.'})
for source, target in activity_copies + frozen_copies:
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)
shutil.copy2(state_path, base / 'completed-sequence.json')
shutil.copy2(__file__, base / 'completion-review-script.py')
(base / 'completion-review.json').write_text(json.dumps(review, indent=2) + '\n')
report['supplemental_completion_review'] = 'completion-review.json'
report['files'] = [{'path': str(path.relative_to(root)), 'sha256': sha(path), 'bytes': path.stat().st_size}
                   for path in sorted(base.rglob('*')) if path.is_file()]
manifest.write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps({'files': len(report['files']), 'profiles': review['profile_processes']}))
