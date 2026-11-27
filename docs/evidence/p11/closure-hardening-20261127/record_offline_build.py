from pathlib import Path
import argparse
import hashlib
import json
import shutil
import xml.etree.ElementTree as ET

parser = argparse.ArgumentParser()
parser.add_argument('label')
args = parser.parse_args()
root = Path(__file__).resolve().parents[2]
output = Path(__file__).resolve().parent / args.label
source_hashes = json.loads((output / 'source-hashes.json').read_text())
assert all(hashlib.sha256((root / name).read_bytes()).hexdigest() == value for name, value in source_hashes.items())
log = (output / 'maven.log').read_text(encoding='utf-8', errors='replace')
assert 'BUILD SUCCESS' in log
assert 'Goal makeAggregateBom requires online mode for execution but Maven is currently offline, skipping' in log
reports = list(output.glob('TEST-*.xml'))
totals = {key: sum(int(ET.parse(path).getroot().get(key, '0')) for path in reports)
          for key in ('tests', 'failures', 'errors', 'skipped')}
assert totals['tests'] == 727 and all(totals[key] == 0 for key in ('failures', 'errors', 'skipped'))
result = {'java': args.label, 'passed': False, 'testsPassed': True, 'tests': totals, 'reports': len(reports),
          'mavenBuildSuccessInLog': True, 'sbomGenerated': False, 'sourceUnchanged': True,
          'archiveFailure': 'Offline Maven skipped CycloneDX; the validation runner could not copy the absent SBOM.',
          'artifacts': {}, 'scope': 'Three-profile offline clean verify tests; SBOM generation remains separate.'}
for module in ('stargenesis-paper', 'stargenesis-helstera', 'stargenesis-craftengine', 'stargenesis-cookery'):
    source = root / module / 'target' / f'{module}-4.0.0-SNAPSHOT.jar'
    destination = output / source.name
    assert source.stat().st_mtime <= (output / 'maven.log').stat().st_mtime
    shutil.copy2(source, destination)
    result['artifacts'][source.name] = {'sha256': hashlib.sha256(destination.read_bytes()).hexdigest(),
                                       'bytes': destination.stat().st_size}
(output / 'offline-result.json').write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(result, indent=2))
