#!/bin/bash
# Full build: every version group, the Spigot 1.21.x remaps (tools/spigot.py), then both plugin jars in build/libs/.
set -e
cd "$(dirname "$0")/.."
./gradlew --no-daemon -q jar selftestJar :boot:jar 2>&1 | grep -v "^Note:" || true
python3 -I tools/spigot.py | tail -1
./gradlew --no-daemon -q pluginJar selftestPluginJar 2>&1 | grep -v "^Note:" || true
ls -la build/libs/
