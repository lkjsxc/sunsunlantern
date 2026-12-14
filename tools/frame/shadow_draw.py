"""Pair the split probe's inclusive ShadowRenderer.draw clocks within one launch."""
import argparse
import csv
import math
import struct
from collections import Counter, defaultdict
from itertools import groupby
from operator import itemgetter
from pathlib import Path
from typing import NamedTuple

# Frame ID, marker host ns, GPU tick, label ID, then twelve cumulative
# command counters. Counter 8 records successful GiTerrain.bind calls.
MARK = struct.Struct(">qqQi32xi12x")
FLAGS = "overflow aborted reset noAcquire noBlit badTick pendingTail unavailable skipped".split()


class Sample(NamedTuple):
    first_ns: int
    last_ns: int
    near_bind: int
    calls: int
    draw_ticks: int
    envelope: str
    envelope_ticks: int


def gpu_interval(records, labels, limit, blit):
    """Return the sum of draw spans and their narrowest common enclosing scope, in ticks."""
    stack = []
    spans = {}
    parents = {"level", "game"}
    calls = draw = 0
    _, first_ns, first_tick, first_label, near_bind = next(records)
    if labels.get(first_label) != "frameStart" or first_tick >= limit or near_bind < 0:
        return None
    ns, tick = first_ns, first_tick
    for _, stamp, value, label, binds in records:
        if stamp < ns or not tick <= value < limit or binds < near_bind or blit in spans:
            return None
        ns, tick, near_bind = stamp, value, binds
        # Pass labels include the attachment details on entry only.
        marker = labels.get(label, "").split("/", 1)[0]
        name = marker[1:]
        if not name or (stack and stack[0][0] == blit and marker != "-" + blit):
            return None
        if marker.startswith("+"):
            if name in ("game", blit) and stack:
                return None
            if name == "level" and not (len(stack) == 1 and stack[0][0] == "game"):
                return None
            if name in spans or (name == "shadowDraw" and any(s == name for s, _ in stack)):
                return None
            stack.append((name, tick))
        elif marker.startswith("-") and stack and stack[-1][0] == name:
            _, start = stack.pop()
            if name == "shadowDraw":
                calls += 1
                draw += tick - start
                parents.intersection_update(scope for scope, _ in stack)
            elif name in ("game", "level", blit):
                spans[name] = tick - start
        else:
            return None
    if stack or blit not in spans:
        return None
    spans["frameToBlit"] = tick - first_tick
    scope = next((s for s in ("level", "game") if s in parents and spans.get(s, 0) > 0), "frameToBlit")
    if draw > spans[scope]:
        return None
    return Sample(first_ns, ns, near_bind, calls, draw, scope, spans[scope])


def gpu_samples(directory):
    info = (directory / "status.txt").read_text().splitlines()[0]
    meta = dict(field.split("=") for field in info.split())
    period, bits = float(meta["period"]), int(meta["validBits"])
    if not math.isfinite(period) or period <= 0 or not 0 < bits <= 64:
        raise ValueError("Invalid timestamp period or valid bit count")
    if meta["closed"] != "true" or meta["overflow"] != "false" or int(meta["errors"]):
        raise ValueError("Incomplete or failed probe capture")
    blit = {"OpenGL": "glBlit", "Vulkan": "blit"}[meta["backend"]]
    labels = {}
    with (directory / "labels.tsv").open() as f:
        for key, name in csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE):
            if int(key) in labels:
                raise ValueError(f"Repeated label ID {key}")
            labels[int(key)] = name

    # The recorder writes a contiguous group when a query retires. Its ID belongs
    # to the frame that issued it. The normal gpu.tsv omits all outside groups.
    samples = {}
    for frame, records in groupby(MARK.iter_unpack((directory / "gpu.bin").read_bytes()), itemgetter(0)):
        if frame in samples:
            raise ValueError(f"Repeated GPU group for frame {frame}")
        samples[frame] = gpu_interval(records, labels, 1 << bits, blit)
    return samples, period / 1e6, int(meta["frames"])


def query(row, samples):
    frame = int(row["frame"])
    present = frame in samples
    sample = samples.pop(frame, None)
    for flag in FLAGS:
        if row[flag] == "1":
            return flag, None
    if row["chosen"] != "1":
        return "notChosen", None
    if not present:
        return "missingFrame", None
    # Marker host stamps are taken at issue, independently of GPU clock origin.
    start = int(row["ns"])
    if not sample or sample.first_ns < start or sample.last_ns > start + int(row["wallNs"]):
        return "invalid", None
    return "complete", sample


def correlate(row, samples, scale):
    state, sample = query(row, samples)
    gpu_calls = sample.calls if sample and row["mode"] in ("detailed", "close") else None
    host = row["shadowDraw"]
    host_ns = -1 if host in (None, "", "NA") else int(host)
    # The split capture only has elapsed time. An explicit count distinguishes
    # an active zero-duration call when provided by the fixture.
    calls = row.get("shadowDrawCalls")
    host_calls = None if calls in (None, "", "NA") else int(calls)
    active = host_ns > 0 if host_calls is None else host_calls > 0
    if host_ns < 0 or (host_calls is not None and host_calls < 0):
        status = "missingHost"
    elif not active:
        status = "conflict" if host_ns or gpu_calls else "inactive"
    elif row["mode"] in ("unmarked", "coarse"):
        status = row["mode"]
    elif not sample:
        status = state
    elif not gpu_calls:
        status = "missingScope"
    elif host_calls is not None and host_calls != gpu_calls:
        status = "countMismatch"
    else:
        status = "ready"

    host_ms = "NA" if status in ("missingHost", "inactive", "conflict") else host_ns / 1e6
    binds = sample.near_bind if sample else "NA"
    counts = (gpu_calls if gpu_calls is not None else "NA",
              host_calls if host_calls is not None and host_calls >= 0 else "NA")
    if status != "ready":
        return status, state, binds, host_ms, "NA", *counts, "NA", "NA", "NA"
    share = sample.draw_ticks / sample.envelope_ticks if sample.envelope_ticks else "NA"
    return (status, state, binds, host_ms, sample.draw_ticks * scale, *counts, sample.envelope,
            sample.envelope_ticks * scale, share)


def percentiles(values):
    # Linear interpolation between ranks, as in the split probe's np.percentile.
    if not values:
        return ["NA"] * 3
    values = sorted(values)
    result = []
    for p in (50, 95, 99):
        index = (len(values) - 1) * p / 100
        lo = int(index)
        result.append(values[lo] + (index - lo) * (values[math.ceil(index)] - values[lo]))
    return result


def report(directory, out):
    samples, scale, frame_count = gpu_samples(directory)
    counts = defaultdict(Counter)
    pairs = defaultdict(list)
    rows = {}
    with (directory / "frames.tsv").open() as source:
        for row in csv.DictReader(source, delimiter="\t"):
            frame = int(row["frame"])
            if frame in rows:
                raise ValueError(f"Repeated host frame {frame}")
            key = row["phase"], row["mode"]
            if row["mode"] not in ("unmarked", "coarse", "detailed", "close"):
                raise ValueError(f"Unknown sampling mode for frame {frame}")
            status, state, binds, host, gpu, *details = correlate(row, samples, scale)
            counts[key][status] += 1
            if status == "ready":
                pairs[key].append((host, gpu))
            rows[frame] = [frame, *key, row["chosen"], status, state, binds, host, gpu, *details]
    if samples:
        raise ValueError(f"GPU group without a host frame {min(samples)}")
    if len(rows) != frame_count:
        raise ValueError("Host frame count differs from status.txt")

    out.mkdir(parents=True, exist_ok=True)
    with (out / "shadow-frames.tsv").open("w") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow("frame phase mode chosen status queryState nearBind hostMs gpuMs calls hostCalls "
                        "envelope envelopeMs gpuShare".split())
        writer.writerows(rows.values())

    with (out / "shadow-summary.tsv").open("w") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow("phase mode frames inactive missingHost conflict active ready unavailable".split()
                        + [f"{metric}P{p}" for metric in ("hostMs", "gpuMs") for p in (50, 95, 99)])
        for key, c in sorted(counts.items()):
            active = c.total() - c["inactive"] - c["missingHost"] - c["conflict"]
            # Outside includes startup and transitions without a fixed scene.
            data = pairs[key] if key[0] != "outside" else []
            writer.writerow([*key, c.total(), c["inactive"], c["missingHost"], c["conflict"],
                             active, c["ready"], active - c["ready"],
                             *percentiles([host for host, _ in data]), *percentiles([gpu for _, gpu in data])])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("split", type=Path, help="one reduced split probe directory")
    parser.add_argument("out", type=Path, help="report directory for this launch")
    args = parser.parse_args()
    report(args.split, args.out)
