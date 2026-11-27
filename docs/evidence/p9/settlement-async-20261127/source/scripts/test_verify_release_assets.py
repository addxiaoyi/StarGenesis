import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile

from verify_release_assets import ASSETS, GROUP, MODULES, verify


class ReleaseAssetsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.pom = self.root / 'pom.xml'
        self.pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><version>4.1.0</version></project>')
        self.dist = self.root / 'dist'
        self.dist.mkdir()
        for name in ASSETS:
            (self.dist / name).write_text('release fixture ' + name)
        self.classes = {'dev/stargenesis/integrations/IntegrationAdapter.class': b'synthetic-class-a',
                        'dev/stargenesis/integrations/IntegrationExtension.class': b'synthetic-class-b'}
        self.plugin = {'plugin.yml': b"name: StarGenesis\nversion: '4.1.0'\n", **self.classes}
        for module in MODULES:
            self.plugin[f'META-INF/maven/{GROUP}/{module}/pom.properties'] = self.properties(module)
        self.sdk = {**self.classes,
                    f'META-INF/maven/{GROUP}/stargenesis-integrations/pom.properties': self.properties('stargenesis-integrations')}
        self.write_jar('StarGenesis.jar', self.plugin)
        self.write_jar('StarGenesis-Integrations-SDK.jar', self.sdk)
        self.parent = dict(group=GROUP, name='stargenesis-parent', version='4.1.0', **{'bom-ref': 'parent'})
        self.components = [dict(group=GROUP, name=name, version='4.1.0', **{'bom-ref': name}) for name in sorted(MODULES)]
        self.bom = {'bomFormat': 'CycloneDX', 'specVersion': '1.6', 'serialNumber': 'urn:uuid:fixture', 'version': 1,
                    'metadata': {'component': self.parent}, 'components': self.components,
                    'dependencies': [dict(ref='parent', dependsOn=sorted(MODULES)),
                                     *[dict(ref=name, dependsOn=[]) for name in sorted(MODULES)]]}
        self.write_boms()
        self.manifest()

    @staticmethod
    def properties(module, version='4.1.0'):
        return f'artifactId={module}\ngroupId={GROUP}\nversion={version}\n'.encode()

    def write_jar(self, name, entries):
        with zipfile.ZipFile(self.dist / name, 'w') as archive:
            for path, value in entries.items():
                archive.writestr(path, value)

    def write_boms(self):
        (self.dist / 'bom.json').write_text(json.dumps(self.bom))
        ns = '{http://cyclonedx.org/schema/bom/1.6}'
        root = ET.Element(ns + 'bom', serialNumber=self.bom['serialNumber'], version=str(self.bom['version']))

        def component(parent, value):
            node = ET.SubElement(parent, ns + 'component', {'bom-ref': value['bom-ref']})
            for key in ['group', 'name', 'version']:
                ET.SubElement(node, ns + key).text = value[key]
        component(ET.SubElement(root, ns + 'metadata'), self.bom['metadata']['component'])
        container = ET.SubElement(root, ns + 'components')
        for value in self.bom['components']:
            component(container, value)
        container = ET.SubElement(root, ns + 'dependencies')
        for value in self.bom['dependencies']:
            node = ET.SubElement(container, ns + 'dependency', ref=value['ref'])
            for target in value['dependsOn']:
                ET.SubElement(node, ns + 'dependency', ref=target)
        ET.ElementTree(root).write(self.dist / 'bom.xml', encoding='utf-8', xml_declaration=True)

    def manifest(self):
        (self.dist / 'SHA256SUMS.txt').write_text(''.join(
            hashlib.sha256((self.dist / name).read_bytes()).hexdigest() + '  ' + name + '\n' for name in sorted(ASSETS)))

    def reject(self, message):
        with self.assertRaisesRegex(ValueError, message):
            verify(self.dist, self.pom, 'v4.1.0')

    def test_complete_distribution_checks_all_versions_sdk_and_sbom(self):
        self.assertEqual(verify(self.dist, self.pom, 'v4.1.0'),
                         dict(verified=True, version='4.1.0', assets=14, sdk_classes=2, sbom_components=5))
        with self.assertRaisesRegex(ValueError, 'Release tag'):
            verify(self.dist, self.pom, 'v4.0.0')

    def test_recomputed_checksums_cannot_hide_a_stale_plugin_or_sdk(self):
        for artifact, entries, module in [('StarGenesis.jar', self.plugin, 'stargenesis-paper'),
                                         ('StarGenesis-Integrations-SDK.jar', self.sdk, 'stargenesis-integrations')]:
            with self.subTest(artifact=artifact):
                changed = dict(entries)
                changed[f'META-INF/maven/{GROUP}/{module}/pom.properties'] = self.properties(module, '4.0.0-SNAPSHOT')
                self.write_jar(artifact, changed); self.manifest()
                self.reject('Unexpected Maven artifact or version')
                self.write_jar(artifact, entries); self.manifest()

    def test_plugin_descriptor_must_match_the_maven_version(self):
        for descriptor in [b"version: '4.0.0-SNAPSHOT'\n", b"version: '4.1.0'\nversion: '4.1.0'\n"]:
            self.write_jar('StarGenesis.jar', {**self.plugin, 'plugin.yml': descriptor}); self.manifest()
            self.reject('Plugin descriptor version')

    def test_matching_sdk_version_does_not_hide_changed_missing_or_foreign_classes(self):
        first = next(iter(self.classes))
        for entries in [{**self.sdk, first: b'old incompatible bytecode'},
                        {k: v for k, v in self.sdk.items() if k != first},
                        {**self.sdk, 'org/example/Unexpected.class': b'foreign'}]:
            self.write_jar('StarGenesis-Integrations-SDK.jar', entries); self.manifest()
            self.reject('SDK class')

    def test_stale_sbom_module_is_rejected_even_when_both_formats_and_checksums_agree(self):
        self.bom['components'][0]['version'] = '4.0.0-SNAPSHOT'
        self.write_boms(); self.manifest()
        self.reject('SBOM project modules')

    def test_json_xml_metadata_components_and_dependency_graph_must_agree(self):
        original = copy.deepcopy(self.bom)
        changes = [lambda d: d['metadata']['component'].update(version='4.0.0'),
                   lambda d: d['components'][0].update(version='4.0.0'),
                   lambda d: d['dependencies'][0]['dependsOn'].pop(),
                   lambda d: d['dependencies'].append(dict(ref='undeclared', dependsOn=[]))]
        for change in changes:
            with self.subTest(change=changes.index(change)):
                self.bom = copy.deepcopy(original)
                change(self.bom)
                (self.dist / 'bom.json').write_text(json.dumps(self.bom)); self.manifest()
                self.reject('SBOM')

    def test_manifest_rejects_changed_missing_duplicate_and_path_entries(self):
        original = (self.dist / 'SHA256SUMS.txt').read_text()
        (self.dist / 'DESIGN_EXCHANGE.md').write_text('changed')
        self.reject('Asset checksum differs')
        self.manifest(); original = (self.dist / 'SHA256SUMS.txt').read_text()
        for content in ['\n'.join(original.splitlines()[1:]) + '\n', original + original.splitlines()[0] + '\n',
                        original + '0' * 64 + '  ../outside\n']:
            (self.dist / 'SHA256SUMS.txt').write_text(content)
            self.reject('checksum')

    def test_missing_extra_or_symlink_assets_cannot_be_published(self):
        target = self.dist / 'DESIGN_EXCHANGE.md'
        data = target.read_bytes(); target.unlink()
        self.reject('asset set')
        target.write_bytes(data)
        unexpected = self.dist / 'old-plugin.jar'; unexpected.write_bytes(b'old')
        self.reject('asset set'); unexpected.unlink()
        outside = self.root / 'outside'; outside.write_bytes(data); target.unlink(); target.symlink_to(outside)
        self.reject('regular files')


if __name__ == '__main__':
    unittest.main()
