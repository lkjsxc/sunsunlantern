#!/usr/bin/env bash
# Run from inside the integration seat's normal software capture guard.
set -euo pipefail
if [[ $# != 6 ]]; then
    echo "usage: bash capture.sh HARNESS JAR NEW_RUN_NAME seed-field|seed-room|field|room|daylight fast|full SAVES" >&2
    exit 2
fi
harness=$(realpath "$1")
jar=$(realpath "$2")
name=$3
export LANTERN_WAVE_PLAN=$4
quality=$5
export SUNSUN_SAVES
SUNSUN_SAVES=$(realpath "$6")
[[ -d $SUNSUN_SAVES && -f $jar && -f $harness/run.sh ]]
[[ $name =~ ^[a-zA-Z0-9_-]+$ && $quality =~ ^(fast|full)$ && $LANTERN_WAVE_PLAN =~ ^(seed-field|seed-room|field|room|daylight)$ ]]
report=$(dirname "$harness")
export SUNSUN_PLAN
SUNSUN_PLAN=$(realpath "$(dirname "$0")/plan.py")
export SUNSUN_GI_OPTS="${SUNSUN_GI_OPTS:-} -Dsunsunlantern.giQuality=$quality"
case "$LANTERN_WAVE_PLAN" in
    seed-*) ;;
    *) export SUNSUN_GI_OPTS="$SUNSUN_GI_OPTS -Dsunsunlantern.giTrace=$report/captures/$name/atlas.csv -Dsunsunlantern.giTraceGrid=0,160,0" ;;
esac
# Identical render settings; vary only the worker tier.
bash "$harness/run.sh" "$name" full vulkan "$jar" dh
case "$LANTERN_WAVE_PLAN" in
    seed-*) test -f "$report/runtime/26.3/$name/saves/Demo_World/level.dat" ;;
    *) test -s "$report/captures/$name/atlas.csv" && test -s "$report/captures/$name/windows.tsv" ;;
esac
