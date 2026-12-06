import io
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile

import numpy as np

from mask_jar import INCLUDE, write_test_jar
from measure import LINEAR, mask_codes, stats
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
                self.assertIn(b'"minecraft:block/farmland_moist"', result.read("assets/minecraft/models/block/light_gray_terracotta.json"))
            with self.assertRaises(FileExistsError):
                write_test_jar(source, out)


if __name__ == "__main__":
    unittest.main()
