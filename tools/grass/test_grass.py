from pathlib import Path
import tempfile
import unittest
import csv
from zipfile import ZipFile

import numpy as np
from PIL import Image

from mask_jar import INCLUDE, write_test_jar
from diagnostics import bin_samples, pair_bins
from measure import LINEAR, captures, mask_codes, reduce, stats, tables
from plan import fixture, plant, poses


class GrassFixtureTest(unittest.TestCase):
    def test_matrix_and_isolated_plants(self):
        for x in (12, 20):
            self.assertEqual(plant(x, 16), "short_grass")
            for dx, dz in ((1, 1), (1, -1), (-1, 1), (-1, -1)):
                self.assertIsNone(plant(x + dx, 16 + dz))
        for biome in ("plains", "swamp", "badlands"):
            proof = fixture(biome, "full", [])
            self.assertEqual([t for t, _, _ in proof], sorted(t for t, _, _ in proof))
            self.assertEqual(sum(a == "shot" for _, a, _ in proof), len(list(poses())) * 6)
            self.assertEqual(sum(a == "await-gi" for _, a, _ in proof), len(list(poses())))
        off = fixture("plains", "off", ["down-meadow"])
        self.assertEqual([v for _, a, v in off if a == "shot"], ["grass-plains-down-meadow-off-color"])
        self.assertFalse(any(a == "await-gi" for _, a, _ in off))

    def test_ids_use_all_channels_and_preserve_black(self):
        mask = np.zeros((100, 100, 3), dtype=np.uint8)
        mask[21, 21:24] = [43, 69, 211]  # ID 3, shade, isolated short grass
        mask[20, 20] = [43, 69, 210]      # near miss must be ignored
        mask[34, 34] = [76, 199, 181]     # upper side, sun
        image = np.zeros_like(mask)
        image[21, 21:23] = [128, 0, 255]
        measured = stats(image, mask_codes(mask))
        a = measured["shade", "short_grass"]
        np.testing.assert_allclose(a, [3, 2 * LINEAR[128], 0, 2])
        np.testing.assert_allclose(measured["shade", "isolated_quad"], a)
        self.assertEqual(measured["sun", "grass_side"][0], 1)
        self.assertEqual(measured["sun", "side_upper"][0], 1)

    def test_visible_chat_smoke_excludes_fading_feedback_only_in_its_corner(self):
        before = np.zeros((540, 960, 3), dtype=np.uint8)
        after = before.copy()
        after[352:462, :664] = [21, 199, 241]
        after[340, 720] = [43, 69, 211]
        mask = mask_codes(after, chat_visible=True)
        self.assertEqual(np.count_nonzero(mask), 1)
        self.assertEqual(mask[340, 720] & 31, 3)

    def test_registered_captures_reduce_linear_ratios_and_reject_shift(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            colors = np.zeros((100, 120, 3), np.uint8)
            ids = np.zeros_like(colors)
            for start, red, green, brightness in ((0, 21, 69, 64), (30, 43, 69, 96),
                                                  (60, 21, 199, 128), (90, 43, 199, 192)):
                ids[:, start:start+30] = [red, green, 241]
                colors[:, start:start+30] = brightness
            directories = []
            for arm in ("full", "off"):
                game = root / arm
                directories.append(game)
                game.mkdir()
                proof = ["1\tcommand\ttp @s 16 164 12 0 49"]
                log = []
                layers = ("mask", "color", "mask-repeat") if arm == "full" else ("color",)
                for layer in layers:
                    name = f"grass-plains-oblique-meadow-{arm}-{layer}"
                    proof.append(f"10\tshot\t{name}")
                    log.append(f"FIELD PROOF {name} eye=(16.0, 165.62, 12.0) domain=X complete=true quality=FULL")
                    log.append(f"WATER PROOF {name} BlockPos minecraft:plains NONE tick=15")
                    Image.fromarray(ids if "mask" in layer else colors).save(game / (name + ".png"))
                (game / "options.txt").write_text("chatVisibility:2")
                (game / "proof.tsv").write_text("\n".join(proof))
                (game / "client.log").write_text("\n".join(log))
                (game / "sunsunlantern.properties").write_text("bouncedSunlight=" + ("false" if arm == "off" else "true"))
            shots = captures(directories)
            tables(reduce(shots), root / "results", {})
            with (root / "results/grass-ratios.tsv").open() as handle:
                rows = list(csv.DictReader(handle, delimiter="\t"))
            sample, = [r for r in rows if r["pose"] == "oblique" and r["arm"] == "off"
                       and r["exposure"] == "shade" and r["numerator"] == "short_grass"]
            self.assertAlmostEqual(float(sample["Y_ratio"]), LINEAR[96] / LINEAR[64], places=7)
            shots["plains", "oblique-meadow", "off", "color"].eye = (16.1, 165.62, 12.0)
            with self.assertRaisesRegex(ValueError, "Camera mismatch"):
                reduce(shots)

    def test_pair_world_bins_once_despite_unequal_screen_pixel_counts(self):
        def view(n, m):
            uv = np.zeros((1, n + m, 3), dtype=np.uint8)
            colors = np.zeros_like(uv)
            uv[:, :n] = (3, 3, 225)
            uv[:, n:] = (5, 3, 225)
            colors[:, :n] = 64
            colors[:, n:] = 180
            mask = np.full((1, n + m), 131)
            return bin_samples(uv, mask, colors, "shade")
        paired = pair_bins(view(8, 80), view(80, 8), 4)
        self.assertEqual(paired[:5], (2, 0, 0, 88, 88))
        self.assertAlmostEqual(paired[5], (LINEAR[64] + LINEAR[180]) / 2)
        np.testing.assert_allclose(paired[-2:], (0.0, 0.0), atol=1e-14)
        self.assertEqual(pair_bins(view(8, 80), view(80, 8), 10)[0], 0)

    def test_swapped_strips_change_locations_and_keep_the_reference_sprites(self):
        regular = fixture("plains", "full", ["down-strips"])
        swapped = fixture("plains", "full", ["down-strips"], swap=True)
        self.assertIn("fill 0 160 6 31 160 6 minecraft:farmland[moisture=7]", [v for _,a,v in regular if a=="command"])
        self.assertIn("fill 0 160 7 31 160 7 minecraft:farmland[moisture=7]", [v for _,a,v in swapped if a=="command"])
        self.assertIn("fill 0 161 9 31 161 9 minecraft:snow[layers=1]", [v for _,a,v in swapped if a=="command"])
        self.assertIn("grass-plains-down-strips-swapped-full-color", [v for _,a,v in swapped if a=="shot"])
        uv = fixture("plains", "full", ["plane-shade"], quad_uv=True)
        self.assertIn("grass-plains-plane-shade-b-full-quad-uv", [v for _,a,v in uv if a=="shot"])

    def test_soil_material_controls_keep_the_same_positions(self):
        plan = fixture("plains", "full", ["down-strips"], soil_controls=True)
        fills = {v for _, action, v in plan if action == "command"}
        self.assertIn("fill 0 160 5 31 160 5 minecraft:rooted_dirt", fills)
        self.assertIn("fill 0 160 7 31 160 7 minecraft:coarse_dirt", fills)

    def test_test_jar_preserves_ordinary_body_and_precedes_face_gate(self):
        with tempfile.TemporaryDirectory() as directory:
            source, out = (Path(directory) / f"{name}.jar" for name in ("ordinary", "test"))
            sig = "vec3 lanternDiffuse(vec3 albedo, out float coverage, out vec3 normal) {"
            body = "\n    if (face < 0) return vec3(0.0);\n}"
            with ZipFile(source, "w") as zip_file:
                zip_file.writestr(INCLUDE, sig + body)
                zip_file.writestr("ordinary.bin", bytes(range(256)))
            write_test_jar(source, out)
            with ZipFile(out) as result:
                edited = result.read(INCLUDE).decode()
                self.assertTrue(edited.endswith(body))
                self.assertLess(edited.index("if (GiOptions.y == 7)"), edited.index("if (face < 0)"))
                self.assertNotIn("PLANT_MAP", edited)
                self.assertEqual(result.read("ordinary.bin"), bytes(range(256)))
                for block in ("light_gray_terracotta", "coarse_dirt"):
                    self.assertIn(b'"minecraft:block/farmland_moist"', result.read(f"assets/minecraft/models/block/{block}.json"))
            with self.assertRaises(FileExistsError):
                write_test_jar(source, out)


if __name__ == "__main__":
    unittest.main()
