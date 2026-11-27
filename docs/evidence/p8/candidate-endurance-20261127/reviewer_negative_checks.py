"""Demonstrate that independently reviewed hashes and trace facts are required."""
from pathlib import Path
import base64
import copy
import hashlib
import json
import shutil
import sys
import tempfile

sys.dont_write_bytecode = True
ROOT = Path(sys.argv[1]).resolve()
sys.path.insert(0, str(ROOT / 'source/scripts'))
sys.path.insert(0, str(ROOT))
from audit_arena_endurance import audit
from review_endurance import review

original = json.loads((ROOT / 'result.json').read_text())
assert review(ROOT)['consistent']
reports = []
for case in ['self_consistent_wrong_simulation_hash', 'missing_stale_guard', 'uncertain_response_changed_to_success']:
    with tempfile.TemporaryDirectory(prefix='sg-endurance-review-negative-') as temporary:
        directory = Path(temporary)
        shutil.copytree(ROOT / 'runtime', directory / 'runtime',
                        ignore=lambda _path, names: [name for name in names if name in ['etcd', 'classes']])
        result = copy.deepcopy(original)
        logs = sorted((directory / 'runtime').glob('process-*/*.probe.log'))
        if case == 'self_consistent_wrong_simulation_hash':
            old = result['rounds'][-1]['completed_checkpoint']
            data = base64.b64decode(old)
            from review_arena import checkpoint
            prior = bytes.fromhex(checkpoint(data)['stateHash'])
            assert data.count(prior) == 1
            body = data[:-32].replace(prior, bytes([prior[0] ^ 1]) + prior[1:])
            raw = body + hashlib.sha256(body).digest()
            altered = base64.b64encode(raw).decode()
            result['rounds'][-1]['completed_checkpoint'] = altered
            result['rounds'][-1]['checkpoint_sha256'] = hashlib.sha256(raw).hexdigest()
            matches = [p for p in logs if old in p.read_text()]
            assert len(matches) == 1
            matches[0].write_text(matches[0].read_text().replace(old, altered))
        else:
            target = ('> GUARD\nERROR IOException Arena cluster ownership is unavailable\n' if case == 'missing_stale_guard'
                      else 'ERROR IOException etcd request did not complete within its bounded deadline\n')
            matches = [p for p in logs if target in p.read_text()]
            assert matches
            path = matches[0]
            path.write_text(path.read_text().replace(target, '' if case == 'missing_stale_guard' else 'OK\n', 1))
        (directory / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
        # The original auditor expressly covers result continuity, not these independent facts.
        assert audit(result, result['plugin_sha256'], 120)['consistent']
        try:
            review(directory)
        except (ValueError, AssertionError) as error:
            reports.append({'case': case, 'original_continuity_auditor_accepts_within_its_scope': True,
                            'independent_reviewer_rejected': True, 'reason': str(error)})
        else:
            raise AssertionError('Independent review accepted tampering: ' + case)
print(json.dumps({'passed': True, 'negative_cases': reports,
                  'scope': 'Copies only; the completed source trace and its runtime files are unchanged.'}, indent=2))
