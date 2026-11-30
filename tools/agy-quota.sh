# sourced helper: quota handling for Antigravity (agy). All Gemini models share one Google quota.
# agy_exhausted FILE -> 0 if FILE shows a 429 quota error.  agy_reset_secs FILE -> seconds until reset (+60), default 1800.
agy_exhausted() { grep -q 'RESOURCE_EXHAUSTED' "$1" 2>/dev/null; }
agy_reset_secs() {
  local t; t=$(grep -oE 'Resets in [0-9hms]+' "$1" 2>/dev/null | head -1 | sed 's/Resets in //')
  [[ -z $t ]] && { echo 1800; return; }
  local h=0 m=0 s=0
  [[ $t =~ ([0-9]+)h ]] && h=${BASH_REMATCH[1]}; [[ $t =~ ([0-9]+)m ]] && m=${BASH_REMATCH[1]}; [[ $t =~ ([0-9]+)s ]] && s=${BASH_REMATCH[1]}
  echo $(( h*3600 + m*60 + s + 60 ))
}
