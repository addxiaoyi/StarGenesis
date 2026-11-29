import os,shutil
from run import ROOT,WORK,run
env=os.environ.copy();env["JAVA_HOME"]="/usr/lib/jvm/java-21-openjdk-amd64";env["PATH"]=env["JAVA_HOME"]+"/bin:"+env["PATH"]
try:run("focused-tests",["sh","mvnw","-B","-ntp","-pl","stargenesis-paper","-am","-Dtest=ProtocolDeliveryTrackerTest,ProtocolLocalDeliveryTest,ProtocolPlayerStoreTest,PlayerStorageWorkerTest,ProtocolMailboxLifecycleTest","-Dsurefire.failIfNoSpecifiedTests=false","test"],env)
finally:
 dest=WORK/"focused";dest.mkdir()
 for p in ROOT.glob("stargenesis-*/target/surefire-reports/TEST-*.xml"):
  if any(name in p.name for name in ["ProtocolDeliveryTrackerTest","ProtocolLocalDeliveryTest","ProtocolPlayerStoreTest","PlayerStorageWorkerTest","ProtocolMailboxLifecycleTest"]):shutil.copyfile(p,dest/p.name)
