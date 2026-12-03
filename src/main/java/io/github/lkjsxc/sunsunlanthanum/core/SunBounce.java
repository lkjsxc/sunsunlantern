package io.github.lkjsxc.sunsunlanthanum.core;

import java.util.ArrayList;
import java.util.List;

/** Diffuse, single-bounce transfer between exposed, axis-aligned terrain faces. */
public final class SunBounce {
    public static final int FACES = 6;
    private static final int BUCKET_WIDTH = 4;
    private static final int RANGE = 7;
    private static final double RANGE_SQUARED = RANGE * RANGE;
    private static final double FACE_OFFSET = 0.501;

    // This order matches Minecraft's 3-D face index.
    private static final int[] NX = {0, 0, 0, 0, -1, 1};
    private static final int[] NY = {-1, 1, 0, 0, 0, 0};
    private static final int[] NZ = {0, 0, -1, 1, 0, 0};

    private SunBounce() {}

    public static byte[] calculate(VoxelVolume terrain, int angle, double strength) {
        byte[] lighting = new byte[terrain.width * terrain.height * terrain.depth * FACES];
        double radians = Math.toRadians(angle);
        double sunX = -Math.sin(radians);
        double sunY = Math.cos(radians);
        if (strength <= 0 || sunY < 0.18) {
            return lighting;
        }

        int bucketsX = buckets(terrain.width);
        int bucketsY = buckets(terrain.height);
        int bucketsZ = buckets(terrain.depth);
        var donors = new ArrayList<ArrayList<Face>>(bucketsX * bucketsY * bucketsZ);
        for (int i = 0; i < bucketsX * bucketsY * bucketsZ; i++) {
            donors.add(new ArrayList<>());
        }
        var receivers = new ArrayList<Face>();
        for (int y = 0; y < terrain.height; y++) {
            for (int z = 0; z < terrain.depth; z++) {
                for (int x = 0; x < terrain.width; x++) {
                    if (terrain.get(x, y, z) != VoxelVolume.OPAQUE) {
                        continue;
                    }
                    for (int n = 0; n < FACES; n++) {
                        if (terrain.get(x + NX[n], y + NY[n], z + NZ[n]) != VoxelVolume.AIR) {
                            continue;
                        }
                        double incident = NX[n] * sunX + NY[n] * sunY;
                        Face face = new Face(x, y, z, n, incident);
                        if (incident > 0 && terrain.clearRay(face.surfaceX(), face.surfaceY(), face.surfaceZ(),
                            sunX * VoxelVolume.SUN_RANGE, sunY * VoxelVolume.SUN_RANGE, 0, true)) {
                            donors.get(bucket(x, y, z, bucketsX, bucketsZ)).add(face);
                        } else {
                            receivers.add(face);
                        }
                    }
                }
            }
        }

        for (Face receiver : receivers) {
            double irradiance = irradianceAt(terrain, receiver, donors, bucketsX, bucketsZ);
            int blockLight = (int) Math.round(Math.min(10, 15 * Math.sqrt(irradiance * strength)));
            lighting[terrain.index(receiver.x, receiver.y, receiver.z) * FACES + receiver.normal] =
                (byte) blockLight;
        }
        return lighting;
    }

    private static double irradianceAt(VoxelVolume terrain, Face receiver,
                                       List<ArrayList<Face>> donors, int bucketsX, int bucketsZ) {
        double sum = 0;
        int maxX = Math.min(terrain.width - 1, receiver.x + RANGE) / BUCKET_WIDTH;
        int maxY = Math.min(terrain.height - 1, receiver.y + RANGE) / BUCKET_WIDTH;
        int maxZ = Math.min(terrain.depth - 1, receiver.z + RANGE) / BUCKET_WIDTH;
        for (int by = Math.max(0, receiver.y - RANGE) / BUCKET_WIDTH; by <= maxY; by++) {
            for (int bz = Math.max(0, receiver.z - RANGE) / BUCKET_WIDTH; bz <= maxZ; bz++) {
                for (int bx = Math.max(0, receiver.x - RANGE) / BUCKET_WIDTH; bx <= maxX; bx++) {
                    for (Face donor : donors.get((by * bucketsZ + bz) * bucketsX + bx)) {
                        sum += transfer(terrain, donor, receiver);
                    }
                }
            }
        }
        return sum;
    }

    private static double transfer(VoxelVolume terrain, Face donor, Face receiver) {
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
        double falloff = 1 - distance / RANGE_SQUARED;
        double diffuseReflectance = 0.55;
        return diffuseReflectance * donor.incident * facingDonor * facingReceiver * falloff * falloff
            / (Math.PI * distance * Math.max(1, distance));
    }

    private static int bucket(int x, int y, int z, int bucketsX, int bucketsZ) {
        return ((y / BUCKET_WIDTH) * bucketsZ + z / BUCKET_WIDTH) * bucketsX + x / BUCKET_WIDTH;
    }

    private static int buckets(int length) {
        return (length + BUCKET_WIDTH - 1) / BUCKET_WIDTH;
    }

    private record Face(int x, int y, int z, int normal, double incident) {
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
