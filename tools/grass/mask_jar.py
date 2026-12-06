"""Make an integration-only 26.3 JAR with geometry IDs and texture-matched control strips."""
import argparse
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
from zipfile import ZipFile, ZIP_DEFLATED

from plan import plant

INCLUDE = "assets/sunsunlantern/shaders/include/gi_terrain.glsl"
MODELS = {
    "brown_terracotta": ("dirt_path_side", "dirt_path_top"),
    "light_gray_terracotta": ("dirt", "farmland_moist"),
}


def write_test_jar(original, output):
    original, output = Path(original), Path(output)
    species = {None: 0, "short_grass": 1, "fern": 2, "poppy": 3}
    words = [sum(species[plant(start + i, z)] << (2 * i) for i in range(16))
             for z in range(32) for start in (0, 16)]
    mask = Path(__file__).with_name("mask.glsl").read_text().replace(
        "PLANT_MAP", ", ".join(f"0x{word:08x}u" for word in words))
    signature = "vec3 lanternDiffuse(vec3 albedo, out float coverage, out vec3 normal) {"
    # Publish a complete new private file. Silently replacing a release JAR
    # or an older measurement arm would destroy the benchmark provenance.
    with NamedTemporaryFile(dir=output.parent, suffix=".jar") as tmp:
        with ZipFile(original) as src, ZipFile(tmp.name, "w", compression=ZIP_DEFLATED) as dst:
            shader = src.read(INCLUDE).decode()
            if shader.count(signature) != 1:
                raise ValueError("26.3 terrain shader hook is absent or ambiguous")
            for item in src.infolist():
                data = src.read(item)
                if item.filename == INCLUDE:
                    data = shader.replace(signature, mask + "\n" + signature +
                                          "\n    if (GiOptions.y == 7) return grassMask(coverage, normal);").encode()
                dst.writestr(item, data)
            for block, (side, top) in MODELS.items():
                path = f"assets/minecraft/models/block/{block}.json"
                if path in src.namelist():
                    raise ValueError(f"Existing {path} would conflict with fixture control")
                dst.writestr(path, json.dumps({"parent": "minecraft:block/cube_bottom_top",
                    "textures": {"bottom": "minecraft:block/dirt", "side": "minecraft:block/" + side,
                                 "top": "minecraft:block/" + top}}))
        os.link(tmp.name, output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("original", type=Path)
    parser.add_argument("new_test_jar", type=Path)
    args = parser.parse_args()
    write_test_jar(args.original, args.new_test_jar)
