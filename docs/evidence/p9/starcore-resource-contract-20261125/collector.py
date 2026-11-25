"""Collect a source-only comparison from fixed Git objects; never read upstream worktree files."""
from pathlib import Path
import datetime
import hashlib
import json
import subprocess

root = Path('/home/add/stargenesis')
upstream = Path('/home/add/starcore')
revision = 'f1ffcf83473c6d3c3eb1e03fd76d8d5cdb7e0524'
local_revision = '547e273'
out = root / 'docs/evidence/p9/starcore-resource-contract-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()


def git(repo, *arguments):
    return subprocess.check_output(['git', '-C', str(repo), *arguments])


def digest(data):
    return hashlib.sha256(data).hexdigest()


local_revision = git(root, 'rev-parse', local_revision).decode().strip()
selections = [
    (upstream, revision, 'pom.xml', [(1, 38)]),
    (upstream, revision, 'docs/API_COMPATIBILITY.md', [(1, 37), (78, 104)]),
    (upstream, revision, 'docs/api/starcore-api-v1.txt', [(254, 272), (908, 913), (1647, 1647)]),
    (upstream, revision, 'src/main/java/dev/starcore/starcore/api/StarCoreApi.java', None),
    (upstream, revision, 'src/main/java/dev/starcore/starcore/module/resource/ResourceService.java', None),
    (upstream, revision, 'src/main/java/dev/starcore/starcore/module/resource/NationResourceTransactionService.java', None),
    (upstream, revision, 'src/main/java/dev/starcore/starcore/module/resource/ResourceModule.java',
     [(190, 195), (517, 525), (550, 557), (795, 935)]),
    (root, local_revision, 'stargenesis-integrations/src/main/java/dev/stargenesis/integrations/NationResourceSettlementGateway.java', None),
]
records = []
excerpts = []
for repo, commit, path, ranges in selections:
    blob = git(repo, 'show', commit + ':' + path)
    lines = blob.decode().splitlines()
    actual_ranges = ranges or [(1, len(lines))]
    name = ('upstream-' if repo == upstream else 'stargenesis-') + Path(path).name + '.txt'
    text = f'{commit}:{path}\n\n'
    for start, end in actual_ranges:
        assert 1 <= start <= end <= len(lines)
        text += f'Lines {start}-{end}\n'
        text += ''.join(f'{number}: {lines[number - 1]}\n' for number in range(start, end + 1))
        text += '\n'
    encoded = text.encode()
    records.append({'repository': 'addxiaoyi/starcore' if repo == upstream else 'addxiaoyi/StarGenesis',
                    'commit': commit, 'path': path, 'git_blob': git(repo, 'rev-parse', commit + ':' + path).decode().strip(),
                    'full_source_sha256': digest(blob), 'full_source_bytes': len(blob), 'full_source_lines': len(lines),
                    'ranges': actual_ranges, 'excerpt': name, 'excerpt_sha256': digest(encoded)})
    excerpts.append((name, encoded))

baseline = git(upstream, 'show', revision + ':docs/api/starcore-api-v1.txt').decode()
assert 'dev.starcore.starcore.module.resource.ResourceService' in baseline
assert 'NationResourceTransactionService' not in baseline
api = git(upstream, 'show', revision + ':src/main/java/dev/starcore/starcore/module/resource/NationResourceTransactionService.java').decode()
assert 'NationId nationId,' in api and 'CONSUME,' in api and 'GRANT' in api
assert 'authorityDomain' not in api and 'targetNation' not in api
assert 'supportsDurableSettlements()' in api and 'settlementReceipt(String transactionId)' in api

report = {
    'reviewed_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'upstream_commit': revision, 'stargenesis_commit': local_revision,
    'assessment': 'Current nation-resource interface does not satisfy the existing two-nation atomic transfer SPI.',
    'method': 'Read exact git show COMMIT:PATH objects. Upstream working-tree changes were neither read as contract evidence nor modified.',
    'locally_known_tags_pointing_at_commit': git(upstream, 'tag', '--points-at', revision).decode().splitlines(),
    'baseline_contains_resource_service': True,
    'baseline_contains_nation_resource_transaction_service': False,
    'findings': [
        {'id': 'atomic-transfer', 'conclusion': 'The request and receipt contain one nation and a resource map. CONSUME/GRANT/settle expose no source-plus-target atomic transfer. Two sequential calls leave a partial-debit boundary.'},
        {'id': 'terminal-decisions', 'conclusion': 'settle persists an insufficient CONSUME decision in the native module; settlementReceipt includes it while transactionReceipt filters to APPLIED. Neither an existing receipt nor a capability flag alone proves an entire two-nation transfer was applied.'},
        {'id': 'unknown-outcomes', 'conclusion': 'Optional.empty does not promise that a prior in-flight operation cannot complete later. The StarGenesis SPI requires that stronger guarantee for NOT_APPLIED.'},
        {'id': 'authority-domain', 'conclusion': 'The upstream request/receipt has no authority-domain pin. The existing StarGenesis SPI requires a stable domain and an atomic domain check with both effects and receipt.'},
        {'id': 'abi-scope', 'conclusion': 'The committed root ABI baseline contains ResourceService but not NationResourceTransactionService. API_COMPATIBILITY explicitly describes separate review for the dynamic service. Source version 1.0.0 and local tag lookup do not establish a published artifact or production compatibility.'},
        {'id': 'authorization', 'conclusion': 'TransactionRequest has no initiator field; business authorization for both nations must be separately defined and tested. Membership alone is not authorization for stockpile transfer.'},
    ],
    'sources': records,
    'not_performed': ['Upstream build or tests', 'Dependency resolution or released-artifact verification',
                      'Production adapter implementation or registration', 'Paper/Folia integration or real settlement'],
    'allow_real_settlement': False,
}
out.mkdir(parents=True)
for name, content in excerpts:
    (out / name).write_bytes(content)
(out / 'collector.py').write_bytes(Path(__file__).read_bytes())
report['files'] = {p.name: digest(p.read_bytes()) for p in sorted(out.iterdir()) if p.is_file()}
(out / 'manifest.json').write_text(json.dumps(report['files'], indent=2) + '\n')
out.with_suffix('.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps({'upstream_commit': revision, 'source_records': len(records), 'files': len(report['files']),
                  'assessment': report['assessment']}))
