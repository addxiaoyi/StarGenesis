"""Portable independent PDC migration, saved-state and quorum-trace review.

Uses Python binary readers, never the production Java codecs. Shared-host automated
evidence does not establish human, physical power-loss or performance acceptance.
"""
from pathlib import Path
import base64, copy, gzip, json, re, struct, uuid
from review_clones import document, envelope, editor, laboratory
from review_grid import Reader, sha
from review_ecology import ecology

BASE=Path(__file__).resolve().parent

def nbt(data):
    r=Reader(gzip.decompress(data))
    def count():
        value=r.integer();assert 0<=value<=1_048_576;return value
    def payload(kind, depth=0):
        assert depth<64
        if kind in [1,2,3,4,5,6]:return r.number({1:'b',2:'h',3:'i',4:'q',5:'f',6:'d'}[kind])
        if kind==7:return r.take(count())
        if kind==8:return r.text(True)
        if kind==9:
            child=r.number('B');return [payload(child,depth+1) for _ in range(count())]
        if kind==10:
            result={}
            while (child:=r.number('B')):
                name=r.text(True);assert name not in result
                result[name]=payload(child,depth+1)
            return result
        if kind in [11,12]:return [r.number('i' if kind==11 else 'q') for _ in range(count())]
        raise AssertionError(kind)
    assert r.number('B')==10;r.text(True)
    value=payload(10);r.end();return value

def arena(fields,owner):
    r=Reader(fields['arena-editor-checkpoint-v1'])
    assert (r.integer(),r.integer(),r.identity())==(0x53474131,1,owner)
    count=r.integer();assert 0<=count<=32
    saved,draft=document(r.text()),document(r.text())
    preview=document(r.text()) if r.number('?') else None
    history=[document(r.text()) for _ in range(count)];r.end()
    persisted=document(fields['arena-ruleset-saved-v1'])
    for doc in [saved,draft,persisted,*history]:
        assert doc['kind']=='ARENA_RULESET' and doc['metadata']['author']==owner
        assert doc['metadata']['permissions']==dict(publicRead=False,allowClone=False,editors=[])
    assert saved==draft==persisted and not history and preview is None
    return saved

def assembly(fields,owner):
    encoded=fields['blueprint-assembly-checkpoint-v1'];assert sha(encoded[:-32])==encoded[-32:].hex()
    r=Reader(encoded[:-32]);assert (r.integer(),r.integer(),r.identity())==(0x53474131,1,owner)
    doc=document(r.text());placed=r.integer();r.end()
    assert doc['kind']=='BLUEPRINT' and doc['metadata']['author']==owner and 0<=placed<=len(doc['components'])
    return dict(blueprint=doc,placed=placed)

def protocol(fields,owner,domain):
    r=Reader(fields[domain+'-v1']);magic,version,identity=r.integer(),r.integer(),r.identity();assert identity==owner
    if domain=='protocol-chips':
        assert (magic,version)==(0x53475043,1)
        count=r.integer();assert 0<=count<=64
        value=dict(unlocked=[r.text() for _ in range(count)],equipped=r.text());r.end()
        assert value['unlocked']==sorted(set(value['unlocked']))
        return value
    assert (magic,version)==(0x53475049,2)
    assert r.integer()==1
    sequence,sent,expiry=r.long(),r.long(),r.long()
    sender,recipient,design,payload,name,session=r.identity(),r.identity(),r.text(),r.text(),r.text(),r.identity()
    assert 0<=sent<expiry and sequence>=0 and recipient==owner and design=='genesis:protocol'
    assert r.integer()==0;r.end()
    return dict(sender=sender,recipient=recipient,payload=payload,name=name,sequence=sequence,sent=sent,expiry=expiry,session=session)

def review_player(kind, write=True):
    root=BASE/kind;result=json.loads((root/'result.json').read_text())
    assert result['passed'] and result['lifecycle']=='completed' and not result.get('cleanup_error')
    assert len(result['checks'])==59 and all(result['checks'].values())
    owner,peer=result['owners'];legacy={}
    for index,who in enumerate(result['owners']):
        data=(root/'legacy-playerdata'/f'{who}.dat').read_bytes();assert sha(data)==result['legacy_playerdata_sha256'][index]
        legacy[who]=nbt(data)['BukkitValues']
    domains=['laboratory','blueprint','assembly','program','protocol-chips','protocol-inbox','ecology','arena']
    records={};values={};raw={};migration_fields=0
    for name,metadata in result['checkpoints'].items():
        data=(root/'checkpoints'/name).read_bytes();assert sha(data)==metadata['sha256'];raw[name]=data
        actor,domain=metadata['owner'],metadata['domain'];fields=envelope(data,actor,domain)
        records[name]=fields
        if name.startswith('migrated-'):
            for key,value in fields.items():
                assert value==legacy[actor]['stargenesis:'+key],(kind,name,key)
                migration_fields+=1
        if domain=='laboratory':
            tick=0 if actor==peer else 1 if name.startswith('migrated') else 2
            values[name]=laboratory(fields,actor,tick)
        elif domain in ['blueprint','program']:values[name]=editor(fields,actor,domain)
        elif domain=='assembly':values[name]=assembly(fields,actor)
        elif domain=='arena':values[name]=arena(fields,actor)
        elif domain=='ecology':
            value=ecology(fields['ecosystem-checkpoint-v4']);assert value['world_id']=='eco-'+actor.replace('-','')
            assert value['tick']==(1 if name.startswith('migrated') else 2);values[name]=value
        else:values[name]=protocol(fields,actor,domain)
    assert len(raw)==25
    for domain in domains:
        before,after,recovered=[f'{stage}-0-{domain}.state' for stage in ['migrated','committed','recovered']]
        assert raw[before]!=raw[after]==raw[recovered]
        assert sha(raw[before])==result['state'][domain]['migrated_sha256']
        assert sha(raw[after])==result['state'][domain]['committed_sha256']
    for stage,equipped,sequence,count in [('migrated','genesis:protocol',41,0),('committed','',42,1),('recovered','',42,1)]:
        prefix=stage+'-0-'
        assert values[prefix+'protocol-chips.state']==dict(unlocked=['genesis:protocol'],equipped=equipped)
        inbox=values[prefix+'protocol-inbox.state']
        assert (inbox['sender'],inbox['payload'],inbox['name'])==(peer,f'8:sequence=2:{sequence}','SgStatePeer')
        bp=values[prefix+'blueprint.state'];assert bp['saved']==bp['draft']==bp['persisted'] and not bp['history']
        assert len(bp['saved']['components'])==1 and bp['saved']['components'][0]['rotation']==count
        assembled=values[prefix+'assembly.state'];assert assembled['blueprint']==bp['saved'] and assembled['placed']==count
        program=values[prefix+'program.state'];assert len(program['saved']['nodes'])==2
        assert program['saved']==program['draft']==program['persisted'] and not program['history']
    earlier=values['migrated-0-arena.state'];later=values['committed-0-arena.state']
    assert later['durationSteps']==earlier['durationSteps']+100
    a,b=copy.deepcopy(earlier),copy.deepcopy(later)
    for doc in [a,b]:doc.pop('metadata');doc.pop('durationSteps')
    assert a==b
    assert result['views']['committed']==result['views']['recovered']
    lives=result['lifecycles'];assert len(lives)==3 and lives[0]['legacy'] and not lives[1]['legacy'] and not lives[2]['legacy']
    assert lives[0]['exit_code']==lives[2]['exit_code']==0 and lives[1]['signal']=='SIGKILL'
    report=dict(passed=True,checkpoints=len(raw),migrated_fields_compared_to_real_legacy_nbt=migration_fields,
                domain_restart_byte_pairs=len(domains),grid_replays=4,ecology_state_hashes=3,checks=len(result['checks']))
    if write: (root/'independent-review.json').write_text(json.dumps(report,indent=2)+'\n')
    return report,raw,values

def main():
    reports={};all_raw={};all_values={}
    for kind in ['paper','folia']:reports[kind],all_raw[kind],all_values[kind]=review_player(kind)
    matching=[]
    for name,data in all_raw['paper'].items():
        if name.endswith('protocol-inbox.state'):continue # Runtime UUID and sender tick intentionally differ.
        assert data==all_raw['folia'][name],name;matching.append(name)
    summary=dict(passed=True,reviews=reports,matching_checkpoint_pairs=len(matching),
                 limitations=['Independent verification covers the recorded eight personal domains and exact PDC bytes.',
                              'Ecology state hashes/conservation are recomputed, but ecology steps are not independently simulated.',
                              'No human, physical power-loss or performance acceptance.'])
    (BASE/'independent-review.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary,indent=2))

if __name__=='__main__':main()
