"""Portable independent receipt reconstruction, content hashes, Ed25519 and bounded-heap evidence review."""
from pathlib import Path
import base64,hashlib,json,re,struct,sys,uuid
from cryptography.hazmat.primitives.serialization import load_der_public_key
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
sys.dont_write_bytecode=True


def sha(value):return hashlib.sha256(value).hexdigest()
def compact(value):return json.dumps(value,ensure_ascii=False,separators=(',',':')).encode()
def canonical(value):return json.dumps(value,ensure_ascii=False,separators=(',',':'),sort_keys=True).encode()


def verify_result(result,document):
    assert set(result)=={'role','subject','publicKeyBase64','keyFingerprint','documentHash','designId','kind','artifactBase64'}
    artifact=base64.b64decode(result['artifactBase64'],validate=True)
    assert 189<=len(artifact)<=262144+512 and artifact[:5]==bytes.fromhex('5347443101')
    author=str(uuid.UUID(bytes=artifact[5:21]));fingerprint=artifact[21:85].decode('ascii')
    length=struct.unpack('>H',artifact[85:87])[0];assert 32<=length<=128
    key=artifact[87:87+length];size=struct.unpack('>I',artifact[87+length:91+length])[0]
    payload=artifact[91+length:-64];signature=artifact[-64:]
    assert 2<=size<=262144 and size==len(payload) and payload==document
    assert sha(key)==fingerprint==result['keyFingerprint']
    assert key==base64.b64decode(result['publicKeyBase64'],validate=True)
    public=load_der_public_key(key);assert isinstance(public,Ed25519PublicKey)
    public.verify(signature,f'StarGenesis/DesignSignature/1\n{author}\n{fingerprint}\n{sha(payload)}'.encode())
    design=json.loads(document);assert document==canonical(design)
    metadata=design['metadata'];declared=metadata['hash']
    without=json.loads(document);del without['metadata']['hash']
    assert sha(canonical(without))==declared==result['documentHash']
    assert result['subject']==author==metadata['author'] and result['role']=='author'
    assert result['designId']==metadata['id']['value'] and result['kind']==design['kind']=='PROGRAM'
    assert len(design['nodes'])==256 and len(design['edges'])==508
    return {'artifact_sha256':sha(artifact),'fingerprint':fingerprint,'document_hash':declared,'signature_verified':True}


def verify_ledger(directory,document,count):
    report=json.loads((directory/'export.json').read_text())
    result=json.loads((directory/'result-template.json').read_text())
    proof=verify_result(result,document)
    previous='0'*64;names=set();total=0;verified=0
    with (directory/'receipts.ndjson').open() as lines:
        for expected,line in enumerate(lines,1):
            row=json.loads(line);payload=row['payload']
            assert set(payload)=={'version','sequence','previous','client','requestId','requestHash','signedAt','configurationSha256'}
            assert payload['version']==1 and payload['sequence']==expected and payload['previous']==previous
            assert payload['client']=='1'*64 and payload['configurationSha256']=='2'*64
            request_id=f'00000000-0000-0000-0000-{expected:012d}'
            assert payload['requestId']==request_id and payload['requestHash']==sha(request_id.encode())
            name=sha((payload['client']+'\n'+request_id).encode())+'.receipt'
            assert name==row['filename'] and name not in names;names.add(name)
            assert isinstance(payload['signedAt'],int) and payload['signedAt']>0
            complete={**payload,'result':result}
            assert sha(canonical(complete))==row['checksum']
            encoded=compact({'payload':complete,'checksum':row['checksum']})
            assert sha(encoded)==row['file_sha256'] and len(encoded)==row['file_bytes']
            assert len(encoded)<376000
            sample=directory/f'sample-{expected}.receipt'
            if sample.exists():assert sample.read_bytes()==encoded
            if expected==1:assert row['file_sha256']==report['first_receipt_sha256']
            previous=row['checksum'];total+=len(encoded);verified+=1
    assert verified==report['records']==count and previous==report['head']
    assert row['file_sha256']==report['last_receipt_sha256']
    assert total==report['receipt_bytes'] and sha(document)==report['document_sha256']
    assert {p.name for p in directory.glob('sample-*.receipt')}=={f'sample-{i}.receipt' for i in [1,count//2,count]}
    return {'count':count,'head':previous,'original_receipt_bytes_reconstructed':total,**proof}


def audit(summary_path):
    assert __debug__,'Run without Python optimization'
    summary_path=Path(summary_path);root=summary_path.with_suffix('');summary=json.loads(summary_path.read_text())
    manifest=json.loads((root/'manifest.json').read_text());assert manifest==summary['files']
    for name,digest in manifest.items():
        path=root/name;assert path.resolve().is_relative_to(root.resolve()) and not path.is_symlink()
        assert sha(path.read_bytes())==digest,name
    assert {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}==set(manifest)|{'manifest.json'}
    document=(root/'large-program.json').read_bytes();assert len(document)==114767
    ledgers={label:verify_ledger(root/('ledger-'+label),document,count) for label,count in [('baseline',512),('full',4096)]}
    profiles={name:json.loads((root/'profiles'/f'{name}.json').read_text())
              for name in ['before-commit','before-reload','after-reload','full-commit','full-reload']}
    for name,row in profiles.items():
        assert row['documentBytes']==len(document) and row['firstAndLastVerified']
        assert row['count']==(4096 if name.startswith('full-') else 512)
        assert row['auditHead']==ledgers['full' if name.startswith('full-') else 'baseline']['head']
        if name.startswith('before-'):assert row['heapUsed']>70*1024*1024 and row['indexedBytes']>70*1024*1024
        else:assert row['heapUsed']<32*1024*1024 and row['indexedBytes']<2*1024*1024
    verification=json.loads((root/'verification.json').read_text())
    assert verification['lifecycle']=='completed' and verification['passed']
    for run in verification['runs']:
        jdk=run['jdk'];log=(root/f'java{jdk}-signing.log').read_text()
        assert run['counts']=={'tests':37,'pass':37,'fail':0,'skipped':0,'cancelled':0} and run['exit_code']==0
        assert sha((root/f'java{jdk}-signing.log').read_bytes())==run['log_sha256']
        assert '# pass 37\n' in log and '# fail 0\n' in log
        assert 'invalidMiddleSignatureRejected":true' in log and '"replayedSequences":[1,2048,4096]' in log
        for fault in ['absent','unreadable','readable-link','dangling-link','directory','checksum','resealed']:
            assert re.search(r'ok \d+ - a '+re.escape(fault)+r' receipt withholds replay',log)
        rows=[json.loads(line[2:]) for line in log.splitlines() if line.startswith('# [{"mode":')]
        assert len(rows)==1
        assert [row['mode'] for row in rows[0]]==['commit','reload']
        assert all(row['count']==512 and row['heapUsed']<32*1024*1024 and row['capacityAndConflictVerified'] for row in rows[0])
    assert {row['jdk'] for row in verification['runs']}=={21,25}
    assert '# pass 49\n' in (root/'reused-node-tests.log').read_text()
    reused=json.loads((root/'java-build-reuse.json').read_text())
    assert reused['unchanged_tracked_module_files']==307 and reused['tests_per_jdk']==740
    for run in verification['runs']:assert run['validator_sha256']==reused['jars'][str(run['jdk'])]
    return {'consistent':True,'manifest_files':len(manifest),'reconstructed_receipts':4608,
            'signature_templates_verified':2,'jdk_signing_checks':[37,37],'new_tests':9,
            'baseline_heap_mib':profiles['before-reload']['heapUsed']/1048576,
            'revised_same_ledger_heap_mib':profiles['after-reload']['heapUsed']/1048576,
            'full_ledger_heap_mib':profiles['full-reload']['heapUsed']/1048576,
            'scope':'Shared-host synthetic signer/ledger checks and process heap observations. '
                    'Full-capacity HTTP tests seed 4095 receipts through the production commit API and replay three over mTLS. '
                    'No production organization identity, human custody, machine power-loss or Minecraft performance acceptance.'}


if __name__=='__main__':print(json.dumps(audit(sys.argv[1]),indent=2))
