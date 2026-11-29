import hashlib,json,zipfile
from run import ROOT,WORK
sha=lambda b:hashlib.sha256(b).hexdigest()
artifacts={label:sha((WORK/path).read_bytes()) for label,path in [('baseline','baseline.jar'),('java21','java21/plugin.jar'),('java25','java25/plugin.jar')]}
assert artifacts['baseline']==json.loads((WORK/'plan.json').read_text())['baseline_plugin_sha256']
assert sha((ROOT/'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar').read_bytes())==artifacts['java21']
(WORK/'artifacts.json').write_text(json.dumps(artifacts,indent=2)+'\n')
entries={}
for label,path in [('baseline','baseline.jar'),('java21','java21/plugin.jar'),('java25','java25/plugin.jar')]:
 with zipfile.ZipFile(WORK/path) as jar:entries[label]={n:sha(jar.read(n)) for n in sorted(jar.namelist()) if not n.endswith('/')}
old,new=entries['baseline'],entries['java21']
changed=[n for n in old.keys()&new.keys() if old[n]!=new[n]]
added=sorted(new.keys()-old.keys());removed=sorted(old.keys()-new.keys())
expected=['ArenaCommandRelayService','ArenaRelayOutboxService','FactoryCommandRelayService','FactoryRelayOutboxService','ProtocolNetworkService','ProtocolRelayOutboxService']
assert not removed and added==['dev/stargenesis/paper/RelayPacketAuthentication$Format.class','dev/stargenesis/paper/RelayPacketAuthentication.class']
assert all(any(n.startswith('dev/stargenesis/paper/'+c+'.') or n.startswith('dev/stargenesis/paper/'+c+'$') for c in expected) for n in changed),changed
for name in ['ProtocolRelayPacketCodec','ProtocolRelayAcknowledgementCodec','FactoryRelayPacketCodec','ArenaRelayPacketCodec','ProtocolRelaySettings']:
 key='dev/stargenesis/paper/'+name+'.class';assert old[key]==new[key],key
(WORK/'artifact-comparison.json').write_text(json.dumps(dict(artifacts=artifacts,changed=sorted(changed),added=added,removed=removed,entries=entries),indent=2)+'\n')
print(json.dumps(dict(artifacts=artifacts,changed=sorted(changed),added=added),indent=2))
