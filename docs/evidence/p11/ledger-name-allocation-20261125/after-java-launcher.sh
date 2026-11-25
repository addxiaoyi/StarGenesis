#!/bin/sh
case "$1" in -version|--version) exec /usr/lib/jvm/java-21-openjdk-amd64/bin/java "$@" ;; esac
exec /usr/lib/jvm/java-21-openjdk-amd64/bin/java -XX:StartFlightRecording=filename=/home/add/stargenesis/.work/p11-allocation-paper-after-20261125.jfr,settings=/home/add/stargenesis/.work/p11-allocation-paper-after-20261125.jfc,dumponexit=true,maxsize=128m "$@"
