#!/usr/bin/env bash
set -euo pipefail
COARSE_JDK="${COARSE_PROBE_JDK:-/home/coder/.local/state/crew-m3/reports/sunsunlantern-wet-ground/toolchain/jdk-25.0.5+8}"
COARSE_REPORT="${1:-/home/coder/.local/state/crew-m3/reports/sunsunlantern-coarse-law-1207/worker}"
COARSE_CORE=src/main/java/io/github/lkjsxc/sunsunlantern/core
mkdir -p "$COARSE_REPORT" build/coarse-baseline build/coarse-e11d51c build/coarse-candidate/"$COARSE_CORE"
git archive f6e58ab "$COARSE_CORE" | tar -x -C build/coarse-baseline
git archive e11d51c "$COARSE_CORE" | tar -x -C build/coarse-e11d51c
cp "$COARSE_CORE"/*.java build/coarse-candidate/"$COARSE_CORE"/
for COARSE_ARM in baseline e11d51c candidate; do
    COARSE_SOURCE="build/coarse-$COARSE_ARM"
    mkdir -p "$COARSE_SOURCE/classes" "$COARSE_REPORT/$COARSE_ARM"
    COARSE_FILES=(tools/coarse/CoarseLawProbe.java)
    if test "$COARSE_ARM" = candidate; then
        COARSE_FILES+=("$COARSE_SOURCE/$COARSE_CORE/CoarseField.java")
    fi
    "$COARSE_JDK/bin/javac" -d "$COARSE_SOURCE/classes" -sourcepath "$COARSE_SOURCE/src/main/java" "${COARSE_FILES[@]}"
    case "$COARSE_ARM" in
        baseline) COARSE_REVISION=$(git rev-parse f6e58ab) ;;
        e11d51c) COARSE_REVISION=$(git rev-parse e11d51c) ;;
        candidate) COARSE_REVISION="$(git rev-parse HEAD)-working-core" ;;
    esac
    sha256sum "$COARSE_SOURCE/$COARSE_CORE"/{VoxelTransport,DiffuseField,CelestialGiKey}.java > "$COARSE_REPORT/$COARSE_ARM/source-sha256.txt"
    if test "$COARSE_ARM" = candidate; then
        sha256sum "$COARSE_SOURCE/$COARSE_CORE/CoarseField.java" >> "$COARSE_REPORT/$COARSE_ARM/source-sha256.txt"
    fi
    "$COARSE_JDK/bin/java" -Xms512m -Xmx1g -XX:+UseSerialGC -cp "$COARSE_SOURCE/classes" \
        io.github.lkjsxc.sunsunlantern.core.CoarseLawProbe "$COARSE_ARM" "$COARSE_REVISION" "$COARSE_REPORT/$COARSE_ARM"
done
