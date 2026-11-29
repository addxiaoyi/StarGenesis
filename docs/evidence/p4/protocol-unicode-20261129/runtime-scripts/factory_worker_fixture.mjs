import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { copyFileSync, mkdirSync, readFileSync, renameSync } from 'node:fs'
import { delimiter, dirname, join, resolve } from 'node:path'
import { libraryJars } from './server_benchmark.mjs'

export function buildFactoryWorkerFixture({ java, pluginJar, runtime, directory }) {
  const sources = resolve('scripts/fixtures/factory-worker'), classes = join(directory, 'worker-fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'FactoryWorkerFixture.java'), join(sources, 'FactoryStorageGate.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  mkdirSync(join(classes, 'gate'))
  renameSync(join(classes, 'dev/stargenesis/paper/FactoryStorageGate.class'), join(classes, 'gate/FactoryStorageGate.bin'))
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const path = join(directory, 'SgFactoryWorkerFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', path, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  return { path, compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(path), sources: Object.fromEntries(['FactoryWorkerFixture.java', 'FactoryStorageGate.java', 'plugin.yml']
      .map(name => [name, sha(join(sources, name))])) }
}
