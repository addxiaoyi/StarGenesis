"""Ensure candidate reports prove every selected test class actually ran cleanly."""
import contextlib
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch

import build_release_candidate as builder
import test_release_candidate_builder as candidate_tests


class ReleaseTestCoverageTest(unittest.TestCase):
    MODULE = 'stargenesis-paper'

    def source(self, root, name='FirstTest', module=MODULE):
        path = root / module / 'src/test/java/fixture' / (name + '.java')
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text('package fixture; class ' + name + ' { @org.junit.jupiter.api.Test void runs() {} }')
        return 'fixture.' + name

    def report(self, root, name='fixture.FirstTest', module=MODULE, case_names=('runs',), filename=None):
        folder = root / module / 'target/surefire-reports'
        folder.mkdir(parents=True, exist_ok=True)
        suite = ET.Element('testsuite', name=name, tests=str(len(case_names)), failures='0', errors='0', skipped='0')
        for case in case_names: ET.SubElement(suite, 'testcase', classname=name, name=case)
        path = folder / (filename or ('TEST-' + name + '.xml'))
        ET.ElementTree(suite).write(path, encoding='utf-8', xml_declaration=True)
        return path

    def test_unreported_test_class_cannot_hide_behind_another_passing_class(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.source(root); self.source(root, 'SecondTest'); self.report(root)
            with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_unexpected_or_wrong_module_test_class_is_rejected(self):
        for mutation in ('unknown', 'wrong-module'):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                self.source(root)
                self.report(root, name='fixture.UnrelatedTest' if mutation == 'unknown' else 'fixture.SecondTest')
                if mutation == 'wrong-module': self.source(root, 'SecondTest', 'stargenesis-api')
                with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_header_without_executed_cases_is_not_a_passing_report(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary); self.source(root)
            path = self.report(root)
            suite = ET.parse(path).getroot(); suite.remove(suite.find('testcase'))
            ET.ElementTree(suite).write(path)
            with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_failure_error_or_skip_cannot_be_hidden_by_zero_header_counts(self):
        for outcome in ('failure', 'error', 'skipped'):
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary); self.source(root)
                path = self.report(root)
                suite = ET.parse(path).getroot(); ET.SubElement(suite.find('testcase'), outcome)
                ET.ElementTree(suite).write(path)
                with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_duplicate_reports_or_case_identities_do_not_inflate_coverage(self):
        for mutation in ('report', 'case'):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary); self.source(root)
                self.report(root, case_names=('runs', 'runs') if mutation == 'case' else ('runs',))
                if mutation == 'report': self.report(root, filename='TEST-copy.xml')
                with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_invalid_root_missing_identity_or_inconsistent_counts_are_rejected(self):
        for mutation in ('root', 'nested-suite', 'suite-name', 'case-class', 'case-name', 'wrong-case-class', 'missing-count', 'negative', 'non-integer', 'overcount'):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary); self.source(root)
                path = self.report(root); suite = ET.parse(path).getroot()
                if mutation == 'root': suite.tag = 'anything'
                elif mutation == 'nested-suite': ET.SubElement(suite, 'testsuite', tests='1', failures='1')
                elif mutation == 'suite-name': del suite.attrib['name']
                elif mutation == 'case-class': del suite.find('testcase').attrib['classname']
                elif mutation == 'case-name': del suite.find('testcase').attrib['name']
                elif mutation == 'wrong-case-class': suite.find('testcase').set('classname', 'fixture.OtherTest')
                elif mutation == 'missing-count': del suite.attrib['failures']
                elif mutation == 'negative': suite.set('errors', '-1')
                elif mutation == 'non-integer': suite.set('tests', '1.0')
                elif mutation == 'overcount': suite.set('tests', '2')
                ET.ElementTree(suite).write(path)
                with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_positive_and_negative_counts_cannot_cancel_each_other(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary); self.source(root); self.source(root, 'SecondTest')
            first = self.report(root); second = self.report(root, 'fixture.SecondTest')
            for path, value in ((first, '1'), (second, '-1')):
                suite = ET.parse(path).getroot(); suite.set('failures', value); ET.ElementTree(suite).write(path)
            with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_standard_test_names_and_parameterized_cases_count_only_selected_modules(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            names = ('FirstTest', 'TestPrefix', 'ManyTests', 'LegacyTestCase')
            for name in names:
                self.source(root, name)
                self.report(root, 'fixture.' + name, case_names=('parameter(int)[1]', 'parameter(int)[2]'))
            self.source(root, 'Helper')
            self.source(root, 'IgnoredTest', 'stargenesis-cookery')
            unused = self.report(root, 'fixture.IgnoredTest', 'stargenesis-cookery')
            unused.write_text('unselected old broken report')
            self.assertEqual(dict(reports=4, tests=8, failures=0, errors=0, skipped=0), builder.test_totals(root, (self.MODULE,)))

    def test_each_selected_module_requires_sources_and_clean_nonempty_reports(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.source(root); self.report(root)
            self.report(root, module='stargenesis-cookery')
            with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE, 'stargenesis-cookery'))

    def test_nested_test_suites_can_cover_their_selected_outer_class(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary); self.source(root)
            self.report(root, 'fixture.FirstTest$Nested')
            self.assertEqual(dict(reports=1, tests=1, failures=0, errors=0, skipped=0), builder.test_totals(root, (self.MODULE,)))

    def test_empty_classes_and_flaky_retries_cannot_be_claimed_as_clean_passes(self):
        for mutation in ('empty', 'flakyFailure', 'rerunFailure', 'flakyError', 'rerunError'):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary); self.source(root); self.source(root, 'SecondTest')
                self.report(root)
                path = self.report(root, 'fixture.SecondTest', case_names=() if mutation == 'empty' else ('runs',))
                if mutation != 'empty':
                    suite = ET.parse(path).getroot(); ET.SubElement(suite.find('testcase'), mutation); ET.ElementTree(suite).write(path)
                with self.assertRaises(RuntimeError): builder.test_totals(root, (self.MODULE,))

    def test_candidate_refuses_partial_coverage_before_publishing_any_artifact(self):
        fixture = candidate_tests.ReleaseCandidateBuilderTest()
        with tempfile.TemporaryDirectory() as temporary:
            root, output, evidence, arguments = fixture.candidate_fixture(Path(temporary))
            self.source(root, 'MissingTest')
            with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                 patch.object(builder.sys, 'argv', arguments), \
                 patch.object(builder, 'git_provenance', return_value={'available': False}), \
                 patch.object(builder, 'prepare_dependencies', return_value={}), \
                 patch.object(builder, 'run_build', side_effect=fixture.successful_fixture_build), \
                 patch.object(builder.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', 'fixture Java')), \
                 contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(RuntimeError): builder.main()
            self.assertFalse(output.exists())
            self.assertFalse(evidence.exists())


if __name__ == '__main__': unittest.main()
