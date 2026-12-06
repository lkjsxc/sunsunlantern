package io.github.lkjsxc.sunsunlantern.core;

import java.util.List;
import java.util.Locale;

/** Counterfactual grass-donor pigment. The neutral witness, geometry and lighting never change. */
public final class DonorProbe {
    private static final VoxelTransport.Domain DOMAIN = new VoxelTransport.Domain(0, 0, 0, 16);

    private record Patch(int pigment) implements VoxelTransport.Scene {
        public int cell(int x, int y, int z) {
            if (y == 4 && x >= 1 && x <= 14 && z >= 1 && z <= 14) {
                return VoxelTransport.DIFFUSE | pigment;
            }
            // A small white downward-facing witness sees the sunlit floor more than the sky.
            if (y == 7 && x == 8 && z == 8) return VoxelTransport.DIFFUSE | 0xffffff;
            return VoxelTransport.AIR;
        }

        public boolean openSky(int x, int y, int z) {
            if (x == 8 && z == 8 && y <= 7) return false;
            return y > 4 || x < 1 || x > 14 || z < 1 || z > 14;
        }

        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    }

    public static void main(String[] args) {
        if (args.length == 0) throw new IllegalArgumentException("Pass one or more six-digit donor sRGB colors");
        var key = new CelestialGiKey();
        key.update(CelestialModel.evaluate(4800, 0, 0, 0));
        System.out.println("tier,donor_srgb,direct_r,direct_g,direct_b,bounce1_r,bounce1_g,bounce1_b");
        for (var quality : DiffuseField.Quality.values()) {
            for (String hex : args) {
                if (!hex.matches("[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Invalid RGB: " + hex);
                var scene = new Patch(Integer.parseInt(hex, 16));
                var field = new DiffuseField(scene, DOMAIN, key.transport(), quality);
                while (!field.complete()) field.advance(Long.MAX_VALUE);
                var incident = field.incident(8, 7, 8, 0);
                System.out.printf(Locale.ROOT, "%s,%s", quality, hex);
                for (int i = 0; i < 6; i++) System.out.printf(Locale.ROOT, ",%.8f", incident[i]);
                System.out.println();
            }
        }
    }
}
