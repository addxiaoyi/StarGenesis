"""Include each core module's Maven test-scoped dependencies, which Paper does not inherit."""
from pathlib import Path
import hashlib
import json
import xml.etree.ElementTree as ET

work = Path(__file__).resolve().parent
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
record = read(work/'compiled-runtime.json')
record['baseProvenanceSha256'] = sha(work/'compiled-runtime.json')
old_source, source = work/'java21-core/source', work/'focused-21b/source'
added = set()
origins = {}
for report in (work/'java21-core/reports').rglob('TEST-*.xml'):
    properties = {p.get('name'):p.get('value') for p in ET.parse(report).getroot().find('properties')}
    for raw in properties['surefire.test.class.path'].split(';'):
        path = Path(raw)
        if path.is_relative_to(old_source): path = source/path.relative_to(old_source)
        assert path.exists()
        if str(path) not in record['classpath']:
            assert path.is_file()
            added.add(str(path))
    origins[report.relative_to(work).as_posix()] = sha(report)
assert len(added) == 4
record['classpath'].extend(sorted(added))
record['dependencySha256'].update({name:sha(Path(name)) for name in added})
record['additionalCoreTestDependencies'] = sorted(added)
record['coreMavenReportSha256'] = origins
record['note'] += ' Core module test dependencies additionally come from every original java21-core Surefire classpath, including json-schema-validator and its test-only transitives.'
target = work/'core-runtime.json'
if target.exists(): assert read(target) == record
else: target.write_text(json.dumps(record, indent=2)+'\n')
print(json.dumps(dict(passed=True, addedCoreTestJars=len(added), dependencyJars=len(record['dependencySha256']))))
