"""Regression tests for isolated release input and test/evidence rejection boundaries."""
import json
import contextlib
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import build_release_candidate as builder


class ReleaseCandidateBuilderTest(unittest.TestCase):
    DIAGNOSTIC_NAMES = ('hs_err_pid24680.log', 'hs_err_pid24680.mdmp', 'replay_pid24680.log', 'java_pid24680.hprof')

    def candidate_fixture(self, directory):
        root = directory / 'source'
        root.mkdir()
        (root / '.mvn').mkdir()
        (root / 'scripts').mkdir()
        (root / 'scripts/build_release_candidate.py').write_text('# isolated driver fixture')
        (root / 'pom.xml').write_text('<project><version>4.0.0-SNAPSHOT</version></project>')
        for module in builder.MODULES:
            target = root / module
            (target / 'src/main/java').mkdir(parents=True)
            (target / 'src/main/java/Fixture.java').write_text('class Fixture {}')
            (target / 'src/test/java/fixture').mkdir(parents=True)
            (target / 'src/test/java/fixture/FixtureTest.java').write_text('package fixture; class FixtureTest {}')
            (target / 'pom.xml').write_text('<project><parent><version>4.0.0-SNAPSHOT</version></parent></project>')
        output, evidence = directory / 'candidate', directory / 'evidence.json'
        arguments = ['builder', '--version', '4.0.0-rc.6', '--java', str(Path(sys.executable).resolve()),
                     '--output-directory', str(output), '--evidence-file', str(evidence), '--fork-count', '0']
        return root, output, evidence, arguments

    def successful_fixture_build(self, root, java, log, fork_count, profiles):
        for module in builder.MODULES:
            reports = root / module / 'target/surefire-reports'
            reports.mkdir(parents=True)
            (reports / 'TEST-fixture.xml').write_text('<testsuite name="fixture.FixtureTest" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase classname="fixture.FixtureTest" name="runs"/></testsuite>')
        (root / 'target').mkdir()
        (root / 'target/sbom.json').write_text(json.dumps({
            'bomFormat': 'CycloneDX', 'specVersion': '1.6', 'version': 1,
            'metadata': {'component': {'group': 'dev.stargenesis', 'name': 'stargenesis-parent', 'version': '4.0.0-rc.6'}},
            'components': [{'group': 'dev.stargenesis', 'name': name, 'version': '4.0.0-rc.6'} for name in builder.MODULES],
        }))
        with zipfile.ZipFile(root / 'stargenesis-paper/target/stargenesis-paper-4.0.0-rc.6.jar', 'w') as jar:
            jar.writestr('plugin.yml', "name: StarGenesis\nversion: '4.0.0-rc.6'\n")
            jar.writestr('dev/stargenesis/paper/Fixture.class', b'class-byte-fixture')
        log.write_text('fixture build completed')
        # Normal build outputs must not be mistaken for source additions.
        (root / 'scripts/__pycache__').mkdir()
        (root / 'scripts/__pycache__/driver.pyc').write_bytes(b'generated')
        return ['mvnw', 'clean', 'verify']

    def test_candidate_refuses_added_deleted_or_changed_inputs_after_preparation_or_build(self):
        for stage in ('preparation', 'build'):
            for mutation in ('modified', 'added', 'deleted', 'driver'):
                with self.subTest(stage=stage, mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                    root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
                    def mutate(build):
                        source = build / 'stargenesis-paper/src/main/java/Fixture.java'
                        if mutation == 'modified': source.write_text('class Fixture { int changed; }')
                        elif mutation == 'added': source.with_name('Extra.java').write_text('class Extra {}')
                        elif mutation == 'deleted': source.unlink()
                        else: (build / 'scripts/build_release_candidate.py').write_text('# changed driver')
                    def prepare(build, *args):
                        if stage == 'preparation': mutate(build)
                        return {}
                    def run(build, *args):
                        self.successful_fixture_build(build, *args)
                        if stage == 'build': mutate(build)
                        return ['mvnw', 'clean', 'verify']
                    with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                         patch.object(builder.sys, 'argv', arguments), \
                         patch.object(builder, 'git_provenance', return_value={'available': False}), \
                         patch.object(builder, 'prepare_dependencies', side_effect=prepare), \
                         patch.object(builder, 'run_build', side_effect=run) as building, \
                         patch.object(builder.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', 'fixture Java')), \
                         contextlib.redirect_stdout(io.StringIO()):
                        with self.assertRaisesRegex(RuntimeError, 'Build inputs changed'):
                            builder.main()
                        if stage == 'preparation': building.assert_not_called()
                    self.assertFalse(output.exists())
                    self.assertFalse(evidence.exists())

    def test_candidate_allows_generated_outputs_and_keeps_source_versions_unchanged(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
            with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                 patch.object(builder.sys, 'argv', arguments), \
                 patch.object(builder, 'git_provenance', return_value={'available': False}), \
                 patch.object(builder, 'prepare_dependencies', return_value={}), \
                 patch.object(builder, 'run_build', side_effect=self.successful_fixture_build), \
                 patch.object(builder.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', 'fixture Java')), \
                 contextlib.redirect_stdout(io.StringIO()):
                builder.main()
            result = json.loads(evidence.read_text())
            self.assertEqual(5, result['tests']['tests'])
            self.assertFalse(result['signed'])
            self.assertEqual(['dependencyPreparation', 'build'], result['inputVerification']['checkedAfter'])
            self.assertTrue(result['inputVerification']['passed'])
            self.assertIn('pom.xml', result['inputVerification']['versionedInputHashes'])
            self.assertIn('stargenesis-paper/src/main/java/Fixture.java', result['inputVerification']['versionedInputHashes'])
            self.assertTrue((output / 'StarGenesis-4.0.0-rc.6.jar').exists())
            self.assertEqual('4.0.0-SNAPSHOT', builder.project_version(root / 'pom.xml'))

    def test_plugin_descriptor_accepts_each_scalar_style_and_line_ending(self):
        with tempfile.TemporaryDirectory() as temporary:
            jar = Path(temporary) / 'plugin.jar'
            for field in ("version: '4.0.0-rc.5'", 'version: "4.0.0-rc.5"',
                          'version: 4.0.0-rc.5', "version: '4.0.0-rc.5' # candidate"):
                for newline in ('\n', '\r\n'):
                    with self.subTest(field=field, newline=newline):
                        with zipfile.ZipFile(jar, 'w') as archive:
                            archive.writestr('plugin.yml', newline.join(('name: StarGenesis', field, '')))
                            archive.writestr('dev/stargenesis/cookery/Bridge.class', b'class-byte-fixture')
                        builder.verified_plugin(jar, '4.0.0-rc.5', 'stargenesis-cookery')

    def test_plugin_descriptor_requires_one_actual_version_field(self):
        with tempfile.TemporaryDirectory() as temporary:
            jar=Path(temporary)/'plugin.jar'
            for descriptor in (
                "name: StarGenesis\nother: \"version: '4.0.0-rc.5'\"\n",
                "version: '4.0.0-rc.5'\nversion: '4.0.0-rc.5'\n",
                "version: '4.0.0-rc.5'\nversion: [invalid]\n",
                "version: '4.0.0-rc.5'\nversion : \n",
                "version: 4.0.0-rc.5-other\n",
            ):
                with zipfile.ZipFile(jar,'w') as archive:
                    archive.writestr('plugin.yml',descriptor)
                    archive.writestr('dev/stargenesis/cookery/Bridge.class',b'class-byte-fixture')
                with self.assertRaises(RuntimeError):
                    builder.verified_plugin(jar,'4.0.0-rc.5','stargenesis-cookery')

    def test_sbom_is_bound_to_selected_reactor_modules_and_candidate_version(self):
        modules=(*builder.MODULES,'stargenesis-cookery')
        sbom={
            'bomFormat':'CycloneDX','specVersion':'1.6','version':1,
            'metadata':{'component':{'group':'dev.stargenesis','name':'stargenesis-parent','version':'4.0.0-rc.5'}},
            'components':[{'group':'dev.stargenesis','name':module,'version':'4.0.0-rc.5'}
                          for module in modules],
        }
        self.assertEqual({'format':'CycloneDX','specVersion':'1.6','components':len(modules)},
                         builder.validate_sbom(sbom,'4.0.0-rc.5',modules))
        for mutation in ('missing-module','unexpected-module','wrong-module-version','wrong-parent-version',
                         'wrong-parent-group','duplicate-module','boolean-version','empty-components'):
            altered=json.loads(json.dumps(sbom))
            if mutation=='missing-module': altered['components'].pop()
            elif mutation=='unexpected-module': altered['components'].append(
                {'group':'dev.stargenesis','name':'stargenesis-helstera','version':'4.0.0-rc.5'})
            elif mutation=='wrong-module-version': altered['components'][0]['version']='4.0.0-SNAPSHOT'
            elif mutation=='wrong-parent-version': altered['metadata']['component']['version']='4.0.0-SNAPSHOT'
            elif mutation=='wrong-parent-group': altered['metadata']['component']['group']='unrelated'
            elif mutation=='duplicate-module': altered['components'].append(altered['components'][0].copy())
            elif mutation=='boolean-version': altered['version']=True
            else: altered['components']=[]
            with self.assertRaises(RuntimeError, msg=mutation):
                builder.validate_sbom(altered,'4.0.0-rc.5',modules)

    def test_missing_wrong_version_and_bundled_provider_jars_are_refused(self):
        with tempfile.TemporaryDirectory() as temporary:
            jar=Path(temporary)/'plugin.jar'
            with self.assertRaises(RuntimeError):builder.verified_plugin(jar,'4.0.0-rc.5','stargenesis-cookery')
            for version,classes in [('4.0.0-SNAPSHOT',['dev/stargenesis/cookery/Bridge.class']),
                                    ('4.0.0-rc.5',['net/kaleidoscope/cookery/recipe/FoodRecipeRegistry.class']),
                                    ('4.0.0-rc.5',['dev/stargenesis/integrations/RecipeCatalog.class']),
                                    ('4.0.0-rc.5',[])]:
                with zipfile.ZipFile(jar,'w') as archive:
                    archive.writestr('plugin.yml',"version: '"+version+"'\n")
                    for name in classes:archive.writestr(name,b'class-byte-fixture')
                with self.assertRaises(RuntimeError):builder.verified_plugin(jar,'4.0.0-rc.5','stargenesis-cookery')
            with zipfile.ZipFile(jar,'w') as archive:
                archive.writestr('plugin.yml',"version: '4.0.0-rc.5'\n")
                archive.writestr('dev/stargenesis/cookery/Bridge.class',b'class-byte-fixture')
            builder.verified_plugin(jar,'4.0.0-rc.5','stargenesis-cookery')

    def test_preparation_with_wrong_lock_cannot_authorize_optional_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary)/'build';(root/'scripts').mkdir(parents=True)
            (root/'scripts/craftengine-api-lock.json').write_text('{}')
            def run(command,**kwargs):
                folder=Path(command[command.index('--work-dir')+1])
                (folder/'preparation.json').write_text(json.dumps({'sourceLockSha256':'0'*64}))
            with patch.object(builder.subprocess,'run',side_effect=run):
                with self.assertRaisesRegex(RuntimeError,'does not match source lock'):
                    builder.prepare_dependencies(root,root/'jdk/bin/java',('craftengine-bridge',))

    def test_selected_optional_modules_and_their_locked_build_inputs_are_isolated(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary)/'source';root.mkdir()
            (root/'pom.xml').write_text('<project/>');(root/'.mvn').mkdir()
            for module in (*builder.MODULES,'stargenesis-cookery','stargenesis-craftengine','stargenesis-helstera'):
                folder=root/module;folder.mkdir();(folder/'pom.xml').write_text('<project/>')
                (folder/'target').mkdir();(folder/'target/prior.jar').write_bytes(b'old')
            scripts=root/'scripts';scripts.mkdir()
            for name in ('build_release_candidate.py','prepare_craftengine_api.py','craftengine-api-lock.json',
                         'prepare_cookery_api.py','cookery-api-lock.json','cookery-api.init.gradle'):
                (scripts/name).write_text('locked fixture '+name)
            destination=Path(temporary)/'copy'
            builder.copy_build_inputs(root,destination,('cookery-bridge',))
            self.assertTrue((destination/'stargenesis-cookery/pom.xml').is_file())
            self.assertFalse((destination/'stargenesis-craftengine').exists())
            self.assertFalse((destination/'stargenesis-helstera').exists())
            self.assertFalse(list(destination.rglob('prior.jar')))
            self.assertEqual((scripts/'cookery-api-lock.json').read_bytes(),(destination/'scripts/cookery-api-lock.json').read_bytes())
            self.assertTrue((destination/'scripts/craftengine-api-lock.json').is_file())
            with self.assertRaises(ValueError):builder.selected_modules(('untrusted-profile',))

    def test_optional_module_with_missing_reports_cannot_hide_behind_base_tests(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);reports=root/'stargenesis-paper/target/surefire-reports';reports.mkdir(parents=True)
            for module in ('stargenesis-paper', 'stargenesis-cookery'):
                source = root / module / 'src/test/java/fixture/FixtureTest.java'
                source.parent.mkdir(parents=True)
                source.write_text('package fixture; class FixtureTest {}')
            (reports/'TEST-base.xml').write_text('<testsuite name="fixture.FixtureTest" tests="3" failures="0" errors="0" skipped="0">'
                + ''.join(f'<testcase classname="fixture.FixtureTest" name="runs{i}"/>' for i in range(3)) + '</testsuite>')
            with self.assertRaises(RuntimeError):builder.test_totals(root,('stargenesis-paper','stargenesis-cookery'))

    def test_posix_build_uses_shell_for_nonexecutable_wrapper_and_records_profile(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary);java=root/'jdk/bin/java';java.parent.mkdir(parents=True)
            with patch.object(builder.os,'name','posix'),patch.object(builder.subprocess,'run') as run:
                run.return_value.returncode=0
                command=builder.run_build(root,java,root/'build.log',0,('cookery-bridge',))
                self.assertEqual(['sh',str(root/'mvnw')],command[:2])
                self.assertIn('-Pcookery-bridge',command)
                self.assertEqual(str(java.parent.parent),run.call_args.kwargs['env']['JAVA_HOME'])

    def test_failed_empty_or_skipped_reports_cannot_be_packaged(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            reports = root / 'stargenesis-paper/target/surefire-reports'
            reports.mkdir(parents=True)
            source = root / 'stargenesis-paper/src/test/java/fixture/FixtureTest.java'
            source.parent.mkdir(parents=True)
            source.write_text('package fixture; class FixtureTest {}')
            with self.assertRaises(RuntimeError):
                builder.test_totals(root)
            for counts in ((0, 0, 0, 0), (1, 1, 0, 0), (1, 0, 1, 0), (1, 0, 0, 1)):
                tests, failures, errors, skipped = counts
                outcome = '<failure/>' if failures else '<error/>' if errors else '<skipped/>' if skipped else ''
                cases = f'<testcase classname="fixture.FixtureTest" name="runs">{outcome}</testcase>' if tests else ''
                (reports / 'TEST-fixture.xml').write_text(
                    f'<testsuite name="fixture.FixtureTest" tests="{tests}" failures="{failures}" errors="{errors}" skipped="{skipped}">{cases}</testsuite>')
                with self.assertRaises(RuntimeError):
                    builder.test_totals(root)
            (reports / 'TEST-fixture.xml').write_text('<testsuite name="fixture.FixtureTest" tests="3" failures="0" errors="0" skipped="0">'
                + ''.join(f'<testcase classname="fixture.FixtureTest" name="runs{i}"/>' for i in range(3)) + '</testsuite>')
            self.assertEqual({'reports': 1, 'tests': 3, 'failures': 0, 'errors': 0, 'skipped': 0}, builder.test_totals(root))

    def test_isolated_inputs_exclude_prior_artifacts_and_version_edits_leave_source_untouched(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'source'
            root.mkdir()
            pom = '<project><version>4.0.0-SNAPSHOT</version></project>'
            (root / 'pom.xml').write_text(pom)
            (root / '.mvn').mkdir()
            for module in builder.MODULES:
                directory = root / module
                directory.mkdir()
                (directory / 'pom.xml').write_text('<project><parent><version>4.0.0-SNAPSHOT</version></parent></project>')
                (directory / 'target').mkdir()
                (directory / 'target/prior.jar').write_bytes(b'old artifact')
                (directory / '__pycache__').mkdir()
                (directory / '__pycache__/prior.pyc').write_bytes(b'old bytecode')
            destination = Path(temporary) / 'isolated'
            builder.copy_build_inputs(root, destination)
            self.assertFalse(list(destination.rglob('prior.*')))
            builder.set_reactor_version(destination / 'pom.xml', '4.0.0-rc.3', True, '4.0.0-SNAPSHOT')
            for module in builder.MODULES:
                builder.set_reactor_version(destination / module / 'pom.xml', '4.0.0-rc.3', False, '4.0.0-SNAPSHOT')
            self.assertEqual(pom, (root / 'pom.xml').read_text())
            self.assertEqual('4.0.0-rc.3', builder.project_version(destination / 'pom.xml'))

    def test_existing_evidence_is_preserved_before_any_build(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            evidence = root / 'existing.json'
            before = json.dumps({'fixture': 'original accepted evidence'}).encode()
            evidence.write_bytes(before)
            output = root / 'release'
            result = subprocess.run([sys.executable, str(Path(builder.__file__).resolve()), '--version', '4.0.0-rc.3',
                                     '--java', str(Path(sys.executable).resolve()), '--output-directory', str(output),
                                     '--evidence-file', str(evidence)], capture_output=True, text=True, timeout=15)
            self.assertNotEqual(0, result.returncode)
            self.assertIn('Release evidence already exists', result.stderr)
            self.assertEqual(before, evidence.read_bytes())
            self.assertFalse(output.exists())

    def test_prior_module_root_jvm_diagnostics_do_not_change_source_identity_or_get_copied(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root, _, _, _ = self.candidate_fixture(directory)
            expected = builder.build_input_hashes(root)
            baseline = directory / 'baseline'
            builder.copy_build_inputs(root, baseline)
            source_identity = builder.tree_sha256(baseline)
            originals = {}
            for module in builder.MODULES:
                for name in self.DIAGNOSTIC_NAMES:
                    path = root / module / name
                    data = ('old diagnostic: ' + module + '/' + name).encode()
                    path.write_bytes(data)
                    originals[path] = data
            self.assertEqual(expected, builder.build_input_hashes(root))
            destination = directory / 'isolated'
            builder.copy_build_inputs(root, destination)
            self.assertEqual(expected, builder.build_input_hashes(destination))
            self.assertEqual(source_identity, builder.tree_sha256(destination))
            builder.verify_build_inputs(destination, (), expected)
            for path, data in originals.items():
                self.assertEqual(data, path.read_bytes())
                self.assertFalse((destination / path.relative_to(root)).exists())
                path.write_bytes(data + b' another host run')
            self.assertEqual(expected, builder.build_input_hashes(root))
            changed_diagnostics = directory / 'changed-diagnostics'
            builder.copy_build_inputs(root, changed_diagnostics)
            self.assertEqual(source_identity, builder.tree_sha256(changed_diagnostics))

    def test_diagnostic_named_resources_directories_and_other_logs_remain_verified_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root, _, _, _ = self.candidate_fixture(directory)
            module = root / 'stargenesis-paper'
            names = [f'src/test/resources/{name}' for name in self.DIAGNOSTIC_NAMES]
            names += ['src/main/resources/hs_err_pid24680.log', 'hs_err_pid24680.log/fixture.txt',
                      'notes.log', 'hs_err_pidexample.log', 'hs_err_pid24680.log.bak', 'java_pid24680.hprof.json']
            for name in names:
                path = module / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('legitimate fixture: ' + name)
            wrapper = root / '.mvn/hs_err_pid24680.log'
            wrapper.write_text('wrapper resource fixture')
            destination = directory / 'isolated'
            builder.copy_build_inputs(root, destination)
            expected = builder.build_input_hashes(destination)
            for original in [*(module / name for name in names), wrapper]:
                relative = original.relative_to(root)
                self.assertIn(relative.as_posix(), expected)
                copied = destination / relative
                self.assertEqual(original.read_bytes(), copied.read_bytes())
                before = copied.read_bytes()
                copied.write_bytes(b'changed fixture')
                with self.assertRaisesRegex(RuntimeError, 'Build inputs changed'):
                    builder.verify_build_inputs(destination, (), expected)
                copied.write_bytes(before)
            builder.verify_build_inputs(destination, (), expected)

    def test_selected_optional_module_diagnostics_are_excluded_but_its_resources_remain(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root, _, _, _ = self.candidate_fixture(directory)
            for module, _ in builder.PROFILES.values():
                folder = root / module
                (folder / 'src/main/resources').mkdir(parents=True)
                (folder / 'pom.xml').write_text('<project/>')
                for name in self.DIAGNOSTIC_NAMES:
                    (folder / name).write_bytes(b'old optional diagnostic')
                    (folder / 'src/main/resources' / name).write_bytes(b'legitimate optional resource')
            for profile in builder.PROFILES:
                for dependency in builder.dependencies_for((profile,)):
                    for name in builder.DEPENDENCY_INPUTS[dependency]:
                        path = root / 'scripts' / name
                        path.parent.mkdir(parents=True, exist_ok=True)
                        path.write_text('locked dependency fixture')
                destination = directory / profile
                builder.copy_build_inputs(root, destination, (profile,))
                selected = builder.PROFILES[profile][0]
                hashes = builder.build_input_hashes(destination, (profile,))
                for name in self.DIAGNOSTIC_NAMES:
                    self.assertFalse((destination / selected / name).exists())
                    self.assertIn(selected + '/src/main/resources/' + name, hashes)
                for module, _ in builder.PROFILES.values():
                    self.assertEqual(module == selected, (destination / module).exists())
                builder.verify_build_inputs(destination, (profile,), hashes)
                (destination / selected / self.DIAGNOSTIC_NAMES[0]).write_bytes(b'new optional diagnostic')
                with self.assertRaisesRegex(RuntimeError, 'JVM diagnostic artifacts appeared'):
                    builder.verify_build_inputs(destination, (profile,), hashes)

    def test_diagnostic_named_symbolic_link_is_not_silently_excluded_from_inputs(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root, _, _, _ = self.candidate_fixture(directory)
            module = root / 'stargenesis-paper'
            resource = module / 'src/main/java/Fixture.java'
            link = module / self.DIAGNOSTIC_NAMES[0]
            try:
                link.symlink_to(resource)
            except (OSError, NotImplementedError) as failure:
                self.skipTest('File symlinks unavailable: ' + str(failure))
            hashes = builder.build_input_hashes(root)
            self.assertEqual(builder.sha256(resource), hashes[link.relative_to(root).as_posix()])
            destination = directory / 'isolated'
            builder.copy_build_inputs(root, destination)
            self.assertEqual(resource.read_bytes(), (destination / link.relative_to(root)).read_bytes())
            # copytree follows links; the resulting isolated diagnostic must fail
            # closed, rather than disappearing from later source verification.
            with self.assertRaisesRegex(RuntimeError, 'JVM diagnostic artifacts appeared'):
                builder.verify_build_inputs(destination, (), hashes)

    def test_fresh_jvm_diagnostics_abort_preparation_or_build_before_any_publication(self):
        for stage in ('preparation', 'build'):
            for location in ('', 'stargenesis-paper'):
                for name in self.DIAGNOSTIC_NAMES:
                    with self.subTest(stage=stage, location=location, name=name), tempfile.TemporaryDirectory() as temporary:
                        root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
                        created = []
                        def crash(build):
                            path = build / location / name
                            path.write_bytes(b'new crash diagnostic must be retained')
                            created.append(path)
                        def prepare(build, *args):
                            if stage == 'preparation': crash(build)
                            return {}
                        def run(build, *args):
                            self.successful_fixture_build(build, *args)
                            if stage == 'build': crash(build)
                            return ['mvnw', 'clean', 'verify']
                        with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                             patch.object(builder.sys, 'argv', arguments), \
                             patch.object(builder, 'git_provenance', return_value={'available': False}), \
                             patch.object(builder, 'prepare_dependencies', side_effect=prepare), \
                             patch.object(builder, 'run_build', side_effect=run) as building, \
                             patch.object(builder.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, '', 'fixture Java')), \
                             contextlib.redirect_stdout(io.StringIO()):
                            with self.assertRaisesRegex(RuntimeError, 'JVM diagnostic artifacts appeared'):
                                builder.main()
                            if stage == 'preparation': building.assert_not_called()
                        self.assertFalse(output.exists())
                        self.assertFalse(evidence.exists())
                        self.assertEqual(1, len(created))
                        self.assertEqual(b'new crash diagnostic must be retained', created[0].read_bytes())


if __name__ == '__main__':
    unittest.main()
