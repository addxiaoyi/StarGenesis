import os,shutil
from run import ROOT,WORK,run
env=os.environ.copy();env["JAVA_HOME"]="/usr/lib/jvm/java-21-openjdk-amd64";env["PATH"]=env["JAVA_HOME"]+"/bin:"+env["PATH"]
try:run("baseline-tests",["sh","mvnw","-B","-ntp","-pl","stargenesis-paper","-am","-Dtest=ProtocolLocalDeliveryTest","-Dsurefire.failIfNoSpecifiedTests=false","test"],env,expected_exit=1)
finally:
 report=ROOT/"stargenesis-paper/target/surefire-reports"
 for p in report.glob("*ProtocolLocalDeliveryTest*"):shutil.copyfile(p,WORK/"baseline"/p.name)
