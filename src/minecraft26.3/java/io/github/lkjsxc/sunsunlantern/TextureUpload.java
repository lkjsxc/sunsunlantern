package io.github.lkjsxc.sunsunlantern;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;

public final class TextureUpload {
    private TextureUpload() {}

    public static void write(CommandEncoder encoder, GpuTexture texture, ByteBuffer pixels,
                             int x, int y, int width, int height) {
        if ("Vulkan".equals(RenderSystem.getDevice().getDeviceInfo().backendName())) {
            // 26.3's ByteBuffer overload requests byte alignment. A Vulkan image copy
            // requires a staging offset aligned to the format's texel block size.
            var staging = encoder.transientMemory().uploadStaging(pixels, texture.getFormat().blockSize(),
                GpuBuffer.USAGE_COPY_SRC);
            encoder.copyBufferToTexture(staging, 0, 0, width, height, texture, x, y, width, height, 0, 0);
        } else {
            encoder.writeToTexture(texture, pixels, 0, 0, x, y, width, height);
        }
    }
}
