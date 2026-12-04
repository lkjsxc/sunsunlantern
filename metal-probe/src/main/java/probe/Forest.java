package probe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

public class Forest implements ClientModInitializer {
    private boolean started;
    private int ticks, step, captureTick;
    private volatile double oceanX = Double.NaN, oceanZ;
    private static final boolean LANTERN = FabricLoader.getInstance().isModLoaded("sunsunlantern");
    private static final String[] MODES = LANTERN ? new String[]{"off","fast","full"} : new String[]{"control"};
    private static final String[] NAMES = {"near-shore","far-shore","ocean","hill-lake"};
    private static final double[][] POSES = {
        {-872.5,62.8,-274.5,-150,6},
        {-860.5,94,-234.5,180,12},
        {0,77,0,0,6},
        {-954.5,90,-464.5,0,40}
    };

    private static void water(String value) {
        if (!LANTERN) return;
        try {
            for (var method : Class.forName("io.github.lkjsxc.sunsunlantern.settings.LanternOptions").getDeclaredMethods()) {
                if (!method.getName().equals("setWater")) continue;
                method.setAccessible(true);
                method.invoke(null, Enum.valueOf(method.getParameterTypes()[0].asSubclass(Enum.class), value.toUpperCase(Locale.ROOT)));
            }
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private static void command(MinecraftServer server, String value) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), value);
    }

    private void pose(MinecraftServer server, int scene, double offset) {
        double[] p = POSES[scene];
        double x = scene == 2 ? oceanX : p[0], z = scene == 2 ? oceanZ : p[2];
        server.execute(() -> command(server, String.format(Locale.ROOT,"tp @a %.3f %.3f %.3f %.3f %.3f",
            x+offset, p[1], z, p[3]+offset*0.75, p[4])));
    }

    private void tick(Minecraft mc) {
        if (!started && mc.gui.screen() instanceof TitleScreen title) {
            started = true;
            if (System.getenv("FAR_WATER_EXISTING") != null) {
                mc.createWorldOpenFlows().openWorld("FarWater", () -> {throw new IllegalStateException("Could not open FarWater");});
            } else mc.createWorldOpenFlows().createFreshLevel("FarWater", MinecraftServer.DEMO_SETTINGS,
                new WorldOptions(170000159059739488L, true, false), WorldPresets::createNormalWorldDimensions, title);
        }
        var server = mc.getSingleplayerServer();
        if (mc.level == null || mc.player == null || server == null) return;
        ticks++;
        if (ticks == 40) {
            server.execute(() -> {
                for (String c : new String[]{"difficulty peaceful","gamemode spectator @a","weather clear",
                    "gamerule minecraft:advance_time false","time set 4000","gamerule minecraft:advance_weather false"}) command(server,c);
                var result = server.overworld().findClosestBiome3d(h -> h.is(Biomes.DEEP_OCEAN),
                    new BlockPos(-860, 64, -234), 6400, 32, 64);
                if (result == null) throw new IllegalStateException("No deep ocean found");
                oceanZ = result.getFirst().getZ() + 0.5;
                oceanX = result.getFirst().getX() + 0.5;
                System.out.println("Ocean location: "+oceanX+" "+oceanZ);
            });
            pose(server,0,0);
        }
        int count = System.getenv("FAR_WATER_OCEAN_ONLY") != null ? 1 : NAMES.length;
        if (ticks < 80 || Double.isNaN(oceanX) || step >= count*MODES.length*4 || mc.gui.screen() != null) return;
        int scene = count == 1 ? 2 : step/(MODES.length*4);
        int mode = (step/4)%MODES.length;
        int sample = step%4;
        String label = NAMES[scene]+"-"+MODES[mode]+"-"+sample;
        if (captureTick == 0) {
            if (sample == 0) water(MODES[mode]);
            pose(server,scene,sample == 0 || System.getenv("FAR_WATER_CONTINUOUS") == null ? sample*0.35 : (sample-1)*0.35);
            int warmup = Integer.parseInt(System.getenv().getOrDefault("FAR_WATER_WARMUP", System.getenv("FAR_WATER_EXISTING") != null ? "600" : "300"));
            captureTick = ticks + (mode == 0 && sample == 0 ? warmup : sample == 0 ? 65 : 12);
            System.out.println("FarWater pose "+label);
        } else if (ticks < captureTick && sample > 0 && System.getenv("FAR_WATER_CONTINUOUS") != null) {
            pose(server,scene,((sample-1)+(12.0-(captureTick-ticks))/12.0)*0.35);
        } else if (ticks == captureTick) {
            Screenshot.grab(mc.gameDirectory, label + ".png", mc.gameRenderer.mainRenderTarget(), 1,
                message -> System.out.println(message.getString()));
        } else if (ticks > captureTick && Files.isRegularFile(Path.of("screenshots", label + ".png"))) {
            if (++step == count*MODES.length*4) mc.stop();
            captureTick = 0;
        }
    }
}
