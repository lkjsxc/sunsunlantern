#!/usr/bin/env bash
# Run from the repository root with a closed 26.3 world and the integration fly plan.
set -euo pipefail
if [[ $# -lt 3 || $# -gt 4 ]]; then
    echo "Usage: $0 OVERWORLD_DIRECTORY FLY_TSV RESULTS_DIRECTORY [PAIRS]" >&2
    exit 2
fi
world=$(realpath "$1")
flight=$(realpath "$2")
mkdir -p "$3"
results=$(realpath "$3")
pairs=${4:-12}
[[ $pairs =~ ^[1-9][0-9]*$ ]] || exit 2
gradle --offline --no-daemon -I tools/lod/classpath.gradle lodClasspath
mkdir -p build/lod/classes
javac -proc:none -cp "$(cat build/lod/classpath)" -d build/lod/classes tools/lod/*.java
python3 tools/lod/export.py "$world/data/DistantHorizons.sqlite" build/lod/archive.bin
(
    cd build/lod
    replay() {
        java --enable-native-access=ALL-UNNAMED -Xms1g -Xmx2g -XX:+UseSerialGC -XX:ActiveProcessorCount=3 \
            -cp "classes:$1" io.github.lkjsxc.sunsunlantern.shadow.Replay "$2" "$flight" "$pairs" "${@:3}"
    }
    replay "$(cat classpath)" archive.bin > "$results/paired.log"
    replay "$(cat classpath)" archive.bin "$world/region" > "$results/direct.log"
    # Class loading the vanilla arm must work without DH.
    plain=$(tr ':' '\n' < classpath | grep -v '/distanthorizons/' | paste -sd: -)
    replay "$plain" "$world/region" > "$results/vanilla.log"
)
python3 tools/lod/summarize.py "$results" | tee "$results/summary.txt"
