from pathlib import Path
import importlib.util,subprocess,xml.etree.ElementTree as ET,os,json,time,hashlib
root=Path('/home/add/stargenesis'); directory=Path(__file__).parent
spec=importlib.util.spec_from_file_location('traced_harness',directory/'traced_harness.py'); harness=importlib.util.module_from_spec(spec);spec.loader.exec_module(harness)
plugin=root/'.work/relay-submissions-java21.jar'; expected='b68dbafda2713ef0f7c45921a4d56cd35fffca91282d554c9ef09adc61a94539'
assert harness.sha(plugin)==expected
result={'started_at':time.time(),'worker_pid':os.getpid(),'plugin_sha256':expected,'scope':'64 separate network namespaces through exact production ArenaClusterStore, shared local mTLS three-member etcd; single owner candidate, no Minecraft or input submission.'}
cluster=None
try:
 report=next(root.glob('stargenesis-paper/target/surefire-reports/TEST-*.xml'))
 props={p.attrib['name']:p.attrib['value'] for p in ET.parse(report).findall('.//property')}
 dependencies=[p for p in props['java.class.path'].split(os.pathsep) if p.endswith('.jar')]
 classes=directory/'classes';classes.mkdir()
 cp=os.pathsep.join([str(plugin),str(classes),*dependencies]);java='/usr/lib/jvm/java-21-openjdk-amd64/bin/java'
 subprocess.run([java+'c','-proc:none','-cp',cp,'-d',str(classes),str(directory/'ArenaBootstrapProbe.java')],check=True)
 cluster=harness.Cluster(root/'.work/etcd-3.7.4/etcd',directory/'etcd',True);result['cluster']=cluster.metadata()
 with (directory/'probe.log').open('x') as log:
  probe=subprocess.Popen([java,'-Xmx128m','-XX:ActiveProcessorCount=2','-cp',cp,'dev.stargenesis.paper.ArenaBootstrapProbe',cluster.cluster_id,cluster.proxies['hub_a'].endpoint,str(cluster.tls_directory)],stdout=log,stderr=subprocess.STDOUT)
  result['probe_pid']=probe.pid;result['exit_code']=probe.wait(timeout=120)
except BaseException as failure:result['error']=repr(failure)
finally:
 if cluster:result['cleanup']=cluster.close()
 result['finished_at']=time.time();(directory/'result.json').write_text(json.dumps(result,indent=2)+'\n')
print(json.dumps(result))
