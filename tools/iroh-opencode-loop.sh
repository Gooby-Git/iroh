#!/usr/bin/env bash
# Overnight keep-alive for the Iroh project in OpenCode. Run by the user timer iroh-opencode-loop.timer.
# Each tick sends one heartbeat prompt to the `iroh-orchestrator` agent in the loop's OWN OpenCode session
# (through the background OpenCode service), so work continues unattended and resumes by itself after a
# Claude usage limit: a tick that fails on the limit is simply retried at the next tick.
# Token design: stage 0 is a script (no model) that skips the tick when nothing on disk changed; stage 1 asks Haiku
# whether the change needs the orchestrator; only stage 2 wakes the orchestrator (Fable). A forced look happens after
# 90 quiet minutes. IROH_LOOP_FORCE=1 skips stages 0-1.
# It never launches a game itself; every safety rule lives in the iroh skill and in Proctor's guard.
#   ON:      iroh-loop on        OFF: iroh-loop off        (off by default; `iroh-loop status` shows the state)
#   HARD STOP for every Iroh keep-alive: touch ~/.cache/iroh/STOP
set -u
C=$HOME/.cache/iroh; mkdir -p "$C"; LOG=$C/opencode-loop.log; SESSION_FILE=$C/opencode-loop.session
OPENCODE=${OPENCODE_BIN:-$HOME/.local/share/mise/shims/opencode}
[ -x "$OPENCODE" ] || OPENCODE=$HOME/.local/share/mise/installs/opencode/latest/node_modules/.bin/opencode
export PATH="$HOME/.local/bin:$HOME/.local/share/mise/shims:$PATH"
say(){ echo "$(date '+%F %T') $*" >> "$LOG"; }
[ -e "$C/STOP" ] && exit 0
[ -e "$C/opencode-loop.on" ] || exit 0
[ -x "$OPENCODE" ] || { say "opencode binary not found"; exit 1; }
exec 9>"$C/opencode-loop.lock"; flock -n 9 || { say "previous tick still running: skipped"; exit 0; }
PROMPT='Iroh heartbeat (unattended loop). Read ~/.claude/skills/iroh/HANDOFF.md if you have not in this session, then the last 60 lines of ~/.claude/skills/iroh/STATE.md. Check on the subagents you started (their reports or child sessions) and on `proctor guard status`. If work is in progress and nothing needs you, or everything waits on the owner (a guard halt, a decision, the GPU or CPU being used by something else), reply in ONE line and stop: do not start new work just to be busy. Otherwise continue the project from the next step in STATE.md / HANDOFF.md: review finished reports, dispatch the next task card (iroh-opus / iroh-sonnet for offline code, iroh-proctor for in-game tests), update STATE.md. Safety rules in DECISIONS.md (SYSTEM SAFETY and SYSTEM SAFETY v2) override everything: games only through Proctor'"'"'s guard, never while the owner'"'"'s own game runs, never `proctor guard ack` (owner only), never the local Ollama worker while an in-game test runs or is queued. The owner is asleep: do not ask questions that block; record provisional decisions in DECISIONS.md and list them in STATE.md under "Waiting on the owner".'
# ---- Budget gate (no tokens): at 80%+ of the plan's session or weekly allowance, do nothing ----
BUD=$("$HOME/.local/bin/iroh-budget" 2>&1); if [ $? -ne 0 ]; then say "tick: $BUD (skipped)"; exit 0; fi
PROMPT="$PROMPT Budget right now: $BUD. Obey it (DECISIONS.md 'Token budget')."
# ---- Stage 0 (no tokens): has anything changed since the orchestrator last ran? ---------------------------------
K=$HOME/.claude/skills/iroh
fingerprint(){
  { stat -c '%Y %n' "$K/STATE.md" "$K/HANDOFF.md" "$K/DECISIONS.md" 2>/dev/null
    find "$K/knowledge" -maxdepth 1 -name '*.md' -newermt '-3 days' -printf '%T@ %f\n' 2>/dev/null | sort | tail -5
    for w in "$HOME"/Projects/iroh-wt-* "$HOME/Projects/vista"; do [ -d "$w" ] && echo "$(basename "$w") $(git -C "$w" rev-parse --short HEAD 2>/dev/null) $(git -C "$w" status --porcelain 2>/dev/null | wc -l)"; done
    ls -l --time-style=+%s "$HOME/Projects/iroh/build-keep" 2>/dev/null | awk '{print $6,$7}'
    ls "$HOME/.cache/proctor/guard" 2>/dev/null | grep -E 'HALT|halt-|KILLED' | sort
    stat -c '%s' "$HOME/.cache/proctor/guard/launches.log" 2>/dev/null
    ps -eo comm=,args= | awk '$1=="java"' | grep -c -- '-Dproctor=1'
  } | sha256sum | cut -c1-16
}
FP=$(fingerprint); LASTFP=$(cat "$C/opencode-loop.fp" 2>/dev/null || true); LASTWAKE=$(cat "$C/opencode-loop.lastwake" 2>/dev/null || echo 0)
QUIET=$(( $(date +%s) - LASTWAKE )); MAXQUIET=${IROH_LOOP_MAX_QUIET:-5400}
if [ "$FP" = "$LASTFP" ] && [ "$QUIET" -lt "$MAXQUIET" ] && [ "${IROH_LOOP_FORCE:-}" != 1 ]; then
  say "tick: nothing changed (no model called; next forced look in $(( (MAXQUIET-QUIET)/60 )) min)"; exit 0
fi
# ---- Stage 1 (Haiku, cheap): is the change something the orchestrator must act on? ----------------------------
if [ "$FP" != "$LASTFP" ] && [ "$QUIET" -lt "$MAXQUIET" ] && [ "${IROH_LOOP_FORCE:-}" != 1 ]; then
  FACTS=$C/opencode-loop.facts.txt
  { echo "Guard:"; proctor guard status 2>&1 | sed -n '1,8p' | cut -c1-160
    echo; echo "GPU turn:"; "$HOME/.local/bin/iroh-gpu-turn" status 2>&1
    echo; echo "Worktrees (name head uncommitted-files, last commit):"
    for w in "$HOME"/Projects/iroh-wt-* "$HOME/Projects/vista"; do [ -d "$w" ] && echo "$(basename "$w") $(git -C "$w" log -1 --format='%h %cr %s' 2>/dev/null | cut -c1-110) | dirty $(git -C "$w" status --porcelain 2>/dev/null | wc -l)"; done
    echo; echo "Last 25 lines of STATE.md:"; tail -n 25 "$K/STATE.md" | cut -c1-400
    echo; echo "Loop log tail:"; tail -n 5 "$LOG"
  } > "$FACTS" 2>&1
  TP='You triage for an unattended project loop. Below are facts about the Iroh project gathered by a script a moment ago. An expensive orchestrator model will be woken only if you say so. Say WAKE if any of these holds: a subagent seems to have finished a card (new commits or a report mentioned, and no sign of ongoing edits: zero uncommitted files in that worktree), a test block ended or failed, a guard halt or kill appeared or was cleared, the GPU became free while tests are waiting, STATE.md says something is waiting for the orchestrator. Say IDLE if work is visibly still in progress (uncommitted files in a worktree that changed minutes ago, a test game running), or if everything waits on the owner. Answer with exactly one line: `WAKE: <reason>` or `IDLE: <reason>`. Facts:
'"$(cat "$FACTS")"
  TOUT=$C/opencode-loop.triage.json; TARGS=(run --model claude-agent/haiku --format json)
  TSID=$(cat "$C/opencode-loop.triage.session" 2>/dev/null || true); [[ "$TSID" == ses* ]] && TARGS+=(--session "$TSID") || TARGS+=(--title "Iroh loop triage (haiku)")
  cd "$HOME" && timeout 180 "$OPENCODE" "${TARGS[@]}" "$TP" > "$TOUT" 2>&1
  NT=$(grep -o 'ses_[A-Za-z0-9]*' "$TOUT" | head -1); [[ "$NT" == ses* ]] && echo "$NT" > "$C/opencode-loop.triage.session"
  VERDICT=$(python3 -I -c "
import sys,json
t=''
for l in open(sys.argv[1]):
    try:o=json.loads(l)
    except Exception: continue
    if o.get('type')=='text': t=o['part'].get('text','')
print(' '.join(t.split())[:200])" "$TOUT" 2>/dev/null)
  if [[ "$VERDICT" == IDLE* ]]; then echo "$FP" > "$C/opencode-loop.fp"; say "tick: haiku triage -> $VERDICT (orchestrator not woken)"; exit 0; fi
  say "tick: haiku triage -> ${VERDICT:-no verdict (waking to be safe)}"
fi
echo "$FP" > "$C/opencode-loop.fp"; date +%s > "$C/opencode-loop.lastwake"
# ---- Stage 2: wake the orchestrator ---------------------------------------------------------------------------
ARGS=(run --agent iroh-orchestrator --auto --format json)
SID=$(cat "$SESSION_FILE" 2>/dev/null || true)
if [[ "$SID" == ses* ]]; then ARGS+=(--session "$SID"); else ARGS+=(--title "Iroh (overnight loop)"); fi
OUT=$C/opencode-loop.last.json
cd "$HOME" && timeout "${IROH_LOOP_TIMEOUT:-2700}" "$OPENCODE" "${ARGS[@]}" "$PROMPT" > "$OUT" 2>&1; rc=$?
NEW=$(grep -o 'ses_[A-Za-z0-9]*' "$OUT" | head -1)
[[ "$NEW" == ses* ]] && echo "$NEW" > "$SESSION_FILE"
SUMMARY=$(python3 -I -c "
import sys,json,re
t='';err=''
for l in open(sys.argv[1],errors='replace'):
    try:o=json.loads(l)
    except Exception: continue
    if o.get('type')=='text': t=o.get('part',{}).get('text','')
    if o.get('type')=='error': err=json.dumps(o.get('error'))[:240]
kind='ok'
if err: kind='limit' if re.search(r'rate.?limit|usage limit|hit your .{0,20}limit|\b429\b',err,re.I) else 'error'
print(kind+'|'+(err if err else ' '.join(t.split())[:220]))" "$OUT" 2>/dev/null)
KIND=${SUMMARY%%|*}; TEXT=${SUMMARY#*|}
if [ $rc -eq 124 ]; then say "tick timed out after ${IROH_LOOP_TIMEOUT:-2700}s (session ${NEW:-$SID})"
elif [ "$KIND" = limit ]; then say "tick: Claude usage limit; will retry next tick (session ${NEW:-$SID}): $TEXT"; rm -f "$C/opencode-loop.fp"; echo 0 > "$C/opencode-loop.lastwake"
elif [ "$KIND" = error ] || [ $rc -ne 0 ]; then say "tick rc=$rc with an error (session ${NEW:-$SID}): $TEXT"; rm -f "$C/opencode-loop.fp"; echo 0 > "$C/opencode-loop.lastwake"
else say "tick ok (session ${NEW:-$SID}): $TEXT"; fi
tail -n 400 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG"
