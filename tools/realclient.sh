#!/bin/bash
# The real Minecraft client (1.21.11, from ../wardenworks-anti-cheat) plays a course on a Paper server running the
# plugin: tools/realclient.sh <paper jar> <run dir> [parts] [lag: ping,jitter[,spikes]]
# The report ends up in <run dir>/real-report.txt. Build the plugin first (tools/build.sh).
JAR=$(realpath "$1"); mkdir -p "$2"; DIR=$(realpath "$2"); ONLY="${3:-}"; LAG="${4:-}"
HERE=$(realpath "$(dirname "$0")/.."); CLIENT=$(realpath "$HERE/../wardenworks-anti-cheat")
P=${PORT:-25661}; H=$((P + 1))
rm -f "$DIR/real-report.txt" "$CLIENT/run-clienttest/real-report.txt"
PORT=$P JVM_EXTRA="-Dwardenworks.realclient=$H" "$HERE/tools/selftest.sh" "$JAR" "$DIR" "" "${JAVA:-java}" > "$DIR/run.log" 2>&1 &
SERVER=$!
for i in $(seq 90); do
  (exec 3<>/dev/tcp/127.0.0.1/$P) 2>/dev/null && break
  kill -0 $SERVER 2>/dev/null || { echo "server didn't start"; tail -20 "$DIR/server.out"; exit 1; }
  sleep 1
done
cd "$CLIENT"
timeout ${LIMIT:-900} ./gradlew --no-daemon -q runClientTest -PnoAntiEsp -PrealPort=$P -PrealHelper=$H -Ponly="$ONLY" -Plag="$LAG" > "$DIR/client.log" 2>&1
cp run-clienttest/real-report.txt "$DIR/" 2>/dev/null || { echo "no report"; grep -n "error:\|Exception\|FAILED" "$DIR/client.log" | head -20; }
pkill -f "wardenworks.realclient=$H" ; wait $SERVER 2>/dev/null
[ -f "$DIR/real-report.txt" ] && grep -m1 "" "$DIR/real-report.txt" && grep -E "^(ok|FAIL) " "$DIR/real-report.txt"
