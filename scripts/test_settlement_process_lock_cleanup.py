"""Mock-only regression coverage for settlement probe process cleanup; no native process is started."""
import contextlib
import importlib.util
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import test_settlement_process_lock as probe


def legacy_cleanup(processes):
    for process in processes:
        if process.poll() is None:
            process.kill()
        process.communicate(timeout=10)


class SettlementProcessLockCleanupTest(unittest.TestCase):
    def process(self, name, events, poll_result=None):
        process = Mock(name=name)
        process.returncode = 0
        process.poll.side_effect = lambda: events.append((name, 'poll')) or poll_result
        process.kill.side_effect = lambda: events.append((name, 'stop'))
        process.communicate.side_effect = lambda timeout: events.append((name, 'drain', timeout)) or ('', '')
        return process

    def successful_processes(self, root, cleanup_failure=None, terminated=False):
        holder = Mock(name='holder')
        holder.returncode = -15 if terminated else 0
        holder.poll.return_value = holder.returncode
        holder.communicate.side_effect = [('holder output', ''), cleanup_failure or ('holder output', '')]
        contender = Mock(name='contender')
        contender.returncode = 0
        contender.poll.side_effect = [None, 0]

        def drain(timeout):
            (root / 'acquired').touch()
            return 'contender output', ''

        contender.communicate.side_effect = drain
        return holder, contender

    def test_legacy_fixture_reproduces_unstopped_contender_after_first_drain_timeout(self):
        holder = Mock(name='holder')
        holder.poll.return_value = None
        failure = subprocess.TimeoutExpired(['holder'], 10)
        holder.communicate.side_effect = failure
        contender = Mock(name='contender')
        with self.assertRaises(subprocess.TimeoutExpired) as caught:
            legacy_cleanup([holder, contender])
        self.assertIs(failure, caught.exception)
        holder.kill.assert_called_once_with()
        contender.poll.assert_not_called()
        contender.kill.assert_not_called()
        contender.communicate.assert_not_called()

    def test_import_does_not_execute_cli_or_launch_processes(self):
        specification = importlib.util.spec_from_file_location('settlement_cleanup_import_fixture', probe.__file__)
        module = importlib.util.module_from_spec(specification)
        with patch.object(probe.subprocess, 'Popen') as start, patch.object(probe.subprocess, 'run') as run, \
                patch.object(sys, 'argv', ['probe', '--not-a-cli-option']):
            specification.loader.exec_module(module)
        start.assert_not_called()
        run.assert_not_called()

    def test_all_live_processes_are_stopped_before_any_bounded_drain(self):
        events = []
        holder = self.process('holder', events)
        contender = self.process('contender', events)
        probe.cleanup_processes([holder, contender])
        self.assertEqual([('holder', 'poll'), ('holder', 'stop'), ('contender', 'poll'), ('contender', 'stop'),
                          ('holder', 'drain', 10), ('contender', 'drain', 10)], events)

    def test_exited_process_is_drained_without_another_stop(self):
        process = self.process('exited', [], poll_result=0)
        probe.cleanup_processes([process])
        process.kill.assert_not_called()
        process.communicate.assert_called_once_with(timeout=10)

    def test_empty_process_list_needs_no_cleanup(self):
        probe.cleanup_processes([])

    def test_poll_failure_still_attempts_stop_and_drains_every_process(self):
        events = []
        holder = self.process('holder', events)
        contender = self.process('contender', events)
        failure = OSError('poll failed')
        holder.poll.side_effect = failure
        with self.assertRaisesRegex(RuntimeError, 'process 1 poll: OSError: poll failed') as caught:
            probe.cleanup_processes([holder, contender])
        self.assertIs(failure, caught.exception.__cause__)
        holder.kill.assert_called_once_with()
        contender.kill.assert_called_once_with()
        holder.communicate.assert_called_once_with(timeout=10)
        contender.communicate.assert_called_once_with(timeout=10)

    def test_stop_failure_does_not_skip_other_stops_or_drains(self):
        events = []
        holder = self.process('holder', events)
        contender = self.process('contender', events)
        failure = PermissionError('stop denied')
        holder.kill.side_effect = failure
        with self.assertRaisesRegex(RuntimeError, 'process 1 stop: PermissionError: stop denied') as caught:
            probe.cleanup_processes([holder, contender])
        self.assertIs(failure, caught.exception.__cause__)
        contender.kill.assert_called_once_with()
        holder.communicate.assert_called_once_with(timeout=10)
        contender.communicate.assert_called_once_with(timeout=10)

    def test_first_drain_timeout_does_not_skip_contender_stop_or_drain(self):
        events = []
        holder = self.process('holder', events)
        contender = self.process('contender', events)
        failure = subprocess.TimeoutExpired(['holder'], 10)
        holder.communicate.side_effect = failure
        with self.assertRaisesRegex(RuntimeError, 'process 1 drain: TimeoutExpired') as caught:
            probe.cleanup_processes([holder, contender])
        self.assertIs(failure, caught.exception.__cause__)
        holder.kill.assert_called_once_with()
        contender.kill.assert_called_once_with()
        contender.communicate.assert_called_once_with(timeout=10)

    def test_all_cleanup_failures_are_reported_after_every_attempt(self):
        holder = self.process('holder', [])
        contender = self.process('contender', [])
        holder.poll.side_effect = OSError('poll failed')
        holder.kill.side_effect = PermissionError('holder stop denied')
        contender.kill.side_effect = PermissionError('contender stop denied')
        holder.communicate.side_effect = subprocess.TimeoutExpired(['holder'], 10)
        contender.communicate.side_effect = OSError('contender drain failed')
        with self.assertRaises(RuntimeError) as caught:
            probe.cleanup_processes([holder, contender])
        for expected in ('process 1 poll', 'process 1 stop', 'process 2 stop', 'process 1 drain', 'process 2 drain'):
            self.assertIn(expected, str(caught.exception))
        holder.kill.assert_called_once_with()
        contender.kill.assert_called_once_with()
        holder.communicate.assert_called_once_with(timeout=10)
        contender.communicate.assert_called_once_with(timeout=10)

    def test_second_launch_failure_still_cleans_holder_and_preserves_original_failure(self):
        holder = self.process('holder', [])
        failure = OSError('contender launch failed')
        with tempfile.TemporaryDirectory() as temporary, \
                patch.object(probe.subprocess, 'Popen', side_effect=[holder, failure]), \
                patch.object(probe, 'wait_for'):
            with self.assertRaises(OSError) as caught:
                probe.scenario(Path('java'), 'classpath', Path(temporary) / 'scenario', False)
        self.assertIs(failure, caught.exception)
        holder.kill.assert_called_once_with()
        holder.communicate.assert_called_once_with(timeout=10)

    def test_cleanup_failure_keeps_original_exception_and_adds_diagnostics(self):
        for failure in (RuntimeError('main scenario failed'), KeyboardInterrupt('interrupted'), SystemExit(3)):
            with self.subTest(failure=type(failure).__name__), tempfile.TemporaryDirectory() as temporary:
                holder = self.process('holder', [])
                contender = self.process('contender', [])
                holder.communicate.side_effect = subprocess.TimeoutExpired(['holder'], 10)
                with patch.object(probe.subprocess, 'Popen', side_effect=[holder, contender]), \
                        patch.object(probe, 'wait_for', side_effect=[None, failure]):
                    with self.assertRaises(type(failure)) as caught:
                        probe.scenario(Path('java'), 'classpath', Path(temporary) / 'scenario', False)
                self.assertIs(failure, caught.exception)
                self.assertTrue(any('Additional cleanup failure:' in note and 'process 1 drain: TimeoutExpired' in note
                                    for note in caught.exception.__notes__))
                holder.kill.assert_called_once_with()
                contender.kill.assert_called_once_with()
                contender.communicate.assert_called_once_with(timeout=10)

    def test_successful_body_cannot_return_success_after_cleanup_failure(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'scenario'
            holder, contender = self.successful_processes(root, subprocess.TimeoutExpired(['holder'], 10))
            with patch.object(probe.subprocess, 'Popen', side_effect=[holder, contender]), \
                    patch.object(probe, 'wait_for'), patch.object(probe.time, 'sleep'):
                with self.assertRaisesRegex(RuntimeError, 'process 1 drain: TimeoutExpired'):
                    probe.scenario(Path('java'), 'classpath', root, False)
            self.assertEqual(2, contender.communicate.call_count)
            self.assertTrue(all(call.kwargs == {'timeout': 10} for call in contender.communicate.call_args_list))

    def test_cleanup_failure_cannot_publish_or_overwrite_success_output(self):
        for previous in (None, b'previous result must remain unchanged'):
            with self.subTest(existing_output=previous is not None), tempfile.TemporaryDirectory() as temporary:
                folder = Path(temporary)
                jar = folder / 'input.jar'
                jar.write_bytes(b'jar fixture')
                output = folder / 'result.json'
                if previous is not None:
                    output.write_bytes(previous)
                holder = Mock(name='holder')
                holder.returncode = 0
                holder.poll.return_value = 0
                holder.communicate.side_effect = [('holder output', ''), subprocess.TimeoutExpired(['holder'], 10)]
                contender = Mock(name='contender')
                contender.returncode = 0
                contender.poll.side_effect = [None, 0]

                def launch(command, **kwargs):
                    if command[-2] == 'hold':
                        return holder
                    root = Path(command[-1])

                    def drain(timeout):
                        (root / 'acquired').touch()
                        return 'contender output', ''

                    contender.communicate.side_effect = drain
                    return contender

                arguments = ['probe', '--java-home', str(folder / 'jdk'), '--plugin-jar', str(jar), '--output', str(output)]
                with patch.object(sys, 'argv', arguments), \
                        patch.object(probe.subprocess, 'Popen', side_effect=launch), \
                        patch.object(probe.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', '')) as run, \
                        patch.object(probe, 'wait_for'), patch.object(probe.time, 'sleep'), \
                        contextlib.redirect_stdout(io.StringIO()) as stdout:
                    with self.assertRaisesRegex(RuntimeError, 'process 1 drain: TimeoutExpired'):
                        probe.main()
                if previous is None:
                    self.assertFalse(output.exists())
                else:
                    self.assertEqual(previous, output.read_bytes())
                self.assertEqual('', stdout.getvalue())
                self.assertEqual(b'jar fixture', jar.read_bytes())
                self.assertEqual(1, run.call_count)
                self.assertEqual(2, contender.communicate.call_count)

    def test_normal_and_terminated_success_keep_existing_lock_result_contract(self):
        for terminated in (False, True):
            with self.subTest(terminated=terminated), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary) / 'scenario'
                holder, contender = self.successful_processes(root, terminated=terminated)
                with patch.object(probe.subprocess, 'Popen', side_effect=[holder, contender]), \
                        patch.object(probe, 'wait_for'), patch.object(probe.time, 'sleep'):
                    result = probe.scenario(Path('java'), 'classpath', root, terminated)
                self.assertEqual({'holderTerminated': terminated, 'blockedWhileHeld': True, 'acquiredAfterRelease': True,
                                  'holderExitCode': -15 if terminated else 0, 'contenderExitCode': 0}, result)
                self.assertEqual(2, holder.communicate.call_count)
                self.assertEqual(2, contender.communicate.call_count)
                self.assertEqual(terminated, holder.terminate.called)
                self.assertFalse(holder.kill.called)
                self.assertFalse(contender.kill.called)


if __name__ == '__main__':
    unittest.main()
