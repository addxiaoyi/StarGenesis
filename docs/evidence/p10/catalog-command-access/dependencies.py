from pathlib import Path
import hashlib
import json
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[2]
work = Path(__file__).resolve().parent
repo = Path('C:/Users/Administrator/.m2/repository')
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()

def capture():
    records = {}; locks = {}; evidence = {}
    for name, group, artifact in (('helstera', 'dev.helstera', 'helstera-api'), ('cookery', 'net.kaleidoscope', 'cookery-api')):
        lock_path = root / f'scripts/{name}-api-lock.json'; lock = read(lock_path)
        preparation_path = root / f'docs/evidence/p11/rc5-modular-build/first/dependency-evidence/{name}/preparation.json'
        preparation = read(preparation_path)
        assert sha(lock_path) == preparation['sourceLockSha256']
        assert lock['artifactVersion'] == preparation['artifactVersion'] and lock['revision'] == preparation['revision']
        version = lock['artifactVersion']; folder = repo / group.replace('.', '/') / artifact / version
        jar, pom = folder / f'{artifact}-{version}.jar', folder / f'{artifact}-{version}.pom'
        assert sha(jar) == preparation['artifactSha256']
        document = ET.parse(pom).getroot(); ns = {'m':'http://maven.apache.org/POM/4.0.0'}
        for key, value in (('groupId', group), ('artifactId', artifact), ('version', version)):
            assert document.findtext('m:' + key, namespaces=ns) == value
        assert document.find('m:dependencies', ns) is None
        records[str(jar)] = sha(jar); records[str(pom)] = sha(pom)
        locks[lock_path.relative_to(root).as_posix()] = sha(lock_path)
        evidence[preparation_path.relative_to(root).as_posix()] = sha(preparation_path)
    lock_path = root / 'scripts/craftengine-api-lock.json'; lock = read(lock_path)
    import sys
    sys.path.insert(0, str(root / 'scripts'))
    from prepare_craftengine_api import artifact_pom
    for module, version in lock['artifactVersions'].items():
        artifact = 'craft-engine-' + module; folder = repo / 'net/momirealms' / artifact / version
        jar, pom = folder / f'{artifact}-{version}.jar', folder / f'{artifact}-{version}.pom'
        assert sha(jar) == lock['files'][f'{artifact}-{lock["version"]}.jar']['sha256']
        published = root / '.work/rc5-build/inputs/craftengine' / f'{artifact}-{lock["version"]}.pom'
        assert sha(published) == lock['files'][published.name]['sha256']
        assert pom.read_bytes() == artifact_pom(published.read_bytes(), module, version)
        records[str(jar)] = sha(jar); records[str(pom)] = sha(pom)
    locks[lock_path.relative_to(root).as_posix()] = sha(lock_path)
    return dict(artifacts=records, locks=locks, historicalPreparationEvidence=evidence,
        scope='Current cached API JAR/POM byte identity checked against locked CraftEngine artifacts and recorded Helstera/Cookery preparation. No upstream rebuild or upstream test rerun.')

if __name__ == '__main__':
    record = capture()
    (work / 'dependencies.json').write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(dict(passed=True, providerFiles=len(record['artifacts']), locks=len(record['locks']))))
