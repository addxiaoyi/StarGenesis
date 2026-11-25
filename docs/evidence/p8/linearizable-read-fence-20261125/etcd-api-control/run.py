from pathlib import Path
import importlib.util,json,time,os,base64
root=Path('/home/add/stargenesis');directory=root/'.work/arena-fence-quorum-diagnostic-20261125'
spec=importlib.util.spec_from_file_location('harness',root/'.work/arena-bootstrap-diagnostic-20261125/traced_harness.py');h=importlib.util.module_from_spec(spec);spec.loader.exec_module(h)
directory.mkdir(); cluster=None
result={'worker_pid':os.getpid(),'started_at':time.time(),'observations':[]}
try:
 cluster=h.Cluster(root/'.work/etcd-3.7.4/etcd',directory/'etcd',True);result['metadata']=cluster.metadata()
 key='/stargenesis/arena/quorum_probe/owner';value='hub_a\nprobe';body={'key':h.encoded(key),'value':h.encoded(value)}
 cluster.call('kv/put',body)
 for member in cluster.members:
  h.request(cluster.scheme+'://127.0.0.1:'+str(member['client_port']),'kv/range',{'key':h.encoded(key)},context=cluster.tls_context)
 cluster.control({'action':'lose-quorum'})
 endpoint=cluster.scheme+'://127.0.0.1:'+str(cluster.members[2]['client_port'])
 compare={'key':h.encoded(key),'target':'VALUE','result':'EQUAL','value':h.encoded(value)}
 for label,ops in [('empty-success',[]),('linearizable-range',[{'request_range':{'key':h.encoded(key)}}])]:
  start=time.monotonic();row={'label':label}
  try:row['response']=h.request(endpoint,'kv/txn',{'compare':[compare],'success':ops,'failure':[]},timeout=3,context=cluster.tls_context)
  except Exception as error:row['error']=repr(error)
  row['elapsed_seconds']=time.monotonic()-start;result['observations'].append(row)
except BaseException as error:result['error']=repr(error)
finally:
 if cluster: result['cleanup']=cluster.close()
 result['finished_at']=time.time();(directory/'result.json').write_text(json.dumps(result,indent=2)+'\n')
print(json.dumps(result['observations']))
