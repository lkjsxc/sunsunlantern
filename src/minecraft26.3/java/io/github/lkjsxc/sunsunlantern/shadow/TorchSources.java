package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

final class TorchSources {
    private TorchSources() {}

    static Source from(BlockState state, int x, int y, int z, int emission) {
        var block = state.getBlock();
        boolean torch = block == Blocks.TORCH || block == Blocks.WALL_TORCH || block == Blocks.SOUL_TORCH
            || block == Blocks.SOUL_WALL_TORCH || block == Blocks.REDSTONE_TORCH || block == Blocks.REDSTONE_WALL_TORCH;
        boolean lantern = block == Blocks.LANTERN || block == Blocks.SOUL_LANTERN;
        boolean campfire = block == Blocks.CAMPFIRE || block == Blocks.SOUL_CAMPFIRE;
        boolean fire = block == Blocks.FIRE || block == Blocks.SOUL_FIRE;
        int palette = 0;
        if (block == Blocks.SOUL_TORCH || block == Blocks.SOUL_WALL_TORCH || block == Blocks.SOUL_LANTERN
            || block == Blocks.SOUL_CAMPFIRE || block == Blocks.SOUL_FIRE) {
            palette = 1;
        } else if (block == Blocks.REDSTONE_TORCH || block == Blocks.REDSTONE_WALL_TORCH) {
            palette = 2;
        } else if (block == Blocks.GLOWSTONE || block == Blocks.SHROOMLIGHT) {
            palette = 3;
        } else if (block == Blocks.SEA_LANTERN || block == Blocks.END_ROD || block == Blocks.CONDUIT) {
            palette = 4;
        } else if (block == Blocks.LAVA) {
            palette = 5;
        } else if (block == Blocks.REDSTONE_LAMP) {
            palette = 6;
        }

        int offX = 128, offY = 128, offZ = 128;
        Support support = Support.NONE;
        Spill spill = Spill.NONE;
        if (torch) {
            spill = Spill.POINT;
            offY = 168;
            support = Support.DOWN;
            if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
                Direction awayFromWall = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
                offX -= 69 * awayFromWall.getStepX();
                offZ -= 69 * awayFromWall.getStepZ();
                offY = 180;
                support = switch (awayFromWall) {
                    case NORTH -> Support.SOUTH;
                    case SOUTH -> Support.NORTH;
                    case WEST -> Support.EAST;
                    case EAST -> Support.WEST;
                    default -> Support.DOWN;
                };
            }
        } else if (lantern) {
            spill = Spill.VERTICAL;
            boolean hanging = state.getValue(BlockStateProperties.HANGING);
            offY = hanging ? 148 : 68;
            support = hanging ? Support.UP : Support.DOWN;
        } else if (campfire || fire) {
            offY = 95;
            support = Support.DOWN;
        }
        // Lava glows from its whole surface as a glowing full block does; its fluid cell stops rays.
        boolean surface = state.isSolidRender() || block instanceof LiquidBlock;
        return new Source(x, y, z, offX, offY, offZ, emission, palette, torch || lantern || campfire || fire,
            support, surface, spill);
    }
}
