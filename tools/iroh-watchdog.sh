#!/usr/bin/env bash
# Keeps the Iroh orchestrator session alive overnight. Run by the user timer iroh-watchdog.timer.
# - If the orchestrator process is gone (crash, closed terminal, logout of that terminal): restart it inside a
#   detached tmux session "iroh", RESUMING the same conversation, in auto permission mode.
# - If the orchestrator runs inside that tmux session and has been silent for 35+ minutes (for example after a
#   usage limit ended its turn), type the heartbeat prompt into it. While the limit is still in force that turn
#   simply fails again and the next poke retries, so work resumes within minutes of the limit lifting.
# It never launches a game; every safety rule lives in the iroh skill and in Proctor's guard.
# OFF SWITCH:  touch ~/.cache/iroh/STOP     (or: systemctl --user disable --now iroh-watchdog.timer)
set -u
C=$HOME/.cache/iroh; mkdir -p "$C"; LOG=$C/watchdog.log
SESSION_ID=4aefdacb-6c14-4962-833d-edc3d221efde
TRANSCRIPT=$HOME/.claude/projects/-home-gooby/$SESSION_ID.jsonl
CLAUDE=$HOME/.local/share/mise/installs/claude/latest/claude
TMUX=/usr/bin/tmux
HEARTBEAT='Iroh heartbeat (from the watchdog). First make sure a recurring heartbeat cron exists in this session (CronList; if none, CronCreate "13,43 * * * *" with the standard Iroh heartbeat prompt from STATE.md). Then: if an Iroh agent is running and nothing needs you, end the turn in one line. Otherwise continue the project from ~/.claude/skills/iroh/RESUME.md and STATE.md: resume any agent cut off by a usage limit (SendMessage to its id; if the limit is still in force, stop and wait), review finished reports, dispatch the next step. Safety rules in DECISIONS.md (SYSTEM SAFETY and SYSTEM SAFETY v2) override everything.'
say(){ echo "$(date '+%F %T') $*" >> "$LOG"; }
[ -e "$C/STOP" ] && exit 0
alive(){ local p; p=$(cat "$C/orchestrator.pid" 2>/dev/null) || return 1; [ -n "$p" ] && [ -r "/proc/$p/cmdline" ] && tr '\0' ' ' < "/proc/$p/cmdline" | grep -q claude; }
in_tmux(){ $TMUX has-session -t iroh 2>/dev/null; }
if alive; then
  if in_tmux && [ -e "$TRANSCRIPT" ]; then
    age=$(( $(date +%s) - $(stat -c %Y "$TRANSCRIPT") ))
    last=$(cat "$C/last-poke" 2>/dev/null || echo 0)
    if (( age > 2100 )) && (( $(date +%s) - last > 1500 )); then
      $TMUX send-keys -t iroh -l "$HEARTBEAT"; $TMUX send-keys -t iroh Enter
      date +%s > "$C/last-poke"; say "poked the tmux session (transcript silent for ${age}s)"
    fi
  fi
  exit 0
fi
# orchestrator is gone: restart it, resuming the same conversation
if in_tmux; then $TMUX kill-session -t iroh 2>/dev/null; fi
[ -x "$CLAUDE" ] || { say "claude binary not found at $CLAUDE"; exit 1; }
printf '%s' "$HEARTBEAT" > "$C/heartbeat-prompt.txt"
$TMUX new-session -d -s iroh -c "$HOME" -x 200 -y 50 ${IROH_DRY:+-e IROH_DRY=1} "$HOME/Projects/iroh/tools/iroh-orchestrator-start.sh" 2>>"$LOG" || { say "tmux could not start the session"; exit 1; }
date +%s > "$C/last-poke"; say "orchestrator was not running: restarted in tmux session 'iroh' (attach: tmux attach -t iroh)"
