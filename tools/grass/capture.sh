#!/usr/bin/env bash
# HARNESS is the directory containing the existing progressive harness run.sh.
set -euo pipefail
if [[ $# != 5 ]]; then
    echo 'usage: bash capture.sh HARNESS TEST_JAR NEW_RUN_NAME plains|swamp|badlands|snowy_plains full|fast|off' >&2
    exit 2
fi
harness=$(realpath "$1")
jar=$(realpath "$2")
run=$3
export GRASS_BIOME=$4 GRASS_ARM=$5
[[ $run =~ ^[a-zA-Z0-9_-]+$ && $GRASS_ARM =~ ^(full|fast|off)$ && $GRASS_BIOME =~ ^(plains|swamp|badlands|snowy_plains)$ ]]
export GRASS_GAME="$(dirname "$harness")/runtime/26.3/$run"
[[ ! -e $GRASS_GAME ]]
export SUNSUN_PLAN="$(cd "$(dirname "$0")" && pwd)/plan.py" SUNSUN_TEST_VIGNETTE=false
export SUNSUN_GI_OPTS="${SUNSUN_GI_OPTS:-} -Dsunsunlantern.giQuality=$([[ $GRASS_ARM == fast ]] && echo fast || echo full)"
if [[ ${GRASS_SOIL_CONTROLS:-0} == 1 ]]; then
    export SUNSUN_GI_OPTS="$SUNSUN_GI_OPTS -Dsunsunlantern.grassSoilControls=true"
fi
# Use identical direct, sky, water and torch settings across all three arms.
exec bash "$harness/run.sh" "$run" full vulkan "$jar" dh
