#!/usr/bin/env bash
# VL-3: boot a real Fabric DEDICATED server (no client, no GPU, no window; Fabric Loader 0.19.x as in the pack, intermediary names,
# the remapped build/libs jar with its embedded libiroh_lod) with Iroh + Fabric API as the only mods, let the Distant
# Terrain server half fill a store, stop the server gracefully, then check:
#   - the half started ("Distant Terrain server half: on (dedicated server")
#   - the class-load log holds no net.vulkanmod / org.lwjgl.vulkan / glfw / opengl / net.minecraft.client class and no Iroh class
#     outside dev.elemore.iroh.lod.* / natives.* / mixin.lod.*
#   - <world>/vista/minecraft/overworld has L0..L4 pack files, blocks.dat, server-id; and the store decodes (lodWorldCheck on a copy)
# The server install is a reflink copy of the hashworld template's launcher/libraries/versions (~/.cache/iroh/hashworld/template,
# read only; run `hashworld setup` once if it is missing). Rules (DECISIONS "SYSTEM SAFETY" + hashworld): a headless server is not a game
# launch, but it runs in a private run dir under ~/.cache/iroh/lod-server-boot, in a
# systemd scope (MemoryMax=6G, CPUWeight=50), nice 10, -Xmx2G, 127.0.0.1 only, one at a time (flock), hard timeout, never while a
# perf-class game or the owner's own game runs. Wrap in tools/heavy.sh:  tools/heavy.sh tools/lod-server-boot.sh
# Last line: "# lodserverboot PASS n/n" or "# lodserverboot FAIL ...".  Env: SETTLE=50 (seconds after "Done"), PORT=25598, KEEP=1 keeps the run dir.
set -uo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
export JAVA_HOME="${IROH_JAVA_HOME:-/home/gooby/.local/share/mise/installs/java/temurin-25.0.5.1+2.0.LTS}"
export PATH="$JAVA_HOME/bin:$PATH"
RUN="$HOME/.cache/iroh/lod-server-boot/run"
TPL="$HOME/.cache/iroh/hashworld/template"
JAR=$(ls build/libs/iroh-*.jar 2>/dev/null | grep -v -- -sources | head -1)
SETTLE="${SETTLE:-50}"; PORT="${PORT:-25598}"
pass=0; total=0; fails=()
check() { total=$((total+1)); if [ "$2" = ok ]; then pass=$((pass+1)); echo "  ok   $1"; else fails+=("$1"); echo "  FAIL $1 ($2)"; fi; }

# --- guard: no owner game, no perf-class test game
if ps -eo args | grep -E "KnotClient" | grep -v '.cache/proctor' | grep -v grep >/dev/null; then echo "# lodserverboot SKIP owner's game is running"; exit 2; fi
if command -v proctor >/dev/null 2>&1; then
  lock=$(proctor guard status 2>/dev/null | grep '^game lock' || true)
  if [ -n "$lock" ] && ! echo "$lock" | grep -q free && echo "$lock" | grep -qi perf; then echo "# lodserverboot SKIP perf game running: $lock"; exit 2; fi
fi
mkdir -p "$HOME/.cache/iroh"
exec 9>"$HOME/.cache/iroh/lod-server-boot.lock"
flock -n 9 || { echo "# lodserverboot SKIP another boot test is running"; exit 2; }

[ -n "$JAR" ] || { echo "# lodserverboot SKIP no build/libs/iroh jar: run ./build.sh"; exit 2; }
[ -f "$TPL/fabric-server-launch.jar" ] && [ -d "$TPL/.fabric" ] || { echo "# lodserverboot SKIP hashworld template missing: run hashworld setup"; exit 2; }
FAPI=$(ls "$TPL"/mods/fabric-api-*.jar 2>/dev/null | head -1)
[ -n "$FAPI" ] || { echo "# lodserverboot SKIP no fabric-api jar in the hashworld template"; exit 2; }
rm -rf "$RUN"; mkdir -p "$RUN/mods"
cp -r --reflink=auto "$TPL/.fabric" "$TPL/libraries" "$TPL/versions" "$TPL/fabric-server-launch.jar" "$RUN/"
cp --reflink=auto "$FAPI" "$RUN/mods/"; cp "$JAR" "$RUN/mods/"
echo "eula=true" > "$RUN/eula.txt"   # throwaway dev server dir, same as the hashworld template
cat > "$RUN/server.properties" <<PROPS
online-mode=false
server-ip=127.0.0.1
server-port=$PORT
level-seed=1234
level-name=world
view-distance=6
simulation-distance=5
spawn-protection=0
max-tick-time=-1
spawn-monsters=false
spawn-animals=false
motd=iroh lod boot test
enable-rcon=false
enable-query=false
PROPS

echo "booting a dedicated server in $RUN with $(basename "$JAR") + $(basename "$FAPI") (scope MemoryMax=6G, hard timeout 420 s)"
( cd "$RUN" && systemd-run --user --scope --quiet -p MemoryMax=6G -p CPUWeight=50 nice -n 10 \
    timeout 420 java -Xmx2G -Xlog:class+load:file="$RUN/classload.log":none -jar fabric-server-launch.jar nogui > "$RUN/stdout.log" 2>&1 ) &
LAUNCH=$!
for i in $(seq 1 360); do
  if [ -f "$RUN/logs/latest.log" ] && grep -q 'Done (' "$RUN/logs/latest.log"; then break; fi
  if ! kill -0 $LAUNCH 2>/dev/null; then break; fi
  sleep 1
done
booted=no; grep -q 'Done (' "$RUN/logs/latest.log" 2>/dev/null && booted=yes
echo "server ready: $booted; letting the capture/cascade run for ${SETTLE}s"
if [ $booted = yes ]; then sleep "$SETTLE"; fi
PID=$(pgrep -f '^java .*lod-server-boot/run/classload.log' | head -1 || true)
if [ -n "$PID" ]; then
  kill -TERM "$PID" 2>/dev/null || true       # the server's shutdown hook halts it gracefully (SERVER_STOPPING fires)
  for i in $(seq 1 120); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done
  if kill -0 "$PID" 2>/dev/null; then kill -KILL "$PID" 2>/dev/null; stopped="did not stop in 120 s (killed)"; else stopped=ok; fi
else stopped="no server process found"; fi
wait $LAUNCH 2>/dev/null || true

LOG="$RUN/logs/latest.log"; CL="$RUN/classload.log"; V="$RUN/world/vista/minecraft/overworld"
echo "--- checks"
check "server booted to Done" "$([ $booted = yes ] && echo ok || echo "no Done line; see $RUN/stdout.log")"
check "server stopped gracefully on SIGTERM" "$stopped"
check "server half started as a dedicated server" "$(grep -q 'Distant Terrain server half: on (dedicated server' "$LOG" 2>/dev/null && echo ok || echo "line missing in latest.log")"
check "no Iroh/Distant Terrain error in the log" "$(if grep -E 'ERROR|FATAL' "$LOG" 2>/dev/null | grep -qiE 'iroh|distant terrain|vulkanmod'; then echo "see $LOG"; else echo ok; fi)"
check "iroh loaded as a mod in the server environment" "$(grep -qE 'iroh|Iroh' "$LOG" 2>/dev/null && echo ok || echo "iroh not mentioned in latest.log")"
bad=$(python3 -I - "$CL" <<'PY'
import re,sys
bad=set(); ok_iroh=0; total=0
allow=("dev.elemore.iroh.lod.","dev.elemore.iroh.natives.","dev.elemore.iroh.mixin.lod.")
deny=("net.vulkanmod.","org.lwjgl.vulkan.","org.lwjgl.glfw.","org.lwjgl.opengl.","net.minecraft.client.")
try: lines=open(sys.argv[1],errors='replace').read().splitlines()
except OSError: print("NO-LOG"); sys.exit()
for l in lines:
    m=re.search(r'(?:^|\s)([A-Za-z_$][\w$.]*)\s+source:',l)
    if not m: continue
    total+=1; c=m.group(1)
    if c.startswith(deny): bad.add(c)
    elif c.startswith("dev.elemore.iroh."):
        if c.startswith(allow): ok_iroh+=1
        else: bad.add(c)
print("OK %d %d"%(total,ok_iroh) if not bad else "BAD "+", ".join(sorted(bad)[:12]))
PY
)
case "$bad" in OK*) check "class-load log clean ($bad: classes, Iroh lod classes)" ok;; *) check "class-load log clean" "$bad";; esac
if [ -d "$V" ]; then
  n0=$(find "$V/L0" -name '*.vpk' 2>/dev/null | wc -l)
  lv=""; for l in 1 2 3 4; do [ -d "$V/L$l" ] && lv="$lv L$l"; done
  check "L0 pack files written ($n0)" "$([ "$n0" -ge 1 ] && echo ok || echo none)"
  check "cascade built levels:$lv" "$(case "$lv" in *L1*L2*L3*L4*) echo ok;; *) echo "missing a level";; esac)"
  check "blocks.dat, biomes.dat, server-id" "$([ -s "$V/blocks.dat" ] && [ -s "$V/biomes.dat" ] && [ -s "$RUN/world/vista/server-id" ] && echo ok || echo missing)"
  echo "store files: $(find "$V" -name '*.vpk' | wc -l) pack files, $(du -sh "$V" | cut -f1)"
  COPY="$HOME/.cache/iroh-lod-world/lod-server-boot"; rm -rf "$COPY"; mkdir -p "$(dirname "$COPY")"
  cp -r --reflink=auto "$RUN/world/vista" "$COPY"
  out=$(cd "$ROOT" && ./gradlew lodWorldCheck -PlodWorld="$COPY" --console=plain --max-workers=2 2>&1 | grep -E "lodworld|FAIL|Exception" | tail -3)
  echo "$out"
  check "store decodes, Java == native (lodWorldCheck)" "$(echo "$out" | grep -q '# lodworld PASS' && echo ok || echo "$out")"
else
  check "store folder $V exists" "missing"
fi
echo "--- Distant Terrain lines"; grep -E 'Distant Terrain' "$LOG" 2>/dev/null | head -12
[ "${KEEP:-0}" = 1 ] || rm -rf "$HOME/.cache/iroh-lod-world/lod-server-boot"
if [ ${#fails[@]} -eq 0 ]; then echo "# lodserverboot PASS $pass/$total"; exit 0; else echo "# lodserverboot FAIL $pass/$total: ${fails[*]}"; exit 1; fi
