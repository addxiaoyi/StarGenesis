"""Regression tests for isolated release input and test/evidence rejection boundaries."""
import json
import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

import build_release_candidate as builder
from process_guard import GuardError


class ReleaseCandidateBuilderTest(unittest.TestCase):
    DIAGNOSTIC_NAMES = ('hs_err_pid24680.log', 'hs_err_pid24680.mdmp', 'replay_pid24680.log', 'java_pid24680.hprof')

    def write_guard(self, log):
        Path(str(log) + '.guard.json').write_text(json.dumps({
            'passed': True, 'status': 'passed', 'exitCode': 0,
            'cleanup': {'emptyVerified': True, 'activeProcessesBeforeCleanup': 0}}))

    def successful_fixture_java_version(self, java, root):
        log = root / 'java-version.log'
        log.write_text('fixture Java')
        self.write_guard(log)
        return 'fixture Java'

    def successful_fixture_preparation(self, root, *arguments):
        directory = root.parent / 'fixture-dependency'
        directory.mkdir()
        lock = directory / 'fixture-lock.json'
        lock.write_text('{}')
        preparation = {'sourceLockSha256': builder.sha256(lock)}
        (directory / 'preparation.json').write_text(json.dumps(preparation))
        log = directory / 'preparation-launch.log'
        log.write_text('fixture dependency preparation')
        self.write_guard(log)
        return {'fixture': {'directory': directory, 'lock': lock, 'preparation': preparation}}

    def candidate_fixture(self, directory):
        root = directory / 'source'
        root.mkdir()
        (root / '.mvn').mkdir()
        (root / 'scripts').mkdir()
        for name in ('build_release_candidate.py', 'process_guard.py'):
            (root / 'scripts' / name).write_text('# isolated tool fixture ' + name)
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
        self.write_guard(log)
        # Normal build outputs must not be mistaken for source additions.
        (root / 'scripts/__pycache__').mkdir()
        (root / 'scripts/__pycache__/driver.pyc').write_bytes(b'generated')
        return ['mvnw', 'clean', 'verify']

    def test_candidate_refuses_added_deleted_or_changed_inputs_at_every_process_boundary(self):
        for stage in ('preparation', 'build', 'java-version'):
            for mutation in ('modified', 'added', 'deleted', 'driver', 'guard', 'guard-deleted'):
                with self.subTest(stage=stage, mutation=mutation), tempfile.TemporaryDirectory() as temporary:
                    root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
                    def mutate(build):
                        source = build / 'stargenesis-paper/src/main/java/Fixture.java'
                        if mutation == 'modified': source.write_text('class Fixture { int changed; }')
                        elif mutation == 'added': source.with_name('Extra.java').write_text('class Extra {}')
                        elif mutation == 'deleted': source.unlink()
                        elif mutation == 'driver': (build / 'scripts/build_release_candidate.py').write_text('# changed driver')
                        elif mutation == 'guard-deleted': (build / 'scripts/process_guard.py').unlink()
                        else: (build / 'scripts/process_guard.py').write_text('# changed process guard')
                    def prepare(build, *args):
                        if stage == 'preparation': mutate(build)
                        return {}
                    def run(build, *args):
                        self.successful_fixture_build(build, *args)
                        if stage == 'build': mutate(build)
                        return ['mvnw', 'clean', 'verify']
                    def java_version(java, build):
                        if stage == 'java-version': mutate(build)
                        return self.successful_fixture_java_version(java, build)
                    with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                         patch.object(builder.sys, 'argv', arguments), \
                         patch.object(builder, 'git_provenance', return_value={'available': False}), \
                         patch.object(builder, 'prepare_dependencies', side_effect=prepare), \
                         patch.object(builder, 'run_build', side_effect=run) as building, \
                         patch.object(builder, 'guard_java_version', side_effect=java_version), \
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
                 patch.object(builder, 'guard_java_version', side_effect=self.successful_fixture_java_version), \
                 contextlib.redirect_stdout(io.StringIO()):
                builder.main()
            result = json.loads(evidence.read_text())
            self.assertEqual(5, result['tests']['tests'])
            self.assertFalse(result['signed'])
            self.assertEqual(['dependencyPreparation', 'build', 'javaVersion'], result['inputVerification']['checkedAfter'])
            self.assertTrue(result['inputVerification']['passed'])
            self.assertIn('pom.xml', result['inputVerification']['versionedInputHashes'])
            self.assertIn('stargenesis-paper/src/main/java/Fixture.java', result['inputVerification']['versionedInputHashes'])
            self.assertIn('scripts/process_guard.py', result['inputVerification']['versionedInputHashes'])
            self.assertTrue((output / 'StarGenesis-4.0.0-rc.6.jar').exists())
            self.assertEqual(builder.java_environment(Path(arguments[arguments.index('--java') + 1]))['MAVEN_OPTS'],
                             result['mavenOpts'])
            self.assertEqual({'build', 'javaVersion'}, set(result['guardedCommands']))
            for name, receipt in result['guardedCommands'].items():
                self.assertEqual(builder.sha256(root / receipt['log']), receipt['logSha256'])
                self.assertEqual(builder.sha256(root / receipt['guard']), receipt['guardSha256'])
                self.assertEqual(output.resolve(), (root / receipt['log']).parent.resolve())
                self.assertEqual(output.resolve(), (root / receipt['guard']).parent.resolve())
            self.assertNotIn('both boundaries', result['inputVerification']['scope'])
            self.assertEqual('4.0.0-SNAPSHOT', builder.project_version(root / 'pom.xml'))

    def test_missing_or_failed_guard_receipts_cannot_publish_a_candidate(self):
        for missing in ('build-guard', 'version-log', 'version-guard', 'failed-build-guard', 'unclean-version-guard'):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as temporary:
                root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
                def java_version(java, build):
                    result = self.successful_fixture_java_version(java, build)
                    build_guard = build / 'release-verify.log.guard.json'
                    version_guard = build / 'java-version.log.guard.json'
                    if missing == 'build-guard': build_guard.unlink()
                    elif missing == 'version-log': (build / 'java-version.log').unlink()
                    elif missing == 'version-guard': version_guard.unlink()
                    elif missing == 'failed-build-guard':
                        report = json.loads(build_guard.read_text())
                        report['passed'] = False
                        build_guard.write_text(json.dumps(report))
                    else:
                        report = json.loads(version_guard.read_text())
                        report['cleanup']['emptyVerified'] = False
                        version_guard.write_text(json.dumps(report))
                    return result
                with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                        patch.object(builder.sys, 'argv', arguments), \
                        patch.object(builder, 'git_provenance', return_value={'available': False}), \
                        patch.object(builder, 'prepare_dependencies', return_value={}), \
                        patch.object(builder, 'run_build', side_effect=self.successful_fixture_build), \
                        patch.object(builder, 'guard_java_version', side_effect=java_version), \
                        contextlib.redirect_stdout(io.StringIO()), \
                        self.assertRaisesRegex(RuntimeError, 'Guarded command evidence'):
                    builder.main()
                self.assertFalse(output.exists())
                self.assertFalse(evidence.exists())

    def test_dependency_preparation_guard_is_copied_and_hash_bound_to_the_candidate(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
            with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                    patch.object(builder.sys, 'argv', arguments), \
                    patch.object(builder, 'git_provenance', return_value={'available': False}), \
                    patch.object(builder, 'prepare_dependencies', side_effect=self.successful_fixture_preparation), \
                    patch.object(builder, 'run_build', side_effect=self.successful_fixture_build), \
                    patch.object(builder, 'guard_java_version', side_effect=self.successful_fixture_java_version), \
                    contextlib.redirect_stdout(io.StringIO()):
                builder.main()
            preparation = json.loads(evidence.read_text())['dependencyPreparation']['fixture']
            receipt = preparation['guardedCommand']
            for path_key, hash_key in (('log', 'logSha256'), ('guard', 'guardSha256')):
                path = root / receipt[path_key]
                self.assertEqual((output / 'dependency-evidence/fixture').resolve(), path.parent.resolve())
                self.assertEqual(builder.sha256(path), receipt[hash_key])
                self.assertEqual(receipt[hash_key], preparation['files'][path.name])

    def test_missing_dependency_preparation_guard_cannot_publish_a_candidate(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
            def prepare(build, *options):
                dependencies = self.successful_fixture_preparation(build, *options)
                (dependencies['fixture']['directory'] / 'preparation-launch.log.guard.json').unlink()
                return dependencies
            with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                    patch.object(builder.sys, 'argv', arguments), \
                    patch.object(builder, 'git_provenance', return_value={'available': False}), \
                    patch.object(builder, 'prepare_dependencies', side_effect=prepare), \
                    patch.object(builder, 'run_build', side_effect=self.successful_fixture_build), \
                    patch.object(builder, 'guard_java_version', side_effect=self.successful_fixture_java_version), \
                    contextlib.redirect_stdout(io.StringIO()), \
                    self.assertRaisesRegex(RuntimeError, 'Guarded command evidence'):
                builder.main()
            self.assertFalse(output.exists())
            self.assertFalse(evidence.exists())

    def test_build_driver_and_process_guard_are_both_required_isolated_inputs(self):
        self.assertEqual(('build_release_candidate.py', 'process_guard.py'), builder.BUILD_TOOL_INPUTS)
        for missing in builder.BUILD_TOOL_INPUTS:
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as temporary:
                directory = Path(temporary)
                root, _, _, _ = self.candidate_fixture(directory)
                (root / 'scripts' / missing).unlink()
                with self.assertRaisesRegex(RuntimeError, 'missing'):
                    builder.copy_build_inputs(root, directory / 'isolated')
                with self.assertRaisesRegex(RuntimeError, 'missing'):
                    builder.build_input_hashes(root)

    def test_linked_process_guard_is_not_accepted_as_an_isolated_tool_input(self):
        with tempfile.TemporaryDirectory() as temporary:
            directory = Path(temporary)
            root, _, _, _ = self.candidate_fixture(directory)
            helper = root / 'scripts/process_guard.py'
            external = directory / 'external-guard.py'
            helper.replace(external)
            try:
                helper.symlink_to(external)
            except (OSError, NotImplementedError) as failure:
                self.skipTest('File symlinks unavailable: ' + str(failure))
            with self.assertRaisesRegex(RuntimeError, 'linked'):
                builder.copy_build_inputs(root, directory / 'isolated')

    def test_guard_failure_never_publishes_candidate_artifacts_or_evidence(self):
        for stage in ('preparation', 'build', 'java-version'):
            with self.subTest(stage=stage), tempfile.TemporaryDirectory() as temporary:
                root, output, evidence, arguments = self.candidate_fixture(Path(temporary))
                def prepare(*args):
                    if stage == 'preparation': raise GuardError('fixture guard refused preparation')
                    return {}
                def build(*args):
                    if stage == 'build': raise GuardError('fixture guard refused build')
                    return self.successful_fixture_build(*args)
                def java_version(*args):
                    if stage == 'java-version': raise GuardError('fixture guard refused java-version')
                    return self.successful_fixture_java_version(*args)
                with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                     patch.object(builder.sys, 'argv', arguments), \
                     patch.object(builder, 'git_provenance', return_value={'available': False}), \
                     patch.object(builder, 'prepare_dependencies', side_effect=prepare) as preparing, \
                     patch.object(builder, 'run_build', side_effect=build) as building, \
                     patch.object(builder, 'guard_java_version', side_effect=java_version) as versioning, \
                     contextlib.redirect_stdout(io.StringIO()):
                    with self.assertRaisesRegex(GuardError, 'fixture guard refused'):
                        builder.main()
                    preparing.assert_called_once()
                    if stage == 'preparation': building.assert_not_called()
                    if stage != 'java-version': versioning.assert_not_called()
                self.assertFalse(output.exists())
                self.assertFalse(evidence.exists())

    def test_java_version_is_guarded_and_reads_the_retained_log(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            java = root / 'jdk/bin/java'
            log = root / 'java-version.log'
            environment = builder.java_environment(java)
            def guarded(command, cwd, env, log_path, **kwargs):
                log_path.write_text('  fixture Java 21\n  ')
                return {'returncode': 0}
            with patch.object(builder, 'run_checked', side_effect=guarded) as checked:
                self.assertEqual('fixture Java 21', builder.guard_java_version(java, root))
            checked.assert_called_once_with([str(java), '-Xmx32m', '-XX:+UseSerialGC', '-version'],
                                            root, environment, log, max_java_processes=1, timeout=30)
            self.assertTrue(log.is_file())

    def test_java_environment_defaults_to_a_bounded_heap_without_overwriting_user_options(self):
        with tempfile.TemporaryDirectory() as temporary:
            java = Path(temporary) / 'jdk/bin/java'
            with patch.object(builder.os, 'environ', {}):
                environment = builder.java_environment(java)
            self.assertIn('-Xmx', environment['MAVEN_OPTS'])
            self.assertIn('-XX:MaxMetaspaceSize=', environment['MAVEN_OPTS'])
            self.assertEqual(str(java.parent.parent), environment['JAVA_HOME'])
            with patch.object(builder.os, 'environ', {'MAVEN_OPTS': '-Xmx512m -Dfixture=user'}):
                environment = builder.java_environment(java)
            self.assertEqual('-Xmx512m -Dfixture=user', environment['MAVEN_OPTS'])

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
            def run(command, cwd, env, log_path, **kwargs):
                folder=Path(command[command.index('--work-dir')+1])
                (folder/'preparation.json').write_text(json.dumps({'sourceLockSha256':'0'*64}))
            with patch.object(builder,'run_checked',side_effect=run):
                with self.assertRaisesRegex(RuntimeError,'does not match source lock'):
                    builder.prepare_dependencies(root,root/'jdk/bin/java',('craftengine-bridge',))

    def test_dependency_preparation_uses_each_audited_java_process_budget(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'build'
            (root / 'scripts').mkdir(parents=True)
            for dependency, names in builder.DEPENDENCY_INPUTS.items():
                (root / 'scripts' / names[1]).write_text('fixture lock ' + dependency)
            java = root / 'jdk/bin/java'
            def guarded(command, cwd, env, log_path, **kwargs):
                folder = Path(command[command.index('--work-dir') + 1])
                lock = root / 'scripts' / builder.DEPENDENCY_INPUTS[folder.name][1]
                (folder / 'preparation.json').write_text(json.dumps({'sourceLockSha256': builder.sha256(lock)}))
                return {'returncode': 0}
            with patch.object(builder, 'run_checked', side_effect=guarded) as checked, \
                    contextlib.redirect_stdout(io.StringIO()):
                preparations = builder.prepare_dependencies(root, java, tuple(builder.PROFILES))
            self.assertEqual({'helstera', 'craftengine', 'cookery'}, set(preparations))
            self.assertEqual(3, checked.call_count)
            budgets = {'helstera': 2, 'craftengine': 1, 'cookery': 4}
            for call in checked.call_args_list:
                command, cwd, environment, log = call.args
                dependency = log.parent.name
                self.assertEqual(root, cwd)
                self.assertEqual(builder.java_environment(java), environment)
                self.assertEqual('preparation-launch.log', log.name)
                self.assertEqual({'max_java_processes': budgets[dependency], 'timeout': 3600}, call.kwargs)
                self.assertIn('--work-dir', command)

    def test_selected_optional_modules_and_their_locked_build_inputs_are_isolated(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary)/'source';root.mkdir()
            (root/'pom.xml').write_text('<project/>');(root/'.mvn').mkdir()
            for module in (*builder.MODULES,'stargenesis-cookery','stargenesis-craftengine','stargenesis-helstera'):
                folder=root/module;folder.mkdir();(folder/'pom.xml').write_text('<project/>')
                (folder/'target').mkdir();(folder/'target/prior.jar').write_bytes(b'old')
            scripts=root/'scripts';scripts.mkdir()
            for name in ('build_release_candidate.py','process_guard.py','prepare_craftengine_api.py','craftengine-api-lock.json',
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
            log = root / 'build.log'
            for fork_count in (0, 1):
                with self.subTest(fork_count=fork_count), patch.object(builder.os,'name','posix'), \
                        patch.object(builder,'run_checked',return_value={'returncode': 0}) as checked:
                    command=builder.run_build(root,java,log,fork_count,('cookery-bridge',))
                    self.assertEqual(['sh',str(root/'mvnw')],command[:2])
                    self.assertIn('-Pcookery-bridge',command)
                    self.assertIn(f'-DforkCount={fork_count}',command)
                    self.assertIn('-T1',command)
                    self.assertEqual(1, len([argument for argument in command if argument.startswith('-DargLine=')]))
                    checked.assert_called_once_with(command, root, builder.java_environment(java), log,
                                                    max_java_processes=1 + fork_count, timeout=3600)

    def test_build_and_dependency_guard_failures_propagate_without_a_success_result(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / 'build'
            root.mkdir()
            java = root / 'jdk/bin/java'
            with patch.object(builder, 'run_checked', side_effect=GuardError('fixture admission refused')), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaisesRegex(GuardError, 'fixture admission refused'):
                    builder.run_build(root, java, root / 'build.log', 0)
                with self.assertRaisesRegex(GuardError, 'fixture admission refused'):
                    builder.prepare_dependencies(root, java, ('craftengine-bridge',))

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
            (root / 'scripts').mkdir()
            for name in builder.BUILD_TOOL_INPUTS:
                (root / 'scripts' / name).write_text('fixture tool ' + name)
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
            arguments = ['builder', '--version', '4.0.0-rc.3', '--java', str(Path(sys.executable).resolve()),
                         '--output-directory', str(output), '--evidence-file', str(evidence)]
            errors = io.StringIO()
            with patch.object(builder, '__file__', str(root / 'scripts/build_release_candidate.py')), \
                    patch.object(builder.sys, 'argv', arguments), \
                    patch.object(builder, 'run_checked') as checked, \
                    patch.object(builder, 'git_provenance') as provenance, \
                    contextlib.redirect_stderr(errors), self.assertRaises(SystemExit) as failure:
                builder.main()
            self.assertEqual(2, failure.exception.code)
            self.assertIn('Release evidence already exists', errors.getvalue())
            checked.assert_not_called()
            provenance.assert_not_called()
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
                             patch.object(builder, 'guard_java_version', side_effect=self.successful_fixture_java_version), \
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
