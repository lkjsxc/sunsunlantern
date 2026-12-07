package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.PublicationPasses;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Matched synthetic CPU transport probe; no Minecraft mesh, GPU, or display timing. */
public final class CoarseLawProbe {
    private static final int WARM_KEYS = 4, TAKES = 2, SIZE = 32;
    private static final int LIGHT = VoxelTransport.DIFFUSE | 0x999999;
    private static final int GRAY = VoxelTransport.DIFFUSE | 0x4c4c4c;
    private static final int[] DISTANCES = {6, 10, 16, 24};
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private record Receiver(String name, int x, int y, int z) {}
    private static final List<Receiver> RECEIVERS = List.of(
        new Receiver("sky", 30, 160, 10), new Receiver("roof", -5, 160, 6),
        new Receiver("torch_blocked", 16, 160, -13), new Receiver("torch_lit", 22, 160, -13),
        new Receiver("doorway_bounce", 31, 160, 3));

    private static final class World implements Scene {
        private static final int WIDTH = 128, HEIGHT = 80;
        private final int[] cells = new int[WIDTH * WIDTH * HEIGHT];
        private final int[] tops = new int[WIDTH * WIDTH];
        private List<Emitter> lights;
        World() {
            java.util.Arrays.fill(tops, 127);
            box(-32, 160, -18, 34, 160, 34, LIGHT);
            box(-25, 167, -9, 24, 168, 23, GRAY);
            box(18, 161, -16, 18, 165, -10, GRAY);
            // Small side room. A one-block western doorway is its only opening.
            box(28, 161, -5, 28, 166, 5, LIGHT);
            box(34, 161, -5, 34, 166, 5, LIGHT);
            box(28, 161, -5, 34, 166, -5, LIGHT);
            box(28, 161, 5, 34, 166, 5, LIGHT);
            box(28, 166, -5, 34, 166, 5, LIGHT);
            shutter(false);
            lights = List.of(
                new Emitter(20.5, 162.6, -12.5, 2.2f, 1.166f, 0.44f),
                new Emitter(26.5, 162.5, 0.5, 2.2f, 1.166f, 0.44f));
            rebuildTops();
        }
        void box(int x0, int y0, int z0, int x1, int y1, int z1, int material) {
            for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++)
                for (int x = x0; x <= x1; x++) cells[index(x,y,z)] = material;
        }
        void shutter(boolean closed) {
            box(28, 161, 0, 28, 163, 0, closed ? LIGHT : VoxelTransport.AIR);
            rebuildTops();
        }
        private void rebuildTops() {
            for (int z = -64; z < 64; z++) for (int x = -64; x < 64; x++) {
                int top = 207;
                while (top >= 128 && cell(x, top, z) == VoxelTransport.AIR) top--;
                tops[x + 64 + WIDTH * (z + 64)] = top;
            }
        }
        private int index(int x, int y, int z) { return x + 64 + WIDTH * (z + 64 + WIDTH * (y - 128)); }
        private boolean known(int x, int y, int z) {
            return x >= -64 && x < 64 && z >= -64 && z < 64 && y >= 128 && y < 208;
        }
        @Override public int cell(int x, int y, int z) {
            return known(x,y,z) ? cells[index(x,y,z)] : VoxelTransport.UNKNOWN;
        }
        @Override public boolean openSky(int x, int y, int z) {
            return known(x,y,z) && y > tops[x + 64 + WIDTH * (z + 64)];
        }
        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
    }

    private record Result(long workNs, int slices, long firstBandNs, long primaryRays,
                          long visibilityRays, long bytes, String fullHash, String transportHash) {}
    private record Value(float[] incident, float sky, boolean sunlit, boolean present) {}
    private static final Field STATES;
    private static final Method DETAIL;
    static {
        try {
            STATES = DiffuseField.class.getDeclaredField("states");
            STATES.setAccessible(true);
            Method detail;
            try { detail = DiffuseField.class.getMethod("sunDetail", int.class, int.class, int.class, int.class); }
            catch (NoSuchMethodException absent) { detail = null; }
            DETAIL = detail;
        } catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
    }

    private static Result finish(DiffuseField field, Quality quality, boolean cold) throws Exception {
        short[][] rows = new short[SIZE * SIZE][];
        long beforePrimary = field.primaryRays(), beforeVisibility = field.visibilityRays();
        long work = 0, first = -1;
        int slices = 0;
        var passes = cold ? PublicationPasses.COLD : PublicationPasses.WARM;
        while (!field.complete()) {
            long start = System.nanoTime();
            var bands = field.advance(passes.sliceBudgetNs(quality), passes);
            work += System.nanoTime() - start;
            slices++;
            for (var band : bands) {
                if (first < 0) first = work;
                if (band.sweep() == quality.finalSweep()) rows[band.y() * SIZE + band.z()] = band.texels();
            }
            if (slices > 100_000) throw new IllegalStateException("near worker starved");
        }
        return new Result(work, slices, first, field.primaryRays() - beforePrimary,
            field.visibilityRays() - beforeVisibility, field.bufferBytes(), hash(rows, false), hash(rows, true));
    }

    private static String hash(short[][] rows, boolean normalizeDetail) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        var bytes = ByteBuffer.allocate(SIZE * 6 * DiffuseField.LAYERS * 4 * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short[] row : rows) {
            bytes.clear();
            for (int i = 0; i < bytes.capacity() / 2; i++) {
                short value = row == null || normalizeDetail && i % 20 == 11 ? 0 : row[i];
                bytes.putShort(value);
            }
            digest.update(bytes.array());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Value value(DiffuseField field, Domain domain, Receiver receiver) throws Exception {
        if (domain.face(receiver.x, receiver.y, receiver.z, 1) < 0) return new Value(new float[9], 0, false, false);
        int slot = ((Math.floorMod(receiver.y,SIZE) * SIZE + Math.floorMod(receiver.z,SIZE)) * SIZE
            + Math.floorMod(receiver.x,SIZE)) * 6 + 1;
        Object state = ((Object[]) STATES.get(field))[slot];
        if (state == null) return new Value(new float[9],0,false,false);
        Field sky = state.getClass().getDeclaredField("directSky");
        Field sunlit = state.getClass().getDeclaredField("sunlit");
        sky.setAccessible(true); sunlit.setAccessible(true);
        return new Value(field.incident(receiver.x, receiver.y, receiver.z, 1),
            sky.getFloat(state), sunlit.getBoolean(state), true);
    }

    private static final class Coarse {
        final Object field;
        final Method advance, complete, restart, incident, snapshot, primary, visibility, memory, groups, faces;
        Coarse(Scene scene, Sun sun, Quality quality) throws Exception {
            Class<?> type = Class.forName("io.github.lkjsxc.sunsunlantern.core.CoarseField");
            Class<?> bounds = Class.forName(type.getName() + "$Bounds");
            Object domain = bounds.getConstructor(int.class,int.class,int.class,int.class,int.class,int.class)
                .newInstance(-48,144,-48,96,32,96);
            field = type.getConstructor(Scene.class,bounds,Sun.class,Quality.class).newInstance(scene,domain,sun,quality);
            advance = type.getMethod("advance",long.class); complete = type.getMethod("complete");
            restart = type.getMethod("restart",Scene.class,Sun.class);
            incident = type.getMethod("incident",int.class,int.class,int.class,int.class);
            snapshot = type.getMethod("snapshot"); primary = type.getMethod("primaryRays");
            visibility = type.getMethod("visibilityRays"); memory = type.getMethod("approximateBytes");
            groups = type.getMethod("groupCount"); faces = type.getMethod("faceCount");
        }
        long number(Method method) throws Exception { return ((Number)method.invoke(field)).longValue(); }
        void restart(Scene scene, Sun sun) throws Exception { restart.invoke(field,scene,sun); }
        Result finish() throws Exception {
            long work = 0, p = number(primary), v = number(visibility);
            int slices = 0;
            while (!(Boolean)complete.invoke(field)) {
                long start = System.nanoTime();
                advance.invoke(field,500_000L);
                work += System.nanoTime() - start;
                if (++slices > 100_000) throw new IllegalStateException("coarse worker starved");
            }
            return new Result(work,slices,work,number(primary)-p,number(visibility)-v,number(memory),"","");
        }
        Value value(Receiver receiver) throws Exception {
            var snap = snapshot.invoke(field);
            var samples = (List<?>)snap.getClass().getMethod("samples").invoke(snap);
            for (var sample : samples) {
                Class<?> type = sample.getClass();
                if (((Number)type.getMethod("normal").invoke(sample)).intValue() != 1) continue;
                for (var member : (List<?>)type.getMethod("members").invoke(sample)) {
                    Class<?> mt = member.getClass();
                    if (((Number)mt.getMethod("x").invoke(member)).intValue() == receiver.x
                        && ((Number)mt.getMethod("y").invoke(member)).intValue() == receiver.y
                        && ((Number)mt.getMethod("z").invoke(member)).intValue() == receiver.z) {
                        return new Value((float[])incident.invoke(field,receiver.x,receiver.y,receiver.z,1),
                            ((Number)type.getMethod("skyVisibility").invoke(sample)).floatValue(),
                            (Boolean)mt.getMethod("sunlit").invoke(member), true);
                    }
                }
            }
            return new Value(new float[9],0,false,false);
        }
    }

    private static String componentsHeader() {
        return "directional_r,directional_g,directional_b,sky_r,sky_g,sky_b,emitter_r,emitter_g,emitter_b,"
            + "bounce1_r,bounce1_g,bounce1_b,higher_r,higher_g,higher_b,sum_r,sum_g,sum_b,"
            + "albedo_r,albedo_g,albedo_b,surface_r,surface_g,surface_b";
    }
    private static void row(PrintWriter out, List<Object> fields) {
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) out.print(',');
            out.print(fields.get(i));
        }
        out.println();
    }
    private static void components(List<Object> row, World world, Receiver receiver, Sun sun, Value value) {
        float solar = value.sunlit ? (float)sun.y() * sun.power() : 0;
        float sky = sun.skyPower() * value.sky;
        float[] beam = {sun.red(),sun.green(),sun.blue()}, skyColor = {sun.skyRed(),sun.skyGreen(),sun.skyBlue()};
        double[] directional = new double[3], diffuse = new double[3], total = new double[3], albedo = new double[3];
        for (int c = 0; c < 3; c++) { directional[c] = solar * beam[c]; row.add(directional[c]); }
        for (int c = 0; c < 3; c++) { diffuse[c] = sky * skyColor[c]; row.add(diffuse[c]); }
        for (int c = 0; c < 3; c++) row.add(value.incident[c] - directional[c] - diffuse[c]);
        for (int c = 3; c < 9; c++) row.add(value.incident[c]);
        for (int c = 0; c < 3; c++) { total[c] = value.incident[c]+value.incident[3+c]+value.incident[6+c]; row.add(total[c]); }
        for (int c = 0; c < 3; c++) { albedo[c] = VoxelTransport.albedo(world.cell(receiver.x,receiver.y,receiver.z),c); row.add(albedo[c]); }
        for (int c = 0; c < 3; c++) row.add(total[c] * albedo[c]);
    }

    private static void runNear(PrintWriter out, String arm, String revision, World world,
                                String scenario, Quality quality, int take) throws Exception {
        int time = scenario.equals("day") ? 4000 : 18000;
        for (var receiver : RECEIVERS) for (int distance : DISTANCES) {
            int cameraX = receiver.x - distance, cameraY = 163, cameraZ = receiver.z;
            var domain = new Domain((cameraX & ~7)-12,(cameraY & ~7)-10,(cameraZ & ~7)-12,SIZE);
            var quantizer = new CelestialGiKey();
            DiffuseField field = null;
            for (int key = 0; key <= WARM_KEYS; key++) {
                int tick = time + key * 120;
                var frame = CelestialModel.evaluate(tick,0,0,0);
                quantizer.update(frame);
                Sun sun = quantizer.transport();
                if (field == null) field = new DiffuseField(world,domain,sun,quality);
                else field.restart(world,sun,new DirtyRegions());
                if (DETAIL != null) DETAIL.invoke(field,cameraX,cameraY,cameraZ,key % 4);
                Result result = finish(field,quality,key == 0);
                Value value = value(field,domain,receiver);
                var fields = new ArrayList<Object>(List.of(arm,revision,scenario,quality,take,key,tick,
                    quantizer.timeBin()*CelestialGiKey.TIME_STEP,frame.primaryBody(),receiver.name,distance,
                    receiver.x,receiver.y,receiver.z,cameraX,cameraY,cameraZ,domain.x(),domain.y(),domain.z(),
                    value.present,value.sky,value.sunlit,result.workNs/1e6,result.slices,result.firstBandNs/1e6,
                    result.bytes,result.primaryRays,result.visibilityRays,result.fullHash,result.transportHash));
                components(fields,world,receiver,sun,value);
                row(out,fields);
            }
        }
        out.flush();
    }

    private static void runCoarse(PrintWriter out, String arm, String revision, World world,
                                  String scenario, Quality quality, int take) throws Exception {
        int time = scenario.equals("day") ? 4000 : 18000;
        var quantizer = new CelestialGiKey();
        Coarse coarse = null;
        for (int key = 0; key <= WARM_KEYS; key++) {
            int tick = time + key*120;
            var frame = CelestialModel.evaluate(tick,0,0,0);
            quantizer.update(frame);
            Sun sun = quantizer.transport();
            if (coarse == null) coarse = new Coarse(world,sun,quality);
            else coarse.restart(world,sun);
            Result result = coarse.finish();
            for (var receiver : RECEIVERS) {
                Value value = coarse.value(receiver);
                long publishedBytes = coarse.number(coarse.memory);
                for (int distance : DISTANCES) {
                    var fields = new ArrayList<Object>(List.of(arm,revision,scenario,quality,take,key,tick,
                        quantizer.timeBin()*CelestialGiKey.TIME_STEP,frame.primaryBody(),receiver.name,distance,
                        receiver.x,receiver.y,receiver.z,value.present,value.sky,value.sunlit,result.workNs/1e6,
                        result.slices,result.bytes,publishedBytes-result.bytes,
                        coarse.number(coarse.groups),coarse.number(coarse.faces),result.primaryRays,result.visibilityRays));
                    components(fields,world,receiver,sun,value);
                    row(out,fields);
                }
            }
        }
        out.flush();
    }

    private static void controls(Path output, String arm, String revision, boolean hasCoarse) throws Exception {
        try (var out = new PrintWriter(Files.newBufferedWriter(output.resolve("controls.csv")))) {
            out.println("arm,revision,quality,route,door_closed,witness,present,sky_visibility,sunlit,"+componentsHeader());
            var world = new World();
            for (var quality : Quality.values()) for (boolean closed : List.of(false,true)) {
                world.shutter(closed);
                Coarse coarse = hasCoarse ? new Coarse(world,DARK,quality) : null;
                if (coarse != null) coarse.finish();
                for (var receiver : RECEIVERS) {
                    int cameraX = receiver.x-6;
                    var domain = new Domain((cameraX&~7)-12,150,(receiver.z&~7)-12,SIZE);
                    var near = new DiffuseField(world,domain,DARK,quality);
                    finish(near,quality,true);
                    for (String route : hasCoarse ? List.of("near","coarse") : List.of("near")) {
                        Value value = route.equals("near") ? value(near,domain,receiver) : coarse.value(receiver);
                        var fields = new ArrayList<Object>(List.of(arm,revision,quality,route,closed,receiver.name,
                            value.present,value.sky,value.sunlit));
                        components(fields,world,receiver,DARK,value);
                        row(out,fields);
                    }
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3 && (args.length != 4 || !args[3].equals("--coarse-only")))
            throw new IllegalArgumentException("arm revision output-directory [--coarse-only]");
        boolean coarseOnly = args.length == 4;
        String arm = args[0], revision = args[1];
        Path output = Path.of(args[2]);
        Files.createDirectories(output);
        boolean hasCoarse;
        try { Class.forName("io.github.lkjsxc.sunsunlantern.core.CoarseField"); hasCoarse = true; }
        catch (ClassNotFoundException absent) { hasCoarse = false; }
        if (coarseOnly && !hasCoarse) throw new IllegalStateException("coarse class was not compiled");
        var world = new World();
        // One unrecorded source change per tier/scenario before measured arms.
        for (var quality : Quality.values()) for (String scenario : List.of("day","night")) {
            var sun = CelestialModel.evaluate(scenario.equals("day")?4000:18000,0,0,0).transport();
            if (!coarseOnly) {
                var near = new DiffuseField(world,new Domain(-28,150,-12,32),sun,quality);
                finish(near,quality,true); near.restart(world,sun,new DirtyRegions()); finish(near,quality,false);
            }
            if (hasCoarse) { var coarse = new Coarse(world,sun,quality); coarse.finish(); coarse.restart(world,sun); coarse.finish(); }
        }
        try (var near = coarseOnly ? null : new PrintWriter(Files.newBufferedWriter(output.resolve("near.csv")));
             var coarse = new PrintWriter(Files.newBufferedWriter(output.resolve("coarse.csv")))) {
            if (near != null) near.println("arm,revision,scenario,quality,take,key,tick,quantized_tick,body,witness,distance,"
                +"x,y,z,camera_x,camera_y,camera_z,domain_x,domain_y,domain_z,present,sky_visibility,sunlit,"
                +"worker_ms,slices,first_band_work_ms,solver_bytes,primary_rays,visibility_rays,full_sha256,transport_sha256,"
                +componentsHeader());
            coarse.println("arm,revision,scenario,quality,take,key,tick,quantized_tick,body,witness,distance,"
                +"x,y,z,present,sky_visibility,sunlit,worker_ms,slices,solver_bytes,snapshot_bytes,groups,faces,"
                +"primary_rays,visibility_rays,"+componentsHeader());
            for (var quality : Quality.values()) for (String scenario : List.of("day","night"))
                for (int take=0;take<TAKES;take++) {
                    if (!coarseOnly) runNear(near,arm,revision,world,scenario,quality,take);
                    if (hasCoarse) runCoarse(coarse,arm,revision,world,scenario,quality,take);
                    System.out.println(arm+" "+quality+" "+scenario+" take "+take+" complete");
                }
        }
        controls(output,arm,revision,hasCoarse);
        Files.writeString(output.resolve("runtime.txt"),System.getProperty("java.runtime.version")+"\n"
            +"warm_keys="+WARM_KEYS+" takes="+TAKES+" detail="+(DETAIL!=null)+" coarse="+hasCoarse+" coarse_only="+coarseOnly+"\n");
        System.out.println("done "+output);
    }
}
