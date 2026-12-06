"""Registered two-sided quad and position-swap diagnostics for the meadow fixture."""
import argparse
import csv
from pathlib import Path

import numpy as np

from measure import LINEAR, LUMA, captures, image, mask_codes, ratio, write
from plan import LAYERS


def bin_samples(uv, mask, rgb, light, albedo=None):
    if uv.shape != rgb.shape or uv.shape[:2] != mask.shape:
        raise ValueError("UV capture dimensions do not match")
    r, g, b = uv.astype(int).transpose(2, 0, 1)
    inside = (mask & 128 != 0) & (((mask & 32) != 0) == (light == "sun"))
    tagged = inside & (b == (229 if light == "sun" else 225)) & (r % 2 == 1) & (g % 2 == 1)
    if not np.any(tagged):
        raise ValueError("No registered quad-coordinate pixels")
    index = (r[tagged] // 2) + 128 * (g[tagged] // 2)
    n = np.bincount(index, minlength=128 * 128)
    linear = LINEAR[rgb[tagged]]
    if albedo is not None:
        reflectance = LINEAR[albedo[tagged]]
        valid = (reflectance > 0.0).all(axis=1)
        index = index[valid]
        n = np.bincount(index, minlength=128 * 128)
        linear = linear[valid] / reflectance[valid]
    y = linear @ LUMA
    totals = np.bincount(index, weights=y, minlength=n.size)
    return n, np.divide(totals, n, out=np.zeros_like(totals), where=n > 0)


def pair_bins(a, b, minimum):
    an, av = a
    bn, bv = b
    ai, bi = an >= minimum, bn >= minimum
    common = ai & bi
    if not np.any(common):
        return (0, int(ai.sum()), int(bi.sum()), 0, 0, np.nan, np.nan, np.nan, np.nan)
    aa, bb = av[common], bv[common]
    ym = (aa + bb).mean() / 2
    return (int(common.sum()), int((ai & ~bi).sum()), int((bi & ~ai).sum()),
            int(an[common].sum()), int(bn[common].sum()), aa.mean(), bb.mean(),
            ratio(abs(aa.mean() - bb.mean()), ym), ratio(abs(aa - bb).mean(), ym))


def pairs(dirs, out):
    shots = captures(dirs)
    runs = sorted({(biome, arm, pose.split("-")[1]) for biome, pose, arm, layer in shots
                   if layer == "quad-uv"})
    if not runs:
        raise ValueError("No quad-uv captures; set GRASS_QUAD_UV=1 for the two plane poses")
    rows = []
    for biome, arm, light in runs:
        views = []
        for side in ("a", "b"):
            pose = f"plane-{light}-{side}"
            base = biome, pose, arm
            uv = shots[*base, "quad-uv"]
            first, last = shots[*base, "mask"], shots[*base, "mask-repeat"]
            if first.command != uv.command or last.command != uv.command or first.eye != uv.eye or last.eye != uv.eye:
                raise ValueError(f"Camera mismatch in {pose}")
            mask = mask_codes(image(first.path), first.chat_visible)
            if not np.array_equal(mask, mask_codes(image(last.path), last.chat_visible)):
                raise ValueError(f"Mask registration changed in {pose}")
            coords = image(uv.path)
            layers = {}
            albedo = shots.get((*base, "albedo"))
            reflectance = image(albedo.path) if albedo else None
            for layer in (*LAYERS, *(("albedo",) if albedo else ())):
                shot = shots[*base, layer]
                if shot.command != uv.command or shot.eye != uv.eye:
                    raise ValueError(f"Camera mismatch in {shot.path}")
                pixels = image(shot.path)
                layers[layer] = bin_samples(coords, mask, pixels, light)
                if reflectance is not None and layer in ("source", "color"):
                    layers[layer + "_over_albedo"] = bin_samples(coords, mask, pixels, light, reflectance)
            views.append(layers)
        for layer in sorted(views[0].keys() & views[1].keys()):
            for minimum in (1, 4, 8):
                rows.append((biome, arm, light, layer, minimum,
                             *pair_bins(views[0][layer], views[1][layer], minimum)))
    write(out, "biome arm light layer min_pixels common_bins a_only_bins b_only_bins a_pixels b_pixels "
          "a_Y b_Y absolute_mean_difference_over_mean mean_absolute_bin_difference_over_mean", rows)


def swaps(means_path, out):
    with means_path.open() as source:
        table = {tuple(r[key] for key in ("biome", "pose", "arm", "layer", "exposure", "subject")):
                 (int(r["pixels"]), float(r["Y"]) if r["Y"] != "NA" else np.nan)
                 for r in csv.DictReader(source, delimiter="\t")}
    rows = []
    runs = sorted({k[:5] for k in table if k[1].endswith("-swapped")})
    if not runs:
        raise ValueError("Need normal and GRASS_SWAP=1 strip captures in the same grass-means.tsv")
    for biome, swapped, arm, layer, light in runs:
        pose = swapped.removesuffix("-swapped")

        def read(view, subject):
            return table[biome, view, arm, layer, light, subject]

        for subject, full in (("path", "full_path"), ("farmland", "full_farmland"),
                              ("snow_layer", "snow_block"), ("stone", "stone"),
                              ("white_concrete", "white_concrete"), ("bare_grass", "bare_grass")):
            # Normal run puts inset in row A, full in B. Swapped reverses them.
            a, b = read(pose, subject), read(pose, full)
            swapped_a, swapped_b = read(swapped, full), read(swapped, subject)
            at_a, at_b = ratio(a[1], swapped_a[1]), ratio(swapped_b[1], b[1])
            rows.append((biome, pose, arm, layer, light, subject, full,
                         a[0], swapped_a[0], swapped_b[0], b[0], a[1], swapped_a[1], swapped_b[1], b[1],
                         ratio(a[1], b[1]), ratio(swapped_b[1], swapped_a[1]), at_a, at_b,
                         np.sqrt(at_a * at_b), ratio(swapped_b[1], a[1]) if subject == full else np.nan))
    write(out, "biome pose arm layer light inset full n_A_inset n_A_full n_B_inset n_B_full "
          "Y_A_inset Y_A_full Y_B_inset Y_B_full normal_cross_row swapped_cross_row same_row_A same_row_B "
          "counterbalanced_ratio unchanged_control_swapped_over_original", rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    pair = commands.add_parser("pair")
    pair.add_argument("dirs", type=Path, nargs="+")
    pair.add_argument("--out", required=True, type=Path)
    swap = commands.add_parser("swap")
    swap.add_argument("grass_means", type=Path)
    swap.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    if args.command == "pair":
        pairs(args.dirs, args.out)
    else:
        swaps(args.grass_means, args.out)
