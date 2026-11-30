#!/usr/bin/env bash
# Restart the Iroh orchestrator after a crash, a reboot, or a closed terminal.
# Usage:   ~/Projects/iroh/tools/resume-iroh.sh            (interactive, in this terminal)
#          ~/Projects/iroh/tools/resume-iroh.sh --at 04:21 (wait until that time today, then start)
# It only starts Claude Code with a resume prompt; every safety rule lives in the iroh skill
# (DECISIONS.md "SYSTEM SAFETY") and in Proctor's guard. It never launches the game itself.
set -euo pipefail
PROMPT='Resume the Iroh project. Load the minecrafter skill, then the iroh skill, read ~/.claude/skills/iroh/RESUME.md and follow it step by step, starting at Step 0. Safety rules in DECISIONS.md "SYSTEM SAFETY" override everything. Keep going through the steps without waiting for me unless a step says to ask.'
if [[ "${1:-}" == "--at" && -n "${2:-}" ]]; then
  target=$(date -d "today $2" +%s); now=$(date +%s)
  (( target < now )) && target=$(date -d "tomorrow $2" +%s)
  echo "Waiting until $(date -d @"$target" '+%F %H:%M') ..."; sleep $(( target - now ))
fi
cd "$HOME"
if pgrep -u "$USER" -f 'claude.*Resume the Iroh project' >/dev/null 2>&1; then
  echo "A resume session already seems to be running; not starting another."; exit 0
fi
exec claude "$PROMPT"
