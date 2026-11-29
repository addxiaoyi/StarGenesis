import os,shutil
from run import ROOT,WORK,run
env=os.environ.copy();env["JAVA_HOME"]="/usr/lib/jvm/java-21-openjdk-amd64";env["PATH"]=env["JAVA_HOME"]+"/bin:"+env["PATH"]
try:run("focused-corrected-tests",["sh","mvnw","-B","-ntp","-pl","stargenesis-paper","-am","-Dtest=ProtocolLocalDeliveryTest,ProtocolPlayerStoreTest,PlayerStorageWorkerTest","-Dsurefire.failIfNoSpecifiedTests=false","test"],env)
finally:
 dest=WORK/"focused-corrected";dest.mkdir()
 for name in ["ProtocolLocalDeliveryTest","ProtocolPlayerStoreTest","PlayerStorageWorkerTest"]:
  for p in (ROOT/"stargenesis-paper/target/surefire-reports").glob("*"+name+"*"):shutil.copyfile(p,dest/p.name)
