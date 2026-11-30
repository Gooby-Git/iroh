#!/usr/bin/env bash
# Started by iroh-watchdog.sh inside tmux session "iroh". Resumes the Iroh orchestrator conversation.
C=$HOME/.cache/iroh; echo $$ > "$C/orchestrator.pid"
PROMPT=$(cat "$C/heartbeat-prompt.txt")
if [ "${IROH_DRY:-}" = 1 ]; then exec sleep 20; fi
cd "$HOME" && exec "$HOME/.local/share/mise/installs/claude/latest/claude" --permission-mode auto --resume 4aefdacb-6c14-4962-833d-edc3d221efde "$PROMPT"
