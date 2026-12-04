package probe;

import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

public class Forest implements ClientModInitializer {
    private boolean started;
    private int ticks;
    private int step;
    private int captureTick;
    // In order: bounce, direct sun, sky, water, wet ground, torch.
    private static final String[][] CASES = {
        {"full","1","1","1","full","1","full"},
        {"off","0","0","0","off","0","off"},
        {"full-repeat","1","1","1","full","1","full"},
        {"rain","1","1","1","full","1","full"}};

    @SuppressWarnings({"unchecked","rawtypes"})
    private static void apply(String[] row) {
        String[] names = {"setBounce","setDirect","setSky","setWater","setWetGround","setTorchLight"};
        try {
            for (var method : Class.forName("io.github.lkjsxc.sunsunlantern.settings.LanternOptions").getDeclaredMethods()) {
                int idx = java.util.Arrays.asList(names).indexOf(method.getName());
                if (idx < 0) continue;
                String value = row[idx+1];
                Class type = method.getParameterTypes()[0];
                method.setAccessible(true);
                method.invoke(null, type == boolean.class ? value.equals("1") : Enum.valueOf(type,value.toUpperCase(java.util.Locale.ROOT)));
            }
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        if (!started && mc.gui.screen() instanceof TitleScreen title) {
            started = true;
            mc.createWorldOpenFlows().createFreshLevel("Forest", MinecraftServer.DEMO_SETTINGS,
                new WorldOptions(170000159059739488L, true, false), WorldPresets::createNormalWorldDimensions, title);
        }
        if (mc.level == null || mc.player == null || mc.getSingleplayerServer() == null) return;
        ticks++;
        if (ticks == 40) {
            var server = mc.getSingleplayerServer();
            server.execute(() -> {
                for (String command : new String[]{"difficulty peaceful", "gamemode creative @a",
                    "weather clear", "time set 4000", "setblock -807 107 -371 minecraft:barrier", "tp @a -806.5 108 -370.5 -30 18",
                    "setblock -805 97 -366 minecraft:lantern"}) {
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
                }
            });
        }
        if (ticks == 210) {
            var server = mc.getSingleplayerServer();
            server.execute(() -> {
                for (String command : new String[]{"setblock -807 107 -371 minecraft:barrier",
                    "setblock -805 97 -366 minecraft:lantern", "tp @a -806.5 108 -370.5 -30 18",
                    "gamerule minecraft:advance_time false", "time set 4000", "gamerule minecraft:advance_weather false"}) {
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
                }
            });
        }
        if (step >= CASES.length || ticks < 400 || mc.gui.screen() != null) return;
        String label = CASES[step][0];
        if (captureTick == 0) {
            if (label.equals("rain")) {
                var server = mc.getSingleplayerServer();
                server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "weather rain"));
            }
            if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("sunsunlantern")) throw new IllegalStateException("Expected pack-minus-Lantern control");
            System.out.println("Forest settings " + label);
            captureTick = ticks + 160;
        } else if (ticks == captureTick) {
            Screenshot.grab(mc.gameDirectory, label + ".png", mc.gameRenderer.mainRenderTarget(), 1,
                message -> System.out.println(message.getString()));
        } else if (ticks > captureTick && Files.isRegularFile(Path.of("screenshots", label + ".png"))) {
            if (++step == CASES.length) mc.stop();
            captureTick = 0;
        }
    }
}
