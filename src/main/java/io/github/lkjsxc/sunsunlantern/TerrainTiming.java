package io.github.lkjsxc.sunsunlantern;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

@Name("sunsunlantern.TerrainWork")
@Label("Sunsun Lantern terrain work")
@Category({"Minecraft", "Sunsun Lantern"})
@Enabled(false)
@StackTrace(false)
public final class TerrainTiming extends Event implements AutoCloseable {
    private static final EventType TYPE = EventType.getEventType(TerrainTiming.class);

    @Label("Stage")
    public String stage;
    @Label("Sections queued")
    public int sections;

    @Label("Daylight rays traced")
    public int sunRaysTraced;

    @Label("Daylight rays reused")
    public int sunRaysReused;

    public static TerrainTiming start(String stage) {
        if (!TYPE.isEnabled()) {
            return null;
        }
        var timing = new TerrainTiming();
        timing.stage = stage;
        timing.begin();
        return timing;
    }

    @Override
    public void close() {
        commit();
    }
}
