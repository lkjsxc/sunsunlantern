package io.github.lkjsxc.sunsunlantern.far.dh;

import static io.github.lkjsxc.sunsunlantern.core.FarOptics.*;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.render.DhApiRenderProxy;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiRendererMode;
import com.seibel.distanthorizons.core.config.Config;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.core.CelestialState;
import io.github.lkjsxc.sunsunlantern.far.FarFrameView;
import io.github.lkjsxc.sunsunlantern.far.FarStage;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.far.FarTerrainProvider;
import io.github.lkjsxc.sunsunlantern.water.UnderwaterRenderer;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;

/** Exact DH 3.3.4 Blaze3D hooks. Each acquisition reads the current wrappers, including after resize. */
public final class DistantHorizonsFarTerrainProvider implements FarTerrainProvider {
    public static final DistantHorizonsFarTerrainProvider INSTANCE = new DistantHorizonsFarTerrainProvider();
    private final FarFrameView view = new FarFrameView();
    private final float[] projection = new float[16];
    private RenderParams params;
    private boolean active, fogHookVisited;
    private CelestialState celestial;
    private float exposureGain = 1;

    private DistantHorizonsFarTerrainProvider() {}

    @Override public int beginFrame(CelestialState celestial, float exposureGain) {
        endFrame();
        this.celestial = celestial;
        this.exposureGain = exposureGain;
        active = Config.Client.Advanced.Debugging.rendererMode.get() != EDhApiRendererMode.DISABLED;
        return active ? HAZE | WATER : 0;
    }

    @Override public boolean acquire(FarStage stage, FarFrameView out) {
        out.clear();
        if (!active || params == null || stage == FarStage.AFTER_COMPOSITE) return false;
        // Deferred transparency composites the same target in multiple stages.
        if (DhApiRenderProxy.INSTANCE.getDeferTransparentRendering()) return false;
        var targets = BlazeDhMetaRenderer.INSTANCE;
        if (targets.dhColorTextureWrapper.isEmpty() || targets.dhDepthTextureWrapper.isEmpty()) return false;
        var color = targets.dhColorTextureWrapper.getTextureView();
        var depth = targets.dhDepthTextureWrapper.getTextureView();
        if (color == null || depth == null || color.isClosed() || depth.isClosed()) return false;
        var ct = color.texture();
        var dt = depth.texture();
        if (ct.isClosed() || dt.isClosed() || ct.getFormat() != GpuFormat.RGBA8_UNORM || !dt.getFormat().hasDepthAspect()
            || ct.getDepthOrLayers() != 1 || dt.getDepthOrLayers() != 1 || color.baseMipLevel() != 0 || depth.baseMipLevel() != 0
            || color.getWidth(0) != depth.getWidth(0) || color.getHeight(0) != depth.getHeight(0)
            || (ct.usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) == 0 || (dt.usage() & GpuTexture.USAGE_TEXTURE_BINDING) == 0) return false;
        params.dhMvmProjMatrix.putValuesInArray(projection);
        out.worldToClip.set(projection).transpose().invert(out.clipToWorld);
        if (!out.clipToWorld.isFinite()) return false;
        out.celestial = celestial;
        out.exposureGain = exposureGain;
        out.color = color;
        out.depth = depth;
        out.width = color.getWidth(0);
        out.height = color.getHeight(0);
        // BlazeDhRenderApiDefinition declares reverse Z and ZERO_TO_POS_ONE on both APIs.
        out.range = DepthRange.ZERO_TO_ONE;
        out.clearDepth = 0;
        out.alpha = Alpha.STRAIGHT;
        out.providerOwnsFade = true;
        out.caps = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER;
        if (stage == FarStage.BEFORE_TRANSPARENCY) {
            if ((ct.usage() & dt.usage() & GpuTexture.USAGE_COPY_SRC) != 0) {
                out.caps |= OPAQUE_SNAPSHOT | FAR_WATER_MASK | FAR_WATER_SURFACE;
            }
        } else {
            out.caps |= FOG_REPLACEMENT;
            out.alreadyFogged = fogHookVisited;
        }
        return true;
    }

    public void terrain(RenderParams render, boolean opaque) {
        endTerrain();
        if (!active || UnderwaterRenderer.active()) return;
        if (opaque) {
            if (celestial != null && GiTerrain.requested()) DistantTerrainPipelines.prepareOpaque();
            return;
        }
        if (!WaterRenderer.eligible()) return;
        params = render;
        try {
            if (acquire(FarStage.BEFORE_TRANSPARENCY, view) && has(view.caps, WATER)) DistantTerrainPipelines.prepare(view);
        } finally {
            release();
        }
    }

    public void endTerrain() { DistantTerrainPipelines.end(); }

    public boolean replaceNativeFog(RenderParams render) {
        boolean drawn = drawHaze(render);
        // The original method runs synchronously when the replacement declines.
        fogHookVisited = true;
        return drawn;
    }

    public void beforeComposite(RenderParams render) {
        // DH may skip its native fog hook. A pass that visited it already owns its fog.
        if (!fogHookVisited) drawHaze(render);
        fogHookVisited = false;
    }

    private boolean drawHaze(RenderParams render) {
        if (!AtmosphereRenderer.active()) return false;
        params = render;
        try {
            return acquire(FarStage.BEFORE_COMPOSITE, view) && AtmosphereRenderer.drawFarHaze(view);
        } finally {
            release();
        }
    }

    private void release() {
        params = null;
        view.clear();
    }

    @Override public void endFrame() {
        release();
        active = false;
        celestial = null;
        exposureGain = 1;
        fogHookVisited = false;
        endTerrain();
    }

    @Override public void close() {
        endFrame();
        DistantTerrainPipelines.close();
    }
}
