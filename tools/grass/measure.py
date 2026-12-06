"""Reduce the matched capture arm directories to TSV grass means, ratios and contrasts."""
import argparse
import csv
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
import re

import numpy as np
from PIL import Image

from plan import REQUIRED_BIOMES, LAYERS, poses

MATERIALS = ("bare_grass", "under_plant", "short_grass", "fern", "poppy", "grass_side",
             "path", "full_path", "farmland", "full_farmland", "snow_layer", "snow_block",
             "stone", "white_concrete")
ALL_SUBJECTS = (*MATERIALS, "side_upper", "isolated_quad")
LUMA = np.array([0.2126, 0.7152, 0.0722])
TO_XYZ = np.array([[.4124564, .3575761, .1804375],
                   [.2126729, .7151522, .0721750],
                   [.0193339, .1191920, .9503041]])
VALUES = np.arange(256, dtype=float) / 255
LINEAR = np.where(VALUES <= .04045, VALUES / 12.92, ((VALUES + .055) / 1.055) ** 2.4)
SHOT = re.compile(r"grass-(plains|swamp|badlands|snowy_plains)-(.+)-(full|fast|off)-(color|source|direct|bounce1|mask|mask-repeat|quad-uv|albedo)")
FIELD = re.compile(r"FIELD PROOF (grass-[\w-]+) eye=\(([^)]+)\).*?complete=(\w+) quality=(\w+)")
BIOME = re.compile(r"WATER PROOF (grass-[\w-]+) .+? minecraft:([\w]+) NONE tick=")


@dataclass
class Capture:
    path: Path
    eye: tuple
    command: str
    verified_controls: frozenset
    chat_visible: bool


def captures(directories):
    found = {}
    for directory in directories:
        log = (directory / "client.log").read_text(errors="replace")
        field = {name: (tuple(map(float, eye.split(","))), complete, quality.lower())
                 for name, eye, complete, quality in FIELD.findall(log)}
        biome_proof = dict(BIOME.findall(log))
        verified = frozenset(re.findall(r"GRASS CONTROL (path|farmland) true ", log))
        settings = (directory / "sunsunlantern.properties").read_text().splitlines()
        options = (directory / "options.txt").read_text().splitlines()
        chat_visible = "chatVisibility:2" not in options
        command, commands = None, {}
        proof = (directory / "proof.tsv").read_text()
        if "minecraft:rooted_dirt" in proof or "minecraft:coarse_dirt" in proof:
            soil = re.findall(r"GRASS CONTROL (path|farmland) true [^\n]+ soil=true insetRgb=([0-9a-f]+) fullRgb=([0-9a-f]+)", log)
            if {name for name, a, b in soil if a == b} != {"path", "farmland"}:
                raise ValueError(f"Missing matching donor colors for the soil controls in {directory}")
        for line in proof.splitlines():
            parts = line.split("\t", 2)
            if len(parts) == 3:
                _, action, value = parts
                if action == "command" and value.startswith("tp @s "):
                    command = value
                if action == "shot":
                    commands[value] = command
        for file in sorted(directory.glob("grass-*.png")):
            match = SHOT.fullmatch(file.stem)
            if not match:
                raise ValueError(f"Unknown grass capture: {file}")
            biome, pose, arm, layer = key = match.groups()
            if key in found:
                raise ValueError(f"Duplicate capture: {file}")
            if file.stem not in field or not commands.get(file.stem) or biome_proof.get(file.stem) != biome:
                raise ValueError(f"Missing camera/biome/teleport evidence for {file}")
            eye, complete, quality = field[file.stem]
            if arm != "off" and (complete != "true" or quality != arm):
                raise ValueError(f"Expected converged {arm}, saw {complete}/{quality} at {file}")
            if f"bouncedSunlight={'false' if arm == 'off' else 'true'}" not in settings:
                raise ValueError(f"Unexpected bounce setting in {directory}")
            found[key] = Capture(file, eye, commands[file.stem], verified, chat_visible)
    if not found:
        raise ValueError("No grass captures in the supplied directories")
    return found


def image(path):
    with Image.open(path) as im:
        return np.asarray(im.convert("RGB"))


def mask_codes(rgb, chat_visible=False):
    rgb = rgb.astype(np.int16)
    red, green, blue = rgb.transpose(2, 0, 1)
    # Require the entire exact byte triplet. Ordinary sky, chat and antialiased
    # pixels have no assigned ID; genuine black remains measurable in the color image.
    valid = ((red - 10) % 11 == 0) & (red >= 21) & (red <= 10 + 11 * len(MATERIALS))
    valid &= np.isin(green, (69, 199)) & np.isin(blue, (181, 211, 241))
    codes = np.where(valid, ((red - 10) // 11) + 32 * (green == 199) +
                     64 * (blue == 181) + 128 * (blue == 211), 0)
    # Exclude HUD areas even if native UI is transparent at capture time.
    h, w = codes.shape
    codes[:int(h * .08), :] = codes[int(h * .9):, :] = 0
    codes[h // 2 - 12:h // 2 + 13, w // 2 - 12:w // 2 + 13] = 0
    if chat_visible:
        # A legacy 960x540, GUI-scale 2 smoke had fading command feedback
        # inside x=0..663, y=352..461. Exclude the entire unfocused chat area.
        if (w, h) != (960, 540):
            raise ValueError("Visible-chat exclusion is calibrated only for 960x540")
        codes[300:, :700] = 0
    return codes


def stats(image_rgb, mask):
    if image_rgb.shape[:2] != mask.shape:
        raise ValueError("Capture dimensions changed")
    out = {}
    for n, subject in enumerate(ALL_SUBJECTS, 1):
        selected = (mask & 31) == n if n <= len(MATERIALS) else (mask & (64 if subject == "side_upper" else 128)) != 0
        for sun, exposure in enumerate(("shade", "sun")):
            pixels = image_rgb[selected & (((mask & 32) != 0) == bool(sun))]
            out[exposure, subject] = np.r_[len(pixels), LINEAR[pixels].sum(axis=0)]
    return out


def reduce(captures_by_key):
    sums = defaultdict(lambda: np.zeros(4))
    for (biome, pose, arm, layer), shot in captures_by_key.items():
        if layer.startswith("mask") or layer in ("quad-uv", "albedo"):
            continue
        mask_arm = arm if arm != "off" else "full"
        reference = captures_by_key[biome, pose, mask_arm, "mask"]
        final_mask = captures_by_key[biome, pose, mask_arm, "mask-repeat"]
        for ref in (reference, final_mask):
            if shot.eye != ref.eye or shot.command != ref.command:
                raise ValueError(f"Camera mismatch at {shot.path}: {shot.eye}, {shot.command}")
        chat_visible = shot.chat_visible or reference.chat_visible or final_mask.chat_visible
        mask = mask_codes(image(reference.path), chat_visible)
        if not np.array_equal(mask, mask_codes(image(final_mask.path), chat_visible)):
            raise ValueError(f"Visible geometry moved between mask shots at {shot.path}")
        if np.count_nonzero(mask) < 256:
            raise ValueError(f"Fewer than 256 material-ID pixels at {reference.path}")
        for (exposure, subject), value in stats(image(shot.path), mask).items():
            if subject.startswith("full_") and subject[5:] not in shot.verified_controls:
                value = np.zeros(4)  # Never call an unverified terracotta top a material match.
            sums[biome, pose, arm, layer, exposure, subject] += value
            regular = pose.removesuffix("-swapped")
            if regular.endswith(("-meadow", "-strips")):
                family = regular.split("-")[0] + ("-swapped" if regular != pose else "")
                sums[biome, family, arm, layer, exposure, subject] += value
    return sums


def rgb(value):
    return value[1:] / value[0] if value[0] else np.full(3, np.nan)


def xy(v):
    xyz = TO_XYZ @ v
    return xyz[:2] / xyz.sum() if xyz.sum() > 0 else np.full(2, np.nan)


def ratio(a, b):
    return a / b if np.isfinite(b) and b > 0 else np.nan


def write(path, columns, rows):
    with path.open("w", newline="") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow(columns.split())
        for row in rows:
            writer.writerow("NA" if isinstance(v, (float, np.floating)) and not np.isfinite(v) else
                            f"{v:.8g}" if isinstance(v, (float, np.floating)) else v for v in row)


def tables(sums, output, baseline):
    output.mkdir(parents=True, exist_ok=True)
    means, ratios, contrasts = [], [], []
    for key, value in sorted(sums.items()):
        v = rgb(value)
        means.append((*key, int(value[0]), *v, v @ LUMA, *xy(v)))
    write(output / "grass-means.tsv", "biome pose arm layer exposure subject pixels R G B Y x y", means)
    groups = sorted({key[:4] for key in sums})
    for group in groups:
        contrasts_by_light = {}
        for light in ("sun", "shade"):
            def material(name):
                return rgb(sums[(*group, light, name)])
            def brightness(name):
                return material(name) @ LUMA
            for a, b in (("short_grass", "bare_grass"), ("under_plant", "bare_grass"),
                         ("bare_grass", "white_concrete"), ("bare_grass", "stone"), ("grass_side", "bare_grass"),
                         ("path", "full_path"), ("farmland", "full_farmland"), ("snow_layer", "snow_block")):
                r = ratio(brightness(a), brightness(b))
                ratios.append((*group, light, a, b, r, np.linalg.norm(xy(material(a)) - xy(material(b)))))
                contrasts_by_light[light, a, b] = r
            biome, pose, arm, layer = group
            if layer == "color" and arm != "off":
                for control in ("bare_grass", "stone", "white_concrete"):
                    off = sums.get((biome, pose, "off", layer, light, control))
                    if off is not None:
                        contrasts.append((*group, light, control, "on_over_off", ratio(brightness(control), rgb(off) @ LUMA)))
                    before = baseline.get((*group, light, control))
                    if before is not None:
                        contrasts.append((*group, light, control, "change_from_baseline",
                                          ratio(brightness(control) - before, before)))
        name = ("short_grass", "bare_grass")
        contrasts.append((*group, "sun/shade", "short_grass/bare_grass", "sun_over_shade_minus_one",
                          ratio(contrasts_by_light["sun", *name], contrasts_by_light["shade", *name]) - 1))
        biome, pose, arm, layer = group
        if pose in ("plane-sun-a", "plane-shade-a"):
            light = pose.split("-")[1]
            other = sums.get((biome, pose[:-1] + "b", arm, layer, light, "isolated_quad"))
            if other is not None:
                first = rgb(sums[(*group, light, "isolated_quad")]) @ LUMA
                second = rgb(other) @ LUMA
                contrasts.append((*group, light, "isolated_quad", "abs_a_minus_b_over_mean",
                                  ratio(abs(first - second), (first + second) / 2)))
    write(output / "grass-ratios.tsv", "biome pose arm layer exposure numerator denominator Y_ratio CIE_xy_distance", ratios)
    write(output / "grass-contrasts.tsv", "biome pose arm layer exposure subject metric value", contrasts)


def baseline_y(path):
    if path is None:
        return {}
    with path.open() as file:
        return {tuple(row[k] for k in ("biome", "pose", "arm", "layer", "exposure", "subject")):
                float(row["Y"]) for row in csv.DictReader(file, delimiter="\t") if row["Y"] != "NA"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directories", type=Path, nargs="+")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--baseline", type=Path, help="phase 1 grass-means.tsv")
    parser.add_argument("--complete", action="store_true", help="require every pose, biome, tier, layer and Off arm")
    args = parser.parse_args()
    images = captures(args.directories)
    if args.complete:
        for shot in images.values():
            if len(shot.verified_controls) != 2:
                raise ValueError(f"Missing baked control proof for {shot.path}")
        for biome in REQUIRED_BIOMES:
            for pose, _ in poses():
                for arm in ("full", "fast", "off"):
                    for layer in (("color",) if arm == "off" else (*LAYERS, "mask", "mask-repeat")):
                        if (biome, pose, arm, layer) not in images:
                            raise ValueError(f"Missing {biome}/{pose}/{arm}/{layer}")
    tables(reduce(images), args.out, baseline_y(args.baseline))


if __name__ == "__main__":
    main()
