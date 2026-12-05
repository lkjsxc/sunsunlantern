package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/** Offline Monte Carlo reference. Follow complete diffuse paths instead of reusing any runtime hit
 * links or radiance. Lighting is measured at the centers of the same unit voxel faces. */
public final class VoxelReference {
    public record Face(int x, int y, int z, int normal) {
        double px() { return VoxelTransport.point(x, VoxelTransport.DX[normal]); }
        double py() { return VoxelTransport.point(y, VoxelTransport.DY[normal]); }
        double pz() { return VoxelTransport.point(z, VoxelTransport.DZ[normal]); }
    }

    public record Patch(double[] incident, int samples, double relativeChange) {}

    private final Scene scene;
    private final Sun sun;
    private final List<HeldLight> heldLights;
    private final Ray ray = new Ray();
    private final Map<Face, float[]> primary = new HashMap<>();

    public VoxelReference(Scene scene, Sun sun) {
        this.scene = scene;
        this.sun = sun;
        heldLights = VoxelTransport.snapshotHeldLights(scene);
    }

    public Patch converge(List<Face> faces, int maxSamples) {
        if (faces.isEmpty() || maxSamples < 1024) throw new IllegalArgumentException();
        double[] previous = null;
        double[] sum = new double[9];
        var random = new SplittableRandom(20261205);
        int count = 0;
        for (int samples = 512; samples <= maxSamples; samples *= 2) {
            for (; count < samples; count++) {
                for (Face face : faces) trace(face, random, sum);
            }
            double[] mean = sum.clone();
            for (int c = 0; c < mean.length; c++) mean[c] /= (double) count * faces.size();
            double change = previous == null ? Double.POSITIVE_INFINITY : distance(previous, mean);
            if (change < 0.02 || samples > maxSamples / 2) {
                return new Patch(mean, samples, change);
            }
            previous = mean;
        }
        throw new IllegalStateException();
    }

    private static double distance(double[] previous, double[] mean) {
        double change = 0;
        for (int term = 0; term < 9; term += 3) {
            double total = 0, delta = 0;
            for (int channel = term; channel < term + 3; channel++) {
                total += mean[channel] * mean[channel];
                delta += Math.pow(previous[channel] - mean[channel], 2);
            }
            change = Math.max(change, Math.sqrt(delta) / Math.max(1e-5, Math.sqrt(total)));
        }
        return change;
    }

    private void trace(Face face, SplittableRandom random, double[] sum) {
        double red = 1, green = 1, blue = 1;
        for (int bounce = 0; bounce <= 8; bounce++) {
            float[] direct = primary.computeIfAbsent(face, this::primary);
            int term = Math.min(bounce, 2) * 3;
            sum[term] += direct[0] * red;
            sum[term + 1] += direct[1] * green;
            sum[term + 2] += direct[2] * blue;

            double radiusSquared = random.nextDouble();
            double angle = random.nextDouble(2 * Math.PI);
            double radius = Math.sqrt(radiusSquared);
            int hit = VoxelTransport.gather(scene, ray, face.px(), face.py(), face.pz(), face.normal,
                radius * Math.cos(angle), radius * Math.sin(angle), Math.sqrt(1 - radiusSquared), 18);
            if (!VoxelTransport.diffuse(hit)) return;
            red *= VoxelTransport.albedo(hit, 0);
            green *= VoxelTransport.albedo(hit, 1);
            blue *= VoxelTransport.albedo(hit, 2);
            face = new Face(ray.x, ray.y, ray.z, ray.normal);
        }
    }

    private float[] primary(Face face) {
        int visible = 0;
        var random = new SplittableRandom(793);
        for (int i = 0; i < 1024; i++) {
            double radiusSquared = random.nextDouble();
            double angle = random.nextDouble(2 * Math.PI);
            double radius = Math.sqrt(radiusSquared);
            if (VoxelTransport.gather(scene, ray, face.px(), face.py(), face.pz(), face.normal,
                radius * Math.cos(angle), radius * Math.sin(angle), Math.sqrt(1 - radiusSquared), 18) == VoxelTransport.SKY) {
                visible++;
            }
        }
        float[] value = new float[3];
        VoxelTransport.direct(scene, sun, ray, face.px(), face.py(), face.pz(), face.normal, visible / 1024.0f, value, 0, heldLights);
        return value;
    }
}
