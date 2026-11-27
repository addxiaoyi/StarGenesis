"""Independently decode native design records, verify signatures and audit commit/recovery syscall ordering."""
import argparse
import base64
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import sys
import uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
sys.dont_write_bytecode = True


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec); spec.loader.exec_module(loaded)
    return loaded


def review(root, source):
    root, source = Path(root), Path(source)
    scripts = source / 'scripts'
    trace = module('design_trace_parser', scripts / 'factory_storage_durability_faults.py')
    crypto = module('design_crypto_decoder', Path(__file__).parent / 'review_runtime.py')
    raw = json.loads((root / 'result.json').read_text())
    assert raw['passed'] and not raw.get('error') and len(raw['cases']) == 26
    for field, path in [('script_sha256', scripts / 'design_storage_durability_faults.py'),
                        ('fixture_sha256', scripts / 'fixtures/DesignStorageDurabilityProbe.java'),
                        ('trace_parser_sha256', scripts / 'factory_storage_durability_faults.py')]:
        assert raw[field] == hashlib.sha256(path.read_bytes()).hexdigest()
    expected = {'submit': ['submission'], 'approve': ['decision', 'release', 'cleanup'],
                'reject': ['decision', 'cleanup'], 'publish': ['release'], 'archive': ['archive'], 'read': []}
    names = {op + '-normal' for op in expected}
    names |= {op + '-' + stage + '-' + fault for op, stages in expected.items() for stage in stages for fault in ['syscall', 'directory']}
    names |= {'approve-decision-' + fault for fault in ['precommit', 'file', 'unsupported']}
    names.add('read-read-recovery')
    assert {case['name'] for case in raw['cases']} == names
    commands = {command['stdout']: command for command in raw['commands']}
    assert len(commands) == len(raw['commands']) == 82 and all(c['returncode'] == 0 for c in commands.values())
    author, reviewer, fresh_author = (str(uuid.UUID(int=n)) for n in [81, 82, 83])
    key = bytes.fromhex('302a300506032b6570032100d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a')
    examples = source / 'stargenesis-design/src/main/resources/examples'
    starter = json.loads((examples / 'arena_ruleset-v2.json').read_text())
    assert crypto.content_hash(starter) == starter['metadata']['hash']

    def candidate(identity):
        doc = json.loads(json.dumps(starter))
        old = starter['metadata']
        doc['metadata'] = {'author': identity, 'dependencies': [{'id': old['id'], 'version': old['version'], 'hash': old['hash']}],
                           'id': {'value': 'genesis:arena/player/' + identity.replace('-', '')}, 'schemaVersion': 2,
                           'source': 'genesis:arena-editor', 'version': '1.0.0', 'hash': '',
                           'permissions': {'allowClone': False, 'editors': [], 'publicRead': False}}
        doc['metadata']['hash'] = crypto.content_hash(doc)
        return doc

    selected, fresh = candidate(author), candidate(fresh_author)
    blueprint, program = [json.loads((examples / (name + '.json')).read_text()) for name in ['blueprint', 'program']]
    documents = {doc['metadata']['hash']: doc for doc in [starter, selected, fresh, blueprint, program]}
    for doc in documents.values(): assert crypto.content_hash(doc) == doc['metadata']['hash']

    def decode(directory, operation, stage):
        complete = stage == 'complete'; applied = stage.endswith(':applied'); boundary = stage.split(':')[0]
        decided = operation in ['approve', 'reject'] and (complete or boundary in ['release', 'cleanup'] or boundary == 'decision' and applied)
        published = operation == 'approve' and (complete or boundary == 'cleanup' or boundary == 'release' and applied)
        pending = operation not in ['approve', 'reject'] or not (complete or boundary == 'cleanup' and applied)
        new_pending = operation == 'submit' and (complete or applied)
        new_published = operation == 'publish' and (complete or applied)
        new_archive = operation == 'archive' and (complete or applied)
        wanted_pending = ({selected['metadata']['hash']} if pending else set()) | ({fresh['metadata']['hash']} if new_pending else set())
        wanted_releases = {starter['metadata']['hash']} | ({selected['metadata']['hash']} if published else set()) | ({fresh['metadata']['hash']} if new_published else set())
        wanted_artifacts = {blueprint['metadata']['hash']} | ({program['metadata']['hash']} if new_archive else set())
        seen_pending, seen_releases, seen_artifacts, seen_decisions = set(), set(), set(), set()
        records = signatures = pins = 0
        paths = [p for p in directory.rglob('*') if p.is_file()]
        for path in paths:
            relative = str(path.relative_to(directory)); suffix = path.suffix
            if suffix == '.key':
                assert relative == 'arena-review-trust/' + reviewer + '.key'
                crypto.key_record(path, reviewer, key, 0x53475254); pins += 1
            elif suffix == '.json':
                doc = json.loads(path.read_text()); meta = doc['metadata']; digest = meta['hash']
                assert doc == documents[digest] and crypto.content_hash(doc) == digest
                assert relative == 'published-designs/' + crypto.sha(meta['id']['value'].encode()) + '/' + meta['version'] + '-' + digest + '.json'
                seen_releases.add(digest)
            elif suffix == '.submission':
                _, r = crypto.checked(path); assert r.integer() == 0x53475231 and r.integer() == 3
                submitter = r.identity(); assert r.text() == '' and r.long() > 0
                doc = json.loads(r.take(r.integer())); r.end(); meta = doc['metadata']; digest = meta['hash']
                assert doc == documents[digest] and submitter == meta['author']
                assert relative == 'arena-reviews/pending/' + digest + '.submission'
                seen_pending.add(digest)
            elif suffix == '.decision':
                _, r = crypto.checked(path); assert r.integer() == 0x53475231 and r.integer() == 3
                digest = r.take(32).hex(); assert digest == selected['metadata']['hash']
                approved = r.take(1); assert approved == (b'\x01' if operation == 'approve' else b'\x00')
                assert r.identity() == author and r.identity() == reviewer and r.long() > 0
                reason = r.text(); assert reason == ('' if operation == 'approve' else 'Revise')
                assert r.text() == '' and r.text() == crypto.sha(key) and r.take(r.short()) == key
                signature = r.take(r.short()); r.end(); assert len(signature) == 64
                outcome = 'APPROVE' if operation == 'approve' else 'REJECT'
                encoded_reason = base64.b64encode(reason.encode()).decode()
                load_der_public_key(key).verify(signature, f'StarGenesis/ArenaReviewDecision/1\n{digest}\n{reviewer}\n{outcome}\n{encoded_reason}'.encode())
                assert relative == 'arena-reviews/decisions/' + digest + '.decision'
                seen_decisions.add(digest); signatures += 1
            elif suffix == '.sgdesign':
                r = crypto.Reader(path.read_bytes()); assert r.integer() == 0x53474431 and r.take(1) == b'\x01'
                identity = r.identity(); assert r.take(64).decode() == crypto.sha(key) and r.take(r.short()) == key
                payload = r.take(r.integer()); doc = json.loads(payload); digest = doc['metadata']['hash']
                assert doc == documents[digest]
                crypto.artifact(path, doc, identity, key)
                assert relative == 'design-library/' + crypto.sha(path.read_bytes()) + '.sgdesign'
                seen_artifacts.add(digest); signatures += 1
            else: raise AssertionError(relative)
            records += 1
        assert pins == 1 and seen_pending == wanted_pending and seen_releases == wanted_releases and seen_artifacts == wanted_artifacts
        assert seen_decisions == ({selected['metadata']['hash']} if decided else set())
        return records, signatures

    def contents(path): return {str(p.relative_to(path)): p.read_bytes() for p in path.rglob('*') if p.is_file()}
    def mutations(calls, data):
        return [(i, c) for i, c in enumerate(calls) if c['syscall'] in ['rename', 'unlink']
                and Path(c['paths'][-1]).is_relative_to(data) and not c['paths'][-1].endswith('.tmp')]
    def boundary(call):
        return 'cleanup' if call['syscall'] == 'unlink' else {'.submission': 'submission', '.decision': 'decision', '.json': 'release', '.sgdesign': 'archive'}[Path(call['paths'][-1]).suffix]
    record_count = signature_count = 0
    for case in raw['cases']:
        name, operation = case['name'], case['operation']; assert case['passed']
        normal = name.endswith('-normal'); fault = case.get('fault'); selected_stage = case.get('boundary')
        expected_stage = 'complete' if normal or fault in ['precommit', 'file', 'unsupported', 'recovery'] else selected_stage + (':applied' if fault == 'directory' else ':absent')
        assert case['stage'] == expected_stage
        for stage in ['visible', 'recovered']:
            path = root / name / stage
            value = contents(path)
            assert {k: crypto.sha(v) for k, v in value.items()} == case[stage]
            records, signatures = decode(path, operation, expected_stage if stage == 'visible' else 'complete')
            record_count += records; signature_count += signatures
        visible = contents(root / name / 'visible'); recovered = contents(root / name / 'recovered')
        for relative, value in visible.items():
            if not relative.endswith('.submission'): assert recovered[relative] == value
        command = commands[name + '.stdout']['command']; data = Path(command[-2])
        actual = trace.events(root / (name + '.strace'))
        failed = [(i, c) for i, c in enumerate(actual) if '(INJECTED)' in c['status']]
        if normal:
            assert not failed and [boundary(c) for _, c in mutations(actual, data)] == expected[operation]
            assert visible == recovered
        else:
            assert len(failed) == 1 and failed[0][1] == case['injected']
            index, injected = failed[0]
            ref = trace.events(root / (operation + '-normal.strace'))
            ref_data = Path(commands[operation + '-normal.stdout']['command'][-2])
            if operation == 'read': target = next(c for c in ref if c['syscall'] == 'fsync')
            else:
                offset, = [i for i, c in mutations(ref, ref_data) if boundary(c) == selected_stage]
                target = ref[offset + {'syscall': 0, 'directory': 1, 'precommit': -2, 'file': -1, 'unsupported': 0}[fault]]
            assert injected['syscall'] == target['syscall'] and injected['ordinal'] == target['ordinal']
            assert 'inject=' + case['injection'] in command and ('EXDEV' if fault == 'unsupported' else 'EIO') in injected['status']
            relative = Path(os.path.relpath(target['paths'][-1], ref_data))
            if fault == 'file': assert Path(injected['paths'][0]).parent == data / relative.parent and injected['paths'][0].endswith('.tmp')
            else: assert Path(injected['paths'][-1]) == (data / relative).resolve()
            if fault in ['syscall', 'directory']: assert not mutations(actual[index + 1:], data)
        for index, commit in mutations(actual, data):
            if commit['status'] != '0': continue
            if commit['syscall'] == 'rename':
                assert actual[index - 1]['syscall'] == 'fsync' and actual[index - 1]['status'] == '0'
                assert actual[index - 1]['paths'] == [commit['paths'][0]]
            after = actual[index + 1]
            assert after['syscall'] == 'fsync' and after['paths'] == [str(Path(commit['paths'][-1]).parent)]
        inspection = trace.events(root / (name + '-inspect.strace'))
        assert not mutations(inspection, data) and not any('(INJECTED)' in c['status'] for c in inspection)
        expected_directories = {str(data.parent), str(data), str(data / 'arena-reviews'), str(data / 'arena-reviews/pending'), str(data / 'published-designs'), str(data / 'design-library')}
        synced = {c['paths'][0] for c in inspection if c['syscall'] == 'fsync' and c['status'] == '0'}
        assert expected_directories <= synced
        assert (root / (name + '-inspect.stdout')).read_text().strip() == 'PASS inspect ' + operation
        assert (root / (name + '-recover.stdout')).read_text().strip() == 'PASS recover ' + operation
    return {'passed': True, 'cases': len(raw['cases']), 'decoded_records': record_count,
            'verified_signatures': signature_count, 'read_only_inspections': len(raw['cases']),
            'completed_recoveries': len(raw['cases']), 'immutable_proofs_and_causal_commits_verified': True}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path); parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True); args = parser.parse_args()
    value = review(args.directory, args.source)
    args.output.write_text(json.dumps(value, indent=2) + '\n'); print(json.dumps(value))
