"""Export reproducible receipt bytes without duplicating the shared signed artifact thousands of times."""
from pathlib import Path
import hashlib,json
root=Path('/home/add/stargenesis/.work/signer-audit-memory-20261125')
sha=lambda b:hashlib.sha256(b).hexdigest()
for label,source,count in [('baseline',root/'audit',512),('full',root/'full/audit',4096)]:
 out=root/('export-'+label);assert not out.exists()
 entries=[];template=None
 for path in source.glob('*.receipt'):
  encoded=path.read_bytes();envelope=json.loads(encoded);payload=envelope['payload']
  result=payload.pop('result')
  if template is None:template=result
  assert result==template
  entries.append({'filename':path.name,'payload':payload,'checksum':envelope['checksum'],
                  'file_sha256':sha(encoded),'file_bytes':len(encoded)})
 assert len(entries)==count
 entries.sort(key=lambda row:row['payload']['sequence'])
 out.mkdir()
 (out/'result-template.json').write_text(json.dumps(template,separators=(',',':'))+'\n')
 (out/'receipts.ndjson').write_text(''.join(json.dumps(row,separators=(',',':'))+'\n' for row in entries))
 for position in [0,count//2-1,count-1]:
  row=entries[position]
  (out/f'sample-{row["payload"]["sequence"]}.receipt').write_bytes((source/row['filename']).read_bytes())
 report={'records':count,'receipt_bytes':sum(row['file_bytes'] for row in entries),
         'first_receipt_sha256':entries[0]['file_sha256'],'last_receipt_sha256':entries[-1]['file_sha256'],
         'head':entries[-1]['checksum'],'document_sha256':sha((root/'large-program.json').read_bytes()),
         'scope':'Each original receipt was read and its shared result matched byte-for-byte as parsed JSON. '
                 'The independent auditor reconstructs exact original JSON bytes, checks all file hashes, '
                 'the complete chain and the shared Ed25519 artifact; first/middle/last raw samples are retained.'}
 (out/'export.json').write_text(json.dumps(report,indent=2)+'\n')
 print(json.dumps({'ledger':label,**report}))
