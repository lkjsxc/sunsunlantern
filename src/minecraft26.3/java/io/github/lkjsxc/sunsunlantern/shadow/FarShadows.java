package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.FarSun;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import org.lwjgl.system.MemoryUtil;

/**
 * Sun shadows for far terrain that shows no tile: past the tiles' reach, and inside it
 * until a tile is solved. There the light is the open-sky model, which lit every face the Sun's cosine
 * reached, so a far valley had no shaded side until the camera had been near it. The shadows come from
 * the provider's merged heights over its whole render distance, read off the
 * render thread; one pass a Sun gives the height under which each cell is shaded
 * ({@link FarShadowField}), and a fragment compares its own height with it.
 *
 * <p>The square is {@link #SIZE} cells wide and follows the camera in steps of a stored section, 64
 * cells. A cell is as many blocks as it takes for the square to hold the render distance: two at the
 * pack's 24 chunks, sixteen at 256. Each change is written whole to the texture not shown and faded to.
 *
 * <p>The same heights go to the solver with the Sun they were made for ({@link #attach}, {@link FarSun}):
 * its Sun ray ends after 56 blocks, and from there the far terrain decides, so a hill's long shadow lies
 * on near faces and tiles as it does on the terrain past them.
 */
public final class FarShadows {
    public static final int SIZE = 512;
    /** Bytes {@link #uniforms} writes: two windows and the state, std140. */
    public static final int UNIFORM_BYTES = 48;
    private static final int SECTIONS = SIZE / 64;
    private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("sunsunlantern.farShadows", "true"));
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final long STEP_NS = TimeUnit.MILLISECONDS.toNanos(8);
    /** A section is read again this often, in turn, for newly generated or changed terrain. */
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
    /** @param reach blocks around the square's centre in which a solve may ask for the Sun */
    private record Request(TerrainProvider.Heights source, Window window, Sun sun, float floor, int reach) {}
    record Result(TerrainProvider.Heights source, Window window, float band, byte[] heights, Sun sun, FarSun far) {}
    /** How long a Sun may wait for its heights before it goes on without them. */
    private static final long ATTACH_NS = TimeUnit.SECONDS.toNanos(2);

    /** The square's tops as last read, never written again. */
    private record Tops(TerrainProvider.Heights source, Window window, float[] cells) {}
    // A read can wait for seconds on terrain generation, and a new Sun must not wait
    // with it for its shadows: they are made on a thread of their own from the tops read so far.
    private static final ScheduledExecutorService SHADER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern far shadow Sun");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private static volatile Request wanted;
    private static volatile Tops heights;
    // The newest result; and the newest whose heights the render thread has not written yet.
    private static volatile Result latest;
    private static final AtomicReference<Result> READY = new AtomicReference<>();
    private static Future<?> shading;
    private static final Shader SHADOWS = new Shader();
    // Render thread: the Sun last handed to the solver, and when the wanted direction last changed.
    private static Sun attached;
    private static long directionSince;
    private static Future<?> pending;
    private static final Reader READER = new Reader();
    // Render thread.
    private static final GpuTexture[] TEXTURES = new GpuTexture[2];
    private static final GpuTextureView[] VIEWS = new GpuTextureView[2];
    private static final Window[] WINDOWS = new Window[2];
    private static final float[] BANDS = new float[2];
    private static ClientLevel world;
    private static TerrainProvider provider;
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

    /** Sixteenths of a block above the world's floor. Zero where nothing shades. */
    static byte[] pack(float[] shadow) {
        byte[] packed = new byte[shadow.length * 2];
        for (int i = 0; i < shadow.length; i++) {
            int height = shadow[i] <= 0 ? 0 : Math.min(65535, Math.round(shadow[i] * 16));
            packed[2 * i] = (byte) (height >> 8); packed[2 * i + 1] = (byte) height;
        }
        return packed;
    }

    /**
     * The Sun the solver may be given for {@code raw}: with the far terrain's heights for its direction.
     * Until those are made, a step of the worker later, it is the Sun given before, so that no solve
     * pairs one Sun's direction with another's shadows.
     *
     * @param reach blocks from the camera within which solves are made
     */
    static Sun attach(TerrainProvider terrain, ClientLevel level, BlockPos camera, Sun raw, int reach) {
        if (!ENABLED || failed || terrain == null || !terrain.enabled()) { clear(); return raw; }
        if (world != level || terrain != provider) { clear(); world = level; provider = terrain; }
        var before = wanted;
        var source = before == null ? terrain.heights(level) : before.source;
        if (source == null) return raw;
        minY = source.floor();
        var window = Window.around(camera.getX(), camera.getZ(), shift(source.radiusBlocks()));
        long now = System.nanoTime();
        if (before == null || !raw.sameDirection(before.sun)) directionSince = now;
        if (before == null || !window.equals(before.window) || !raw.sameDirection(before.sun) || reach != before.reach)
            wanted = new Request(source, window, raw, minY, reach);
        if (pending == null) pending = WORKER.scheduleWithFixedDelay(READER::step, 0, 40, TimeUnit.MILLISECONDS);
        if (shading == null) shading = SHADER.scheduleWithFixedDelay(SHADOWS::step, 0, 40, TimeUnit.MILLISECONDS);
        var held = latest;
        if (held != null && held.source == source && held.sun.sameDirection(raw)) return attached = raw.withFar(held.far);
        return attached != null && now - directionSince < ATTACH_NS ? attached : raw;
    }

    /** Render thread. Never upload a texture completed by an earlier session. */
    static Result takeReady() {
        var result = READY.getAndSet(null);
        var current = wanted;
        return result != null && current != null && result.source == current.source ? result : null;
    }

    /** Each frame the far terrain may be drawn: writes heights that have been made since. */
    static void update(ClientLevel level) {
        if (!ENABLED || failed || world != level) return;
        long now = System.nanoTime();
        if (now - fadeStart < (long) (FADE * 1e9)) return;
        var result = takeReady();
        if (result == null) return;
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
        world = null; provider = null; wanted = null; heights = null; latest = null; attached = null;
        READY.set(null);
        WINDOWS[0] = WINDOWS[1] = null; fadeStart = 0;
        if (pending != null) { pending.cancel(false); pending = null; }
        if (shading != null) { shading.cancel(false); shading = null; }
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

    /** Its own thread: the shadows of the tops last read, for the Sun last wanted. */
    private static final class Shader {
        private Tops done;
        private Sun doneSun;
        // The far terrain last handed out and its Sun: handed out again while it shades the same.
        private FarSun held;
        private Sun heldSun;
        private final float[] shadow = new float[SIZE * SIZE];
        private boolean reported;

        void step() {
            var request = wanted;
            var tops = heights;
            if (request == null) { done = null; doneSun = null; held = null; heldSun = null; return; }
            if (tops == null || tops.source != request.source) return;
            var sun = request.sun;
            if (tops == done && doneSun.sameDirection(sun)) return;
            try {
                long start = System.nanoTime();
                var window = tops.window;
                float cell = 1 << window.shift;
                FarShadowField.shadow(tops.cells, SIZE, cell, sun.x(), sun.y(), sun.z(), shadow);
                byte[] packed = pack(shadow);
                double flat = Math.hypot(sun.x(), sun.z());
                // The height a shadow loses over one cell: its edge is that soft.
                float drop = flat < 1e-6 ? 2 : (float) (cell * sun.y() / flat);
                var far = new FarSun(window.x, window.z, window.shift, SIZE, request.floor, tops.cells, shadow.clone());
                // A square that has moved, or terrain read since, is a new Sun to the solver only if it shades
                // otherwise where solves are made; a slack of a section covers the camera's place in the square.
                // Far terrain that shades nothing there is none: level country and a high Sun make no new Sun at all.
                int centerX = window.x + SIZE / 2, centerZ = window.z + SIZE / 2, radius = (request.reach >> window.shift) + 64;
                if (!far.shades(centerX, centerZ, radius)) far = null;
                else if (held != null && done.source == tops.source && heldSun.sameDirection(sun)
                    && held.sameShade(far, centerX, centerZ, radius)) far = held;
                held = far; heldSun = sun;
                var result = new Result(request.source, window, Math.clamp(drop, 0.25f, 2f), packed, sun, far);
                done = tops; doneSun = sun;
                // The world may have been left meanwhile.
                var current = wanted;
                if (current == null || current.source != request.source) return;
                latest = result; READY.set(result);
                if (TIMING) {
                    int known = 0;
                    for (float top : tops.cells) if (top != FarShadowField.NONE) known++;
                    LanternClient.LOGGER.info("GI far shadows ns={} window={} known={} far={} computeNs={}", start, window,
                        known, far == null ? "none" : Integer.toHexString(System.identityHashCode(far)), System.nanoTime() - start);
                }
            } catch (Throwable failure) {
                // An error would end the schedule without a word.
                if (!reported) {
                    LanternClient.LOGGER.warn("Far shadows could not be made; far terrain keeps open-sky light", failure);
                    reported = true;
                }
            }
        }
    }

    /** Worker only: the tops of the square, the sections read into it, and what was last handed to the shadows. */
    private static final class Reader {
        private record Section(int x, int z) {}
        private Request applied;
        private final float[] tops = new float[SIZE * SIZE], shadow = new float[SIZE * SIZE];
        private final boolean[] read = new boolean[SECTIONS * SECTIONS];
        private ArrayList<Section> order = new ArrayList<>();
        private boolean dirty, reported;
        private int first, nextBackground;
        private long backgroundDue, published;

        void step() {
            var request = wanted;
            if (request == null) { applied = null; return; }
            try {
                if (applied == null || applied.source != request.source || !applied.window.equals(request.window)) {
                    move(request);
                    // The cells both squares hold go on shading while the others are read.
                    hand(request, System.nanoTime());
                }
                applied = request;
                long start = System.nanoTime();
                if (dirty && start - published >= PARTIAL_INTERVAL) hand(request, start);
                while (first < order.size()) {
                    // Advance before the read so a refusal or exception cannot starve the next tile.
                    var section = order.get(first++);
                    if (read[section.x + SECTIONS * section.z]) continue;
                    if (!readSection(request, section, start + STEP_NS)) return;
                    if (dirty && System.nanoTime() - published >= PARTIAL_INTERVAL) hand(request, System.nanoTime());
                    if (System.nanoTime() - start > STEP_NS) return;
                }
                first = 0;
                if (start - backgroundDue >= 0 && !order.isEmpty()) {
                    backgroundDue = start + BACKGROUND_INTERVAL;
                    var section = order.get(nextBackground);
                    nextBackground = (nextBackground + 1) % order.size();
                    if (read[section.x + SECTIONS * section.z]) readSection(request, section, start + STEP_NS);
                }
                if (dirty) hand(request, System.nanoTime());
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
            if (LIVE != null) synchronized (LIVE) {
                var active = wanted;
                if (active != null && active.source == request.source) LIVE.mark(Kind.HEIGHT_WINDOW, next.shift,
                    next.x >> 6, (int) request.floor, next.z >> 6, SECTIONS);
            }
            var before = applied == null || applied.source != request.source ? null : applied.window;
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
            first = nextBackground = 0;
            dirty = true;
        }

        /** @return false when the provider refused. Retry on the next pass. */
        private boolean readSection(Request request, Section section, long deadline) throws Exception {
            var window = request.window;
            var cells = request.source.read(window.shift, (window.x >> 6) + section.x,
                (window.z >> 6) + section.z);
            var current = wanted;
            if (LIVE != null) synchronized (LIVE) {
                var active = wanted;
                if (active != null && active.source == request.source) LIVE.height(window.shift,
                    (window.x >> 6) + section.x, (int) request.floor, (window.z >> 6) + section.z, cells, deadline);
            }
            if (cells == null || current == null || current.source != request.source) return false;
            read[section.x + SECTIONS * section.z] = true;
            for (int z = 0; z < 64; z++) {
                int at = section.x * 64 + SIZE * (section.z * 64 + z);
                for (int x = 0; x < 64; x++) {
                    float top = cells.top(x + 64 * z);
                    if (tops[at + x] != top) { tops[at + x] = top; dirty = true; }
                }
            }
            return true;
        }

        private void hand(Request request, long now) {
            var current = wanted;
            if (current == null || current.source != request.source) return;
            heights = new Tops(request.source, request.window, tops.clone());
            dirty = false; published = now;
        }
    }
}
