"""Make an integration-only 26.3 JAR with geometry IDs and texture-matched control strips."""
import argparse
import json
import os
import subprocess
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED

from plan import plant

INCLUDE = "assets/sunsunlantern/shaders/include/gi_terrain.glsl"
MODELS = {
    "brown_terracotta": ("dirt_path_side", "dirt_path_top"),
    "light_gray_terracotta": ("dirt", "farmland_moist"),
    "rooted_dirt": ("dirt_path_side", "dirt_path_top"),
    "coarse_dirt": ("dirt", "farmland_moist"),
}


def baked_proof(runtime, libraries):
    """Compile one capture-only class against the actual pinned harness libraries."""
    runtime = Path(runtime)
    with TemporaryDirectory() as directory:
        tmp = Path(directory)
        api, = (runtime / "mods-cache").glob("fabric-api-*.jar")
        classpath = []
        for entry in (runtime / "classpath").read_text().strip().split(os.pathsep):
            if Path(entry).is_file():
                classpath.append(entry)
            elif libraries is not None and "/libraries/" in entry:
                classpath.append(str(Path(libraries) / entry.split("/libraries/", 1)[1]))
            elif Path(entry).name != "client.jar":
                raise ValueError(f"Missing {entry}; supply --libraries with the matching copied 26.3 libraries")
        classpath.append(str(runtime / "client.jar"))
        with ZipFile(api) as bundle:
            for module in ("fabric-api-base-", "fabric-lifecycle-events-v1-"):
                entry, = [n for n in bundle.namelist() if n.startswith("META-INF/jars/" + module) and n.endswith(".jar")]
                file = tmp / Path(entry).name
                file.write_bytes(bundle.read(entry))
                classpath.append(str(file))
        subprocess.run(["javac", "--release", "25", "-proc:none", "-classpath", os.pathsep.join(classpath),
                        "-d", str(tmp), str(Path(__file__).with_name("BakedControls.java"))], check=True)
        return (tmp / "grassproof/BakedControls.class").read_bytes()


def write_test_jar(original, output, proof_class=None):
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
                                          "\n    if (GiOptions.y == 7) return grassMask(coverage, normal);"
                                          "\n    if (GiOptions.y == 5) return grassMask(coverage, normal);"
                                          "\n    if (GiOptions.y == 4) return albedo;").encode()
                if item.filename == "fabric.mod.json" and proof_class is not None:
                    metadata = json.loads(data)
                    metadata["entrypoints"]["client"].append("grassproof.BakedControls")
                    data = json.dumps(metadata).encode()
                dst.writestr(item, data)
            if proof_class is not None:
                dst.writestr("grassproof/BakedControls.class", proof_class)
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
    parser.add_argument("--runtime", type=Path, help="26.3 runtime; compile the baked-control proof with JDK 25")
    parser.add_argument("--libraries", type=Path, help="matching 26.3 libraries when the original classpath was moved")
    args = parser.parse_args()
    write_test_jar(args.original, args.new_test_jar, baked_proof(args.runtime, args.libraries) if args.runtime else None)
