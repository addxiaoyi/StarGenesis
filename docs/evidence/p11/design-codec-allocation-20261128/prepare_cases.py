import copy,hashlib,json,random,shutil
from pathlib import Path
WORK=Path(__file__).resolve().parent
root=WORK.parents[1];inputs=WORK/'inputs'; cases=[]
def text(node,ascii=False):return json.dumps(node,ensure_ascii=ascii,separators=(',',':'))
def canonical(node):
    if isinstance(node,dict):return {k:sorted(x if isinstance(x,str) else '' for x in node[k]) if k=='editors' and isinstance(node[k],list) else canonical(node[k]) for k in sorted(node)}
    if isinstance(node,list):return [canonical(x) for x in node]
    return node
def seal(node):
    node=copy.deepcopy(node);node['metadata'].pop('hash',None)
    node['metadata']['hash']=hashlib.sha256(text(canonical(node)).encode()).hexdigest();return node
def add(name,method,accepted,content=None,file=None):
    if content is not None:
        file=name+'.json'
        with (inputs/file).open('x') as f:f.write(content)
    cases.append(dict(name=name,method=method,accepted=accepted,file=file))

generated=sorted(inputs.glob('*.json'))
origins={}
for name in ['near-limit','at-limit','overflow-1','overflow-32','overflow-64']:
    source=root/'.work/program-boundaries-20261128/fixtures'/(name+'.json')
    assert not (inputs/source.name).exists();shutil.copyfile(source,inputs/source.name)
    origins[source.name]={'path':str(source.relative_to(root)),'sha256':hashlib.sha256(source.read_bytes()).hexdigest()}
for path in generated+[inputs/'near-limit.json',inputs/'at-limit.json']:
    name=path.stem;node=json.loads(path.read_text())
    add(name+'-load','load',True,file=path.name)
    add(name+'-edit','edit',True,file=path.name)
    add(name+'-unauthorized','unauthorized',False,file=path.name)
    unsigned=copy.deepcopy(node);unsigned['metadata']['hash']=''
    add(name+'-seal','seal',True,text(unsigned))
    add(name+'-signed-seal','seal',False,file=path.name)
    # Equivalent wire permutations preserve ordered arrays and only reorder the editor set.
    for seed in [17,91]:
        rng=random.Random(seed)
        def shuffle(value):
            if isinstance(value,dict):
                keys=list(value);rng.shuffle(keys);return {k:shuffle(value[k]) for k in keys}
            if isinstance(value,list):return [shuffle(x) for x in value]
            return value
        permuted=shuffle(node);permuted['metadata']['permissions']['editors'].reverse()
        # A fully escaped boundary input may legitimately exceed the wire budget.
        encoded=text(permuted,ascii=(seed==91))
        add(name+'-permutation-'+str(seed),'load',len(encoded.encode())<=262144,encoded)
    tampered=copy.deepcopy(node);tampered['metadata']['source']='tampered'
    add(name+'-tampered','load',False,text(tampered))
for name in ['overflow-1','overflow-32','overflow-64']:add(name+'-seal','seal',False,file=name+'.json')
add('stale-program-write','stale',False,file='program.json')

base=json.loads((inputs/'program-64.json').read_text())
def invalid(name,mutate):
    node=copy.deepcopy(base);mutate(node)
    # Correct independently calculated hash reaches decoder rejection, not just hash mismatch.
    add(name+'-load','load',False,text(seal(node)))
    node['metadata']['hash']='';add(name+'-seal','seal',False,text(node))
invalid('root-unknown',lambda n:n.update(executeCommand='op'))
invalid('metadata-unknown',lambda n:n['metadata'].update(extra=1))
invalid('nested-unknown',lambda n:n['nodes'][0].update(extra=[]))
invalid('nested-parameter-hash',lambda n:n['nodes'][0]['parameters'].update(hash='value'))
invalid('parameter-number',lambda n:n['nodes'][0]['parameters'].update(value=1))
invalid('enum-number',lambda n:n['nodes'][0].update(operation=1))
invalid('editor-duplicate',lambda n:n['metadata']['permissions']['editors'].append(n['metadata']['permissions']['editors'][0]))
invalid('editor-uppercase',lambda n:n['metadata']['permissions']['editors'].append('00000000-0000-0000-0000-0000000000AA'))
invalid('editor-short',lambda n:n['metadata']['permissions']['editors'].append('1-1-1-1-1'))
invalid('editor-object',lambda n:n['metadata']['permissions']['editors'].append({}))
invalid('author-short',lambda n:n['metadata'].update(author='1-1-1-1-1'))
invalid('author-uppercase',lambda n:n['metadata'].update(author='00000000-0000-0000-0000-0000000000AA'))
invalid('permissions-string',lambda n:n['metadata']['permissions'].update(publicRead='true'))
invalid('primitive-null',lambda n:n.update(maxInstructionsPerStep=None))
invalid('primitive-float',lambda n:n.update(maxInstructionsPerStep=64.5))
invalid('primitive-string',lambda n:n.update(maxInstructionsPerStep='64'))
invalid('primitive-missing',lambda n:n.pop('maxInstructionsPerStep'))
invalid('schema-overflow',lambda n:n['metadata'].update(schemaVersion=4294967297))
invalid('schema-unsupported',lambda n:n['metadata'].update(schemaVersion=2))
invalid('kind-wrong',lambda n:n.update(kind='COMMAND'))
invalid('kind-missing',lambda n:n.pop('kind'))
invalid('kind-number',lambda n:n.update(kind=0))
invalid('node-overbound',lambda n:n['nodes'].extend(n['nodes']*4))
invalid('node-empty',lambda n:n.update(nodes=[]))

for name,content in [('empty',''),('null','null'),('array','[]'),('trailing','{}{}'),
    ('duplicate','{"kind":"PROGRAM","kind":"BLUEPRINT"}'),('deep','['*40+'0'+']'*40),
    ('input-overbudget',' '*262145),('multibyte-overbudget','"'+'界'*100000+'"')]:
    add(name,'load',False,content)
for name,value in [('surrogate-high','bad-\ud800'),('surrogate-low','bad-\udc00')]:
    node=copy.deepcopy(base);node['metadata']['hash']='';node['metadata']['source']=value
    add(name,'seal',False,text(node,ascii=True))
for name,value in [('hash-missing',None),('hash-invalid','Z'*64),('hash-empty',''),('hash-number',1)]:
    node=copy.deepcopy(base)
    if value is None:node['metadata'].pop('hash')
    else:node['metadata']['hash']=value
    add(name,'load',False,text(node))
source=root/'stargenesis-design/src/main/resources/examples/legacy-blueprint-v0.json'
add('legacy-migration','migrate-v0',True,source.read_text())
add('arena-migration','migrate-arena',True,file='arena_ruleset.json')
add('legacy-migration-tampered','migrate-v0',False,source.read_text().replace('genesis:core','genesis:fake'))
add('arena-migration-tampered','migrate-arena',False,file='arena_ruleset-tampered.json')
(inputs/'cases.json').write_text(json.dumps(cases,indent=2)+'\n')
(WORK/'input-origins.json').write_text(json.dumps(origins,indent=2)+'\n')
(WORK/'input-hashes.json').write_text(json.dumps({p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(inputs.iterdir())},indent=2)+'\n')
print(len(cases),'cases;',len(list(inputs.iterdir())),'input files')
