"""Emit the progressive 26.3 capture mod's proof.tsv on stdout."""
import math
import os
import re
from pathlib import Path

REQUIRED_BIOMES = ("plains", "swamp", "badlands")
BIOMES = {"plains": 0, "swamp": 64, "badlands": 128, "snowy_plains": 192}
# Consecutive X strips cross the same roof edge. Their material varies along Z.
STRIPS = {4: "dirt_path", 5: "brown_terracotta", 6: "farmland[moisture=7]",
          7: "light_gray_terracotta", 8: "stone", 9: "snow_block",
          10: "stone", 11: "white_concrete", 12: "air"}
LAYERS = ("color", "source", "direct", "bounce1")
PLANE_CELLS = ((12, 16), (20, 16))


def plant(x, z):
    if z % 16 in STRIPS or (x + z) % 2:
        return None
    for px, pz in PLANE_CELLS:
        if (x, z) != (px, pz) and abs(x - px) <= 1 and abs(z - pz) <= 1:
            return None
    if z % 16 == 2:
        return "fern" if x % 4 == 0 else "poppy"
    return "short_grass"


def poses():
    # In spectator mode the camera is 1.62 blocks above the teleport Y.
    # The highest eye stays below the roof underside at 167.
    for tile, z in (("meadow", 16.5), ("strips", 23.5)):
        yield f"oblique-{tile}", (16, 164.6, z - 4.5, 0, 49)
        yield f"eye-{tile}", (16, 161.15, z - 5.0, 0, 18)
        yield f"down-{tile}", (16, 164.9, z, 0, 90)
    # View the same isolated short-grass quad from both sides of its plane.
    for light, (x, z) in zip(("shade", "sun"), PLANE_CELLS):
        for side, d in (("a", -1.8), ("b", 1.8)):
            yaw = math.degrees(math.atan2(d, -d))
            yield f"plane-{light}-{side}", (x + .5 + d, 159.98, z + .5 + d, yaw, 3)


def fixture(biome, arm, selected, quad_uv=False, swap=False, soil_controls=False):
    offset = BIOMES[biome]
    events = []
    tick = 1

    def event(action, value="", wait=0):
        nonlocal tick
        events.append((tick, action, value))
        tick += wait

    def cmd(value, wait=0):
        event("command", value, wait)

    def fill(x, y, z, X, Y, Z, block):
        cmd(f"fill {offset + x} {y} {z} {offset + X} {Y} {Z} minecraft:{block}")

    cmd("gamemode spectator")
    cmd("difficulty peaceful")
    cmd("gamerule minecraft:advance_time false")
    cmd("gamerule minecraft:advance_weather false")
    cmd("gamerule minecraft:random_tick_speed 0")
    cmd("weather clear 1000000")
    cmd("time set 6000")
    cmd(f"tp @s {offset + 16} 164 16 0 30", 80)
    # The existing harness starts in a copied seeded world. Isolate the platform
    # at altitude and clear its surroundings without exceeding /fill's limit.
    for y in range(151, 176, 5):
        fill(-7, y, -7, 38, y + 4, 38, "air")
    for x in (-8, 16):
        for z in (-8, 16):
            cmd(f"fillbiome {offset+x} 148 {z} {offset+x+23} 175 {z+23} minecraft:{biome}")
    fill(0, 159, 0, 31, 159, 31, "dirt")
    fill(0, 160, 0, 31, 160, 31, "grass_block")
    fill(0, 167, 0, 15, 167, 31, "stone")
    strips = STRIPS | ({5: "rooted_dirt", 7: "coarse_dirt"} if soil_controls else {})
    for z in range(32):
        strip = z % 16
        if swap and 4 <= strip <= 9:
            strip ^= 1
        if strip in strips:
            fill(0, 160, z, 31, 160, z, strips[strip])
            if strip == 8:
                fill(0, 161, z, 31, 161, z, "snow[layers=1]")
        else:
            for x in range(32):
                species = plant(x, z)
                if species:
                    cmd(f"setblock {offset+x} 161 {z} minecraft:{species}")
        tick += 1
    event("await-block", f"{offset+20} 161 16 short_grass", 30)
    for pose, (x, y, z, yaw, pitch) in poses():
        if selected and not any(pose == s or pose.startswith(s + "-") for s in selected):
            continue
        cmd(f"tp @s {offset+x:.4f} {y:.4f} {z:.4f} {yaw:.4f} {pitch:.4f}", 35)
        if arm != "off":
            event("await-gi", wait=6)
        prefix = f"grass-{biome}-{pose}{'-swapped' if swap else ''}-{arm}"
        event("mark", prefix)
        layers = ("color",) if arm == "off" else ("mask", *LAYERS, "mask-repeat")
        if quad_uv and pose.startswith("plane-") and arm != "off":
            layers = (*layers[:-1], "quad-uv", "albedo", layers[-1])
        for layer in layers:
            if arm != "off":
                overrides = {"mask": "blockers", "mask-repeat": "blockers", "quad-uv": "sky_visibility", "albedo": "bounce2"}
                inspection = overrides.get(layer, layer)
                event("layer", inspection, 5)
            event("shot", f"{prefix}-{layer}", 5)
    event("stop")
    return events


def main():
    biome = os.environ.get("GRASS_BIOME", "plains")
    arm = os.environ.get("GRASS_ARM", "full")
    if biome not in BIOMES or arm not in ("full", "fast", "off"):
        raise SystemExit("GRASS_BIOME=plains|swamp|badlands|snowy_plains; GRASS_ARM=full|fast|off")
    selected = os.environ.get("GRASS_POSES", "").split()
    if selected and any(not any(p == s or p.startswith(s + "-") for p, _ in poses()) for s in selected):
        raise SystemExit("GRASS_POSES contains an unknown pose")
    # The shared runner writes its settings before it asks for proof.tsv. Only
    # the wrapper supplies this explicit, newly created private game directory.
    if copied_game := os.environ.get("GRASS_GAME"):
        options = Path(copied_game) / "options.txt"
        opt, count = re.subn(r"(?m)^chatVisibility:[012]$", "chatVisibility:2", options.read_text())
        if count != 1:
            raise SystemExit("Missing or ambiguous chatVisibility in the copied game")
        options.write_text(opt)
        config = Path(copied_game) / "config/sunsunlantern.properties"
        settings = config.read_text()
        if settings.count("bouncedSunlight=true\n") != 1:
            raise SystemExit("Unexpected harness bounce configuration")
        if arm == "off":
            config.write_text(settings.replace("bouncedSunlight=true\n", "bouncedSunlight=false\n"))
    for row in fixture(biome, arm, selected, os.environ.get("GRASS_QUAD_UV") == "1", os.environ.get("GRASS_SWAP") == "1",
                       os.environ.get("GRASS_SOIL_CONTROLS") == "1"):
        print(*row, sep="\t")


if __name__ == "__main__":
    main()
