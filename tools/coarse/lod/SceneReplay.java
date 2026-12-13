package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.shadow.Tape.Event;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Key;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.util.HashMap;
import java.util.Map;

/** The accepted DH/client stream is downstream of ticket validation, decoding and residency policy.
 * Both arms keep exactly this Stage 1 capture for the one GI solver. */
final class SceneReplay {
    final CoarseScene[] scenes = {new CoarseScene(0, null), new CoarseScene(1, null)};
    final CoarseScene.Bounds[] bounds = new CoarseScene.Bounds[2];
    final Map<Key, float[]> heights = new HashMap<>();
    private Key origin;

    void apply(Event e) {
        var k = e.key();
        int l = k.level();
        switch (e.kind()) {
            case RESET -> {
                for (int i = 0; i < 2; i++) { scenes[i].clear(); bounds[i] = null; }
                heights.clear();
                origin = null;
            }
            case CLEAR -> { scenes[l].clear(); bounds[l] = null; }
            case MOVE -> {
                bounds[l] = e.bounds();
                scenes[l].move(bounds[l], e.extra()[5]);
            }
            case CAPTURED, REVOKED, WITHDRAWN -> {
                var b = bounds[l];
                int column = k.x() - b.x() + b.width() * (k.z() - b.z());
                scenes[l].set(column, k.y(), e.input() == null ? null : e.input().image());
            }
            case PUBLISH -> {
                var a = e.extra();
                scenes[l].receiverHole(a.length == 0 ? null : new CoarseScene.Hole(a[0], a[1], a[2], a[3]));
                scenes[l].publish(l == 0 ? null : scenes[0].snapshot());
            }
            case HEIGHT_WINDOW -> {
                origin = k;
                heights.keySet().removeIf(key -> !inside(key));
            }
            case HEIGHT -> { if (inside(k)) heights.put(k, e.heights()); }
            // Residency and unsuccessful reads never remove a previously published image.
            default -> {}
        }
    }

    private boolean inside(Key k) {
        return origin != null && k.level() == origin.level() && k.y() == origin.y() && k.x() >= origin.x()
            && k.z() >= origin.z() && k.x() < origin.x() + 8 && k.z() < origin.z() + 8;
    }

    boolean receiver(Key k, CoarseScene.Hole hole) {
        return bounds[k.level()].receiverColumn(k.x(), k.z()) && (hole == null || !hole.contains(k.x(), k.z()));
    }

    static int incrementalStart(java.util.List<Event> events) {
        int moves = 0;
        for (int i = 0; i < events.size(); i++) {
            var e = events.get(i);
            if (e.kind() == Kind.MOVE && e.key().level() == 0 && ++moves == 2) return i;
        }
        return events.size();
    }
}
