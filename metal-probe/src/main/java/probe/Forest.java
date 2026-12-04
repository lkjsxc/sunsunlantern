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
    private boolean requested;
    private final Path result = Path.of("screenshots/forest.png");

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
        if (ticks >= 400 && !requested && mc.gui.screen() == null) {
            requested = true;
            Screenshot.grab(mc.gameDirectory, "forest.png", mc.gameRenderer.mainRenderTarget(), 1,
                message -> System.out.println(message.getString()));
        }
        if (requested && Files.isRegularFile(result)) mc.stop();
    }
}
