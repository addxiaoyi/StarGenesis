"""Verify assembled release versions, SDK compatibility, SBOMs and checksums before upload."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

from project_artifacts import project_artifacts

ASSETS = frozenset({
    'StarGenesis.jar', 'StarGenesis-Integrations-SDK.jar', 'bom.json', 'bom.xml',
    'design_exchange.mjs', 'arena_review_sign.mjs', 'organization_signer.mjs',
    'organization_signer.example.json', 'DESIGN_EXCHANGE.md', 'EXTENSION_SDK.md',
    'ORGANIZATION_SIGNER.md', 'TRANSACTION_SAGAS.md', 'ARENA_CLUSTER.md',
})
MODULES = frozenset('stargenesis-' + name for name in ('api', 'design', 'sim', 'integrations', 'paper'))
GROUP = 'dev.stargenesis'
SDK_PREFIX = 'dev/stargenesis/integrations/'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def maven_identity(archive, artifact, version):
    name = f'META-INF/maven/{GROUP}/{artifact}/pom.properties'
    properties = {}
    for line in archive.read(name).decode('utf-8').splitlines():
        if not line or line.startswith('#'):
            continue
        key, separator, value = line.partition('=')
        require(separator and key not in properties, f'Invalid Maven metadata: {artifact}')
        properties[key] = value
    require(properties == {'artifactId': artifact, 'groupId': GROUP, 'version': version},
            f'Unexpected Maven artifact or version: {artifact}')


def verify_jars(directory, version):
    with zipfile.ZipFile(directory / 'StarGenesis.jar') as plugin, \
            zipfile.ZipFile(directory / 'StarGenesis-Integrations-SDK.jar') as sdk:
        for archive in (plugin, sdk):
            require(len(archive.namelist()) == len(set(archive.namelist())), 'Duplicate JAR entry')
        for module in MODULES:
            maven_identity(plugin, module, version)
        maven_identity(sdk, 'stargenesis-integrations', version)
        # plugin.yml is generated from the repository's fixed template.
        declared = re.findall(r'^version:\s*[\'"]?([^\'"\s]+)[\'"]?\s*$',
                              plugin.read('plugin.yml').decode('utf-8'), re.MULTILINE)
        require(declared == [version], 'Plugin descriptor version differs from the release')
        sdk_classes = {name for name in sdk.namelist() if name.endswith('.class')}
        plugin_classes = {name for name in plugin.namelist() if name.startswith(SDK_PREFIX) and name.endswith('.class')}
        require(sdk_classes and sdk_classes == plugin_classes and
                all(name.startswith(SDK_PREFIX) for name in sdk_classes), 'SDK class set differs from the plugin')
        require(all(sdk.read(name) == plugin.read(name) for name in sdk_classes),
                'SDK class bytes differ from the plugin')
        return len(sdk_classes)


def verify_sboms(directory, version):
    bom = json.loads((directory / 'bom.json').read_text(encoding='utf-8'))
    require(bom['bomFormat'] == 'CycloneDX' and bom['specVersion'] == '1.6', 'Unexpected SBOM format')
    xml = ET.parse(directory / 'bom.xml').getroot()
    namespace = '{http://cyclonedx.org/schema/bom/1.6}'
    require(xml.tag == namespace + 'bom' and xml.get('serialNumber') == bom['serialNumber'] and
            xml.get('version') == str(bom['version']), 'JSON/XML SBOM identities differ')

    def json_identity(component):
        return tuple(component.get(key) for key in ('group', 'name', 'version', 'bom-ref'))

    def xml_identity(component):
        require(component is not None, 'Missing XML SBOM component')
        return tuple(component.findtext(namespace + key) for key in ('group', 'name', 'version')) + \
            (component.get('bom-ref'),)

    parent = json_identity(bom['metadata']['component'])
    require(parent[:3] == (GROUP, 'stargenesis-parent', version), 'SBOM project version differs')
    require(xml_identity(xml.find(namespace + 'metadata/' + namespace + 'component')) == parent,
            'JSON/XML SBOM project metadata differs')
    components = bom['components']
    identities = [json_identity(component) for component in components]
    require(Counter(identities) == Counter(xml_identity(c) for c in
            xml.findall(namespace + 'components/' + namespace + 'component')), 'JSON/XML SBOM components differ')
    require(len({identity[3] for identity in identities}) == len(identities) and
            all(identity[1] and identity[3] for identity in identities), 'Duplicate or missing SBOM component identity')
    projects = [identity for identity in identities if identity[0] == GROUP]
    require(len(projects) == len(MODULES) and {identity[1] for identity in projects} == MODULES and
            all(identity[2] == version for identity in projects), 'SBOM project modules differ from the release')
    valid_refs = {parent[3], *(identity[3] for identity in identities)}

    def dependencies(rows):
        result = {}
        for ref, children in rows:
            require(ref in valid_refs and ref not in result and len(children) == len(set(children))
                    and set(children) <= valid_refs, 'Invalid SBOM dependency reference')
            result[ref] = frozenset(children)
        require(set(result) == valid_refs, 'Incomplete SBOM dependency graph')
        return result

    graph = dependencies((row['ref'], row.get('dependsOn', [])) for row in bom['dependencies'])
    xml_graph = dependencies((row.get('ref'), [child.get('ref') for child in row.findall(namespace + 'dependency')])
                             for row in xml.findall(namespace + 'dependencies/' + namespace + 'dependency'))
    require(graph == xml_graph, 'JSON/XML SBOM dependency graphs differ')
    return len(components)


def verify(directory, pom, release_tag):
    version = project_artifacts(pom, release_tag)['PROJECT_VERSION']
    directory = Path(directory)
    entries = list(directory.iterdir())
    require({path.name for path in entries} == ASSETS | {'SHA256SUMS.txt'}, 'Unexpected release asset set')
    require(all(path.is_file() and not path.is_symlink() for path in entries), 'Release assets must be regular files')
    checksums = {}
    for line in (directory / 'SHA256SUMS.txt').read_text(encoding='ascii').splitlines():
        match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9_.-]+)', line)
        require(match is not None, 'Invalid checksum manifest line')
        expected, name = match.groups()
        require(name in ASSETS and name not in checksums, 'Unexpected or duplicate checksum entry')
        require(digest(directory / name) == expected, 'Asset checksum differs: ' + name)
        checksums[name] = expected
    require(set(checksums) == ASSETS, 'Missing asset checksum')
    return {'verified': True, 'version': version, 'assets': len(entries),
            'sdk_classes': verify_jars(directory, version), 'sbom_components': verify_sboms(directory, version)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--directory', type=Path, default=Path('dist'))
    parser.add_argument('--pom', type=Path, default=Path('pom.xml'))
    parser.add_argument('--release-tag', required=True)
    args = parser.parse_args()
    try:
        result = verify(args.directory, args.pom, args.release_tag)
    except (ValueError, OSError, KeyError, TypeError, ET.ParseError, zipfile.BadZipFile) as error:
        parser.exit(1, f'Release assets rejected: {error}\n')
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
