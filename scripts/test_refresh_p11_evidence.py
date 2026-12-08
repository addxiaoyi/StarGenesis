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
from process_guard import GuardError


class RefreshEvidenceTest(unittest.TestCase):
    def write_guard(self, log):
        Path(str(log) + '.guard.json').write_text(json.dumps({
            'passed': True, 'status': 'passed', 'exitCode': 0,
            'cleanup': {'emptyVerified': True, 'activeProcessesBeforeCleanup': 0}}))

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
            if log_path is not None:
                if not log_path.exists(): log_path.write_text('Signer fixture passed')
                self.write_guard(log_path)
        return run

    def test_run_uses_the_guard_with_a_retained_log_and_bounded_budget(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            command = ['fixture-command', 'verify']
            environment = {'FIXTURE': 'guarded'}
            for explicit in (False, True):
                requested = root / 'evidence' / 'command.log' if explicit else None
                with self.subTest(explicit=explicit), \
                        patch.object(refresh, 'run_checked', return_value={'returncode': 0}) as checked, \
                        contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual('', refresh.run(command, root, environment, requested))
                checked.assert_called_once()
                guarded_command, cwd, env, log = checked.call_args.args
                self.assertEqual(command, guarded_command)
                self.assertEqual(root, cwd)
                self.assertEqual(environment, env)
                self.assertTrue(log.parent.is_dir())
                if explicit:
                    self.assertEqual(requested, log)
                else:
                    self.assertEqual(root / '.work', log.parent)
                    self.assertTrue(log.name.startswith('p11-command-'))
                    self.assertEqual('.log', log.suffix)
                self.assertEqual({'max_java_processes': 2, 'timeout': 3600}, checked.call_args.kwargs)

    def test_run_propagates_guard_failure_in_both_log_modes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for log in (None, root / 'evidence/failed.log'):
                with self.subTest(log=log), \
                        patch.object(refresh, 'run_checked', side_effect=GuardError('fixture guard refused')) as checked, \
                        contextlib.redirect_stdout(io.StringIO()), \
                        self.assertRaisesRegex(GuardError, 'fixture guard refused'):
                    refresh.run(['fixture-command'], root, {}, log)
                checked.assert_called_once()

    def test_smoke_uses_its_own_guard_budget_and_a_sibling_streaming_log(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / 'servers/paper'
            java, server, plugin = root / 'jdk/bin/java', root / 'server.jar', root / 'plugin.jar'
            environment = {'FIXTURE': 'smoke'}
            def guarded(command, cwd, env, log_path, **kwargs):
                self.assertTrue(log_path.parent.is_dir())
                directory.mkdir()
                (directory / 'smoke-result.json').write_text(json.dumps({'passed': True}))
                (directory / 'smoke-console.log').write_text('fixture console')
                log_path.write_text('fixture streaming launch log')
                return {'returncode': 0}
            with patch.object(refresh, 'run_checked', side_effect=guarded) as checked, \
                    patch.object(refresh, 'run') as general_run, contextlib.redirect_stdout(io.StringIO()):
                result, result_path, console_path = refresh.smoke(
                    'paper', java, server, plugin, directory, root, environment, True)
            general_run.assert_not_called()
            self.assertEqual({'passed': True}, result)
            self.assertEqual(directory / 'smoke-result.json', result_path)
            self.assertEqual(directory / 'smoke-console.log', console_path)
            command, cwd, env, log = checked.call_args.args
            self.assertEqual([sys.executable, str(root / 'scripts/server_smoke.py')], command[:2])
            self.assertIn('--accept-eula', command)
            self.assertEqual(str(directory), command[command.index('--directory') + 1])
            self.assertEqual(root, cwd)
            self.assertEqual(environment, env)
            self.assertEqual(directory.parent / 'paper-launch.log', log)
            self.assertEqual({'max_java_processes': 2, 'timeout': 14400}, checked.call_args.kwargs)

    def test_smoke_guard_failure_cannot_reuse_a_passing_result_or_print_an_unbounded_log(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / 'servers/folia'
            directory.mkdir(parents=True)
            (directory / 'smoke-result.json').write_text(json.dumps({'passed': True}))
            failure = GuardError('fixture cleanup failed')
            def guarded(command, cwd, env, log_path, **kwargs):
                log_path.write_text('start-marker\n' + 'x' * 20000 + '\nend-marker')
                raise failure
            errors = io.StringIO()
            with patch.object(refresh, 'run_checked', side_effect=guarded), \
                    contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(errors), \
                    self.assertRaisesRegex(RuntimeError, 'folia server smoke failed') as raised:
                refresh.smoke('folia', root / 'java', root / 'server.jar', root / 'plugin.jar',
                              directory, root, {}, False)
            self.assertIs(failure, raised.exception.__cause__)
            self.assertIn('end-marker', errors.getvalue())
            self.assertNotIn('start-marker', errors.getvalue())
            self.assertLessEqual(len(errors.getvalue()), 8193)

    def test_smoke_rejects_a_failed_result_after_a_successful_guard(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            directory = root / 'paper'
            directory.mkdir()
            (directory / 'smoke-result.json').write_text(json.dumps({'passed': False}))
            with patch.object(refresh, 'run_checked', return_value={'returncode': 0}), \
                    contextlib.redirect_stdout(io.StringIO()), \
                    self.assertRaisesRegex(RuntimeError, 'paper server smoke did not pass'):
                refresh.smoke('paper', root / 'java', root / 'server.jar', root / 'plugin.jar',
                              directory, root, {}, False)

    def test_guard_failure_during_build_or_smoke_never_writes_a_success_summary(self):
        for stage in ('build', 'smoke'):
            with self.subTest(stage=stage), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                evidence = root / 'evidence'
                server = root / 'server.jar'
                server.write_bytes(b'fixture server')
                build = patch.object(refresh, 'run', side_effect=self.build_outputs(root)) \
                    if stage == 'smoke' else contextlib.nullcontext()
                arguments = ['--build-only'] if stage == 'build' else [
                    '--paper-server-jar', str(server), '--folia-server-jar', str(server)]
                with build, patch.object(refresh, 'run_checked', side_effect=GuardError('fixture guard refused')) as checked, \
                        contextlib.redirect_stderr(io.StringIO()), \
                        self.assertRaisesRegex(RuntimeError, 'fixture guard refused|paper server smoke failed'):
                    self.invoke(root, evidence, *arguments)
                checked.assert_called_once()
                self.assertFalse((evidence / 'summary.json').exists())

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
            self.assertEqual({'build', 'boundary', 'releaseSigner', 'signedDesignSigner'},
                             set(summary['guardedCommands']))
            for receipt in summary['guardedCommands'].values():
                self.assertEqual(refresh.sha256(evidence / receipt['log']), receipt['logSha256'])
                self.assertEqual(refresh.sha256(evidence / receipt['guard']), receipt['guardSha256'])
            signer_calls = [call for call in run.call_args_list if '--output' in call.args[0]]
            self.assertEqual(2, len(signer_calls))
            self.assertTrue(all(call.args[3].parent.resolve() == evidence.resolve() for call in signer_calls))

    def test_missing_main_command_receipts_prevent_a_success_summary(self):
        for name in ('maven-clean-verify.log', 'boundary-check.log', 'release-signer-launch.log',
                     'signed-design-signer-launch.log'):
            with self.subTest(log=name), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                evidence = root / 'evidence'
                successful = self.build_outputs(root)
                def run(*args):
                    successful(*args)
                    if args[3].name == name:
                        Path(str(args[3]) + '.guard.json').unlink()
                with patch.object(refresh, 'run', side_effect=run), \
                        self.assertRaisesRegex(RuntimeError, 'Guarded command evidence'):
                    self.invoke(root, evidence, '--build-only')
                self.assertFalse((evidence / 'summary.json').exists())

    def test_smoke_failure_retains_its_launch_receipt_without_a_success_summary(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            server = root / 'server.jar'
            server.write_bytes(b'fixture server')
            def smoke(kind, java, server_jar, plugin_jar, directory, workdir, env, accept_eula):
                directory.parent.mkdir(parents=True, exist_ok=True)
                launch = directory.parent / (directory.name + '-launch.log')
                launch.write_text('fixture launch failed')
                Path(str(launch) + '.guard.json').write_text(json.dumps({'passed': False, 'reason': 'fixture failure'}))
                raise GuardError('fixture smoke refused')
            with patch.object(refresh, 'run', side_effect=self.build_outputs(root)), \
                    patch.object(refresh, 'smoke', side_effect=smoke) as checking, \
                    self.assertRaisesRegex(GuardError, 'fixture smoke refused'):
                self.invoke(root, evidence, '--paper-server-jar', str(server), '--folia-server-jar', str(server))
            checking.assert_called_once()
            self.assertEqual('fixture launch failed', (evidence / 'paper-launch.log').read_text())
            self.assertFalse(json.loads((evidence / 'paper-launch.log.guard.json').read_text())['passed'])
            self.assertFalse((evidence / 'summary.json').exists())

    def test_smoke_success_without_a_guard_receipt_cannot_publish_a_summary(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'evidence'
            server = root / 'server.jar'
            server.write_bytes(b'fixture server')
            def smoke(kind, java, server_jar, plugin_jar, directory, workdir, env, accept_eula):
                directory.mkdir(parents=True)
                result_path = directory / 'smoke-result.json'
                console = directory / 'smoke-console.log'
                result = {'passed': True, 'server_sha256': refresh.sha256(server_jar),
                          'plugin_sha256': refresh.sha256(plugin_jar)}
                result_path.write_text(json.dumps(result))
                console.write_text('fixture console')
                (directory.parent / (directory.name + '-launch.log')).write_text('fixture launch')
                return result, result_path, console
            with patch.object(refresh, 'run', side_effect=self.build_outputs(root)), \
                    patch.object(refresh, 'smoke', side_effect=smoke) as checking, \
                    self.assertRaisesRegex(RuntimeError, 'Guarded command evidence'):
                self.invoke(root, evidence, '--paper-server-jar', str(server), '--folia-server-jar', str(server))
            checking.assert_called_once()
            self.assertTrue((evidence / 'paper-launch.log').is_file())
            self.assertFalse((evidence / 'summary.json').exists())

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
                launch = directory.parent / (directory.name + '-launch.log')
                launch.write_text('fixture ' + kind + ' launch')
                self.write_guard(launch)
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
                receipt = summary[kind]['guardedCommand']
                self.assertEqual(receipt, summary['guardedCommands'][kind + 'Smoke'])
                self.assertEqual(kind + '-launch.log', receipt['log'])
                self.assertEqual(refresh.sha256(evidence / receipt['log']), receipt['logSha256'])
                self.assertEqual(refresh.sha256(evidence / receipt['guard']), receipt['guardSha256'])


if __name__ == '__main__':
    unittest.main()
