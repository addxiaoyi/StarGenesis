from pathlib import Path
import datetime,hashlib,json,shutil,subprocess
import cryptography
root=Path('/home/add/stargenesis');work=root/'.work/signer-audit-memory-20261125'
out=root/'docs/evidence/p10/signer-audit-memory-20261125'
assert not out.exists() and not out.with_suffix('.json').exists()
sha=lambda p:hashlib.sha256(Path(p).read_bytes()).hexdigest()
verification=json.loads((work/'verification.json').read_text())
assert verification['passed'] and verification['lifecycle']=='completed'
pids=[verification['worker_pid']]+[row['worker_pid'] for row in verification['runs']]
assert all(not Path('/proc',str(pid)).exists() for pid in pids)
assert not list(Path('/tmp').glob('sg-organization-signing-*'))
for source,digest in verification['source_sha256'].items():assert sha(root/source)==digest
head=subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip()
profiles={name:json.loads((work/path).read_text()) for name,path in {
 'before-commit':'before-commit.json','before-reload':'before-reload.json','after-reload':'after-reload.json',
 'full-commit':'full/commit.json','full-reload':'full/reload.json'}.items()}
summary={'phase':'P10 bounded retained signing audit memory with verified persisted retries',
 'created_at':datetime.datetime.now(datetime.timezone.utc).isoformat(),'base_commit':'f1dda50',
 'implementation_commit':head,'new_tests':9,'signer_tests_per_jdk':27,'signing_and_interop_per_jdk':37,
 'source_sha256':verification['source_sha256'],'profiles':profiles,'owned_coordinator_and_workers_exited':pids,
 'java_build_reused':json.loads((work/'java-build-reuse.json').read_text()),
 'independent_ledgers':json.loads((work/'independent-ledgers.json').read_text()),
 'cryptography_version':cryptography.__version__,
 'scope':[
  'A 114767-byte canonical PROGRAM with 256 nodes/508 edges is sealed by the packaged Java 21 validator. '
  'Five hundred twelve old production ledger commits/reloads retain full Base64 results; measured post-GC '
  'heap is 80.636/79.597 MiB. The same immutable ledger with the revised index reloads in about 5.354 MiB '
  'with identical head and earliest/latest results. These are observations, not a general peak-memory bound.',
  'Reload validates one complete receipt at a time, retains only identity/sequence/previous/request/checksum '
  'metadata and publishes the completed index atomically. Commit retains the same compact index. Retry '
  'rereads and validates the persisted receipt and compares the checksum to the indexed value before '
  'returning any original result. File format, hash chain, capacity and conflict semantics are unchanged.',
  'Seven actual mTLS fault cases cover absent/unreadable/linked/dangling/directory/checksum-invalid '
  'and validly rechecksummed but changed records. Each withholds the result, retains the original index '
  'and recovers exactly after the original file is restored.',
  'Two additional regressions cover 512 independent large result objects under a 64 MiB old-space limit, '
  'and a full 4096-receipt ledger with actual mTLS replay of sequence 1/2048/4096 after service restart. '
  'The full HTTP test obtains one real signed result and seeds 4095 valid receipts using the production '
  'commit API; it is not 4096 HTTP requests or an operational throughput benchmark.',
  'Each JDK completes 27 signer tests plus 10 interop tests. Full-capacity anchored offline audits run '
  'under 64 MiB old-space and reject a damaged middle signature even after its outer checksum is updated. '
  'The unchanged 49 Node checks reuse verified source/log hashes; 307 unchanged module files and exact '
  'JAR hashes support reuse of the prior 740 tests per JDK. No Maven or Minecraft suite is claimed rerun.',
  'A separate 4096-record commit/reload probe completes with 64 MiB old-space, about 7.161/6.042 MiB '
  'post-GC heap and a 1338286-byte serialized index. Its peak RSS remains separately recorded; V8 '
  'old-space and post-GC heap are not process RSS limits.',
  'Independent Python reconstructs all 4608 original diagnostic receipt byte sequences from unique '
  'metadata plus each ledger shared signed result, matches every original file hash and byte count, '
  'verifies both complete chains and Ed25519 artifacts and recomputes the design content hash. '
  'First/middle/last raw receipt samples are retained. No private keys are archived.',
  'Shared host and synthetic credentials; no real organization identity/custody, human, physical '
  'power-loss, sustained signer throughput, Minecraft/P11 performance or live deployment acceptance. '
  'Regression coordinators/workers exit and temporary TLS credentials are removed. Real settlement stays disabled.'
 ]}
copies=[]
def copy(source,target):
 source=Path(source);assert source.is_file() and not source.is_symlink(),source
 copies.append((source,out/target,sha(source)))
for source,target in [('large-program.json','large-program.json'),('probe.mjs','probe.mjs'),
 ('source-freeze.json','source-freeze.json'),('verification.json','verification.json'),
 ('targeted-test.log','targeted-test.log'),('capacity-targeted-test.log','capacity-targeted-test.log'),
 ('java21-signing.log','java21-signing.log'),('java25-signing.log','java25-signing.log'),
 ('independent-ledgers.json','independent-ledgers.json'),('node-reuse.json','node-reuse.json'),
 ('java-build-reuse.json','java-build-reuse.json'),('boundaries.log','boundaries.log')]:copy(work/source,target)
for name,path in {'before-commit':'before-commit.json','before-reload':'before-reload.json',
 'after-reload':'after-reload.json','full-commit':'full/commit.json','full-reload':'full/reload.json'}.items():
 copy(work/path,'profiles/'+name+'.json')
for label in ['baseline','full']:
 for path in (work/('export-'+label)).iterdir():copy(path,'ledger-'+label+'/'+path.name)
for path in (work/'before-source').iterdir():
 assert subprocess.check_output(['git','show','f1dda50:scripts/'+path.name],cwd=root)==path.read_bytes()
 copy(path,'before-source/'+path.name)
for source,digest in verification['source_sha256'].items():
 assert subprocess.check_output(['git','show',head+':'+source],cwd=root)==(root/source).read_bytes()
 copy(root/source,'source/'+source)
for name in ['verify_signer_audit_memory_20261125.py','export_signer_audit_memory_20261125.py',
             'archive_signer_audit_memory_20261125.py']:
 copy(root/'.work'/name,name)
copy(root/'.work/audit_signer_memory_20261125.py','portable-auditor.py')
reuse=json.loads((work/'node-reuse.json').read_text());copy(root/reuse['reused_log'],'reused-node-tests.log')
copy(root/'docs/evidence/p7/review-storage-paths-20261125/java21.json','reused-java21-build.json')
copy(root/'docs/evidence/p7/review-storage-paths-20261125/java25.json','reused-java25-build.json')
assert len({dest for _,dest,_ in copies})==len(copies)
for source,dest,digest in copies:
 assert sha(source)==digest;dest.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(source,dest)
summary['files']={str(path.relative_to(out)):sha(path) for path in sorted(out.rglob('*')) if path.is_file()}
(out/'manifest.json').write_text(json.dumps(summary['files'],indent=2)+'\n')
out.with_suffix('.json').write_text(json.dumps(summary,indent=2)+'\n')
print(json.dumps({'summary':str(out.with_suffix('.json')),'manifest_files':len(summary['files'])}))
