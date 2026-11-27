from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

from project_artifacts import project_artifacts


REPO = Path(__file__).resolve().parents[1]
SCRIPT = REPO / 'scripts/project_artifacts.py'


class ProjectArtifactsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.pom = self.root / 'pom.xml'

    def write_pom(self, version):
        project = ET.Element('project', xmlns='http://maven.apache.org/POM/4.0.0')
        # A parent's different version must never determine this project's assets.
        ET.SubElement(ET.SubElement(project, 'parent'), 'version').text = '1.2.3'
        if version is not None:
            ET.SubElement(project, 'version').text = version
        ET.ElementTree(project).write(self.pom, encoding='utf-8', xml_declaration=True)

    def test_current_repository_paths_match_the_pom(self):
        values = project_artifacts(REPO / 'pom.xml')
        self.assertEqual(values['STARGENESIS_PLUGIN_JAR'], values['SGDESIGN_VALIDATOR_JAR'])
        version = values['PROJECT_VERSION']
        for module, key in [('stargenesis-paper', 'STARGENESIS_PLUGIN_JAR'),
                            ('stargenesis-integrations', 'STARGENESIS_SDK_JAR')]:
            self.assertEqual(values[key], f'{module}/target/{module}-{version}.jar')

    def test_next_snapshot_release_and_prerelease_select_their_own_artifacts(self):
        for version in ['4.1.0-SNAPSHOT', '4.1.0', '4.1.0-rc.2', '4.1.0+build.7']:
            with self.subTest(version=version):
                self.write_pom(version)
                values = project_artifacts(self.pom)
                self.assertEqual(values['PROJECT_VERSION'], version)
                self.assertTrue(values['SGDESIGN_VALIDATOR_JAR'].endswith(f'-{version}.jar'))
                self.assertTrue(values['STARGENESIS_SDK_JAR'].endswith(f'-{version}.jar'))
                if not version.endswith('-SNAPSHOT'):
                    self.assertEqual(project_artifacts(self.pom, f'v{version}'), values)

    def test_snapshot_or_mismatched_release_tag_is_rejected(self):
        for version, tag in [('4.1.0-SNAPSHOT', 'v4.1.0-SNAPSHOT'), ('4.1.0', 'v4.0.0'),
                             ('4.1.0', '4.1.0'), ('4.1.0-rc.2', 'v4.1.0')]:
            with self.subTest(version=version, tag=tag):
                self.write_pom(version)
                with self.assertRaises(ValueError):
                    project_artifacts(self.pom, tag)

    def test_missing_unresolved_or_unsafe_version_is_rejected(self):
        for version in [None, '', '${revision}', '../4.1.0', '4.1.0\nEXTRA=value', '4.1.0/../../x']:
            with self.subTest(version=version):
                self.write_pom(version)
                with self.assertRaises(ValueError):
                    project_artifacts(self.pom)
        self.write_pom('4.1.0')
        tree = ET.parse(self.pom)
        ET.SubElement(tree.getroot(), '{http://maven.apache.org/POM/4.0.0}version').text = '4.2.0'
        tree.write(self.pom)
        with self.assertRaises(ValueError):
            project_artifacts(self.pom)

    def test_cli_exports_paths_used_to_open_the_versioned_jar(self):
        self.write_pom('4.1.0')
        expected = project_artifacts(self.pom, 'v4.1.0')
        for key in ['STARGENESIS_PLUGIN_JAR', 'STARGENESIS_SDK_JAR']:
            path = self.root / expected[key]
            path.parent.mkdir(parents=True)
            path.write_bytes(key.encode())
        environment_file = self.root / 'github-env'
        environment_file.write_text('EXISTING=value\n')
        result = subprocess.run([sys.executable, str(SCRIPT), '--pom', str(self.pom),
                                 '--release-tag', 'v4.1.0', '--github-env', str(environment_file)],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        values = dict(line.split('=', 1) for line in environment_file.read_text().splitlines())
        self.assertEqual(values, {'EXISTING': 'value', **expected})
        # Exercise the environment inherited by downstream tests/commands.
        child = subprocess.run([sys.executable, '-c',
            'import os,pathlib; assert pathlib.Path(os.environ["SGDESIGN_VALIDATOR_JAR"]).read_bytes() == b"STARGENESIS_PLUGIN_JAR"'],
            cwd=self.root, env={**os.environ, **values}, capture_output=True, text=True)
        self.assertEqual(child.returncode, 0, child.stderr)

    def test_cli_validation_failure_never_partially_updates_environment(self):
        self.write_pom('4.1.0-SNAPSHOT')
        environment_file = self.root / 'github-env'
        original = 'EXISTING=value\n'
        environment_file.write_text(original)
        result = subprocess.run([sys.executable, str(SCRIPT), '--pom', str(self.pom),
                                 '--release-tag', 'v4.1.0', '--github-env', str(environment_file)],
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('non-SNAPSHOT', result.stderr)
        self.assertEqual(environment_file.read_text(), original)


if __name__ == '__main__':
    unittest.main()
