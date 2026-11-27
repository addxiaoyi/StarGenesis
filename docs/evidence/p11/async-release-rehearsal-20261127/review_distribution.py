"""Read the actual assembled distribution and the two rehearsal build artifacts."""
from pathlib import Path
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

ASSETS = ['StarGenesis.jar', 'StarGenesis-Integrations-SDK.jar', 'bom.json', 'bom.xml',
          'design_exchange.mjs', 'arena_review_sign.mjs', 'organization_signer.mjs',
          'organization_signer.example.json', 'DESIGN_EXCHANGE.md', 'EXTENSION_SDK.md',
          'ORGANIZATION_SIGNER.md', 'TRANSACTION_SAGAS.md', 'ARENA_CLUSTER.md']
MODULES = ['api', 'design', 'sim', 'integrations', 'paper']
sha = lambda data: hashlib.sha256(data).hexdigest()


def inspect_jars(plugin_path, sdk_path, version):
    with zipfile.ZipFile(plugin_path) as plugin, zipfile.ZipFile(sdk_path) as sdk:
        assert len(plugin.namelist()) == len(set(plugin.namelist()))
        assert len(sdk.namelist()) == len(set(sdk.namelist()))
        for module in MODULES:
            path = f'META-INF/maven/dev.stargenesis/stargenesis-{module}/pom.properties'
            props = dict(line.split('=', 1) for line in plugin.read(path).decode().splitlines()
                         if line and not line.startswith('#'))
            assert props == dict(artifactId='stargenesis-' + module, groupId='dev.stargenesis', version=version)
        props = dict(line.split('=', 1) for line in sdk.read(
            'META-INF/maven/dev.stargenesis/stargenesis-integrations/pom.properties').decode().splitlines()
            if line and not line.startswith('#'))
        assert props['version'] == version and props['artifactId'] == 'stargenesis-integrations'
        assert re.search(r"^version: '" + re.escape(version) + r"'$", plugin.read('plugin.yml').decode(), re.MULTILINE)
        assert 'allow-real-settlement: false' in plugin.read('config.yml').decode()
        classes = {name for name in sdk.namelist() if name.endswith('.class')}
        assert len(classes) == 29 and all(name.startswith('dev/stargenesis/integrations/') for name in classes)
        assert all(sdk.read(name) == plugin.read(name) for name in classes)
        production = {name: sha(plugin.read(name)) for name in plugin.namelist()
                      if re.match(r'dev/stargenesis/(api|design|sim|integrations|paper)/.*\.class$', name)}
        assert len(production) > 393
        return {'plugin_sha256': sha(plugin_path.read_bytes()), 'sdk_sha256': sha(sdk_path.read_bytes()),
                'version': version, 'sdk_classes_identical_to_plugin': 29,
                'production_classes': production, 'real_settlement_disabled': True}


def review(work):
    work = Path(work).resolve()
    plan = json.loads((work / 'plan.json').read_text())
    version = plan['rehearsal_version']
    assert version == '4.0.0' and len(plan['mutations']) == 6
    reports = {}
    for jdk in ['21', '25']:
        root = work / ('java' + jdk)
        for row in plan['files']:
            assert sha((root / row['path']).read_bytes()) == row['rehearsal_sha256'], row['path']
        plugin = root / f'stargenesis-paper/target/stargenesis-paper-{version}.jar'
        sdk = root / f'stargenesis-integrations/target/stargenesis-integrations-{version}.jar'
        reports[jdk] = inspect_jars(plugin, sdk, version)
        frozen = work / 'frozen' / ('java' + jdk + '.jar')
        with zipfile.ZipFile(frozen) as old:
            original = {name: sha(old.read(name)) for name in old.namelist()
                        if re.match(r'dev/stargenesis/(api|design|sim|integrations|paper)/.*\.class$', name)}
        assert original == reports[jdk]['production_classes']
        assert len(original) == plan['production_class_count'][jdk]
        assert original == json.loads((work / 'frozen-class-reference.json').read_text())[jdk]
        assert sha(frozen.read_bytes()) == plan['frozen_candidates'][jdk]
        reports[jdk]['frozen_candidate_sha256'] = sha(frozen.read_bytes())
        reports[jdk]['classes_identical_to_matching_jdk_candidate'] = len(original)
        tests = {'tests': 0, 'failures': 0, 'errors': 0, 'skipped': 0}
        for report in root.glob('stargenesis-*/target/surefire-reports/TEST-*.xml'):
            suite = ET.parse(report).getroot()
            for key in tests:
                tests[key] += int(suite.attrib[key])
        assert tests == dict(tests=1153, failures=0, errors=0, skipped=0), tests
        reports[jdk]['maven'] = tests
    dist = work / 'java21/dist'
    assert {path.name for path in dist.iterdir()} == set(ASSETS + ['SHA256SUMS.txt'])
    sums = {}
    for line in (dist / 'SHA256SUMS.txt').read_text().splitlines():
        digest, name = line.split('  ')
        assert name not in sums and name in ASSETS and sha((dist / name).read_bytes()) == digest
        sums[name] = digest
    assert set(sums) == set(ASSETS)
    assert sums['StarGenesis.jar'] == reports['21']['plugin_sha256']
    assert sums['StarGenesis-Integrations-SDK.jar'] == reports['21']['sdk_sha256']
    for name in ASSETS:
        if name.endswith('.mjs') or name == 'organization_signer.example.json':
            assert (dist / name).read_bytes() == (work / 'java21/scripts' / name).read_bytes()
        elif name.endswith('.md'):
            assert (dist / name).read_bytes() == (work / 'java21/docs' / name).read_bytes()
    sbom = json.loads((dist / 'bom.json').read_text())
    assert sbom['bomFormat'] == 'CycloneDX'
    parent = sbom['metadata']['component']
    assert (parent['group'], parent['name'], parent['version']) == ('dev.stargenesis', 'stargenesis-parent', version)
    modules = {c['name']: c for c in sbom['components'] if c.get('group') == 'dev.stargenesis'}
    assert set(modules) == {'stargenesis-' + name for name in MODULES}
    assert all(value['version'] == version for value in modules.values())
    xml = ET.parse(dist / 'bom.xml').getroot()
    ns = {'c': xml.tag.split('}')[0][1:]}
    xml_components = xml.findall('c:components/c:component', ns)
    assert len(xml_components) == len(sbom['components'])
    xml_identities = {(c.findtext('c:group', namespaces=ns), c.findtext('c:name', namespaces=ns),
                       c.findtext('c:version', namespaces=ns)) for c in xml_components}
    assert xml_identities == {(c.get('group'), c['name'], c.get('version')) for c in sbom['components']}
    return {'consistent': True, 'version': version, 'jdk_builds': reports, 'distribution_assets': sums,
            'sbom_components': len(sbom['components']), 'sbom_modules': {k: v['version'] for k, v in modules.items()},
            'scope': 'Actual local non-SNAPSHOT builds and exact release assembly. All production class bytes match '
                     'their frozen candidate on the corresponding JDK. No tag, remote workflow, attestation or release.'}


if __name__ == '__main__':
    print(json.dumps(review(sys.argv[1]), indent=2))
