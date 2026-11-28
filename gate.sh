#!/bin/bash
# usage: gate.sh  -> exit 0 only if the phone is idle. Logs one gate line.
# Idle = (optional) hub /health call.busy false and talk_active false, AND every mCallState=0.
# Config: config.json (adb_serial, hub_health_url) or env WACR_ADB / WACR_HUB_HEALTH.
HERE="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"
CFGJ="${WACR_CONFIG:-$HERE/config.json}"
[ -f "$CFGJ" ] || CFGJ="$HOME/.config/wacr/config.json"
cfg() { python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get(sys.argv[2],""))' "$CFGJ" "$1" 2>/dev/null; }
D="${WACR_ADB:-$(cfg adb_serial)}"
HU="${WACR_HUB_HEALTH:-$(cfg hub_health_url)}"
[ -n "$D" ] || { echo "gate: set adb_serial in config.json or WACR_ADB" >&2; exit 3; }
LOG="${WACR_GATE_LOG:-$HERE/logs/gate.log}"
mkdir -p "$(dirname "$LOG")"
adb -s "$D" get-state 2>/dev/null | grep -q device || adb connect "$D" >/dev/null 2>&1   # connect only if missing (connect can hang on a healthy link)
if [ -n "$HU" ]; then
  H=$(curl -s -m 8 "$HU")
  B=$(echo "$H" | python3 -c "import sys,json;j=json.load(sys.stdin);print(j.get('call',{}).get('busy'), j.get('talk',{}).get('talk_active'))" 2>/dev/null)
else
  H=skipped; B="False False"   # no hub configured: telephony state only
fi
C=$(adb -s "$D" shell dumpsys telephony.registry 2>/dev/null | grep -o "mCallState=[0-9]" | tr "\n" " ")
echo "$(date -Iseconds) gate busy/talk=$B $C" >> "$LOG"
[ -n "$H" ] && [[ "$B" == "False False" || "$B" == "False None" ]] && [ -n "$C" ] && ! echo "$C" | grep -q "mCallState=[1-9]"
