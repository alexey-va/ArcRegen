#!/usr/bin/env bash
# Run only against a fresh world and a private, ephemeral loopback port.
set -euo pipefail
probe=${PAPER_PROBE_RUN:-../arc-core/.github/actions/paper-e2e/probe.py}
[[ -f "$probe" ]] || { echo "Missing shared Paper probe: $probe" >&2; exit 1; }
curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
  -o build/paper-test/plugins/CoreProtect.jar https://cdn.modrinth.com/data/Lu3KuzdV/versions/PTDli43x/CoreProtect-CE-25.0.jar
echo '830ae2ed497dd9859444bc7ac675b1c23f064bfdb5edeae19a5d319279c06fed  build/paper-test/plugins/CoreProtect.jar' | shasum -a 256 -c -
mkdir -p build/paper-test/plugins/CoreProtect
printf 'check-updates: false\napi-enabled: true\ndatabase-type: sqlite\n' > build/paper-test/plugins/CoreProtect/config.yml

# Check the actual audit rows flushed on shutdown, before the temporary world is removed.
PYTHONPATH="$(dirname "$probe")" python3 -B - <<'PYDB'
import sqlite3

import probe


def check_persistence(server, log):
    if 'ARC_HEALTH component=arc-regen state=up ready=true' not in log:
        raise SystemExit("ArcRegen did not report readiness")
    database = server / "plugins/CoreProtect/database.db"
    db = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)
    blocks = db.execute("""SELECT b.action, m.material
        FROM co_block b JOIN co_user u ON u.id = b.user JOIN co_material_map m ON m.id = b.type
        WHERE u.user = '#ArcRegen' AND b.x = 8 AND b.y = 70 AND b.z = 8 ORDER BY b.rowid""").fetchall()
    items = db.execute("""SELECT c.action, m.material, c.amount
        FROM co_container c JOIN co_user u ON u.id = c.user JOIN co_material_map m ON m.id = c.type
        WHERE u.user = '#ArcRegen' AND c.x = 8 AND c.y = 70 AND c.z = 8""").fetchall()
    if blocks != [(0, "minecraft:barrel"), (1, "minecraft:barrel")] or items != [(0, "minecraft:diamond", 3)]:
        raise SystemExit(f"Unexpected CoreProtect history: blocks={blocks}, items={items}")
    print("CoreProtect persisted one barrel removal, one restoration and three diamonds")
    db.close()


probe.run("[ArcRegenContainerProbe] CONTAINER_PROBE_OK dropped=0 restored=3 conflict=preserved tiles=verified",
          after_stop=check_persistence)
PYDB
