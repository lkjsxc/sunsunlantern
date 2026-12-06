package grassproof;

import java.util.ArrayList;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Record the actually baked top sprite and height, including resource pack precedence. */
public final class BakedControls implements ClientModInitializer {
    private boolean recorded;

    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // CLIENT_STARTED precedes the initial model bake on this version.
            if (recorded || client.level == null || client.player == null) return;
            recorded = true;
            compare(client, "path", Blocks.DIRT_PATH.defaultBlockState(),
                Blocks.DYED_TERRACOTTA.brown().defaultBlockState(), "minecraft:block/dirt_path_top");
            compare(client, "farmland", Blocks.FARMLAND.defaultBlockState().setValue(BlockStateProperties.MOISTURE, 7),
                Blocks.DYED_TERRACOTTA.lightGray().defaultBlockState(), "minecraft:block/farmland_moist");
        });
    }

    private static void compare(Minecraft client, String name, BlockState inset, BlockState full, String expected) {
        var a = top(client, inset);
        var b = top(client, full);
        var aSprite = a.materialInfo().sprite().contents().name().toString();
        var bSprite = b.materialInfo().sprite().contents().name().toString();
        boolean matched = expected.equals(aSprite) && aSprite.equals(bSprite)
            && a.position0().y() == 0.9375f && b.position0().y() == 1.0f;
        System.out.printf("GRASS CONTROL %s %b %s %.4f %s %.4f%n", name, matched,
            aSprite, a.position0().y(), bSprite, b.position0().y());
    }

    private static BakedQuad top(Minecraft client, BlockState state) {
        var model = client.getModelManager().getBlockStateModelSet().get(state);
        var parts = new ArrayList<BlockStateModelPart>();
        model.collectParts(RandomSource.create(1), parts);
        for (var part : parts) {
            for (var face : new Direction[]{Direction.UP, null}) {
                for (var quad : part.getQuads(face)) {
                    if (quad.direction() == Direction.UP) return quad;
                }
            }
        }
        throw new IllegalStateException("Fixture control has no upward quad: " + state);
    }
}
