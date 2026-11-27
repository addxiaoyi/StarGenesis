/** Storage-path faults exercised only against the smoke runner's isolated review data. */
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, renameSync,
  rmdirSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { signArenaReview } from './arena_review_sign.mjs'

export async function verifyArenaReviewPaths(context) {
  const { data, fixtures, consoleCommand, playerCommand, check, result, reviewer, reviewerPem,
    pendingPath, decisionPath, releasePath, document } = context
  const sha = bytes => createHash('sha256').update(bytes).digest('hex')
  const hash = candidate => candidate.metadata.hash
  const reason = 'Please revise path fixture'
  const proof = (candidate, approved) => signArenaReview({ privateKeyPem: reviewerPem, hash: hash(candidate),
    reviewer, decision: approved ? 'approve' : 'reject', ...(approved ? {} : { reason }) }).signatureBase64
  const reject = (candidate, expected) => playerCommand(
    `genesis arena reject ${hash(candidate)} ${proof(candidate, false)} ${reason}`, expected)
  const recover = (candidate, expected) => consoleCommand(
    `genesis arena recover ${hash(candidate)} ${reviewer} ${proof(candidate, true)}`, expected)
  const snapshots = join(fixtures, 'review-path-snapshots')
  const backups = join(fixtures, 'review-path-backups')
  mkdirSync(snapshots); mkdirSync(backups)
  const candidates = Object.fromEntries(['paths-published', 'paths-rejected', 'paths-fresh', 'paths-new']
    .map(name => [name.slice(6), JSON.parse(readFileSync(join(fixtures, `${name}.json`), 'utf8'))]))
  const { published, rejected, fresh, new: newCandidate } = candidates
  const evidence = result.review_paths = { reason, candidates: {}, faults: [], snapshots: [] }
  for (const [name, candidate] of Object.entries(candidates)) {
    copyFileSync(join(fixtures, `paths-${name}.sgdesign`), join(data, 'design-imports', `paths-${name}.sgdesign`))
    evidence.candidates[name] = { hash: hash(candidate), author: candidate.metadata.author,
      approve_signature: proof(candidate, true), reject_signature: proof(candidate, false) }
    if (name !== 'new') await consoleCommand(`genesis design import paths-${name}`, hash(candidate))
  }
  const publishedSubmission = readFileSync(pendingPath(hash(published)))
  const rejectedSubmission = readFileSync(pendingPath(hash(rejected)))
  await playerCommand(`genesis arena approve ${hash(published)} ${proof(published, true)}`, '已审核并发布')
  await reject(rejected, '已拒绝该规则集，原因已记录。')
  check('review_paths_terminal_decisions_created_by_commands', existsSync(releasePath(published))
    && !existsSync(releasePath(rejected)) && existsSync(decisionPath(hash(rejected)))
    && !existsSync(pendingPath(hash(published))) && !existsSync(pendingPath(hash(rejected))))

  const restoreCleanupImages = () => {
    assert.ok(!existsSync(pendingPath(hash(published))) && !existsSync(pendingPath(hash(rejected))))
    writeFileSync(pendingPath(hash(published)), publishedSubmission, { flag: 'wx' })
    writeFileSync(pendingPath(hash(rejected)), rejectedSubmission, { flag: 'wx' })
  }
  restoreCleanupImages()
  const watched = [
    ['awaiting.submission', pendingPath(hash(document))], ['awaiting.decision', decisionPath(hash(document))],
    ['fresh.submission', pendingPath(hash(fresh))], ['published.submission', pendingPath(hash(published))],
    ['published.decision', decisionPath(hash(published))], ['published.json', releasePath(published)],
    ['rejected.submission', pendingPath(hash(rejected))], ['rejected.decision', decisionPath(hash(rejected))]
  ]
  const originals = new Map(watched.map(([name, path]) => [name, readFileSync(path)]))
  function capture(label) {
    const target = join(snapshots, label); mkdirSync(target)
    const record = { label, files: [] }
    for (const [name, path] of watched) {
      const bytes = readFileSync(path)
      assert.ok(bytes.equals(originals.get(name)), `${label}: ${name} changed`)
      const snapshot = join(target, name); writeFileSync(snapshot, bytes, { flag: 'wx' })
      record.files.push({ name, path: snapshot, sha256: sha(bytes), bytes: bytes.length })
    }
    evidence.snapshots.push(record)
    assert.ok(!existsSync(decisionPath(hash(fresh))) && !existsSync(releasePath(fresh)))
    assert.ok(!existsSync(pendingPath(hash(newCandidate))) && !existsSync(decisionPath(hash(newCandidate)))
      && !existsSync(releasePath(newCandidate)))
  }
  capture('original')
  async function cleanup(label) {
    await recover(published, 'Recovered approved arena release')
    await reject(rejected, '已拒绝该规则集，原因已记录。')
    check(`${label}_repair_allows_cleanup_without_rewriting_decisions`,
      !existsSync(pendingPath(hash(published))) && !existsSync(pendingPath(hash(rejected)))
      && readFileSync(decisionPath(hash(published))).equals(originals.get('published.decision'))
      && readFileSync(decisionPath(hash(rejected))).equals(originals.get('rejected.decision'))
      && readFileSync(releasePath(published)).equals(originals.get('published.json')))
  }
  const archiveFailure = 'Arena review archive could not be read; no decision state is available.'
  let first = true
  for (const [component, path] of [['data', data], ['reviews', join(data, 'arena-reviews')],
    ['pending', dirname(pendingPath(hash(document)))], ['decisions', dirname(decisionPath(hash(document)))]]) {
    for (const kind of ['link', 'dangling', 'file']) {
      if (!first) restoreCleanupImages()
      first = false
      const label = `review_paths_${component}_${kind}`, saved = join(backups, label)
      renameSync(path, saved)
      const missing = join(backups, `${label}-missing`)
      try {
        if (kind === 'file') writeFileSync(path, 'directory location occupied', { flag: 'wx' })
        else symlinkSync(kind === 'link' ? saved : missing, path)
        if (component !== 'decisions') await playerCommand('genesis arena review', 'Arena review queue could not be read; no candidate state is available.')
        if (component !== 'pending') {
          const listed = await consoleCommand('genesis arena decisions', archiveFailure)
          const inspected = await consoleCommand(`genesis arena decision ${hash(document)}`, archiveFailure)
          assert.ok(!listed.includes('records=0') && !inspected.includes('Unknown arena review decision.'))
        }
        const retry = await consoleCommand('genesis design import success', 'Design signing operation failed:')
        const submit = await consoleCommand('genesis design import paths-new', 'Design signing operation failed:')
        const approval = await playerCommand(`genesis arena approve ${hash(fresh)} ${proof(fresh, true)}`,
          '竞技规则集审核未通过：')
        const rejection = await reject(fresh, '竞技规则集审核未完成：')
        const waiting = await recover(document, 'Arena approval recovery failed:')
        const terminal = await recover(published, 'Arena approval recovery failed:')
        const terminalReject = await reject(rejected, '竞技规则集审核未完成：')
        check(`${label}_queries_and_mutations_report_failures`, !retry.includes('已提交') && !submit.includes('已提交')
          && !approval.some(message => message.includes('已审核并发布'))
          && ![...rejection, ...terminalReject].some(message => message.includes('已拒绝该规则集'))
          && ![waiting, terminal].some(text => text.includes('Recovered approved arena release')
            || text.includes('No persisted arena approval exists')))
        const preserved = kind === 'file' ? readFileSync(path, 'utf8') === 'directory location occupied'
          : lstatSync(path).isSymbolicLink()
        check(`${label}_substitution_preserved`, preserved && !existsSync(missing))
        evidence.faults.push({ label, component, kind, substitution_preserved: preserved })
      } finally { unlinkSync(path); renameSync(saved, path) }
      capture(label)
      check(`${label}_all_original_bytes_preserved`, true)
      await cleanup(label)
    }
  }
  for (const [name, candidate] of [['published', published], ['rejected', rejected]]) {
    for (const kind of ['link', 'dangling', 'directory']) {
      restoreCleanupImages()
      const path = pendingPath(hash(candidate)), label = `review_paths_${name}_record_${kind}`
      const saved = join(backups, label), missing = join(backups, `${label}-missing`)
      renameSync(path, saved)
      try {
        if (kind === 'directory') mkdirSync(path)
        else symlinkSync(kind === 'link' ? saved : missing, path)
        if (name === 'published') {
          const response = await recover(candidate, 'Arena approval recovery failed:')
          assert.ok(!response.includes('Recovered approved arena release'))
          await playerCommand(`genesis arena approve ${hash(candidate)} ${proof(candidate, true)}`,
            '竞技规则集审核未通过：')
        } else await reject(candidate, '竞技规则集审核未完成：')
        check(`${label}_retry_rejected_and_record_preserved`, readFileSync(saved).equals(originals.get(`${name}.submission`))
          && (kind === 'directory' ? lstatSync(path).isDirectory() && readdirSync(path).length === 0
            : lstatSync(path).isSymbolicLink()) && !existsSync(missing))
        evidence.faults.push({ label, component: `${name}-record`, kind, substitution_preserved: true })
      } finally {
        if (kind === 'directory') rmdirSync(path); else unlinkSync(path)
        renameSync(saved, path)
      }
      capture(label)
      check(`${label}_all_original_bytes_preserved`, true)
      await cleanup(label)
    }
  }
  await reject(fresh, '已拒绝该规则集，原因已记录。')
  await consoleCommand('genesis design import paths-new', hash(newCandidate))
  await playerCommand(`genesis arena approve ${hash(newCandidate)} ${proof(newCandidate, true)}`, '已审核并发布')
  await recover(published, 'Recovered approved arena release')
  await reject(rejected, '已拒绝该规则集，原因已记录。')
  await playerCommand('genesis arena review', '待审核竞技规则集 | records=3 | page=1/1')
  check('review_paths_repaired_new_decisions_and_terminal_retries_complete',
    !existsSync(pendingPath(hash(fresh))) && !existsSync(releasePath(fresh)) && existsSync(releasePath(newCandidate))
    && !existsSync(pendingPath(hash(newCandidate))) && readdirSync(backups).length === 0)
  const final = join(snapshots, 'final'); mkdirSync(final)
  for (const [name, candidate] of Object.entries(candidates)) {
    copyFileSync(decisionPath(hash(candidate)), join(final, `${name}.decision`))
    if (existsSync(releasePath(candidate))) copyFileSync(releasePath(candidate), join(final, `${name}.json`))
  }
}
