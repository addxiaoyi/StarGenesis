"""Exercise evidence-mode boundaries without starting Maven or a server."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import build_release_candidate as builder
import refresh_p11_evidence as refresh


class RefreshEvidenceTest(unittest.TestCase):
    def invoke(self, root, evidence, *arguments):
        command = ['refresh_p11_evidence.py', '--java', str(Path(sys.executable).resolve()),
                   '--evidence-directory', str(evidence), *arguments]
        with patch.object(refresh, '__file__', str(root / 'scripts/refresh_p11_evidence.py')), \
                patch.object(sys, 'argv', command), contextlib.redirect_stdout(io.StringIO()):
            refresh.main()

    def build_outputs(self, root, invalid_sbom=False):
        def run(command, workdir, env, log_path=None):
            if 'verify' in command:
                log_path.write_text('P11_SCALE arena=32x32 players=8 rounds=32 elapsedMillis=10 finalHash=' + 'a' * 64)
                artifact = root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar'
                artifact.parent.mkdir(parents=True)
                artifact.write_bytes(b'fixture artifact')
                sbom = {'bomFormat': 'CycloneDX', 'specVersion': '1.6', 'version': 1,
                        'metadata': {'component': {'group': 'dev.stargenesis', 'name': 'stargenesis-parent',
                                                   'version': '4.0.0-SNAPSHOT'}},
                        'components': [{'group': 'dev.stargenesis', 'name': module, 'version': '4.0.0-SNAPSHOT'}
                                       for module in builder.MODULES]}
                if invalid_sbom:
                    sbom['components'].pop()
                (root / 'target').mkdir()
                (root / 'target/sbom.json').write_text(json.dumps(sbom))
                (root / 'pom.xml').write_text('<project><version>4.0.0-SNAPSHOT</version></project>')
                for module in (*builder.MODULES, 'stargenesis-cookery'):
                    reports = root / module / 'target/surefire-reports'
                    reports.mkdir(parents=True)
                    source = root / module / 'src/test/java/fixture/FixtureTest.java'
                    source.parent.mkdir(parents=True)
                    source.write_text('package fixture; class FixtureTest {}')
                    count = 3 if module in builder.MODULES else 99
                    (reports / 'TEST-fixture.xml').write_text(
                        f'<testsuite name="fixture.FixtureTest" tests="{count}" failures="0" errors="0" skipped="0">'
                        + ''.join(f'<testcase classname="fixture.FixtureTest" name="runs{i}"/>' for i in range(count)) + '</testsuite>')
            elif '--output' in command:
                result = {'passed': True, 'algorithm': 'Ed25519', 'signatureVerified': True,
                          'tamperRejected': True, 'testKeyEphemeral': True, 'validSignatureVerified': True,
                          'signatureTamperRejected': True, 'unknownKeyIdRejected': True, 'scope': 'Fixture self-test'}
                Path(command[command.index('--output') + 1]).write_text(json.dumps(result))
            elif log_path is not None:
                log_path.write_text('Boundary fixture passed')
        return run

    def test_build_only_never_starts_servers_and_counts_only_built_modules(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            with patch.object(refresh, 'run', side_effect=self.build_outputs(root)) as run, \
                    patch.object(refresh, 'smoke') as smoke:
                self.invoke(root, evidence, '--build-only', '--fork-count', '0')
            smoke.assert_not_called()
            self.assertIn('-DforkCount=0', run.call_args_list[0].args[0])
            summary = json.loads((evidence / 'summary.json').read_text())
            self.assertEqual(15, summary['build']['testsPassed'])
            self.assertEqual(5, summary['build']['tests']['reports'])
            self.assertTrue(summary['serverSmoke']['skipped'])
            self.assertIn('No Paper/Folia', summary['scope'])
            self.assertNotIn('paper', summary)
            self.assertNotIn('folia', summary)
            self.assertFalse((evidence / 'paper-result.json').exists())

    def test_build_only_rejects_live_workflows_before_any_output_or_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            for options in (['--player-workflow'], ['--folia-player-workflow'],
                            ['--folia-sustained-lab-minutes', '1']):
                errors = io.StringIO()
                with self.subTest(options=options), patch.object(refresh, 'run') as run, \
                        contextlib.redirect_stderr(errors), self.assertRaises(SystemExit) as failure:
                    self.invoke(root, evidence, '--build-only', *options)
                self.assertEqual(2, failure.exception.code)
                self.assertIn('--build-only cannot', errors.getvalue())
                run.assert_not_called()
                self.assertFalse(evidence.exists())

    def test_existing_evidence_is_preserved_before_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            evidence.mkdir()
            before = b'previous evidence'
            (evidence / 'summary.json').write_bytes(before)
            with patch.object(refresh, 'run') as run, contextlib.redirect_stderr(io.StringIO()), \
                    self.assertRaises(SystemExit) as failure:
                self.invoke(root, evidence, '--build-only')
            self.assertEqual(2, failure.exception.code)
            run.assert_not_called()
            self.assertEqual(before, (evidence / 'summary.json').read_bytes())
            self.assertEqual(['summary.json'], [path.name for path in evidence.iterdir()])

    def test_live_mode_requires_both_server_jars_before_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            with patch.object(refresh, 'run') as run, contextlib.redirect_stderr(io.StringIO()), \
                    self.assertRaises(SystemExit) as failure:
                self.invoke(root, root / 'evidence')
            self.assertEqual(2, failure.exception.code)
            run.assert_not_called()
            self.assertFalse((root / 'evidence').exists())

    def test_invalid_sbom_is_rejected_before_signing_or_reporting_success(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            with patch.object(refresh, 'run', side_effect=self.build_outputs(root, invalid_sbom=True)) as run, \
                    patch.object(refresh, 'smoke') as smoke, self.assertRaisesRegex(RuntimeError, 'SBOM'):
                self.invoke(root, evidence, '--build-only')
            smoke.assert_not_called()
            self.assertFalse(any('--output' in call.args[0] for call in run.call_args_list))
            self.assertFalse((evidence / 'summary.json').exists())

    def test_server_jars_may_be_supplied_to_build_only_without_a_missing_jar_claim(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            server = root / 'server.jar'
            server.write_bytes(b'fixture server')
            with patch.object(refresh, 'run', side_effect=self.build_outputs(root)), \
                    patch.object(refresh, 'smoke') as smoke:
                self.invoke(root, evidence, '--build-only', '--paper-server-jar', str(server),
                            '--folia-server-jar', str(server))
            smoke.assert_not_called()
            reason = json.loads((evidence / 'summary.json').read_text())['serverSmoke']['reason']
            self.assertNotIn('not provided', reason)

    def test_live_mode_keeps_both_server_results_bound_to_the_current_artifact(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            server = root / 'server.jar'
            server.write_bytes(b'fixture server')

            def smoke(kind, java, server_jar, plugin_jar, directory, workdir, env, accept_eula):
                directory.mkdir(parents=True)
                result = {'passed': True, 'server_sha256': refresh.sha256(server_jar),
                          'plugin_sha256': refresh.sha256(plugin_jar)}
                result_path = directory / 'smoke-result.json'
                console_path = directory / 'smoke-console.log'
                result_path.write_text(json.dumps(result))
                version = '1.21.11-132' if kind == 'paper' else '1.21.11-14'
                console_path.write_text(f'This server is running {kind.title()} version {version}')
                return result, result_path, console_path

            with patch.object(refresh, 'run', side_effect=self.build_outputs(root)), \
                    patch.object(refresh, 'smoke', side_effect=smoke) as server_checks:
                self.invoke(root, evidence, '--paper-server-jar', str(server), '--folia-server-jar', str(server))
            self.assertEqual(['paper', 'folia'], [call.args[0] for call in server_checks.call_args_list])
            summary = json.loads((evidence / 'summary.json').read_text())
            self.assertNotIn('serverSmoke', summary)
            for kind in ('paper', 'folia'):
                self.assertTrue(summary[kind]['passed'])
                self.assertEqual(summary['build']['paperArtifactSha256'], summary[kind]['pluginSha256'])
                self.assertTrue((evidence / summary[kind]['result']).is_file())


if __name__ == '__main__':
    unittest.main()
