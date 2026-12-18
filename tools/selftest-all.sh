#!/bin/bash
# Self test on several servers, one after another: tools/selftest-all.sh paper-1.21.3 spigot-26.2 ...
# Server jars come from $TEST_DIR/jars/<name>.jar (default ../ac-plugin-test), results go to $TEST_DIR/st-<name>/.
# ONLY=x_timer,walk runs just those scenarios. 26.x servers need Java 25.
P="$(cd "$(dirname "$0")/.." && pwd)"; T="${TEST_DIR:-$P/../ac-plugin-test}"
port=25631
for n in "$@"; do
  j=java; case $n in *-26.*) j=/usr/lib/jvm/java-25-openjdk/bin/java;; esac
  start=$(date +%s)
  out=$(PORT=$port timeout 900 $P/tools/selftest.sh $T/jars/$n.jar $T/st-$n "${ONLY:-}" $j 2>&1)
  echo "== $n ($(( $(date +%s)-start ))s)"; echo "$out" | grep -v "^server ticks\|^$" | head -12
  port=$((port+1))
done
