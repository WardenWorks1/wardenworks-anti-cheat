#!/bin/bash
# Runs the self test on a Bukkit server jar: tools/selftest.sh <server.jar> <run dir> [only] [java]
# Writes <run dir>/selftest-report.txt. The server stops by itself when the test is done.
set -e
JAR=$(realpath "$1"); DIR="$2"; ONLY="${3:-}"; JAVA="${4:-java}"
PLUGIN=$(realpath "$(dirname "$0")/../build/libs/wardenworks-anti-cheat-selftest.jar")
mkdir -p "$DIR/plugins" && cd "$DIR"
rm -rf world world_nether world_the_end selftest-report.txt plugins/WardenWorksAntiCheat plugins/wardenworks-anti-cheat*.jar logs/latest.log
cp "$PLUGIN" plugins/
echo eula=true > eula.txt
cat > server.properties <<P
difficulty=easy
gamemode=survival
generate-structures=false
level-name=world
level-type=minecraft\:flat
online-mode=false
server-port=${PORT:-25631}
enable-query=false
enable-rcon=false
management-server-port=0
simulation-distance=6
spawn-protection=0
view-distance=6
P
"$JAVA" -Xmx3G ${JVM_EXTRA:-} -Dwardenworks.selftest=true -Dwardenworks.selftest.only="$ONLY" -Dwardenworks.selftest.players="${PLAYERS:-100}" -jar "$JAR" --nogui > server.out 2>&1 < /dev/null || true
if [ -f selftest-report.txt ]; then head -3 selftest-report.txt; grep -E "^FAIL" selftest-report.txt | head -40; else echo "NO REPORT"; tail -30 server.out; fi
