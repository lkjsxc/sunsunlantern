package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import java.nio.ByteBuffer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.system.MemoryStack;

/** The local player's hand emitters, sampled on the client tick and positioned at render time. */
final class HeldTorchLights {
    static final BindGroupLayout TERRAIN_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternTorchGrid", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternHeldTorches", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternHeldLightmap", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();

    private static final int TORCH = flags(Blocks.TORCH);
    private static final int LANTERN = flags(Blocks.LANTERN);
    private static final int SOUL_TORCH = flags(Blocks.SOUL_TORCH);
    private static final int GLOWSTONE = flags(Blocks.GLOWSTONE);

    private int main;
    private int off;

    void update(LocalPlayer player) {
        if (player == null || player.isSpectator()) {
            // Spectators have no rendered hands.
            main = 0;
            off = 0;
            return;
        }
        main = flags(player.getMainHandItem());
        off = flags(player.getOffhandItem());
    }

    boolean active() {
        return (main | off) != 0;
    }

    GpuBufferSlice upload(CommandEncoder encoder, SectionPos origin, LocalPlayer player, float partialTick) {
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(2 * 4 * Float.BYTES);
            var eye = player.getEyePosition(partialTick);
            float yaw = player.getViewYRot(partialTick) * Mth.DEG_TO_RAD;
            float sin = Mth.sin(yaw);
            float cos = Mth.cos(yaw);
            // Place the sources within the player's footprint so turning into a wall keeps them in the room.
            float x = (float) (eye.x - origin.minBlockX()) - 0.16f * sin;
            float drop = Math.min(0.46f, player.getEyeHeight() * 0.45f);
            float y = (float) (eye.y - origin.minBlockY()) - drop;
            float z = (float) (eye.z - origin.minBlockZ()) + 0.16f * cos;
            float side = player.getMainArm() == HumanoidArm.RIGHT ? 0.24f : -0.24f;
            put(bytes, x - side * cos, y, z - side * sin, main);
            put(bytes, x + side * cos, y, z + side * sin, off);
            bytes.flip();
            int alignment = RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment();
            return encoder.transientMemory().uploadGpu(bytes, alignment, GpuBuffer.USAGE_UNIFORM);
        }
    }

    private static void put(ByteBuffer bytes, float x, float y, float z, int flags) {
        bytes.putFloat(x).putFloat(y).putFloat(z).putFloat(flags);
    }

    private static int flags(ItemStack stack) {
        if (stack.is(Items.TORCH)) return TORCH;
        if (stack.is(Items.LANTERN)) return LANTERN;
        if (stack.is(Items.SOUL_TORCH)) return SOUL_TORCH;
        if (stack.is(Items.GLOWSTONE)) return GLOWSTONE;
        return 0;
    }

    private static int flags(Block block) {
        var state = block.defaultBlockState();
        var source = TorchSources.from(state, 0, 0, 0, state.getLightEmission());
        return source.emission() | (source.palette() << 4);
    }
}
