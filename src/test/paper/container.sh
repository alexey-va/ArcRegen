#!/usr/bin/env bash
# Run only against a fresh world and a private, ephemeral loopback port.
set -euo pipefail
server_dir=$(mktemp -d "$PWD/build/paper-test/run.XXXXXX")
cd "$server_dir"
cp -R ../plugins .
curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
  -o plugins/CoreProtect.jar https://cdn.modrinth.com/data/Lu3KuzdV/versions/PTDli43x/CoreProtect-CE-25.0.jar
echo '830ae2ed497dd9859444bc7ac675b1c23f064bfdb5edeae19a5d319279c06fed  plugins/CoreProtect.jar' | shasum -a 256 -c -
mkdir -p plugins/CoreProtect
printf 'check-updates: false\napi-enabled: true\ndatabase-type: sqlite\n' > plugins/CoreProtect/config.yml
cat > server.properties <<'PROPERTIES'
server-ip=127.0.0.1
server-port=0
level-name=regen-probe
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
generate-structures=false
view-distance=3
simulation-distance=3
allow-nether=false
PROPERTIES
java -XX:ActiveProcessorCount=2 -Xmx2G -Dcom.mojang.eula.agree=true -Darcregen.containerProbe=true \
  -jar ../../paper-e2e/paper.jar --nogui --nojline 2>&1 | tee ../console.log
if grep -E '/(ERROR|FATAL)\]|[[:alnum:]]+(Exception|Error):|Failed to register events for ' logs/latest.log; then
  exit 1
fi
grep -Fq 'Implementing API version 26.3.build.277-stable' logs/latest.log
grep -Fq '[ArcRegenContainerProbe] CONTAINER_PROBE_OK dropped=0 restored=3 conflict=preserved' logs/latest.log
grep -Fq 'ARC_HEALTH component=arc-regen state=up ready=true' logs/latest.log
# CoreProtect flushes its consumer on shutdown. Check the persisted audit trail,
# including the original count, rather than only the in-memory API response.
python3 - <<'PYDB'
import sqlite3

db = sqlite3.connect("file:plugins/CoreProtect/database.db?mode=ro", uri=True)
blocks = db.execute("""SELECT b.action, m.material
    FROM co_block b JOIN co_user u ON u.id = b.user JOIN co_material_map m ON m.id = b.type
    WHERE u.user = '#ArcRegen' AND b.x = 8 AND b.y = 70 AND b.z = 8 ORDER BY b.rowid""").fetchall()
items = db.execute("""SELECT c.action, m.material, c.amount
    FROM co_container c JOIN co_user u ON u.id = c.user JOIN co_material_map m ON m.id = c.type
    WHERE u.user = '#ArcRegen' AND c.x = 8 AND c.y = 70 AND c.z = 8""").fetchall()
if blocks != [(0, "minecraft:barrel"), (1, "minecraft:barrel")] or items != [(0, "minecraft:diamond", 3)]:
    raise SystemExit(f"Unexpected CoreProtect history: blocks={blocks}, items={items}")
print("CoreProtect persisted one barrel removal, one restoration and three diamonds")
PYDB
