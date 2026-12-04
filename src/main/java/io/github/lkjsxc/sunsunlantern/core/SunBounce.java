package io.github.lkjsxc.sunsunlantern.core;

import java.util.ArrayList;
import java.util.List;

/** Diffuse, single-bounce transfer between exposed, axis-aligned terrain faces. */
public final class SunBounce {
    public static final int FACES = 6;
    public static final int MAX_SKY_COORD = 15 * 16;
    private static final int BUCKET_WIDTH = 4;
    private static final int RANGE = 10;
    private static final double RANGE_SQUARED = RANGE * RANGE;
    private static final double FACE_OFFSET = 0.501;
    private static final double DIFFUSE_REFLECTANCE = 0.45;
    private static final double MAX_SKY_LIFT = 0.92;
    private static final double[] LINEAR = new double[256];
    private static final int[] DAYLIGHT_ANGLES = {-52, -26, 0, 26, 52};
    private static final double[] SUN_X = new double[DAYLIGHT_ANGLES.length];
    private static final double[] SUN_Y = new double[DAYLIGHT_ANGLES.length];

    static {
        for (int i = 0; i < LINEAR.length; i++) {
            double s = i / 255.0;
            LINEAR[i] = s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
        }
        for (int i = 0; i < DAYLIGHT_ANGLES.length; i++) {
            double angle = Math.toRadians(DAYLIGHT_ANGLES[i]);
            SUN_X[i] = -Math.sin(angle);
            SUN_Y[i] = Math.cos(angle);
        }
    }

    // This order matches Minecraft's 3-D face index.
    private static final int[] NX = {0, 0, 0, 0, -1, 1};
    private static final int[] NY = {-1, 1, 0, 0, 0, 0};
    private static final int[] NZ = {0, 0, -1, 1, 0, 0};

    private SunBounce() {}

    public static byte[] calculate(VoxelVolume terrain) {
        return calculate(terrain, null);
    }

    /**
     * Produce the usual neutral sky lift and, if requested, two signed color differences per face.
     * Both outputs share donor and receiver visibility and the same diffuse transfer weights.
     */
    public static byte[] calculate(VoxelVolume terrain, byte[] color) {
        byte[] lighting = new byte[terrain.width * terrain.height * terrain.depth * FACES];
        int bucketsX = buckets(terrain.width);
        int bucketsY = buckets(terrain.height);
        int bucketsZ = buckets(terrain.depth);
        var donors = new ArrayList<ArrayList<Donor>>(bucketsX * bucketsY * bucketsZ);
        for (int i = 0; i < bucketsX * bucketsY * bucketsZ; i++) {
            donors.add(new ArrayList<>());
        }
        var receivers = new ArrayList<Receiver>();
        for (int y = 0; y < terrain.height; y++) {
            for (int z = 0; z < terrain.depth; z++) {
                for (int x = 0; x < terrain.width; x++) {
                    if (terrain.get(x, y, z) != VoxelVolume.OPAQUE) {
                        continue;
                    }
                    int rgb = color == null ? 0 : terrain.reflectance(x, y, z);
                    double red = LINEAR[(rgb >>> 16) & 255];
                    double green = LINEAR[(rgb >>> 8) & 255];
                    double blue = LINEAR[rgb & 255];
                    // Green map colors represent vegetation coverage. They overstate the
                    // saturation of diffuse reflection from a mix of stems, soil and leaves.
                    double chroma = 1.0 / (1.0 + 6.0 * Math.max(0, green - Math.max(red, blue)));
                    double redGreen = (red - green) * chroma;
                    double blueGreen = (blue - green) * chroma;
                    for (int n = 0; n < FACES; n++) {
                        if (terrain.get(x + NX[n], y + NY[n], z + NZ[n]) != VoxelVolume.AIR) {
                            continue;
                        }
                        var surface = new Face(x, y, z, n);
                        double incident = averageDaylight(terrain, surface);
                        if (incident > 0) {
                            donors.get(bucket(x, y, z, bucketsX, bucketsZ))
                                .add(new Donor(surface, incident, redGreen, blueGreen));
                        }
                        receivers.add(new Receiver(surface, incident));
                    }
                }
            }
        }

        for (Receiver sample : receivers) {
            Face receiver = sample.face;
            int index = terrain.index(receiver.x, receiver.y, receiver.z) * FACES + receiver.normal;
            double irradiance = irradianceAt(terrain, sample, donors, bucketsX, bucketsZ, color, index);
            // Encode transport into the game's nonlinear skylight lookup. Keep four sub-level bits.
            double skyLift = Math.min(MAX_SKY_LIFT, 4.0 * Math.sqrt(irradiance));
            lighting[index] = (byte) Math.round(MAX_SKY_COORD * skyLift);
        }
        return lighting;
    }

    private static double irradianceAt(VoxelVolume terrain, Receiver sample,
        List<ArrayList<Donor>> donors, int bucketsX, int bucketsZ, byte[] color, int index) {
        Face receiver = sample.face;
        double sum = 0;
        double redGreen = 0;
        double blueGreen = 0;
        int maxX = Math.min(terrain.width - 1, receiver.x + RANGE) / BUCKET_WIDTH;
        int maxY = Math.min(terrain.height - 1, receiver.y + RANGE) / BUCKET_WIDTH;
        int maxZ = Math.min(terrain.depth - 1, receiver.z + RANGE) / BUCKET_WIDTH;
        for (int by = Math.max(0, receiver.y - RANGE) / BUCKET_WIDTH; by <= maxY; by++) {
            for (int bz = Math.max(0, receiver.z - RANGE) / BUCKET_WIDTH; bz <= maxZ; bz++) {
                for (int bx = Math.max(0, receiver.x - RANGE) / BUCKET_WIDTH; bx <= maxX; bx++) {
                    for (Donor donor : donors.get((by * bucketsZ + bz) * bucketsX + bx)) {
                        double energy = transfer(terrain, donor, receiver);
                        sum += energy;
                        if (color != null && energy != 0.0) {
                            redGreen += energy * donor.redGreen;
                            blueGreen += energy * donor.blueGreen;
                        }
                    }
                }
            }
        }
        if (color != null && sum > 0) {
            // The same sun visibility used for donors limits the color correction
            // on a directly illuminated receiver. It survives a skylight step at an aperture.
            double shade = 1.0 - Math.min(1, sample.incident / 0.75);
            double weight = Math.min(1, 5.0 * Math.sqrt(sum)) * shade;
            color[index * 2] = signedColor(weight * (redGreen / sum + 0.19));
            color[index * 2 + 1] = signedColor(weight * (blueGreen / sum - 0.11));
        }
        return sum;
    }

    private static byte signedColor(double value) {
        return (byte) Math.round(127 * Math.clamp(value, -1, 1));
    }

    private static double averageDaylight(VoxelVolume terrain, Face face) {
        double sum = 0;
        for (int i = 0; i < DAYLIGHT_ANGLES.length; i++) {
            double incident = NX[face.normal] * SUN_X[i] + NY[face.normal] * SUN_Y[i];
            if (incident > 0 && terrain.clearRay(face.surfaceX(), face.surfaceY(), face.surfaceZ(),
                SUN_X[i] * VoxelVolume.SUN_RANGE, SUN_Y[i] * VoxelVolume.SUN_RANGE, 0, true)) {
                sum += incident;
            }
        }
        return sum / DAYLIGHT_ANGLES.length;
    }

    private static double transfer(VoxelVolume terrain, Donor source, Face receiver) {
        Face donor = source.face;
        double x = donor.surfaceX() - receiver.surfaceX();
        double y = donor.surfaceY() - receiver.surfaceY();
        double z = donor.surfaceZ() - receiver.surfaceZ();
        double distance = x * x + y * y + z * z;
        double facingReceiver = -(NX[donor.normal] * x + NY[donor.normal] * y + NZ[donor.normal] * z);
        double facingDonor = NX[receiver.normal] * x + NY[receiver.normal] * y + NZ[receiver.normal] * z;
        if (distance >= RANGE_SQUARED || distance < 0.04 || facingReceiver <= 0 || facingDonor <= 0
            || !terrain.clearRay(receiver.surfaceX(), receiver.surfaceY(), receiver.surfaceZ(), x, y, z, false)) {
            return 0;
        }
        double edge = Math.max(0, (Math.sqrt(distance) / RANGE - 0.55) / 0.45);
        double falloff = 1 - edge * edge * (3 - 2 * edge);
        return DIFFUSE_REFLECTANCE * source.incident * facingDonor * facingReceiver * falloff
            / (Math.PI * distance * Math.max(1, distance));
    }

    private static int bucket(int x, int y, int z, int bucketsX, int bucketsZ) {
        return ((y / BUCKET_WIDTH) * bucketsZ + z / BUCKET_WIDTH) * bucketsX + x / BUCKET_WIDTH;
    }

    private static int buckets(int length) {
        return (length + BUCKET_WIDTH - 1) / BUCKET_WIDTH;
    }

    private record Donor(Face face, double incident, double redGreen, double blueGreen) {}

    private record Receiver(Face face, double incident) {}

    private record Face(int x, int y, int z, int normal) {
        double surfaceX() {
            return x + 0.5 + NX[normal] * FACE_OFFSET;
        }

        double surfaceY() {
            return y + 0.5 + NY[normal] * FACE_OFFSET;
        }

        double surfaceZ() {
            return z + 0.5 + NZ[normal] * FACE_OFFSET;
        }
    }
}
