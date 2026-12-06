package grassproof;

import java.util.ArrayList;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.material.MapColor;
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
            boolean soil = Boolean.getBoolean("sunsunlantern.grassSoilControls");
            compare(client, "path", Blocks.DIRT_PATH.defaultBlockState(),
                (soil ? Blocks.ROOTED_DIRT : Blocks.DYED_TERRACOTTA.brown()).defaultBlockState(),
                "minecraft:block/dirt_path_top", soil);
            compare(client, "farmland", Blocks.FARMLAND.defaultBlockState().setValue(BlockStateProperties.MOISTURE, 7),
                (soil ? Blocks.COARSE_DIRT : Blocks.DYED_TERRACOTTA.lightGray()).defaultBlockState(),
                "minecraft:block/farmland_moist", soil);
        });
    }

    private static void compare(Minecraft client, String name, BlockState inset, BlockState full, String expected, boolean soil) {
        var a = top(client, inset);
        var b = top(client, full);
        var aSprite = a.materialInfo().sprite().contents().name().toString();
        var bSprite = b.materialInfo().sprite().contents().name().toString();
        int insetRgb = inset.getMapColor(client.level, BlockPos.ZERO).calculateARGBColor(MapColor.Brightness.HIGH);
        int fullRgb = full.getMapColor(client.level, BlockPos.ZERO).calculateARGBColor(MapColor.Brightness.HIGH);
        boolean matched = (!soil || insetRgb == fullRgb) && expected.equals(aSprite) && aSprite.equals(bSprite)
            && a.position0().y() == 0.9375f && b.position0().y() == 1.0f;
        System.out.printf("GRASS CONTROL %s %b %s %.4f %s %.4f soil=%b insetRgb=%08x fullRgb=%08x%n", name, matched,
            aSprite, a.position0().y(), bSprite, b.position0().y(), soil, insetRgb, fullRgb);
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
