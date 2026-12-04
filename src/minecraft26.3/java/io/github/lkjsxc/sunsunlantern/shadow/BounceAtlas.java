package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient.BounceColor;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import java.nio.ByteBuffer;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

final class BounceAtlas {
    // Two consecutive z rows per texture row, matching the address in sun_shadow.fsh.
    private static final int WIDTH = BounceColor.SIZE * SunBounce.FACES * 2;
    private static final int HEIGHT = BounceColor.SIZE * BounceColor.SIZE / 2;

    private GpuTexture texture;
    private GpuTextureView view;
    private ByteBuffer staging;
    private BounceColor uploaded;

    GpuTextureView prepare(CommandEncoder encoder, BounceColor color) {
        if (texture == null) {
            var device = RenderSystem.getDevice();
            texture = device.createTexture("Sunsun Lantern diffuse bounce color",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.RG8_UNORM, WIDTH, HEIGHT, 1, 1);
            view = device.createTextureView(texture);
            encoder.clearColorTexture(texture, new Vector4f());
        }
        if (color != null && color != uploaded) {
            if (staging == null) {
                staging = MemoryUtil.memAlloc(WIDTH * HEIGHT * 2);
            }
            staging.put(0, color.texels(), 0, color.texels().length);
            TextureUpload.write(encoder, texture, staging, 0, 0, WIDTH, HEIGHT);
            uploaded = color;
        }
        return view;
    }

    void close() {
        if (texture != null) {
            view.close();
            texture.close();
            texture = null;
            view = null;
            uploaded = null;
        }
        if (staging != null) {
            MemoryUtil.memFree(staging);
            staging = null;
        }
    }
}
