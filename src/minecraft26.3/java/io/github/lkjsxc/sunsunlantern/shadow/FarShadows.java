package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.core.config.Config;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryUtil;

/**
 * Sun shadows for the Distant Horizons terrain that shows no tile: past the tiles' reach, and inside it
 * until a tile is solved. There the light is the open-sky model, which lit every face the Sun's cosine
 * reached, so a far valley had no shaded side until the camera had been near it. The shadows come from
 * the heights of Distant Horizons' own merged cells over its whole render distance, read off the
 * render thread; one pass a Sun gives the height under which each cell is shaded
 * ({@link FarShadowField}), and a fragment compares its own height with it.
 *
 * <p>The square is {@link #SIZE} cells wide and follows the camera in steps of a stored section, 64
 * cells. A cell is as many blocks as it takes for the square to hold the render distance: two at the
 * pack's 24 chunks, sixteen at 256. Each change is written whole to the texture not shown and faded to.
 */
public final class FarShadows {
    public static final int SIZE = 512;
    /** Bytes {@link #uniforms} writes: two windows and the state, std140. */
    public static final int UNIFORM_BYTES = 48;
    private static final int SECTIONS = SIZE / 64;
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("sunsunlantern.farShadows", "true"));
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final long STEP_NS = TimeUnit.MILLISECONDS.toNanos(8);
    /** A section is read again this often, in turn, for terrain Distant Horizons has made or changed since. */
    private static final long BACKGROUND_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    /** While first reads go on, what has been read is shown this often. */
    private static final long PARTIAL_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final double FADE = 0.5;
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern far shadows");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    /** The square: its corner in cells, and a cell's side as a power of two. */
    record Window(int x, int z, int shift) {
        static Window around(double eyeX, double eyeZ, int shift) {
            // The stored section corner nearest the camera is the square's centre.
            int section = 6 + shift, half = 32 << shift;
            return new Window(((int) Math.floor(eyeX) + half >> section) * 64 - SIZE / 2,
                ((int) Math.floor(eyeZ) + half >> section) * 64 - SIZE / 2, shift);
        }
    }
    private record Request(ClientLevel client, IDhApiLevelWrapper world, Window window, Sun sun) {}
    private record Result(ClientLevel client, Window window, float band, byte[] heights) {}

    private static volatile Request wanted;
    private static volatile Result ready;
    private static Future<?> pending;
    private static final Reader READER = new Reader();
    // Render thread.
    private static final GpuTexture[] TEXTURES = new GpuTexture[2];
    private static final GpuTextureView[] VIEWS = new GpuTextureView[2];
    private static final Window[] WINDOWS = new Window[2];
    private static final float[] BANDS = new float[2];
    private static ClientLevel world;
    private static int current;
    private static long fadeStart;
    private static float minY;
    private static boolean failed;
    private static ByteBuffer staging;

    private FarShadows() {}

    /** The power of two of blocks a cell must be for the square to hold this many blocks around the camera. */
    static int shift(int radiusBlocks) {
        // The camera is up to half a section from the square's centre: 32 cells of its half width are slack.
        int shift = 1;
        while ((SIZE / 2 - 32 << shift) < radiusBlocks && shift < 6) shift++;
        return shift;
    }

    /** Each frame the far terrain may be drawn. */
    static void update(ClientLevel level, Vec3 eye, Sun sun) {
        // Only where Distant Horizons is installed is this class loaded at all.
        if (!ENABLED || failed || !DhCoarseArchive.renderingEnabled()) { clear(); return; }
        if (world != level) { clear(); world = level; }
        var before = wanted;
        IDhApiLevelWrapper dh = before != null && before.client == level ? before.world : DhCoarseArchive.findLevel(level);
        if (dh == null) return;
        minY = dh.getMinHeight();
        int radius = Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.get() * 16;
        var window = Window.around(eye.x, eye.z, shift(radius));
        if (before == null || !window.equals(before.window) || !sun.equals(before.sun))
            wanted = new Request(level, dh, window, sun);
        if (pending == null) pending = WORKER.scheduleWithFixedDelay(READER::step, 0, 40, TimeUnit.MILLISECONDS);
        var result = ready;
        long now = System.nanoTime();
        if (result == null || result.client != level || now - fadeStart < (long) (FADE * 1e9)) return;
        ready = null;
        try {
            int target = 1 - current;
            resources();
            if (staging == null) staging = MemoryUtil.memAlloc(SIZE * SIZE * 2);
            staging.clear();
            staging.put(result.heights).flip();
            TextureUpload.write(RenderSystem.getDevice().createCommandEncoder(), TEXTURES[target], staging, 0, 0, SIZE, SIZE);
            WINDOWS[target] = result.window; BANDS[target] = result.band;
            current = target; fadeStart = now;
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.error("Far shadow heights could not be written; far terrain keeps open-sky light", failure);
            failed = true; clear();
        }
    }

    private static void resources() {
        var device = RenderSystem.getDevice();
        for (int i = 0; i < 2; i++) {
            if (TEXTURES[i] != null) continue;
            TEXTURES[i] = device.createTexture("Sunsun Lantern far shadow heights " + i,
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RG8_UNORM, SIZE, SIZE, 1, 1);
            VIEWS[i] = device.createTextureView(TEXTURES[i]);
        }
    }

    /** Two ivec4 windows (corner cell x and z, cell shift, cells a side or zero) and a vec4: the share of the
     * first window's shadows shown, the two edge widths in blocks, and the world's floor. */
    public static void uniforms(ByteBuffer out) {
        float weight = (float) Math.clamp((System.nanoTime() - fadeStart) / (FADE * 1e9), 0, 1);
        for (int i = 0; i < 2; i++) {
            var window = WINDOWS[i == 0 ? current : 1 - current];
            if (window == null) out.putInt(0).putInt(0).putInt(0).putInt(0);
            else out.putInt(window.x).putInt(window.z).putInt(window.shift).putInt(SIZE);
        }
        if (WINDOWS[1 - current] == null) weight = 1;
        out.putFloat(weight).putFloat(BANDS[current]).putFloat(BANDS[1 - current]).putFloat(minY);
    }

    public static void bind(RenderPass pass) {
        // Until a square has been written its window is empty and the shader reads neither texture.
        resources();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternFarShadow0", VIEWS[current], nearest);
        pass.setUniform("LanternFarShadow1", VIEWS[1 - current], nearest);
    }

    static void clear() {
        world = null; wanted = null; ready = null;
        WINDOWS[0] = WINDOWS[1] = null; fadeStart = 0;
        if (pending != null) { pending.cancel(false); pending = null; }
    }

    static void close() {
        clear();
        for (int i = 0; i < 2; i++) {
            if (VIEWS[i] != null) VIEWS[i].close();
            if (TEXTURES[i] != null) TEXTURES[i].close();
            VIEWS[i] = null; TEXTURES[i] = null;
        }
        if (staging != null) { MemoryUtil.memFree(staging); staging = null; }
        failed = false;
    }

    /** Worker only: the tops of the square, the sections read into it, and what was last published. */
    private static final class Reader {
        private record Section(int x, int z) {}
        private Request applied;
        private final float[] tops = new float[SIZE * SIZE], shadow = new float[SIZE * SIZE];
        private final boolean[] read = new boolean[SECTIONS * SECTIONS];
        private ArrayList<Section> order = new ArrayList<>();
        private boolean dirty, reported;
        private int nextBackground;
        private long backgroundDue, published;

        void step() {
            var request = wanted;
            if (request == null) { applied = null; return; }
            try {
                if (applied == null || applied.client != request.client || !applied.window.equals(request.window)) move(request);
                else if (!applied.sun.equals(request.sun)) dirty = true;
                applied = request;
                long start = System.nanoTime();
                boolean waiting = false;
                for (var section : order) {
                    if (read[section.x + SECTIONS * section.z]) continue;
                    if (System.nanoTime() - start > STEP_NS || !readSection(request, section)) { waiting = true; break; }
                }
                if (!waiting && start - backgroundDue >= 0 && !order.isEmpty()) {
                    backgroundDue = start + BACKGROUND_INTERVAL;
                    readSection(request, order.get(nextBackground));
                    nextBackground = (nextBackground + 1) % order.size();
                }
                // One result waits at a time; a newer one is made when the render thread has taken it.
                if (dirty && ready == null && (!waiting || start - published >= PARTIAL_INTERVAL)) publish(request, start);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable failure) {
                // An error would end the schedule without a word.
                if (!reported) {
                    LanternClient.LOGGER.warn("Far shadow heights could not be read; far terrain keeps open-sky light", failure);
                    reported = true;
                }
            }
        }

        /** Keeps the cells both squares hold and has the sections that entered read. */
        private void move(Request request) {
            var next = request.window;
            var before = applied == null || applied.client != request.client ? null : applied.window;
            float[] kept = before != null && before.shift == next.shift ? tops.clone() : null;
            boolean[] keptRead = kept != null ? read.clone() : null;
            Arrays.fill(tops, FarShadowField.NONE);
            Arrays.fill(read, false);
            if (kept != null) {
                int dx = next.x - before.x, dz = next.z - before.z;
                for (int z = 0; z < SIZE; z++) {
                    int fromZ = z + dz;
                    if (fromZ < 0 || fromZ >= SIZE) continue;
                    int x0 = Math.max(0, -dx), x1 = Math.min(SIZE, SIZE - dx);
                    if (x1 > x0) System.arraycopy(kept, x0 + dx + SIZE * fromZ, tops, x0 + SIZE * z, x1 - x0);
                }
                for (int z = 0; z < SECTIONS; z++) for (int x = 0; x < SECTIONS; x++) {
                    int fromX = x + dx / 64, fromZ = z + dz / 64;
                    read[x + SECTIONS * z] = fromX >= 0 && fromZ >= 0 && fromX < SECTIONS && fromZ < SECTIONS
                        && keptRead[fromX + SECTIONS * fromZ];
                }
            }
            order = new ArrayList<>();
            for (int z = 0; z < SECTIONS; z++) for (int x = 0; x < SECTIONS; x++) order.add(new Section(x, z));
            order.sort(Comparator.comparingInt(at -> Math.max(Math.abs(2 * at.x + 1 - SECTIONS), Math.abs(2 * at.z + 1 - SECTIONS))));
            nextBackground = 0;
            dirty = true;
        }

        /** @return false when Distant Horizons refused: asked again at the next step */
        private boolean readSection(Request request, Section section) throws Exception {
            var window = request.window;
            float[] cells = DhCoarseArchive.readTops(request.world, window.shift, (window.x >> 6) + section.x,
                (window.z >> 6) + section.z);
            if (cells == null) return false;
            read[section.x + SECTIONS * section.z] = true;
            for (int z = 0; z < 64; z++) {
                int at = section.x * 64 + SIZE * (section.z * 64 + z);
                for (int x = 0; x < 64; x++) if (tops[at + x] != cells[x + 64 * z]) { tops[at + x] = cells[x + 64 * z]; dirty = true; }
            }
            return true;
        }

        private void publish(Request request, long now) {
            var sun = request.sun;
            float cell = 1 << request.window.shift;
            FarShadowField.shadow(tops, SIZE, cell, sun.x(), sun.y(), sun.z(), shadow);
            byte[] heights = new byte[SIZE * SIZE * 2];
            for (int i = 0; i < shadow.length; i++) {
                // Sixteenths of a block above the world's floor; zero where nothing shades.
                int packed = shadow[i] <= 0 ? 0 : Math.min(65535, Math.round(shadow[i] * 16));
                heights[2 * i] = (byte) (packed >> 8); heights[2 * i + 1] = (byte) packed;
            }
            double flat = Math.hypot(sun.x(), sun.z());
            // The height a shadow loses over one cell: its edge is that soft.
            float drop = flat < 1e-6 ? 2 : (float) (cell * sun.y() / flat);
            ready = new Result(request.client, request.window, Math.clamp(drop, 0.25f, 2f), heights);
            dirty = false; published = now;
            if (TIMING) {
                int known = 0;
                for (float top : tops) if (top != FarShadowField.NONE) known++;
                LanternClient.LOGGER.info("GI far shadows ns={} window={} known={} computeNs={}", now, request.window, known,
                    System.nanoTime() - now);
            }
        }
    }
}
