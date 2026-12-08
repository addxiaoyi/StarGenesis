"""Failure injection for signer self-test result classification; no JVM required."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import test_release_artifact_signer as release
import test_signed_design_package_signer as design


class SignerProbeResultTest(unittest.TestCase):
    RELEASE = 'Release artifact operation failed: Release artifact does not match the signed manifest: sbom.json'
    DESIGN = 'Signed design operation failed: Publisher signature mismatch'

    def invoke(self, module, positive, reason=None):
        return module.run(Path('java'), Path('.') if module is release else 'classpath', ['verify'], positive,
                          expected_failure=reason)

    def test_positive_success_preserves_both_helper_return_contracts(self):
        result = subprocess.CompletedProcess([], 0, 'verified', '')
        for module in (release, design):
            with self.subTest(module=module.__name__), patch.object(module.subprocess, 'run', return_value=result) as run:
                value = self.invoke(module, True)
                options = ['-Xms8m', '-Xmx128m' if module is release else '-Xmx64m',
                           '-XX:MaxMetaspaceSize=96m' if module is release else '-XX:MaxMetaspaceSize=64m',
                           '-XX:ReservedCodeCacheSize=32m', '-XX:+UseSerialGC', '-XX:ActiveProcessorCount=2']
                target = [str(release.SIGNER)] if module is release else ['-cp', 'classpath', 'SignedDesignPackageSigner']
                keywords = dict(text=True, encoding='utf-8', errors='replace', capture_output=True, timeout=120)
                if module is release:
                    keywords['cwd'] = Path('.')
                run.assert_called_once_with([str(Path('java')), *options, *target, 'verify'], **keywords)
                self.assertIs(False if module is release else result, value)

    def assert_design_compiler_launch(self, compile_run, compiler, jar):
        command = compile_run.call_args.args[0]
        classes = Path(command[command.index('-d') + 1])
        compile_run.assert_called_once_with([
            str(compiler.resolve()), '-J-Xms8m', '-J-Xmx128m', '-J-XX:MaxMetaspaceSize=96m',
            '-J-XX:ReservedCodeCacheSize=32m', '-J-XX:+UseSerialGC', '-J-XX:ActiveProcessorCount=2',
            '-encoding', 'UTF-8', '--release', '21', '-classpath', str(jar.resolve()),
            '-d', str(classes), str(design.SIGNER),
        ], check=True, timeout=120)
        return classes

    def test_positive_probe_never_accepts_nonzero_exit(self):
        for module in (release, design):
            for code in (1, 2, -9):
                with self.subTest(module=module.__name__, code=code), patch.object(module.subprocess, 'run', return_value=subprocess.CompletedProcess([], code, '', 'failed')):
                    with self.assertRaises(RuntimeError): self.invoke(module, True)

    def test_negative_probe_rejects_vm_io_classloading_and_unrelated_signer_failures(self):
        errors = ('Could not reserve enough space for object heap', 'java.lang.OutOfMemoryError: Java heap space',
                  'java.lang.StackOverflowError', 'Error: Could not find or load main class SignedDesignPackageSigner',
                  'Release artifact operation failed: PEM key is not regular or exceeds 4 KiB',
                  'Signed design operation failed: Publisher signature could not be verified', '')
        for module, reason in ((release, self.RELEASE), (design, self.DESIGN)):
            for error in errors:
                with self.subTest(module=module.__name__, error=error), patch.object(module.subprocess, 'run', return_value=subprocess.CompletedProcess([], 1, '', error)):
                    with self.assertRaises(RuntimeError): self.invoke(module, False, reason)

    def test_exact_rejection_in_stderr_accepts_only_expected_exit_code(self):
        for module, reason in ((release, self.RELEASE), (design, self.DESIGN)):
            result = subprocess.CompletedProcess([], 1, '', 'Picked up JAVA_TOOL_OPTIONS: bounded fixture\n' + reason + '\n')
            with self.subTest(module=module.__name__), patch.object(module.subprocess, 'run', return_value=result):
                self.assertIs(True if module is release else result, self.invoke(module, False, reason))

    def test_rejection_in_stdout_substrings_wrong_reason_and_other_exit_codes_fail(self):
        for module, reason in ((release, self.RELEASE), (design, self.DESIGN)):
            for code, stdout, stderr in ((1, reason, ''), (1, '', reason + ' extra'), (1, '', 'extra ' + reason),
                                          (0, '', reason), (2, '', reason), (-9, '', reason)):
                with self.subTest(module=module.__name__, code=code, stdout=stdout, stderr=stderr), \
                        patch.object(module.subprocess, 'run', return_value=subprocess.CompletedProcess([], code, stdout, stderr)):
                    with self.assertRaises(RuntimeError): self.invoke(module, False, reason)

    def test_invalid_expectation_is_rejected_before_launch(self):
        for module in (release, design):
            for positive, reason in ((False, None), (False, ''), (True, 'unexpected')):
                with self.subTest(module=module.__name__, positive=positive, reason=reason), patch.object(module.subprocess, 'run') as run:
                    with self.assertRaises(ValueError): self.invoke(module, positive, reason)
                    run.assert_not_called()

    def test_timeout_is_an_infrastructure_failure_for_positive_and_negative_probes(self):
        for module in (release, design):
            for positive in (True, False):
                with self.subTest(module=module.__name__, positive=positive), \
                        patch.object(module.subprocess, 'run', side_effect=subprocess.TimeoutExpired(['java'], 120)):
                    with self.assertRaisesRegex(RuntimeError, 'timed out'):
                        self.invoke(module, positive, None if positive else self.DESIGN)

    def test_release_failure_cannot_publish_success_and_keeps_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary); jar = folder / 'input.jar'; sbom = folder / 'sbom.json'; output = folder / 'result.json'
            jar.write_bytes(b'jar fixture'); sbom.write_bytes(b'{}')
            arguments = ['signer', '--java', 'java', '--plugin-jar', str(jar), '--sbom', str(sbom), '--output', str(output)]
            with patch.object(sys, 'argv', arguments), patch.object(release, 'run', side_effect=[False, False, False, RuntimeError('VM failed')]) as run:
                with self.assertRaises(RuntimeError): release.main()
            self.assertFalse(output.exists()); self.assertEqual(b'jar fixture', jar.read_bytes()); self.assertEqual(b'{}', sbom.read_bytes())
            self.assertEqual(self.RELEASE, run.call_args.kwargs['expected_failure'])
            self.assertFalse(Path(run.call_args.args[2][1]).parent.exists())

    def design_main(self, folder, same_signature=False, fail_verify=False):
        jdk = folder / 'jdk'; (jdk / 'bin').mkdir(parents=True)
        compiler = jdk / 'bin' / ('javac.exe' if os.name == 'nt' else 'javac')
        compiler.write_bytes(b'fixture')
        jar = folder / 'input.jar'; document = folder / 'design.json'; output = folder / 'result.json'
        jar.write_bytes(b'jar fixture'); document.write_bytes(b'{}')
        calls, generated = [], []
        def run(java, classpath, arguments, positive, *, expected_failure=None):
            calls.append((arguments, positive, expected_failure))
            if arguments[0] == 'keygen':
                for name in arguments[1:]: Path(name).write_text('temporary key'); generated.append(Path(name))
            elif arguments[0] == 'sign':
                signature = 'original' if same_signature or arguments[2] == 'publisher.smoke' else 'alternate'
                Path(arguments[4]).write_text(json.dumps(dict(keyId=arguments[2], signature=signature)))
            elif arguments[2] == 'publisher.smoke' and not positive:
                self.assertEqual('alternate', json.loads(Path(arguments[3]).read_text())['signature'])
                if fail_verify: raise RuntimeError('VM failed')
            return subprocess.CompletedProcess([], 0 if positive else 1, '', expected_failure or '')
        arguments = ['signer', '--java-home', str(jdk), '--java', str(jdk / 'bin/java'), '--plugin-jar', str(jar), '--design', str(document), '--output', str(output)]
        with patch.object(sys, 'argv', arguments), patch.object(design, 'run', side_effect=run), \
                patch.object(design.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as compile_run, contextlib.redirect_stdout(io.StringIO()):
            if same_signature or fail_verify:
                with self.assertRaises(RuntimeError): design.main()
                self.assertFalse(output.exists())
            else:
                design.main(); self.assertTrue(json.loads(output.read_text())['signatureTamperRejected'])
        classes = self.assert_design_compiler_launch(compile_run, compiler, jar)
        self.assertFalse(classes.parent.exists())
        self.assertEqual(b'jar fixture', jar.read_bytes()); self.assertEqual(b'{}', document.read_bytes())
        self.assertTrue(generated); self.assertTrue(all(not path.exists() for path in generated))
        return calls

    def test_design_tamper_uses_verified_alternate_signature_and_expected_reasons(self):
        with tempfile.TemporaryDirectory() as temporary:
            calls = self.design_main(Path(temporary))
        self.assertEqual(['Signed design operation failed: Publisher key is not trusted', self.DESIGN], [reason for _, positive, reason in calls if not positive])
        self.assertTrue(any(arguments[0] == 'verify' and arguments[2] == 'publisher.alternate' and positive for arguments, positive, _ in calls))

    def test_design_invalid_fixture_or_verifier_failure_cannot_publish_success(self):
        for same_signature, fail_verify in ((True, False), (False, True)):
            with self.subTest(same_signature=same_signature), tempfile.TemporaryDirectory() as temporary:
                self.design_main(Path(temporary), same_signature, fail_verify)

    def test_design_compiler_timeout_cannot_launch_probes_or_publish_success(self):
        with tempfile.TemporaryDirectory() as temporary:
            folder = Path(temporary)
            jdk = folder / 'jdk'; (jdk / 'bin').mkdir(parents=True)
            compiler = jdk / 'bin' / ('javac.exe' if os.name == 'nt' else 'javac')
            compiler.write_bytes(b'fixture')
            jar = folder / 'input.jar'; document = folder / 'design.json'; output = folder / 'result.json'
            jar.write_bytes(b'jar fixture'); document.write_bytes(b'{}')
            arguments = ['signer', '--java-home', str(jdk), '--java', str(jdk / 'bin/java'), '--plugin-jar', str(jar), '--design', str(document), '--output', str(output)]
            failure = subprocess.TimeoutExpired(['javac'], 120)
            with patch.object(sys, 'argv', arguments), patch.object(design, 'run') as probes, \
                    patch.object(design.subprocess, 'run', side_effect=failure) as compile_run:
                with self.assertRaisesRegex(RuntimeError, 'Signed design compiler timed out after 120 seconds') as raised:
                    design.main()
            self.assertIs(failure, raised.exception.__cause__)
            classes = self.assert_design_compiler_launch(compile_run, compiler, jar)
            probes.assert_not_called()
            self.assertFalse(output.exists()); self.assertFalse(classes.parent.exists())
            self.assertEqual(b'jar fixture', jar.read_bytes()); self.assertEqual(b'{}', document.read_bytes())


if __name__ == '__main__': unittest.main()
